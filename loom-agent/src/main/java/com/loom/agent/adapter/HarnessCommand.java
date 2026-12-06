package com.loom.agent.adapter;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把管理员配置的一条 harness 命令变成 {@link ProcessBuilder}。
 *
 * <h3>安全边界（这个类存在的理由）</h3>
 * 命令行<b>永远</b>来自 {@code engines.command}（管理员在后台填的），
 * 用户输入只有两种去处：{@code stdin}，或者命令里显式写了 {@code {prompt}} 的位置。
 * 两者都<b>不经过 shell</b>：
 * <ul>
 *   <li>命令按空白切分成参数数组交给 {@code ProcessBuilder}，没有 {@code sh -c} / {@code cmd /c} 拼接；</li>
 *   <li>Windows 上 {@code .cmd} / {@code .bat} 必须用 {@code cmd.exe} 启动，
 *       而 {@code cmd.exe} <b>会二次解析</b>命令行 —— 见下面的实测。</li>
 * </ul>
 *
 * <h3>{@code {prompt}} 为什么对 {@code .cmd} 是"有条件允许"</h3>
 * 最初的规则是".cmd / .bat 一律不许 {prompt}"，理由是提示词进 cmd.exe 就是进 shell 解析。
 * 这条规则<b>实测是对的</b>，但不能只停在这里：{@code dsh} 的 headless 模式
 * 只收位置参数（{@code argument("[task...]")}，没有 stdin 通道），而它恰好是个
 * {@code .cmd} 外壳。于是分两步：
 *
 * <ol>
 *   <li><b>先证明 cmd.exe 真的会二次解析</b>（本机 Windows 实测，提示词由
 *       {@code ProcessBuilder} 以"单个参数"交给 {@code cmd.exe /d /c}）：
 *       <ul>
 *         <li>{@code 做一个首页 & 顺便 | 加个 <导航> ^和 %PATH% 变量}
 *             → {@code & | < >} 在双引号内确实是字面量，但 <b>{@code %PATH%} 被展开</b>
 *             （提示词里的变量名会被替换成本机路径）；</li>
 *         <li>{@code 把标题改成 "你好"，然后收工} → 参数被 {@code "} 切断；</li>
 *         <li>{@code x" & > INJECTED.txt echo pwned & "} → <b>注入成功</b>
 *             （{@code INJECTED.txt} 真的被创建，内容是 pwned）；</li>
 *         <li>多行提示词 → 命令行在第一个换行处断掉，shim 根本没跑起来。</li>
 *       </ul>
 *       结论：<b>只要提示词经过 cmd.exe，就没有安全的转义方式</b>（{@code %} 在引号内也展开，
 *       {@code "} 无法在引号内转义）。所以"仅对解释器类禁止、.cmd 放行"是错的。</li>
 *   <li><b>再绕过 cmd.exe</b>：npm 装的 CLI 都会带一个 {@code .cmd} 外壳，外壳内容里写着
 *       真正要跑的程序（{@code node <…>\bin.js} 或 {@code <…>.exe}）。能解析出来就<b>直接
 *       启动真实目标</b>，把参数交给 {@code CreateProcess}（{@code node} / 目标 exe 自己
 *       按 argv 取参，不再有任何 shell 解析）——见 {@link #unwrapShim(Path)}。</li>
 * </ol>
 *
 * 于是规则变成：{@code {prompt}} 只允许用在「能被 {@code CreateProcess} 直接启动的可执行文件」上；
 * {@code .cmd} / {@code .bat} <b>只有在能解析出真实目标</b>时才算数，
 * 解释器本体（{@code cmd} / {@code powershell} / {@code sh} …）永远不行。
 *
 * <h3>三个占位符</h3>
 * <ul>
 *   <li>{@code {prompt}} → 用户提示词作为<b>单独一个 argv</b>（多行、空格、引号都原样保留）；</li>
 *   <li>{@code {settings}} → 平台本轮生成的临时 settings JSON 的路径，同样作为单独一个 argv
 *       （<b>不能</b>把 JSON 本身写进命令行：{@code claude --settings '{"a":1}'}
 *       经 shell 转一手就会变成 {@code Invalid JSON provided to --settings}，实测如此）；</li>
 *   <li>两个都不写 → 提示词写进子进程 stdin。</li>
 * </ul>
 *
 * <h3>子进程环境：白名单，不是继承</h3>
 * 起进程时由 {@link HarnessEnv} 把环境<b>清空后按名单重建</b>：harness 只拿得到调用模型
 * 必需的凭据；数据库密码、加密主密钥、平台 Key、管理员密码一律不传
 * （{@code SPRING_*} / {@code LOOM_*} / {@code MYSQL_*} / {@code JAVA_*} / {@code MAVEN_*}
 * 都不在名单里）。名单本身、以及"为什么每一项非在不可"，写在 {@link HarnessEnv}。
 * <p>
 * 为什么不是"继承父环境再删几个危险项"：黑名单会漏（后端明天多一个变量就悄悄漏一次），
 * 而白名单漏了只会让 harness 起不来 —— 失败是可见的，泄漏不是。
 */
public final class HarnessCommand {

    /** 命令里的提示词占位符：整 token 等于它才会被替换 */
    public static final String PROMPT_PLACEHOLDER = "{prompt}";

    /**
     * 命令里的 settings 文件占位符。
     *
     * <p>平台每轮生成一个临时 JSON（权限设置），把<b>路径</b>交给 harness。
     * 用占位符而不是写死在适配器里，是为了让"沙箱配置"仍然是<b>管理员可见的命令</b>的一部分：
     * 换了 harness 就知道 settings 该传给谁，不传就说明这个 harness 没有这个能力。
     */
    public static final String SETTINGS_PLACEHOLDER = "{settings}";

    /** 需要 {@code cmd.exe} 包一层的扩展名（Windows 上双击可执行、但 CreateProcess 不认） */
    private static final List<String> SHELL_SCRIPT_EXTENSIONS = List.of(".cmd", ".bat");

    /**
     * 本身就是"命令解析器"的可执行文件。
     *
     * <p>把用户提示词作为参数交给它们，等于把提示词丢进 shell 解析 ——
     * 一个 {@code &} 就能续上第二条命令。所以这些程序一律不允许 {@code {prompt}}，
     * 提示词只能走 stdin。
     */
    private static final List<String> SHELL_EXECUTABLES = List.of(
            "cmd", "cmd.exe", "powershell", "powershell.exe", "pwsh", "pwsh.exe",
            "bash", "bash.exe", "sh", "sh.exe", "zsh", "fish", "csh", "tcsh", "wsl");

    /** npm 生成的 {@code .cmd} 外壳里，真正要跑的目标总在这几种扩展名上 */
    private static final Pattern SHIM_TARGET = Pattern.compile("\"([^\"]*\\.(?:exe|js|mjs|cjs))\"",
            Pattern.CASE_INSENSITIVE);

    /** {@code %dp0%}：npm 外壳里代表"外壳自己所在的目录" */
    private static final Pattern SHIM_DP0 = Pattern.compile("%dp0%", Pattern.CASE_INSENSITIVE);

    /** 外壳里还残留的其它 %变量% —— 我们不做变量展开，只能放弃绕过 */
    private static final Pattern SHIM_UNRESOLVED_VAR = Pattern.compile("%[A-Za-z_][A-Za-z0-9_]*%");

    /** 外壳文件最多读这么多（npm 外壳都是几 KB；超了说明不是外壳） */
    private static final long SHIM_MAX_BYTES = 32 * 1024;

    private HarnessCommand() {
    }

    /** 一条命令能否解析到可执行文件（界面上的"可用 / 未安装"） */
    public static boolean available(String command) {
        return executableToken(command) != null;
    }

    /**
     * 命令的第一个 token 能否解析到真实文件。
     *
     * @return 解析到的可执行文件；解析不到返回 null
     */
    public static Path executableToken(String command) {
        List<String> tokens = tokenize(command);
        if (tokens.isEmpty()) {
            return null;
        }
        return resolve(tokens.get(0));
    }

    /**
     * 命令里是否用了 {@code {prompt}}，且这个位置能安全地放用户输入。
     *
     * <p>三条：不是命令解释器；是能直接 CreateProcess 的程序；
     * 若它只是 {@code .cmd} / {@code .bat} 外壳，必须能解析出真实目标（否则会经 cmd.exe 二次解析）。
     */
    public static boolean supportsPromptArgument(String command) {
        if (!tokenize(command).contains(PROMPT_PLACEHOLDER)) {
            return false;
        }
        Path exe = executableToken(command);
        if (exe == null || isShell(exe)) {
            return false;
        }
        if (!needsCmdWrapper(exe)) {
            return true;
        }
        return unwrapShim(exe).isPresent();
    }

    /** 这个可执行文件是不是一个命令行解释器 */
    static boolean isShell(Path exe) {
        if (exe == null) {
            return false;
        }
        String name = exe.getFileName().toString().toLowerCase(Locale.ROOT);
        return SHELL_EXECUTABLES.contains(name);
    }

    /**
     * 这条命令有没有<b>下发限制参数</b>（给界面显示"受限模式"用，不参与任何安全判定）。
     *
     * <p>判据就是命令里有没有那几根杠杆：工具白名单（{@code --tools} /
     * {@code --allowedTools} / {@code --disallowedTools}）、权限模式
     * （{@code --permission-mode}）、以及平台下发的受限设置（{@code {settings}}）。
     * <b>没有</b>这些的 harness 命令（比如 {@code dsh --profile headless {prompt}}）
     * 就是"跑起来再说"，界面不该给它贴受限的标签 —— 否则用户会以为已经关住笼子了。
     */
    public static boolean restricted(String command) {
        List<String> tokens = tokenize(command);
        for (String token : tokens) {
            String lower = token.toLowerCase(Locale.ROOT);
            if ("--tools".equals(lower) || "--allowedtools".equals(lower) || "--allowed-tools".equals(lower)
                    || "--disallowedtools".equals(lower) || "--disallowed-tools".equals(lower)
                    || "--permission-mode".equals(lower) || "--sandbox".equals(lower)) {
                return true;
            }
            if (SETTINGS_PLACEHOLDER.equals(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从 npm 风格的 {@code .cmd} / {@code .bat} 外壳里解析出"真正要跑的程序"。
     *
     * <p>为什么要这么做：Windows 上 {@code .cmd} 只能经 {@code cmd.exe} 启动，
     * 而 {@code cmd.exe} 会对命令行做第二次解析（{@code %} 展开、{@code "} 切词，
     * 详见类注释里的实测）。直接把外壳里写明的目标程序启动起来，这些解析就不存在了。
     *
     * <h3>只认"确定是 npm 外壳"的形状</h3>
     * <ol>
     *   <li>扩展名 {@code .cmd} / {@code .bat}，文件不大；</li>
     *   <li>内容里出现 {@code node_modules}（npm 全局安装的特征）；</li>
     *   <li>最后一个形如 {@code "…{@code \}node_modules{@code \}…{@code \}.js|.exe"} 的引号串是目标，
     *       {@code %dp0%} 换成外壳所在目录；</li>
     *   <li>目标还是 {@code %其他变量%} 包着的、或者 {@code .js} 却找不到 {@code node} → 放弃。</li>
     * </ol>
     *
     * @return 直接启动的 argv 前缀（{@code ["node.exe", "…\bin.js"]} 或 {@code ["…\claude.exe"]}）；
     *         不是可识别的 npm 外壳时返回空
     */
    static Optional<List<String>> unwrapShim(Path shim) {
        if (shim == null || !isWindows() || !needsCmdWrapper(shim)) {
            return Optional.empty();
        }
        if (isShell(shim)) {
            return Optional.empty();
        }
        String text;
        try {
            if (Files.size(shim) > SHIM_MAX_BYTES) {
                return Optional.empty();
            }
            text = Files.readString(shim, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        if (!text.toLowerCase(Locale.ROOT).contains("node_modules")) {
            return Optional.empty();
        }

        Path dir = shim.toAbsolutePath().getParent();
        if (dir == null) {
            return Optional.empty();
        }
        String target = null;
        Matcher matcher = SHIM_TARGET.matcher(text);
        while (matcher.find()) {
            String candidate = matcher.group(1);
            if (candidate.toLowerCase(Locale.ROOT).contains("node_modules")) {
                // 取最后一个：npm 外壳里目标在 %* 之前，前面那句 IF EXIST 只是选 node
                target = candidate;
            }
        }
        if (target == null) {
            return Optional.empty();
        }
        String expanded = SHIM_DP0.matcher(target).replaceAll(Matcher.quoteReplacement(dir.toString() + File.separator));
        if (SHIM_UNRESOLVED_VAR.matcher(expanded).find()) {
            return Optional.empty();
        }

        Path targetPath;
        try {
            targetPath = Path.of(expanded);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        if (!Files.isRegularFile(targetPath)) {
            return Optional.empty();
        }
        String lower = expanded.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".exe")) {
            return Optional.of(List.of(targetPath.toString()));
        }
        // .js / .mjs / .cjs：用 node 跑。优先外壳旁边的 node.exe（npm 全局目录里就有），
        // 否则回退到 PATH 上的 node —— 两者都要能解析到真实文件
        Path node = Files.isRegularFile(dir.resolve("node.exe")) ? dir.resolve("node.exe") : resolve("node");
        if (node == null) {
            return Optional.empty();
        }
        return Optional.of(List.of(node.toString(), targetPath.toString()));
    }

    /**
     * 组装子进程。
     *
     * @param command      管理员配置的命令
     * @param prompt       用户提示词 + 站点上下文；命令里含 {@code {prompt}} 时作为单个参数传入
     * @param settingsPath 平台本轮生成的 settings JSON 路径；非空时替换命令里的 {@code {settings}}
     * @param cwd          工作目录（站点 {@code public/}）
     * @throws IllegalArgumentException 命令为空 / 解析不到可执行文件 / 占位符用法不安全
     */
    public static ProcessBuilder processBuilder(String command, String prompt, Path settingsPath, Path cwd) {
        List<String> tokens = tokenize(command);
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("引擎没有配置 harness 启动命令");
        }
        Path exe = resolve(tokens.get(0));
        if (exe == null) {
            throw new IllegalArgumentException("找不到可执行文件：" + tokens.get(0));
        }

        boolean usesPrompt = tokens.contains(PROMPT_PLACEHOLDER);
        boolean inlinePrompt = usesPrompt && supportsPromptArgument(command);
        if (usesPrompt && !inlinePrompt) {
            throw new IllegalArgumentException("「" + exe.getFileName() + "」不能在命令行里接收提示词"
                    + (isShell(exe) ? "（它是命令解释器）" : "（它是 .cmd/.bat 外壳，且无法解析出真实目标）"));
        }
        boolean usesSettings = tokens.contains(SETTINGS_PLACEHOLDER);
        if (usesSettings && settingsPath == null) {
            throw new IllegalArgumentException("{settings} 需要平台生成配置文件，但这次运行没有生成");
        }

        // 真的要跑谁：.cmd 外壳且必须内联提示词时，先试着绕过 cmd.exe
        List<String> prefix = new ArrayList<>();
        boolean viaCmd = needsCmdWrapper(exe);
        if (viaCmd && inlinePrompt) {
            List<String> direct = unwrapShim(exe).orElse(null);
            if (direct == null) {
                throw new IllegalArgumentException("「" + exe.getFileName() + "」是 .cmd/.bat 外壳，"
                        + "绕过 cmd.exe 需要能解析出真实目标程序，这个外壳解析不出来");
            }
            prefix.addAll(direct);
            viaCmd = false;
        }
        if (prefix.isEmpty()) {
            prefix.add(exe.toString());
        }

        List<String> argv = new ArrayList<>(prefix);
        for (String token : tokens.subList(1, tokens.size())) {
            if (PROMPT_PLACEHOLDER.equals(token)) {
                argv.add(prompt == null ? "" : prompt);
            } else if (SETTINGS_PLACEHOLDER.equals(token)) {
                argv.add(settingsPath.toString());
            } else {
                argv.add(token);
            }
        }

        ProcessBuilder builder;
        if (viaCmd) {
            // 这条路径上命令行里<b>没有</b>用户输入（inlinePrompt 已在上面排除）
            List<String> wrapped = new ArrayList<>(List.of("cmd.exe", "/d", "/c"));
            wrapped.addAll(argv);
            builder = new ProcessBuilder(wrapped);
        } else {
            builder = new ProcessBuilder(argv);
        }

        builder.directory(cwd.toFile());
        builder.redirectErrorStream(true);
        // ★ 环境必须<b>先清空再按白名单放回</b>（见 {@link HarnessEnv}）：
        //   ProcessBuilder.environment() 是父进程环境的一份**副本**，只 put 不 clear
        //   就等于把后端的整份环境（数据库密码 / 加密主密钥 / 平台 Key / 管理员密码）
        //   原样交给一个外部进程。CI / NO_COLOR / TERM 这三个"关掉交互"的开关也由
        //   HarnessEnv 统一写入（父环境里的同名值会被覆盖）。
        HarnessEnv.apply(builder.environment());
        return builder;
    }

    /** 兼容旧调用：不带 settings 占位符的命令 */
    public static ProcessBuilder processBuilder(String command, String prompt, Path cwd) {
        return processBuilder(command, prompt, null, cwd);
    }

    // ------------------------------------------------------------ 解析

    /**
     * 按空白切分，双引号内保留空白（例如带空格的安装路径）。
     *
     * <p>只处理引号分组，<b>不做</b>变量展开、通配、转义 —— 这正是"不要 shell"的意思：
     * 切出来的 token 原样交给 {@code ProcessBuilder}。
     */
    static List<String> tokenize(String command) {
        List<String> tokens = new ArrayList<>();
        if (command == null) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        boolean started = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (ch == '"') {
                quoted = !quoted;
                started = true;
                continue;
            }
            if (!quoted && Character.isWhitespace(ch)) {
                if (started) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    started = false;
                }
                continue;
            }
            current.append(ch);
            started = true;
        }
        if (started) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /** 解析第一个 token：可能是路径，也可能是 PATH 上的命令名 */
    static Path resolve(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String cleaned = token.trim();
        if (cleaned.indexOf('/') >= 0 || cleaned.indexOf('\\') >= 0 || cleaned.indexOf(':') >= 0) {
            Path direct = Path.of(cleaned);
            return Files.isRegularFile(direct) ? direct : null;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        boolean windows = isWindows();
        for (String dir : pathEnv.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            Path base;
            try {
                base = Path.of(dir);
            } catch (RuntimeException e) {
                continue;
            }
            Path hit = probe(base, cleaned, windows);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    /**
     * 在某个 PATH 目录里找命令。
     *
     * <p><b>Windows 上必须先试扩展名</b>：npm 的全局目录里同时有 {@code claude.cmd}（给 cmd 用）、
     * {@code claude.ps1}（给 PowerShell 用）和<b>无扩展名的 {@code claude}</b>（给 Git Bash 用）。
     * 无扩展名那个是 shell 脚本，{@code CreateProcess} 根本执行不了
     * （报 {@code error=193 %1 不是有效的 Win32 应用程序}）。
     * 先试 {@code .cmd} 就能拿到真正能跑的那个。
     */
    private static Path probe(Path dir, String name, boolean windows) {
        if (!windows || hasExtension(name)) {
            Path direct = dir.resolve(name);
            return Files.isRegularFile(direct) ? direct : null;
        }
        for (String ext : new String[]{".exe", ".cmd", ".bat", ".com"}) {
            Path candidate = dir.resolve(name + ext);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        // 只有无扩展名的 shim（Git Bash 用的那种）：仍然返回它，
        // 让"装是装了"这件事成立，真跑不起来时由启动报错说明原因
        Path bare = dir.resolve(name);
        return Files.isRegularFile(bare) ? bare : null;
    }

    private static boolean hasExtension(String name) {
        int dot = name.lastIndexOf('.');
        int sep = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        return dot > sep;
    }

    /** .cmd / .bat 在 Windows 上不能直接 CreateProcess，要 cmd.exe 包一层 */
    static boolean needsCmdWrapper(Path exe) {
        if (!isWindows()) {
            return false;
        }
        String name = exe.getFileName().toString().toLowerCase(Locale.ROOT);
        return SHELL_SCRIPT_EXTENSIONS.stream().anyMatch(name::endsWith);
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** 给管理端校验用的可读提示 */
    public static Optional<String> validate(String command) {
        if (command == null || command.isBlank()) {
            return Optional.of("harness 启动命令不能为空");
        }
        List<String> tokens = tokenize(command);
        if (tokens.isEmpty()) {
            return Optional.of("harness 启动命令不能为空");
        }
        if (containsShellMetacharacters(tokens)) {
            return Optional.of("harness 启动命令不能包含 shell 元字符（; | & $ ` > < 换行）——"
                    + "命令是直接交给进程的，不需要 shell");
        }
        if (tokens.contains(PROMPT_PLACEHOLDER) && !supportsPromptArgument(command)) {
            return Optional.of("{prompt} 不能放在这条命令里：用户提示词进 cmd.exe / powershell 就等于进 shell 解析"
                    + "（实测：提示词里一个 \" 就能续上任意命令）。能用的写法是"
                    + "①把 {prompt} 交给一个真正的可执行文件（.exe）；②交给 npm 装的 xxx.cmd 外壳"
                    + "（平台会绕过外壳直接启动里面的 node / 目标程序）；③去掉 {prompt}，提示词走 stdin");
        }
        return Optional.empty();
    }

    private static boolean containsShellMetacharacters(List<String> tokens) {
        for (String token : tokens) {
            for (char ch : token.toCharArray()) {
                if (ch == ';' || ch == '|' || ch == '&' || ch == '$' || ch == '`'
                        || ch == '>' || ch == '<' || ch == '\n' || ch == '\r') {
                    return true;
                }
            }
        }
        return false;
    }
}
