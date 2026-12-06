package com.loom.agent.adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 外部 harness 子进程的<b>白名单环境</b>：父进程的环境<b>先清空，再按名单放回</b>。
 *
 * <h3>为什么必须清空</h3>
 * {@link ProcessBuilder#environment()} 拿到的是父进程环境的一份<b>副本</b>。旧写法只往上面
 * {@code put} 了 {@code CI} / {@code NO_COLOR} / {@code TERM} 三个键，<b>从没 clear()</b>，
 * 于是 harness 完整继承了后端的整份环境 —— 包括那些只该待在后端进程里的东西：
 * <pre>
 * SPRING_DATASOURCE_URL            jdbc:mysql://mysql:3306/loom
 * LOOM_DB_USER / LOOM_DB_PASSWORD  MySQL 的 root 账号（生产上与 MYSQL_ROOT_PASSWORD 同一个值）
 * LOOM_SECRET_KEY                  API Key 的加密主密钥
 * LOOM_PLATFORM_API_KEY            平台自己的模型 Key
 * LOOM_DEMO_PASSWORD               演示管理员的初始密码
 * MYSQL_ROOT_PASSWORD              数据库 root 密码
 * </pre>
 * 后果不是"理论上可能"：{@code dsh} 有命令执行能力，一句 {@code env} 就全拿到了；
 * {@code claude-code} 虽然没有 Bash，但它有 <b>Read</b> 工具，读 {@code /proc/self/environ}
 * 拿到的是同一份数据。<b>两个引擎都拿得到</b>，所以这不是"只有不受限的那个才有的问题"。
 *
 * <h3>边界（这句话就是这个类的规格）</h3>
 * harness 只拿得到调用模型必需的凭据；数据库密码、加密主密钥、平台 Key、管理员密码
 * 一律不传。
 *
 * <h3>为什么是白名单，而不是把危险项删掉</h3>
 * 黑名单永远会漏：明天后端多一个 {@code LOOM_XXX}、后台多一个 {@code SPRING_YYY}，
 * 忘了加进黑名单就又是一次泄漏，而且<b>不会有任何测试失败</b>。
 * 白名单反过来：新变量默认不传，要用就显式加进来并把理由写在注释里 ——
 * 漏配的后果是"harness 起不来"（立刻可见），而不是"悄悄泄漏"。
 *
 * <p>所以下面每一份名单都是<b>常量 + 逐条注释</b>：每一项都必须能回答"少了它 harness 会怎样"。
 * 尤其 Windows 上的 {@link #SYSTEM_KEYS SystemRoot / COMSPEC / PATHEXT} 三项：
 * 少了它们 {@code .cmd} 直接起不来，而 npm 装的 claude / dsh <b>都是 .cmd 外壳</b>（本机实测）。
 */
public final class HarnessEnv {

    private static final Logger log = LoggerFactory.getLogger(HarnessEnv.class);

    /**
     * 系统类：进程起得来、找得到程序、写得了临时文件、说对语言所需的键。
     *
     * <p>这些值都是<b>机器事实</b>，不含任何平台机密 —— 泄漏它们正是"harness 能正常工作"的前提。
     */
    public static final List<String> SYSTEM_KEYS = List.of(
            // harness 自己（node / claude.exe / dsh）和它拉起的子进程（rg / git / npx）都靠它找程序。
            // 去掉它，命令解析得到文件也起不来第二层；dsh 尤其依赖（node 再拉 node）。
            "PATH",
            // claude-code 把状态写进 ~/.claude.json 与 ~/.claude/；没有 HOME 它只能到处猜。
            "HOME",
            // 我是谁、在什么 shell 里：CLI 拿它做家目录回退、提示符、遥测里的"用户"字段。
            "USER", "LOGNAME", "SHELL",
            // 语言与编码：缺了 LANG，中文提示词经管道往返可能变成问号。
            "LANG", "LC_ALL",
            // 时区：日志与会话时间按谁算（容器里通常就是 TZ=Asia/Shanghai）。
            "TZ",
            // 临时文件：harness 写 settings、缓存、原子写都要一个可写目录。
            "TMPDIR", "TEMP", "TMP",
            // ------------------------------------------------ 以下 Windows 专用（本机实测）----
            // SystemRoot：cmd.exe 与 node 用它定位 %SystemRoot%\system32 下的 DLL / conhost。
            // 清空环境后少了它，Windows 上连 `cmd.exe /c` 都起不来（CreateProcess 报
            // "系统找不到指定的路径"），而 npm 装的 claude / dsh 一律是 .cmd 外壳 —— 两个引擎全废。
            "SystemRoot", "SYSTEMROOT",
            // COMSPEC：cmd.exe 的完整路径。npm 外壳靠它再拉命令解释器
            // （dsh.cmd 里就写着 `title %COMSPEC%`），少了它 .cmd 外壳内部的语法直接失效。
            "COMSPEC",
            // PATHEXT：决定不带扩展名的命令怎么补全（.COM;.EXE;.BAT;.CMD;.JS…）。
            // 少了它，cmd.exe 里 `node` / `npx` 这类写法全部"不是内部或外部命令"，
            // 而 dsh.cmd 的目标恰好就是 `node <...>\bin.js`（见 HarnessCommand#unwrapShim）。
            "PATHEXT",
            // WINDIR：SystemRoot 的老名字，安装脚本 / 老工具读它（与 SystemRoot 同值）。
            "WINDIR");

    /**
     * harness 能正常跑起来所必需、但值由平台决定（或由部署决定）的键。
     *
     * <p>{@code DSH_HOME} 必须在名单里，理由有两条：
     * <ol>
     *   <li>管理员显式设了它（{@code .env} / compose / systemd）时，白名单不能把部署决策抹掉
     *       —— 它得能从父环境透传下来；</li>
     *   <li>没设时由 {@link HarnessEnvironment#apply} 注入 {@code {数据目录}/.dsh}，
     *       注入的前提也是"这个键允许出现在子进程环境里"。</li>
     * </ol>
     */
    public static final List<String> PLATFORM_KEYS = List.of(HarnessEnvironment.DSH_HOME);

    /**
     * 模型凭据：harness 自己去调模型，删不掉。
     *
     * <p>这些<b>不是</b>"顺手传的"：{@code kind=cli} 引擎的模型调用由 harness 子进程自己发出，
     * 平台不代理（只有 {@code api-direct} 走平台）。所以这几把 Key 必须给，
     * 而且只给这几把 —— 平台自己的 {@code LOOM_PLATFORM_API_KEY} <b>不在此列</b>。
     */
    public static final List<String> MODEL_KEYS = List.of(
            // claude-code 连哪个端点：本套件默认指向 DeepSeek 的 Anthropic 兼容端点
            "ANTHROPIC_BASE_URL",
            // claude-code 的主力凭据（Authorization: Bearer）
            "ANTHROPIC_AUTH_TOKEN",
            // 同一把 Key 的另一种头发法（x-api-key）；两种都认，所以两种都留
            "ANTHROPIC_API_KEY",
            // claude 不知道 DeepSeek 有哪些模型，不指它就只能拿 Anthropic 的默认模型名去撞
            "ANTHROPIC_MODEL",
            // dsh 的 deepseek-official 路由默认读它（apiKeyEnv 的默认值）
            "DEEPSEEK_API_KEY",
            // dsh 的端点（默认 https://api.deepseek.com）
            "DEEPSEEK_BASE_URL");

    /**
     * 平台自己加的行为开关：值由平台决定，父环境里的同名值<b>一律被覆盖</b>。
     *
     * <p>{@code CI=1} 关掉交互式提示（harness 不该等一个永远不会来的 TTY），
     * {@code NO_COLOR=1} / {@code TERM=dumb} 让它走最朴素的输出 ——
     * 平台的解析器按行吃 stdout，转义序列只会变成噪音。
     */
    public static final Map<String, String> FIXED = Map.of(
            "CI", "1",
            "NO_COLOR", "1",
            "TERM", "dumb");

    /**
     * 绝不传给 harness 的变量（按<b>名字前缀</b>拦）。
     *
     * <p>白名单已经保证这些进不来，这一层是<b>兜底</b>：万一以后有人往白名单里加错一项
     * （例如为了"修一下 dsh 连不上库"把 {@code LOOM_DB_*} 加进去），或者这个类被绕过去，
     * 这里仍然把它们拦下 —— 单元测试会盯着这条不变式。
     */
    public static final List<String> FORBIDDEN_PREFIXES = List.of(
            // SPRING_DATASOURCE_URL / SPRING_DATASOURCE_PASSWORD / SPRING_PROFILES_ACTIVE …
            "SPRING_",
            // 平台自己的配置，一次全盖住：LOOM_DB_*、LOOM_SECRET_KEY、LOOM_PLATFORM_API_KEY、
            // LOOM_DEMO_PASSWORD、LOOM_DATA_DIR、LOOM_GIT_EXE … 一个都不该出后端进程
            "LOOM_",
            // MYSQL_ROOT_PASSWORD / MYSQL_DATABASE …（compose 里 mysql 服务的变量也会串进 loom 容器）
            "MYSQL_",
            // 构建期的东西：MAVEN_HOME / MAVEN_ARGS / MAVEN_OPTS
            "MAVEN_",
            // JAVA_HOME / JAVA_TOOL_OPTIONS —— 后者还能加载 java agent，等于把代码注入交给环境变量
            "JAVA_");

    /** 白名单全集：系统类 + 平台注入项 + 模型凭据 + 平台固定项（顺序与上面注释一致） */
    public static final List<String> ALLOWED_KEYS;

    static {
        List<String> keys = new ArrayList<>(SYSTEM_KEYS);
        keys.addAll(PLATFORM_KEYS);
        keys.addAll(MODEL_KEYS);
        keys.addAll(FIXED.keySet());
        ALLOWED_KEYS = List.copyOf(keys);
    }

    private HarnessEnv() {
    }

    /**
     * 把子进程环境重置成白名单（父环境 = 当前 JVM 的环境）。
     *
     * <p>调用点在 {@link HarnessCommand#processBuilder} 里、{@code start()} 之前：
     * 环境必须在进程起来之前就位。
     *
     * @param env {@link ProcessBuilder#environment()} 返回的那份可写副本
     */
    public static void apply(Map<String, String> env) {
        apply(env, System.getenv());
    }

    /**
     * 同上，但父环境由调用方给。
     *
     * <p>第二个参数存在的唯一理由是可测：JVM 改不了自己的 {@link System#getenv()}，
     * 而"父环境里有数据库密码"是<b>部署形态</b>才成立的事（docker-compose 注入）。
     * 测试用一份"像生产那样"的表驱动<b>同一条</b>代码路径，再真的把 harness 起起来
     * 看它拿到了什么 —— 不是只读代码。
     *
     * @param env    目标环境表（通常是 {@code ProcessBuilder.environment()}）
     * @param parent 父进程环境（生产上是 {@code System.getenv()}）
     */
    static void apply(Map<String, String> env, Map<String, String> parent) {
        if (env == null) {
            return;
        }
        // ★ 这一步就是修复本身：不清空 = 把父进程的整份环境交给一个外部进程。
        //   ProcessBuilder.environment() 返回的是父环境的**副本**，只 put 不 clear，
        //   数据库密码、加密主密钥、平台 Key、管理员密码就全跟着副本进了 harness。
        env.clear();
        if (parent != null) {
            for (Map.Entry<String, String> entry : parent.entrySet()) {
                String name = entry.getKey();
                String value = entry.getValue();
                if (name == null || value == null || value.isEmpty()) {
                    // 空值不传：compose 里 `${X:-}` 没配置时会展开成空串，
                    // 传进去等于告诉 harness"这个变量设了，但是空的"
                    // （例如 ANTHROPIC_AUTH_TOKEN="" 会让 CLI 以为有凭据）
                    continue;
                }
                if (forbidden(name)) {
                    if (canonical(name) != null) {
                        // 既在白名单又命中敏感名单 = 有人把敏感项加进白名单了，这是代码错误，
                        // 值得每次都喊一声（生产上正常情况下走不到这里）
                        log.warn("[agent] 环境变量 {} 同时出现在白名单与敏感名单里，已拦下 —— 白名单配错了", name);
                    } else {
                        // 正常情况：父环境里有这些键，但它们本来就不在白名单里。
                        // DEBUG 级：名字不是秘密，但每轮都 WARN 一遍只会淹掉真正要紧的日志
                        log.debug("[agent] 环境变量 {} 命中敏感名单，没有传给 harness", name);
                    }
                    continue;
                }
                String key = canonical(name);
                if (key == null) {
                    // 白名单之外的一律丢弃 —— 这条分支就是"数据库密码不会过去"的落点
                    continue;
                }
                env.put(key, value);
            }
        }
        env.putAll(FIXED);
        // 只记数量，不记内容：日志里永远不该出现环境变量的值（那本身就是一次泄漏）
        log.debug("[agent] harness 环境已重置为白名单，共 {} 项；父环境里的其余变量一律不传", env.size());
    }

    /** 这个键会不会出现在 harness 子进程的环境里 */
    public static boolean allowed(String name) {
        return canonical(name) != null;
    }

    /** 这个键是不是"即使父环境里有也绝不传"的敏感项 */
    public static boolean forbidden(String name) {
        if (name == null) {
            return false;
        }
        String upper = name.toUpperCase(Locale.ROOT);
        for (String prefix : FORBIDDEN_PREFIXES) {
            if (upper.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 这个键在白名单里的规范写法；不在名单里返回 {@code null}。
     *
     * <p>Windows 的环境变量名<b>本来就不区分大小写</b>：系统给的是 {@code Path} / {@code ComSpec} /
     * {@code windir}，而子进程认的是 {@code PATH} / {@code COMSPEC} / {@code WINDIR}。
     * 所以只在 Windows 上做忽略大小写的匹配，其它平台保持精确匹配。
     */
    static String canonical(String name) {
        if (name == null) {
            return null;
        }
        for (String key : ALLOWED_KEYS) {
            if (key.equals(name)) {
                return key;
            }
        }
        if (!HarnessCommand.isWindows()) {
            return null;
        }
        for (String key : ALLOWED_KEYS) {
            if (key.equalsIgnoreCase(name)) {
                return key;
            }
        }
        return null;
    }
}
