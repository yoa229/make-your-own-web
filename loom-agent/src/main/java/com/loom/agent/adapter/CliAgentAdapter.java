package com.loom.agent.adapter;

import com.loom.agent.model.AgentDef;
import com.loom.agent.model.AttachmentFile;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ToolEvent;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.config.LoomProperties;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.IdGen;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 真正的 harness 适配器：起一个外部进程，让它自己读写站点目录。
 *
 * <h3>它和 {@link LlmAgentAdapter} 的根本区别</h3>
 * LLM 适配器是"平台拼提示词 → 模型回文本 → 平台解析文件块 → 平台落盘"，
 * 文件是<b>平台</b>写的。这个适配器相反：平台只给一个工作目录，文件由
 * harness（{@code dsh} / {@code claude} …）自己写，平台事后<b>检查</b>写了什么。
 * 于是"模型说它写了"不再等于"文件真的变了" —— 这正是 {@link WorkspaceDiff} 存在的意义。
 *
 * <h3>进程装配</h3>
 * <ul>
 *   <li>工作目录 = 站点 {@code public/}，harness 直接往里写
 *       （<b>注意</b>：cwd 只是"从哪儿开始"，<b>不是</b>沙箱 —— 沙箱靠下面两条）；</li>
 *   <li>提示词 = 用户这句话 + 站名 / 分类 / 现有文件清单，<b>通过 stdin 传入</b>（或占位符参数，见 {@link HarnessCommand}）；</li>
 *   <li>命令里写了 {@code {settings}} 时，平台每轮生成一份受限的 settings JSON
 *       （{@link HarnessSandbox}）并把<b>路径</b>交给 harness：工具白名单 +
 *       {@code --permission-mode acceptEdits}（站点目录内放行、目录外拒绝）+ settings 里的
 *       {@code permissions.deny}，站外写入由 harness 自己挡掉；</li>
 *   <li>{@code stderr} 合并进 {@code stdout}：harness 的报错往往写在 stderr，
 *       而失败时用户最需要看到的恰恰是它；</li>
 *   <li>{@code DSH_HOME} 没被显式设置时，平台注入 {@code {数据目录}/.dsh}
 *       （见 {@link HarnessEnvironment}）—— 不依赖 {@code $HOME} 可写，profile 也跟着数据卷走；</li>
 *   <li>子进程环境是<b>白名单</b>（{@link HarnessEnv}）：清空继承来的环境后只放回系统变量、
 *       {@code DSH_HOME}、以及调模型必需的 {@code ANTHROPIC_*} / {@code DEEPSEEK_*}。
 *       harness 只拿得到调用模型必需的凭据；数据库密码、加密主密钥、平台 Key、管理员密码
 *       一律不传（{@link HarnessEnv} 的注释里写清了每一项的理由）；</li>
 *   <li>命令只来自管理员配置的 {@code engines.command}，<b>绝不</b>由用户输入拼成。</li>
 * </ul>
 *
 * <h3>收尾的四条判定</h3>
 * <ol>
 *   <li>超时（{@code run-timeout-seconds}）→ 杀掉<b>整棵进程树</b>，抛 {@link ErrorCode#RUN_TIMEOUT}；</li>
 *   <li>用户点停止 → 同样杀树，抛 {@link RunCancelledException}；</li>
 *   <li><b>站点目录之外被动过</b> → {@link OutsideChangeGuard} 记 ERROR 日志并抛
 *       {@link ErrorCode#HARNESS_OUTSIDE_WRITE}。</li>
 *   <li>正常结束但 {@code public/} <b>一个文件都没动</b>、<b>也没回话</b> → 报错并附上输出尾部。
 *       这条最重要：否则用户会看到"成功了"却什么都没变，然后去怀疑模型。
 *       "动过"包含<b>harness 自己 {@code git commit} 的情形</b>（{@link WorkspaceDiff} 三路并集）——
 *       不受限的 harness 提交之后工作区是干净的，别把它的成果判成零改动。
 *       "回话"的判据见下面那条。</li>
 * </ol>
 *
 * <p><b>另有一条不参与成败的判定</b>：这一轮运行期间<b>别的站点</b>的工作区有没有被动过
 * （{@link #checkOtherSites}）。它只记 ERROR + 推一条 {@code failed} 的 check 事件，
 * <b>不让本轮失败</b> —— 站点之间互相看不见是当前容器隔离的真实缺口，
 * 但那个信号有竞态噪声，不该有废掉一整轮成果的权限。详见 {@code OutsideChangeGuard} 的类注释。
 *
 * <p><b>但零改动本身不等于失败</b>：{@code exit == 0} 且 harness <b>确实回了话</b>时，
 * 那是<b>合法的对话轮</b>（寒暄 / 提问 / 澄清需求本来就不该改文件），这里只记一条
 * INFO 日志然后正常返回 —— <b>不推任何提示性事件</b>：对话轮是正常结果，
 * 用户明确要求"没有新增也不用提示"（那条卡片以前会在对话里弹一下，纯噪声）。
 * 只有"退出码非零"或"既没改文件、也没说话"才抛错。
 *
 * <h3>「回了话」到底怎么判：两条通道都算</h3>
 * harness 把正文吐到 stdout 上有<b>两种形态</b>，缺一不可：
 * <ul>
 *   <li><b>stream-json</b>（{@code claude --output-format stream-json}）→ 解析出
 *       {@code assistant} 消息里的 text 块，走 {@link HarnessOutputParser.Listener#text}；</li>
 *   <li><b>纯文本</b>（{@code dsh} 这类）→ 每一行都是认不出的原文，走
 *       {@link HarnessOutputParser.Listener#raw} 兜底通道。</li>
 * </ul>
 * 所以判据是 {@code exit == 0 && (解析出过 assistant 正文 || raw 兜底输出足够长)}，
 * "足够长"= 去掉首尾空白后累计 {@link #RAW_REPLY_MIN_CHARS} 字（理由见该常量）。
 * <b>只认前者是线上真实事故</b>：dsh 输出纯文本，正文全走 raw，于是它答得再完整
 * 也会被判成"没有给出可供展示的回复"。而"够长"这一半挡的是另一个方向 ——
 * 只打一行 {@code nothing-to-do} 就退出的坏 harness 不该被当成正常回答。
 *
 * <h3>命令不可用时报 {@code 40012}；开发机上最常见的原因</h3>
 * {@code engines.command} 的第一个 token 靠 {@code PATH} 解析：解析不到时
 * {@link #available(AgentDef)} 为 {@code false}（前端把这一行显示成「未安装」并置灰），
 * 真跑起来则抛 {@link ErrorCode#HARNESS_NOT_INSTALLED}（HTTP <b>40012</b>），消息里带上命令本身。
 * <b>绝不回退到 {@link LlmAgentAdapter}</b> —— 那会把"没装"伪装成"跑成功"，还悄悄花掉 Key 的钱。
 * 开发机上最常见的两个原因：<b>Node 版本低于 22</b>（{@code @anthropic-ai/claude-code} 的
 * {@code engines.node} 要求 {@code >=22}，平台侧只看到退出码非零 + 输出尾部里的 Node 版本报错）；
 * 以及 Windows 上 {@code dsh} 首次运行要在 {@code $DSH_HOME/profiles/node_modules} 建软链，
 * 缺开发者模式 / 管理员权限会 {@code EPERM}（后者由 {@link HarnessHints} 追加排查步骤，
 * Linux 容器里是普通 {@code symlink()}，没有这个问题）。
 */
@Component
public class CliAgentAdapter implements AgentAdapter {

    private static final Logger log = LoggerFactory.getLogger(CliAgentAdapter.class);

    /** 注册表按 {@code kind} 派发；这个 id 只用于日志与断言 */
    public static final String ADAPTER_ID = "cli";

    /** 失败时回贴多少字输出（够看清一行 EPERM / 登录提示，又不会把 SSE 撑爆） */
    private static final int TAIL_CHARS = 3000;

    /**
     * 纯文本 harness 的 <b>raw 兜底输出</b>要多长，才算它真的回了一段话。
     *
     * <h3>为什么需要这个数</h3>
     * 零改动时判断"这轮算不算对话轮"要回答一个问题：harness <b>说话了没有</b>？
     * 而正文有<b>两条通道</b>：stream-json 的 assistant text 走 {@code text()}，
     * 纯文本（{@code dsh} 这类）走 {@code raw()}。以前只认前者，于是 dsh 一次
     * "答得很完整、但没改文件"的对话被判成「没有给出可供展示的回复」——
     * 线上真实反馈，dsh 一直有这个问题，claude-code 因为吐 stream-json 才躲过去。
     *
     * <h3>为什么是 40</h3>
     * 两头都要挡住：
     * <ul>
     *   <li>太严 → dsh 的正文（目录树 / 表格 / 汇总）明明几十上百行，却被判成没回话；</li>
     *   <li>太松 → "只打一行 {@code nothing-to-do} 就退出"的坏 harness 会被当成正常回答，
     *       那正是 {@code reportsZeroChangesWhenNothingHappens} 用例要守住的场景。</li>
     * </ul>
     * 40 字足够容纳一句真正的人话（"你好，我是织站的助手，告诉我你想做什么"约 22 字，
     * 带上一句追问就过线），而 {@code nothing-to-do} 这种作业标记远远够不着。
     *
     * <p><b>判长度时先去掉首尾空白</b>（纯文本 harness 常在结尾打一串空行），
     * 并且按<b>所有 raw 输出累加</b>算而不是单行：它常常一行只吐一小段
     * （目录树一行一个文件），逐行判必然漏。
     */
    static final int RAW_REPLY_MIN_CHARS = 40;

    /** 提示词里最多列多少个现有文件 */
    private static final int MAX_LISTED_FILES = 40;

    /** 提示词里最多带多少条历史 */
    private static final int MAX_HISTORY = 6;

    /** 进度心跳的间隔：harness 长时间不吭声时，让用户看到"还活着" */
    private static final long HEARTBEAT_MILLIS = 2000;

    /**
     * 用户随消息附上的图片在站点里的落脚处（相对 {@code public/}）。
     *
     * <p>为什么要在站点<b>里面</b>：harness 的沙箱边界就是它的工作目录，
     * 读工作目录之外的文件会被它自己的权限系统拒掉（见 {@link #stageImages}）。
     * 名字用下划线开头、不用点号：点号目录在各类管道里常被当成"隐藏文件"跳过，
     * 而 {@code _ref/} 一眼能看出是"参考素材"，并且<b>不在</b>
     * {@code PublishExclusions} 里 —— 用户拿它当背景图时，发布出去的产物里必须有这张图。
     */
    static final String REF_DIR = "_ref";

    private final SettingsService settings;
    private final LoomProperties properties;
    private final OutsideChangeGuard guard;
    private final HarnessOutputParser parser = new HarnessOutputParser();

    public CliAgentAdapter(SettingsService settings, LoomProperties properties, OutsideChangeGuard guard) {
        this.settings = settings;
        this.properties = properties;
        this.guard = guard;
    }

    @Override
    public String id() {
        return ADAPTER_ID;
    }

    /** 命令解析得到才算"装了"；解析不到时界面置灰，运行时明确报错，绝不回退到 LLM 适配器 */
    public boolean available(AgentDef agent) {
        return agent != null && HarnessCommand.available(agent.getCommand());
    }

    @Override
    public void run(RunContext context, EventSink sink) {
        AgentDef agent = context.agent();
        String command = agent == null ? null : agent.getCommand();
        if (command == null || command.isBlank()) {
            throw new BizException(ErrorCode.HARNESS_NOT_INSTALLED,
                    "引擎「" + (agent == null ? "?" : agent.getName()) + "」没有配置 harness 启动命令，"
                            + "请管理员在后台补上");
        }
        Path executable = HarnessCommand.executableToken(command);
        if (executable == null) {
            // 明确说清"没装"，并带上命令本身 —— 不要回退到直接调模型，那会变成一次
            // 悄悄花掉 key 的钱、还假装是 harness 干的运行
            throw new BizException(ErrorCode.HARNESS_NOT_INSTALLED,
                    "引擎「" + agent.getName() + "」的 harness 未安装：命令「"
                            + firstToken(command) + "」找不到。请先安装它，或让管理员改这个引擎的命令");
        }

        Path publicDir = context.publicDir();
        Path siteRoot = publicDir.getParent() == null ? publicDir : publicDir.getParent();
        try {
            Files.createDirectories(publicDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建站点目录: " + e.getMessage(), e);
        }

        // ★ 带图的 cli 运行：**运行前**把图片搬进站点工作区（public/_ref/）。
        //   不能只把绝对路径写进提示词 —— harness 的沙箱边界就是它的工作目录，
        //   acceptEdits 下读站外文件同样被拒（实测 Read 返回
        //   "Permission to use Read has been denied"），它拿着读不了的路径只会得出
        //   "目录里没有图片"的结论。详见 stageImages 的注释。
        List<StagedImage> images = stageImages(publicDir, context.images());
        String prompt = buildPrompt(context, images);
        // 单次运行超时（app_settings 的 run-timeout-seconds）。下限 1 秒而不是 30 秒：
        // 这个值就是"管理员允许这个 harness 跑多久"，短任务配一个短超时是合法的
        long timeoutSeconds = Math.max(1, settings.intValue(AppSetting.RUN_TIMEOUT_SECONDS));

        // 命令里写了 {settings} 就说明这个 harness 认 settings 文件：平台下发受限权限配置。
        // 内容见 HarnessSandbox（acceptEdits + 工具禁用清单），传的是路径，不是 JSON 本身。
        Path settingsFile = settingsFileFor(command, agent);

        // 启动前后各拍一次快照：差集才是"这一轮"改的文件（之前几轮可能留着未提交的改动）
        String gitExe = properties.gitExe();
        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, gitExe);
        // 站外快照（最后一道防线）：项目根的 git 状态 / 源码树 mtime，见 OutsideChangeGuard
        OutsideChangeGuard.Snapshot outsideBefore = guard.snapshot();
        if (outsideBefore != null && outsideBefore.entries().isEmpty()) {
            // 被监视的根上没有 .git、也没有那几个源码目录（例如服务的工作目录被改成了 "/"）：
            // 这一轮"站外核查"其实等于没生效 —— 说出来，别让人以为防线还在
            log.warn("[agent] 站外核查没找到可观察的对象（被监视的根 {} 上既没有 .git 也没有源码目录），"
                    + "这一轮只有 harness 自己的权限在拦", guard.projectRoot());
        }
        // ★ 第二路站外核查：同一数据卷上的**兄弟站点**（{data-dir}/workspaces/*）。
        //   产品源码那一路盯的是 Loom 自己的代码树，而所有站点的工作区在同一块卷上、
        //   以同一个 uid 跑 —— dsh 一条 `cat ../<别的siteId>/public/index.html` 就能跨站。
        //   这一路只报警、不让本轮失败（理由见 OutsideChangeGuard 的类注释）。
        OutsideChangeGuard.OtherSites otherSitesBefore =
                guard.otherSitesSnapshot(dataDir(), context.siteId(), Set.of());

        sink.status("正在启动 " + agent.getName() + " harness");
        log.info("[agent] 启动 harness：engine={} cwd={} command={} timeout={}s sandbox={}",
                agent.getId(), publicDir, command, timeoutSeconds, settingsFile != null);
        if (settingsFile != null) {
            sink.tool(event("sandbox", "受限沙箱模式",
                    "只给文件工具（无 Bash / 无网络）；站外写入由 harness 拒绝，平台跑完再核一遍",
                    60));
        }
        if (!images.isEmpty()) {
            // 让用户看见"图已经在站点里了"：否则他无法区分"平台没收到图"和"harness 没看图"
            sink.tool(event("ref", "图片已放进站点 " + REF_DIR + "/",
                    String.join("、", images.stream().map(StagedImage::relativePath).toList()), 90));
        }

        ProcessBuilder builder;
        try {
            builder = HarnessCommand.processBuilder(command, prompt, settingsFile, publicDir);
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.HARNESS_NOT_INSTALLED,
                    "引擎「" + agent.getName() + "」的 harness 启动失败：" + e.getMessage());
        }

        // ★ DSH_HOME：显式设置过就尊重（不覆盖），没设就注入 {数据目录}/.dsh。
        //   为什么不是 $HOME/.dsh：那台 Windows 开发机上 $HOME 不可写，dsh 第一轮就 EPERM 退出；
        //   而数据目录是平台自己验过可写的，且跟着数据卷走（容器重建后 profile 还在、能一起备份）。
        Path dataDir = dataDir();
        String dshHome = HarnessEnvironment.apply(builder, dataDir);

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new BizException(ErrorCode.HARNESS_NOT_INSTALLED,
                    "引擎「" + agent.getName() + "」的 harness 无法启动（" + firstToken(command)
                            + "）：" + e.getMessage());
        }
        log.info("[agent] harness 已启动 pid={}", process.pid());
        sink.tool(event("run", "启动 harness", agent.getName() + " · pid " + process.pid(), 60));

        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicReference<String> cancelReason = new AtomicReference<>();
        Thread watchdog = watchdog(process, context, timeoutSeconds, timedOut, cancelReason);
        watchdog.start();

        Capture capture = new Capture(sink, context);
        // stdin 交给虚拟线程：提示词可能比管道缓冲区大，而 harness 也可能在读完 stdin 之前
        // 先往里写 —— 同一个线程先写完再读会有互相等死的可能
        Thread stdinPump = Thread.ofVirtual().name("harness-stdin")
                .start(() -> writePrompt(process, command, prompt));

        int exit;
        try {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    capture.line(line);
                }
            } catch (IOException e) {
                log.debug("[agent] 读取 harness 输出中断: {}", e.getMessage());
            }
            exit = process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessTree.kill(process);
            throw new RunCancelledException();
        } catch (RuntimeException | Error e) {
            // 读输出时被取消（RunCancelledException）或任何意外：先确保进程树没了再往上抛
            ProcessTree.kill(process);
            throw e;
        } finally {
            watchdog.interrupt();
            stdinPump.interrupt();
        }
        log.info("[agent] harness 结束 pid={} exit={} timedOut={} cancelled={}",
                process.pid(), exit, timedOut.get(), cancelReason.get() != null);
        // 进程已经结束，受限设置文件可以立刻删掉（异常路径靠 deleteOnExit 兜底）
        HarnessSandbox.delete(settingsFile);

        if (timedOut.get()) {
            throw new BizException(ErrorCode.RUN_TIMEOUT,
                    "harness 运行超过 " + timeoutSeconds + " 秒，已终止整棵进程树。它的输出尾部：\n"
                            + capture.tail());
        }
        if (cancelReason.get() != null) {
            throw new RunCancelledException();
        }

        // 运行环境类失败的"怎么办"：只在退出码非零、且输出里出现权限 / harness 家目录特征时才有。
        // 原来这里只是把上游 stderr 原样回贴（"Error: EPERM ... symlink ..."），用户读不懂；
        // 判断逻辑是纯函数（HarnessHints），拼在错误消息**末尾**，不替换上游原文。
        String environmentHint = HarnessHints
                .explain(exit, capture.tail(), dataDir == null ? null : dataDir.toString(), dshHome)
                .map(text -> "\n\n" + text)
                .orElse("");

        // 第二路：别的站点的工作区在这一轮里有没有被动过（只报警，不失败）
        checkOtherSites(otherSitesBefore, context, sink);

        // 最后一道防线：这一轮有没有动到站点目录之外的东西
        checkOutsideChanges(outsideBefore, agent);

        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, gitExe);
        // 三路并集（见 WorkspaceDiff）：文件系统快照 + git 脏状态 + 新提交的 diff。
        // 最后一路专治"自己 git commit 的不受限 harness"（dsh 之类）：它提交之后工作区干净，
        // 只看 git status 会把整轮改动判成零改动 —— 用户看到一长串工作总结，平台却说没改动。
        WorkspaceDiff.Change change = WorkspaceDiff.detect(before, after, siteRoot, gitExe);
        List<String> changed = change.paths();
        if (changed.isEmpty()) {
            // 零改动**不等于失败** —— 要看它有没有说话。
            //
            // 实测（claude-code 2.1.201）：用户只发一句「你好」，harness 会正常回一段话、
            // 一个 tool_use 都不发、`num_turns=1`、`permission_denials=[]`、exit=0。
            // 这是**合法结果**：寒暄、提问、澄清需求本来就不该改文件。以前这里无条件抛
            // 「没有改动任何文件」，等于告诉用户"你的问候失败了"。
            //
            // 所以判据是三条同时满足才算成功：
            //   ① exit == 0（harness 自己认为成功）
            //   ② 它确实说了话（{@link Capture#sawReply()}：stream-json 的 assistant 正文，
            //      或者纯文本 harness 足够长的 raw 输出 —— 两条通道都可能是正文）
            //   ③ 没有站外改动（上面 checkOutsideChanges 已经过）
            if (exit == 0 && capture.sawReply()) {
                // ★ 对话轮**不推任何事件**：没有文件新增本来就是正常结果，
                //   以前那张 "本轮没有改动文件" 的 check 卡会把一次正常的问答
                //   显示成一条像告警的步骤，用户明确要求去掉。日志留着给运维看。
                log.info("[agent] CLI 适配器完成（对话轮，无文件改动）：engine={} exit=0 回复 {} 字"
                                + "（assistant 正文={}，raw {} 字）",
                        agent.getId(), capture.replyText().length(),
                        capture.sawAssistantText(), capture.rawReplyChars());
                return;
            }
            // 剩下的才是真失败：要么 harness 报错退出，要么它既没改文件也没说话。
            // 只有两种原因：新判据下 sawReply() 为真就意味着 replyText() 非空，
            // 所以"回了话但正文是空白"这一支已经不可能走到，不再写一段执行不到的文案。
            String why;
            if (exit != 0) {
                why = "harness 以退出码 " + exit + " 结束，且没有改动任何文件";
            } else {
                why = "harness 正常结束，但没有改动文件、也没有给出可供展示的回复"
                        + "（stdout 上只有杂项输出，可能是启动参数或鉴权有问题）";
            }
            throw new IllegalStateException(why + "，这次改动没有生效。它的输出尾部：\n" + capture.tail()
                    + environmentHint);
        }

        int written = 0;
        for (String path : changed) {
            boolean exists = WorkspaceDiff.exists(publicDir, path);
            String detail = path + (exists ? " · " + size(publicDir.resolve(path)) + " 字节" : " · 已删除");
            sink.tool(event("write", exists ? "harness 写入文件" : "harness 删除文件", detail, 180));
            if (exists) {
                written++;
            }
        }
        // 文案要能一眼看出改动是怎么来的：harness 自己提交了 git 的，"确认"的依据是新提交
        String how;
        if (change.fromCommit().isEmpty()) {
            how = changed.size() + " 个文件的改动已确认（git / 目录快照比对）";
        } else if (change.onlyFromCommit()) {
            how = changed.size() + " 个文件（harness 自己提交了 git，改动来自新提交）";
        } else {
            how = changed.size() + " 个文件的改动已确认（git / 目录快照比对；其中 "
                    + change.fromCommit().size() + " 个来自 harness 自己提交的 git）";
        }
        sink.tool(event("check", "产物检查", how, 90));

        String reply = capture.replyText();
        if (reply.isBlank()) {
            // harness 一句话都没说（有的只在文件里干活）：替它总结一句，用户才知道发生了什么
            reply = "改好了，这一轮" + (written > 0 ? "写入 " + written + " 个文件" : "删除了文件")
                    + "：\n" + String.join("\n", changed.stream().map(p -> "· " + p).toList())
                    + "\n\n右侧预览已刷新；满意的话可以点右上角「发布」。";
            sink.delta(reply);
        }
        if (exit != 0) {
            // 有产物就保住：退出码非零可能是收尾步骤失败，而不是"什么都没做成"
            String note = "\n\n（注意：harness 退出码是 " + exit + "，但它确实改动了文件，"
                    + "所以这次改动被保留了；输出尾部供排查：\n" + capture.tail() + "）"
                    + environmentHint;
            sink.delta(note);
            reply += note;
            log.warn("[agent] harness 退出码 {} 但产出了 {} 个文件的改动", exit, written);
        }
        log.info("[agent] CLI 适配器完成：engine={} 改动 {} 个文件 exit={}",
                agent.getId(), changed.size(), exit);
    }

    // ------------------------------------------------------------ 环境

    /**
     * 数据根目录（{@code loom.data-dir}）。
     *
     * <p>两个用处：给 harness 注入 {@code DSH_HOME}（{@link HarnessEnvironment}），
     * 以及运行环境类失败的提示里告诉用户"哪个目录该可写"（{@link HarnessHints}）。
     * 配置为空时返回 {@code null} —— 此时不注入、提示里留占位，而不是猜一个目录出来。
     */
    private Path dataDir() {
        String configured = properties.dataDir();
        if (configured == null || configured.isBlank()) {
            return null;
        }
        return Path.of(configured).toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------ 站外防护

    /**
     * 生成这一轮交给 harness 的受限 settings 文件（命令里没有 {@code {settings}} 就是 null）。
     *
     * <p>写文件而不是把 JSON 塞进命令行：JSON 经 shell 转一手就会被改成
     * {@code Invalid JSON provided to --settings}（实测）。传路径则与引号、空格全部无关。
     */
    private Path settingsFileFor(String command, AgentDef agent) {
        if (!HarnessCommand.tokenize(command).contains(HarnessCommand.SETTINGS_PLACEHOLDER)) {
            return null;
        }
        Path file;
        try {
            file = HarnessSandbox.writeSettings();
        } catch (IOException e) {
            throw new IllegalStateException("无法生成 harness 受限设置文件: " + e.getMessage(), e);
        }
        file.toFile().deleteOnExit();
        if (!HarnessSandbox.commandLineSafe(file.toString())) {
            // 临时目录路径里带 & % ! ^ " 时，这条命令要经过 .cmd 外壳（claude.cmd 就是），
            // cmd.exe 会把路径重排 —— 与其赌，不如当场说清楚
            HarnessSandbox.delete(file);
            throw new BizException(ErrorCode.HARNESS_NOT_INSTALLED,
                    "系统临时目录「" + file.getParent() + "」含有不能让 cmd.exe 原样传递的字符"
                            + "（& % ! ^ \"），无法把受限设置文件的路径安全地交给引擎「"
                            + agent.getName() + "」；请把临时目录换成一个普通路径");
        }
        log.info("[agent] 本轮受限设置：engine={} settings={}", agent.getId(), file);
        return file;
    }

    /**
     * 站点目录之外被改动 → ERROR 日志 + 这次运行失败。
     *
     * <p>这是<b>最后一道防线</b>：它不阻止（进程已经跑完了），但必须发现。
     * 关掉 {@code harness.outside-check} 时 {@code before} 为 null，这里什么都不做。
     */
    private void checkOutsideChanges(OutsideChangeGuard.Snapshot before, AgentDef agent) {
        if (before == null) {
            return;
        }
        List<String> touched = guard.changed(before, guard.snapshot());
        if (touched.isEmpty()) {
            return;
        }
        log.error("[agent] ★ 外部 harness 修改了站点目录之外的文件：engine={} root={} files=[{}]",
                agent.getId(), guard.projectRoot(), String.join(",", touched));
        throw new BizException(ErrorCode.HARNESS_OUTSIDE_WRITE,
                "外部 harness 修改了站点目录之外的文件：" + OutsideChangeGuard.describe(touched)
                        + "。请检查并考虑停用该引擎；如果是你自己同时在改代码造成的误报，"
                        + "可以把设置项 " + AppSetting.HARNESS_OUTSIDE_CHECK.key() + " 关掉");
    }

    /**
     * 跨站点核查：这一轮运行期间，<b>别的站点</b>的工作区有没有被动过 → ERROR 日志 + 一条
     * {@code failed} 的 check 事件，<b>但这次运行不算失败</b>。
     *
     * <h3>为什么需要它</h3>
     * 所有站点的工作区是同一个数据卷上的兄弟目录（{@code {data-dir}/workspaces/{siteId}/public}），
     * harness 以同一个 uid 跑、{@code cwd} 只是"从哪儿开始"。所以 {@code dsh}
     * 一条 {@code cat ../<另一个siteId>/public/index.html} 就能读到别人的站点，
     * 写也一样 —— 而上面那道产品源码核查<b>根本扫不到站点工作区</b>（见
     * {@link OutsideChangeGuard}）。这次改动之前，跨站点篡改<b>连一条日志都没有</b>。
     *
     * <h3>为什么只报警、不让本轮失败</h3>
     * 判据本身有噪声：站点锁只保证"同一个站点不并发"，<b>不同站点可以同时跑</b>，
     * 另一个站点的一轮运行完全可能正好在这期间结束或开始（那些站点已经在
     * {@link OutsideChangeGuard#otherSitesSnapshot} 里排除，但竞态窗口消不掉）。
     * 一个可能误报的信号不该有"废掉用户一整轮成果"的权限。
     * 也<b>刻意不做成设置项</b>：它不花任何人的运行、关掉它只会让盲区重新变回黑洞
     * （会失败的那一路才有开关的必要，即 {@code harness.outside-check}）。
     */
    private void checkOtherSites(OutsideChangeGuard.OtherSites before, RunContext context, EventSink sink) {
        if (before == null) {
            return;
        }
        Map<String, List<String>> touched = guard.otherSitesChanged(
                before, guard.otherSitesSnapshot(dataDir(), context.siteId(), before.excludedSiteIds()));
        if (touched.isEmpty()) {
            return;
        }
        String detail = OutsideChangeGuard.describeSites(touched);
        log.error("[agent] ★ 本轮运行期间其他站点的工作区被改动：engine={} 当前站点={} 被改动的站点={} 文件=[{}]",
                context.agent() == null ? "?" : context.agent().getId(),
                context.siteId(), touched.keySet(), detail);
        sink.tool(new ToolEvent(IdGen.of("e"), ToolEvent.KIND_CHECK, "★ 其他站点被改动",
                "本次运行期间，这些站点的工作区被改动了：" + detail
                        + "。平台没有拦住它（同一块数据卷、同一个运行用户），"
                        + "这一轮也不判定失败（另一个站点可能刚好在跑完收尾）。"
                        + "请人工核对这些文件不是你或别的会话改的；"
                        + "需要真隔离请见 README 的「安全边界」一节。",
                "failed", 90));
    }

    // ------------------------------------------------------------ 提示词

    /**
     * 站名 / 分类 / 现有文件清单 + 环境约束 + 用户这句话。
     *
     * <p><b>不做</b>文件块格式约束：harness 有它自己的工具（读文件、写文件），
     * 平台不再要求它吐 {@code <<<FILE index.html>>>}。这正是两种引擎的分水岭。
     *
     * <p>{@code 【环境约束】} 那一段对<b>所有</b> {@code kind='cli'} 引擎生效
     * （这个适配器只处理 cli；{@code api-direct} 走 {@link LlmAgentAdapter}，不执行命令，
     * 因此不需要这些约束）。内容见方法里逐条的注释 —— 每一条都对应一次线上事故。
     *
     * <p>带图的一轮：图片已经由 {@link #stageImages} 复制进站点工作区，
     * 这里的重载只负责把<b>相对路径</b>写进提示词（单参版本自己先做一次 staging，
     * 于是"复制"与"怎么说"只有一条路径，不会各自算一个落盘名）。
     */
    String buildPrompt(RunContext context) {
        return buildPrompt(context, stageImages(context.publicDir(), context.images()));
    }

    /**
     * 拼提示词。<b>不做任何文件复制</b> —— 图片必须已经由 {@link #stageImages} 放进
     * {@code _ref/}，这里只把它们<b>在站点里的相对路径</b>交给 harness。
     *
     * @param staged 这一轮已经落进站点的图片（{@link #stageImages} 的返回值）
     */
    String buildPrompt(RunContext context, List<StagedImage> staged) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你在「织站」里为用户维护一个静态网站。\n");
        prompt.append("当前工作目录就是这个站点的产物目录（public/），请直接在这里创建/修改文件。\n\n");

        if (context.siteName() != null && !context.siteName().isBlank()) {
            prompt.append("站点名：").append(context.siteName()).append('\n');
        }
        if (context.siteCategory() != null && !context.siteCategory().isBlank()) {
            prompt.append("分类：").append(context.siteCategory()).append('\n');
        }
        prompt.append('\n');

        List<String> existing = listFiles(context.publicDir());
        if (existing.isEmpty()) {
            prompt.append("当前站点还是空的，请从零开始。\n\n");
        } else {
            prompt.append("当前已有的文件：\n");
            for (String file : existing) {
                prompt.append("· ").append(file).append('\n');
            }
            prompt.append('\n');
        }

        if (context.systemPrompt() != null && !context.systemPrompt().isBlank()) {
            prompt.append("额外要求：\n").append(context.systemPrompt()).append("\n\n");
        }

        List<ChatMessage> history = context.history();
        if (history != null && !history.isEmpty()) {
            prompt.append("之前聊过：\n");
            int from = Math.max(0, history.size() - MAX_HISTORY);
            for (ChatMessage message : history.subList(from, history.size())) {
                String content = message.getContent() == null ? "" : message.getContent();
                prompt.append(ChatMessage.ROLE_USER.equals(message.getRole()) ? "用户：" : "你：")
                        .append(content.length() > 400 ? content.substring(0, 400) + "…" : content)
                        .append('\n');
            }
            prompt.append('\n');
        }

        prompt.append("硬性约束：\n");
        prompt.append("1. 只产出静态资源（HTML / CSS / JavaScript / SVG），不要服务端代码；\n");
        prompt.append("2. 入口是 index.html，样式 styles.css，脚本 app.js，全部相对路径引用；\n");
        prompt.append("3. 页面要响应式，360px 宽度下也成立；\n");
        prompt.append("4. 只改这个目录里的文件。\n\n");

        // ★ 环境约束：这一段的每一句都来自线上事故，不是"说明书里的客气话"。
        //   - git 操作：dsh 在 public/ 里 git add/commit，甚至去写 public/ 之外的 .git/index.lock，
        //     结果拿到 Permission denied（[sandbox: file access denied under workspace-write mode]）
        //     再报一堆失败；提交这件事平台自己会做（SiteVersionService.commitAll）；
        //   - 装依赖：它在 2 核服务器上跑 npm install，几分钟没有任何产出，还把 .npm-cache/
        //     留在站点目录里污染发布产物、把发布校验顶到 max-site-files 上限；
        //   - 工程文件：package.json / .gitignore / node_modules 一旦出现，站点就不再是
        //     "一堆静态文件"，部署与预览都要为它们做特殊处理。
        prompt.append("【环境约束】\n");
        prompt.append("- 当前工作目录就是站点的公开目录，你能改的只有它里面的文件。\n");
        prompt.append("- 不要执行任何 git 操作（add / commit / checkout / reset）：版本控制由平台负责，\n");
        prompt.append("  你的改动平台会自动提交；`.git` 目录不在你的可写范围内，尝试提交只会浪费时间。\n");
        prompt.append("- 不要安装依赖：不要跑 npm / pnpm / yarn / pip install。这里是纯静态站点，\n");
        prompt.append("  产物只能是 HTML / CSS / JS / 图片 / 字体等静态资源，没有构建步骤。\n");
        prompt.append("- 不要创建 node_modules、.npm-cache、package.json、.gitignore 这类工程文件，\n");
        prompt.append("  它们不属于站点内容。\n\n");

        /*
         * ★ 用户随这条消息附了图片。
         *
         * harness（dsh / claude-code）走的是**命令行**，平台和它之间没有"带图的请求体"
         * 这条通道 —— 它自己的工具才读得到图片。于是问题不在于"告不告诉它"，而在于
         * "它<b>读不读得到</b>"：
         *
         * 旧做法是把图片的**绝对路径**（{dataRoot}/uploads/{sessionId}/x.png）写进提示词，
         * 理由是"这些文件本来就是用户自己传的，让它读不越权"。这个假设是错的 ——
         * harness 的沙箱边界就是它的工作目录（public/），acceptEdits 下**读站外文件同样被拒**
         * （实测：让它读 C:\Windows\win.ini，Read 返回 "Permission to use Read has been denied"）。
         * 它拿着一条读不了的路径，能得出的唯一结论就是"目录内没找到图片" ——
         * 用户看到的就是"AI 根本没识到我的图"。
         *
         * 现在改成：运行前由 {@link #stageImages} 把图片复制进站点工作区的 {@code _ref/}，
         * 提示词里只给**相对路径**。这样它既能用读文件工具读，也能直接在 HTML/CSS 里引用；
         * {@code _ref/} 不在发布排除清单里，用户拿它当背景图时，发布产物里就有这张图。
         */
        if (!staged.isEmpty()) {
            StagedImage example = staged.get(0);
            prompt.append("用户随这条消息附了 ").append(staged.size())
                    .append(" 张图片，已经放在站点的 ").append(REF_DIR).append("/ 目录下：\n");
            for (StagedImage image : staged) {
                prompt.append("· ").append(image.relativePath())
                        .append("（").append(image.mime()).append("，")
                        .append(image.bytes()).append(" 字节）\n");
            }
            prompt.append("要用它们就用相对路径引用（例如 CSS 里 url('")
                    .append(example.relativePath()).append("')），\n");
            prompt.append("也可以用你的读文件工具直接读 ").append(example.relativePath())
                    .append(" —— 它在你的工作目录里。\n\n");
        }

        prompt.append("这次的要求：\n").append(context.userContent()).append('\n');
        return prompt.toString();
    }

    // ------------------------------------------------------------ 图片

    /**
     * 把这一轮的图片<b>复制进站点工作区</b>的 {@code _ref/}，返回"提示词里该怎么称呼它们"。
     *
     * <h3>为什么是复制，而不是把上传目录的绝对路径告诉 harness</h3>
     * harness 的沙箱边界就是它自己的工作目录（{@code cwd = public/}）：
     * {@code --permission-mode acceptEdits} 下<b>读</b>工作目录之外的文件同样被拒
     * （实测 claude-code 2.1.201：让它读 {@code C:\Windows\win.ini}，Read 工具返回
     * {@code Permission to use Read has been denied}）。于是"给绝对路径让它自己读"这条路
     * 根本走不通 —— 它拿到一条读不了的路径，只能得出"目录里没有图片"的结论，
     * 用户看到的就是"AI 没识到我的图"。复制进站点之后，它既是工作目录里的普通文件，
     * 也能被 {@code url('_ref/…')} 直接引用，还能随站点一起发布。
     *
     * <h3>落盘名</h3>
     * {@code {attachmentId}.{由 mime 推出的扩展名}}，例如 {@code _ref/att_9f3c1.png}。
     * <b>用户上传时的原始文件名不参与</b>：那是客户端说了算的字符串（可能带 {@code ../}、
     * 空格、引号、控制字符），拼进路径就是一次路径穿越的机会。attachmentId 是平台自己
     * 生成的，这里再安全化一次（只留 {@code [A-Za-z0-9_-]}）以防万一。
     *
     * <h3>失败要吵，不要静默</h3>
     * 盘满 / 权限不足时抛 {@link IllegalStateException}：静默跳过等于又回到"用户发了图，
     * 模型没看到图，界面还说成功"的老路。
     *
     * <p>同名覆盖：同一次运行里两张图不可能同 id（id 是主键），跨轮重复上传同一张图时
     * 覆盖掉旧副本正是想要的行为。
     *
     * @param publicDir 站点产物目录（不存在也没关系，{@code _ref/} 会被建出来）
     * @param images    这一轮的图片（可为空 / null）
     */
    List<StagedImage> stageImages(Path publicDir, List<AttachmentFile> images) {
        if (images == null || images.isEmpty() || publicDir == null) {
            return List.of();
        }
        Path refDir = publicDir.resolve(REF_DIR).normalize();
        List<StagedImage> staged = new ArrayList<>(images.size());
        for (AttachmentFile image : images) {
            if (image == null || image.path() == null) {
                continue;
            }
            String name = imageName(image);
            Path target = refDir.resolve(name).normalize();
            if (!target.startsWith(refDir)) {
                // 兜底：落盘名只由 attachmentId 派生，正常走不到这里；
                // 真走到了宁可失败，也不要往 _ref/ 外面写
                throw new IllegalStateException("图片落盘名不安全：" + name);
            }
            long copied;
            try {
                Files.createDirectories(refDir);
                Files.copy(image.path(), target, StandardCopyOption.REPLACE_EXISTING);
                // 用**复制之后**的真实大小，而不是客户端/库里记的字节数
                copied = Files.size(target);
            } catch (IOException e) {
                // 不静默跳过：用户发了图却没被用上，比一次明确的失败更糟
                throw new IllegalStateException("无法把图片复制进站点目录 " + target + "："
                        + e.getMessage(), e);
            }
            staged.add(new StagedImage(REF_DIR + "/" + name, image.mime(), copied));
        }
        if (!staged.isEmpty()) {
            log.info("[agent] 本轮 {} 张图片已复制进站点工作区 {}", staged.size(), refDir);
        }
        return List.copyOf(staged);
    }

    /** 落盘名 = 安全化的 attachmentId + 由 mime 推出的扩展名（原始文件名不参与） */
    static String imageName(AttachmentFile image) {
        return safeId(image.id()) + "." + extensionOf(image.mime());
    }

    /**
     * 把 id 收敛成"能安全当文件名"的字符串：只留 {@code [A-Za-z0-9_-]}，其余一律换成下划线。
     *
     * <p>点号也换掉 —— 这样 {@code ..} 不可能出现，{@code _ref/} 里也不可能长出子目录。
     * 全空（或者只剩下划线）时给固定名 {@code image}，不至于落成 {@code _ref/.png}。
     */
    static String safeId(String id) {
        StringBuilder builder = new StringBuilder();
        for (char ch : (id == null ? "" : id).toCharArray()) {
            boolean safe = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-';
            builder.append(safe ? ch : '_');
        }
        String safe = builder.toString();
        if (safe.isBlank() || safe.chars().allMatch(ch -> ch == '_')) {
            return "image";
        }
        return safe.length() > 64 ? safe.substring(0, 64) : safe;
    }

    /**
     * 由 MIME 推扩展名（{@code image/png} → {@code png}）。
     *
     * <p>MIME 是上传时<b>按文件头</b>判出来的（只有 JPEG / PNG / GIF / WebP 四种，
     * 见 {@code ImageTypes}），所以这里就是张固定映射；认不出的格式退回子类型里
     * 的安全字符，绝不把原始字符串直接拼进文件名。
     */
    static String extensionOf(String mime) {
        String normalized = mime == null ? "" : mime.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "image/png" -> "png";
            case "image/jpeg" -> "jpg";
            case "image/gif" -> "gif";
            case "image/webp" -> "webp";
            default -> {
                int slash = normalized.indexOf('/');
                String subtype = slash < 0 ? "" : normalized.substring(slash + 1);
                String safe = subtype.replaceAll("[^a-z0-9]", "");
                yield safe.isEmpty() ? "png" : safe;
            }
        };
    }

    /**
     * 一张已经放进站点工作区的参考图 —— 提示词里只说 {@code relativePath}。
     *
     * @param relativePath 相对站点目录 {@code public/} 的路径，例如 {@code _ref/att_9f3c1.png}
     * @param mime         图片格式（上传时按文件头判出来的）
     * @param bytes        实际落盘的字节数（复制之后量出来的，不是客户端声明的）
     */
    record StagedImage(String relativePath, String mime, long bytes) {
    }

    private List<String> listFiles(Path publicDir) {
        if (!Files.isDirectory(publicDir)) {
            return List.of();
        }
        try (var walk = Files.walk(publicDir)) {
            return walk.filter(Files::isRegularFile)
                    .map(path -> publicDir.relativize(path).toString().replace('\\', '/'))
                    .sorted()
                    .limit(MAX_LISTED_FILES)
                    .toList();
        } catch (IOException e) {
            log.warn("[agent] 列站点文件失败: {}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------ 进程

    /** 提示词进 stdin（默认）或作为参数（命令里写了 {@code {prompt}}），随后关闭 stdin */
    private void writePrompt(Process process, String command, String prompt) {
        boolean inline = HarnessCommand.supportsPromptArgument(command);
        if (inline) {
            return;
        }
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(prompt.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        } catch (IOException e) {
            // harness 不读 stdin 就退出时这里必然断管：不是错误，输出会告诉我们真相
            log.debug("[agent] 写入 harness stdin 失败: {}", e.getMessage());
        }
    }

    /**
     * 看门狗：超时或用户取消时杀掉整棵进程树。
     *
     * <p>为什么用轮询而不是 {@code process.waitFor(timeout)}：还要同时盯取消信号。
     * 轮询间隔 200ms，对一个动辄几分钟的运行来说可以忽略。
     */
    private Thread watchdog(
            Process process, RunContext context, long timeoutSeconds,
            AtomicBoolean timedOut, AtomicReference<String> cancelReason
    ) {
        Thread thread = new Thread(() -> {
            long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
            try {
                while (process.isAlive()) {
                    if (context.isCancelled()) {
                        cancelReason.set("cancelled");
                        ProcessTree.kill(process);
                        return;
                    }
                    if (System.nanoTime() >= deadline) {
                        timedOut.set(true);
                        ProcessTree.kill(process);
                        return;
                    }
                    Thread.sleep(200);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "harness-watchdog");
        thread.setDaemon(true);
        return thread;
    }

    // ------------------------------------------------------------ 输出

    /** 收 harness 的输出：一边推事件，一边留一份尾部给失败时回贴 */
    private final class Capture implements HarnessOutputParser.Listener {

        private final EventSink sink;
        private final RunContext context;
        private final StringBuilder reply = new StringBuilder();
        /**
         * raw 兜底通道收到的原文 —— 只用来量"够不够一段话"（{@link #sawReply()}）。
         *
         * <p>为什么要单独留一份：纯文本 harness 的正文全在 raw 通道上，
         * 而 {@link #sawAssistantText} 永远不会为真。判长度要按<b>累加</b>算
         * （目录树一行一个文件），所以得把整段攒下来，不能只看最后一行。
         */
        private final StringBuilder rawReply = new StringBuilder();
        /** 是否收到过**解析出来的** assistant 正文（stream-json 那条通道） */
        private boolean sawAssistantText;
        /**
         * 是否收到过**逐轮**的 usage（assistant 消息里的 {@code message.usage}）。
         *
         * <p>状态放在这里而不是解析器里：解析器是适配器的单例字段，而
         * {@link Capture} 是<b>一轮一个</b> —— 写错地方会让并发的两轮互相串味。
         */
        private boolean sawTurnUsage;
        private final Deque<String> tail = new ArrayDeque<>();
        private int tailChars;
        private long lastHeartbeat = System.currentTimeMillis();
        private String currentFile;

        private Capture(EventSink sink, RunContext context) {
            this.sink = sink;
            this.context = context;
        }

        private void line(String raw) {
            remember(raw);
            parser.line(raw, this);
            heartbeat();
            if (context.isCancelled()) {
                // 单个耗时步骤的检查点：真正的终止由看门狗做
                throw new RunCancelledException();
            }
        }

        private void remember(String raw) {
            if (raw == null || raw.isBlank()) {
                return;
            }
            tail.addLast(raw);
            tailChars += raw.length() + 1;
            while (tailChars > TAIL_CHARS * 2 && !tail.isEmpty()) {
                tailChars -= tail.removeFirst().length() + 1;
            }
        }

        private void heartbeat() {
            long now = System.currentTimeMillis();
            if (now - lastHeartbeat < HEARTBEAT_MILLIS) {
                return;
            }
            lastHeartbeat = now;
            sink.status(currentFile == null
                    ? "harness 正在运行"
                    : "harness 正在处理 " + currentFile);
        }

        @Override
        public void thinking(String text) {
            sink.thinking(text);
        }

        @Override
        public void text(String text) {
            sawAssistantText = true;
            reply.append(text);
            sink.delta(text);
        }

        /**
         * 认不出的原文：照样给用户看，也算进"这一轮说了什么"。
         *
         * <p>为什么必须同时记进 {@link #rawReply}：纯文本 harness（dsh 这类）的<b>整段正文</b>
         * 都走这条通道，一个字都不经过 {@link #text}。判据见 {@link #sawReply()}。
         */
        @Override
        public void raw(String line) {
            rawReply.append(line);
            reply.append(line);
            sink.delta(line);
        }

        @Override
        public void tool(String kind, String title, String detail) {
            if ("write".equals(kind) && detail != null && !detail.isBlank()) {
                currentFile = detail;
            }
            sink.tool(new ToolEvent(IdGen.of("e"), kind, title, detail, "done", 60));
        }

        @Override
        public void usage(int totalTokens) {
            // 每个 turn 的用量：覆盖式地报上去 —— 它同时是"上下文现在多大"的实时值
            sawTurnUsage = true;
            sink.usage(totalTokens);
        }

        /**
         * {@code result} 行里的整轮累计用量：<b>只在一次逐轮 usage 都没拿到时</b>才采纳。
         *
         * <p>claude 每个 assistant 消息都带自己的 usage，而 result 行给的是所有 turn 的
         * 总和。把总和当成"最近一次调用的上下文"会大出一截（20 轮就是 20 倍量级），
         * 所以逐轮拿到过就丢掉它。反过来，dsh 这类输出里压根没有逐轮 usage，
         * 结尾这一次就是唯一能拿到的真实数字 —— 那时它是兜底，不是重复。
         */
        @Override
        public void runUsage(int totalTokens) {
            if (!sawTurnUsage) {
                sink.usage(totalTokens);
            }
        }

        private boolean sawAssistantText() {
            return sawAssistantText;
        }

        /**
         * 这一轮 harness <b>到底回了话没有</b> —— 零改动的对话轮靠它判。
         *
         * <p><b>两条通道都可能是正文</b>：
         * <ul>
         *   <li>stream-json（claude-code）→ 解析出 assistant 的 text 块，走 {@link #text}，
         *       {@link #sawAssistantText} 置真；</li>
         *   <li>纯文本（dsh 这类）→ 每行都是认不出的原文，走 {@link #raw} 兜底通道，
         *       {@code sawAssistantText} <b>永远是 false</b>。</li>
         * </ul>
         * 只认前者就是线上那个事故：dsh 答得再完整也会被判成"没有给出可供展示的回复"。
         *
         * <p>raw 这一路要求<b>去掉首尾空白后累计至少 {@link #RAW_REPLY_MIN_CHARS} 字</b>：
         * 一行 {@code nothing-to-do} 之类的作业标记不该被当成正常回答。
         */
        private boolean sawReply() {
            return sawAssistantText || rawReplyChars() >= RAW_REPLY_MIN_CHARS;
        }

        /** raw 兜底通道累计的正文字数（去掉首尾空白之后；所有 raw 输出 <b>累加</b>，不是单行） */
        private int rawReplyChars() {
            return rawReply.toString().strip().length();
        }

        private String replyText() {
            return reply.toString().strip();
        }

        /** 给用户排查用的输出尾部（只保留最后 {@link #TAIL_CHARS} 字） */
        private String tail() {
            StringBuilder builder = new StringBuilder();
            for (String line : tail) {
                builder.append(line).append('\n');
            }
            String text = builder.toString();
            return text.length() <= TAIL_CHARS
                    ? text : "…（前略）\n" + text.substring(text.length() - TAIL_CHARS);
        }
    }

    // ------------------------------------------------------------ 辅助

    private static String firstToken(String command) {
        List<String> tokens = HarnessCommand.tokenize(command);
        return tokens.isEmpty() ? command : tokens.get(0);
    }

    private static String size(Path path) {
        try {
            return String.valueOf(Files.size(path));
        } catch (IOException e) {
            return "?";
        }
    }

    private static ToolEvent event(String kind, String title, String detail, int duration) {
        return new ToolEvent(IdGen.of("e"), kind, title, detail, "done", duration);
    }
}
