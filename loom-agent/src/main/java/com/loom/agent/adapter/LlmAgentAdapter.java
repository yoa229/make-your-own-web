package com.loom.agent.adapter;

import com.loom.agent.client.ModelClient;
import com.loom.agent.client.ModelClientFactory;
import com.loom.agent.client.ModelDiagnostics;
import com.loom.agent.client.ModelProperties;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ToolEvent;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.KeyRouter;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.ContentTypes;
import com.loom.common.util.IdGen;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「自研 Loop」适配器：平台自己拼提示词、自己调模型 API，<b>带着工具循环</b>把一句话变成站点改动。
 *
 * <h3>状态是磁盘上的文件，不是聊天记录</h3>
 * 提示词按"文件清单优先"组装：{@code public/} 里每个文件给出
 * <b>相对路径 · 字节数 · 开头若干字符</b>（见 {@link #buildPrompt}），
 * 聊天历史只带最近 3 条（上下文吃紧时只剩 1 条）。理由很直接：
 * 决定这次要改什么的<b>是磁盘上的现状</b>，聊天记录只是陪衬；
 * 老版本把 12 条历史塞进去，等于用最不值钱的上下文挤掉最值钱的东西。
 * 详细内容也不必全塞进提示词 —— 模型自己会 {@code read_file}。
 *
 * <h3>循环（这是它和"一次性文本生成"的本质差别）</h3>
 * <ol>
 *   <li>调一次模型，带上三个工具（{@link SiteTools}：{@code list_files} /
 *       {@code read_file} / {@code write_file}，<b>没有</b>命令执行）；</li>
 *   <li>模型要工具 → 真执行 → 结果回灌进对话 → 回到第 1 步；</li>
 *   <li>模型不再要工具 → 这一轮的文字就是给用户的总结，结束。</li>
 * </ol>
 * 每一轮都推 {@code tool} 事件与 {@code usage}（"这一次调用"的 token 数），
 * 用户在界面上能实时看见它在读哪个文件、写哪个文件、上下文涨到多少。
 * 每一轮之间检查取消信号，点了停止就抛 {@link RunCancelledException}。
 *
 * <h3>轮数上限为什么硬编码 24</h3>
 * 24 轮足够"看清单 → 读两三个文件 → 写四五个文件 → 收尾"，而正常一次改版只用到 6-10 轮。
 * 之所以不做成设置项：轮数上限是<b>防跑飞的保险丝</b>，不是业务旋钮 ——
 * 调大它只会让"模型陷入反复读同一文件"的坏循环烧更多钱，调小又会在复杂改版上半途而废。
 * 触到上限<b>不报错</b>（可能已经写了不少文件，那些改动是真的），
 * 只在日志和对话里注明"已达到 24 轮上限，先停在这里"。
 *
 * <h3>旧协议保留为兜底</h3>
 * 有的模型/兼容端点不返回 {@code tool_calls}。所以"没有工具调用但有正文"时，
 * 仍然走老的 {@code <<<FILE>>>} 文件块解析（{@link #parse}）；
 * 一个文件块都没有时，也仍然沿用"降到 minimal 思考强度 + 【重试】强指令"的那次重试。
 * 那套重试/诊断刚在线上验证过有效，不因为有了工具循环就拆掉。
 *
 * <h3>与浏览器之间的取舍</h3>
 * 模型输出里混着整段 HTML/CSS，直接流到对话气泡会非常难看，所以正文等解析完再以
 * "说明文字"的形式分批推 {@code delta}。唯一的例外是<b>思考内容</b>：它不含站点代码，
 * 是一路实时推给前端当进度看的（见 {@link EventSink#thinking}），并且绝不落盘。
 */
@Component
public class LlmAgentAdapter implements AgentAdapter {

    private static final Logger log = LoggerFactory.getLogger(LlmAgentAdapter.class);

    public static final String ADAPTER_ID = "llm";

    /**
     * 工具循环的最大轮数（一次模型调用 = 一轮）。理由见类注释。
     */
    static final int MAX_ROUNDS = 24;

    /**
     * 一轮里最多执行多少个工具调用。
     *
     * <p>超出部分<b>不执行</b>，但仍然每条都回一个结果（见 {@link #runToolCalls}）——
     * 协议要求每个 {@code tool_call} 都有对应结果，缺一条下一轮请求就非法。
     */
    private static final int MAX_TOOL_CALLS_PER_ROUND = 8;

    /** 一轮最多推多少个工具事件给前端（防止界面被刷爆；工具仍然照常执行） */
    private static final int MAX_TOOL_EVENTS_PER_ROUND = 8;

    /** 旧的文件块协议单轮最多写多少个文件 */
    private static final int MAX_BLOCK_FILES = 20;

    /** 提示词里"文件清单 + 摘要"的总预算：预算让给文件，而不是聊天记录 */
    static final int PROMPT_FILE_BUDGET = 40 * 1024;

    /** 每个文件在提示词里露多少字 / 多少行（工具能读全，所以这里只给一眼） */
    static final int FILE_HEAD_CHARS = 200;
    static final int FILE_HEAD_LINES = 8;

    /** 历史消息条数：正常 3 条，上下文吃紧时 1 条 */
    static final int MAX_HISTORY = 3;
    static final int MAX_HISTORY_TIGHT = 1;

    /**
     * 上下文压力阈值：最近一次调用的 token 数超过上下文窗口的这个比例时，
     * 提示词改用更激进的裁剪（历史降到 1 条、文件只留清单不要摘要）。
     */
    static final double CONTEXT_PRESSURE = 0.6;

    /** 中间轮次的正文最多留多少字（工具循环里那些"我看看"之类的话） */
    private static final int MAX_INTERMEDIATE_CHARS = 2000;

    /** 从磁盘上读多少字节当"开头摘要"（一个页面远到不了；只为省内存与 IO） */
    private static final int HEAD_READ_BYTES = 4096;

    private static final Pattern FILE_BLOCK = Pattern.compile(
            "<<<\\s*FILE\\s+([^>\\s]+)\\s*>>>(.*?)<<<\\s*END\\s*>>>",
            Pattern.DOTALL);

    private static final String INSTRUCTIONS = """
            你正在「织站」里为用户改一个**静态网站**。
            这个站点的状态就是磁盘上 public/ 目录里的文件 —— 不是聊天记录，也不是你记得的内容。

            硬性约束：
            1. 只能产出静态资源：HTML、CSS、JavaScript、SVG。不要输出服务端代码、不要引用任何外部 CDN 或追踪脚本。
            2. 站点入口必须是 index.html；样式写在 styles.css；交互脚本写在 app.js（可以省略）。
            3. 所有资源用相对路径引用（./styles.css、./app.js）。
            4. 页面必须响应式，在 360px 宽度下也成立；没有图片素材时也要好看。
            5. 内容要与用户这次的要求直接相关，不要套模板敷衍。

            你手上只有三个工具，全部在站点目录 public/ 之内，全部只能碰文件：
            - list_files：列出站点现在有哪些文件（相对路径 + 字节数）；
            - read_file：读一个文本文件的完整内容；
            - write_file：写入或覆盖一个文件（内容是完整文件，不是 diff 片段）。
            改文件必须用 write_file。你没有命令执行能力，也不能删除、重命名或移动文件。

            动手顺序：先确认现状（清单已经在下面了，不确定的再 list_files），
            改一个已有文件之前先 read_file 读它，然后用 write_file 写回完整内容。

            只有一种情况例外：如果你的运行时不支持工具调用（拿不到工具），
            才退回下面的文件块格式，一次性输出整站：

            <<<FILE index.html>>>
            （这里是完整的文件内容）
            <<<END>>>
            """;

    private final ModelClientFactory clients;
    private final KeyRouter keyRouter;
    private final ModelProperties properties;
    private final SettingsService settings;
    private final CatalogService catalog;

    public LlmAgentAdapter(
            ModelClientFactory clients, KeyRouter keyRouter, ModelProperties properties,
            SettingsService settings, CatalogService catalog
    ) {
        this.clients = clients;
        this.keyRouter = keyRouter;
        this.properties = properties;
        this.settings = settings;
        this.catalog = catalog;
    }

    @Override
    public String id() {
        return ADAPTER_ID;
    }

    /** 模型自己带了 Key 才能走真实模型；没 Key 时上层会直接报错，不做假的兜底 */
    public boolean available(String userId, ModelDef model) {
        return keyRouter.canResolve(model);
    }

    // ------------------------------------------------------------ 运行

    @Override
    public void run(RunContext context, EventSink sink) {
        String apiKey = keyRouter.resolve(context.model());

        // 真正发请求用哪个协议：引擎声明顺序 ∩ 模型协议 的第一个。
        // 这一步必须和"兼容性判断"用同一套交集规则，否则会出现"校验通过但发不出去"。
        String protocol = catalog.resolveProtocol(context.agent(), context.model());
        if (protocol == null) {
            throw new IllegalStateException("引擎「" + context.agent().getName()
                    + "」与模型「" + context.model().getName() + "」没有共同协议");
        }
        String baseUrl = properties.resolveBaseUrl(
                context.model().getBaseUrl(), context.model().getProvider());

        sink.status("正在读取当前站点");
        List<SiteFileInfo> existing = readExisting(context.publicDir());
        sink.tool(event(ToolEvent.KIND_READ, "读取当前站点",
                existing.isEmpty() ? "public/ · 尚无文件"
                        : "public/ · " + existing.size() + " 个文件", 120));

        // ★ 请求体里的 model 必须是"上游模型名"，不是站内标识。
        //   用户新建模型时 id 由显示名自动生成（「我的 DeepSeek」→ deepseek），
        //   把这个 id 发给厂商只会得到 400；上游模型名为空时才回退到 id（老数据）。
        String upstreamModel = context.model().effectiveUpstreamModel();
        // ★ 思考强度来自设置项 model.reasoning-effort（默认 low）。有了工具循环之后，
        //   思考不再是一次性白烧的预算：想清楚要改哪个文件，能少走好几轮。
        String effort = settings.choiceValue(AppSetting.MODEL_REASONING_EFFORT);
        int maxOutputTokens = Math.max(1024, resolveMaxOutputTokens(context.model()));
        Plan plan = new Plan(protocol, baseUrl, upstreamModel, maxOutputTokens, apiKey);
        // 显示名与上游模型名一起打：排错时一眼能看出"界面上的这个名字，实际发的是哪个模型"
        log.info("[agent] 调用模型：显示名「{}」→ 上游 model={}（base_url={}, protocol={}, "
                        + "reasoning_effort={}, 工具循环上限={} 轮）",
                context.model().getName(), upstreamModel, baseUrl, protocol, effort, MAX_ROUNDS);

        SiteTools tools = new SiteTools(context.publicDir(),
                settings.intValue(AppSetting.MAX_SITE_FILES),
                settings.intValue(AppSetting.MAX_SITE_SIZE_MB));

        List<ModelClient.Message> messages = new ArrayList<>();
        /*
         * ★ 图片挂在这一条用户消息上（提示词 + 图）。
         *
         * 为什么是"同一条消息"而不是单独再发一条只带图的消息：模型要看到的是
         * 「这张图 + 这句话」的组合。"先发图、再问话"会把一次请求拆成两轮，
         * 而这两轮之间多出来的那一次调用纯属浪费（图的 token 已经花了两遍）。
         *
         * 这条消息在整个工具循环里一直留在 {@code messages[0]}，所以第 2、3… 轮
         * 模型仍然看得见图 —— 它并没有"记得图片"，只是每一轮都重发了这条消息。
         * 代价是每轮请求都带一次 base64（请求体大），换来的是"改到第三轮还知道图长什么样"，
         * 这笔交易在视觉改版场景里是划算的。
         */
        messages.add(ModelClient.Message.user(
                buildPrompt(context, existing, promptMode(context)),
                imageParts(context)));

        int written = 0;
        long tokens = 0;
        boolean usedTools = false;
        boolean retriedWithoutBlocks = false;
        boolean hitRoundLimit = false;
        int round = 0;
        StringBuilder narration = new StringBuilder();
        Set<String> touched = new LinkedHashSet<>();
        String finalText = "";
        ModelClient.ChatReply firstReply = null;

        while (true) {
            if (context.isCancelled()) {
                throw new RunCancelledException();
            }
            round++;
            sink.status(round == 1
                    ? "正在让 " + context.model().getName() + " 生成"
                    : "第 " + round + " 轮：正在继续修改（已写 " + written + " 个文件）");

            ModelClient.ChatReply reply = call(plan, context, messages, effort, sink,
                    SiteTools.specs());
            // token 已经花掉了：先报用量，再去做可能失败的解析与落盘（记账不能等人成功）
            sink.usage(reply.totalTokens());
            tokens += reply.totalTokens();

            if (reply.wantsTools()) {
                usedTools = true;
                // 回灌"模型要了什么"：assistant 消息里必须原样带着这些调用（含 id）
                messages.add(ModelClient.Message.assistantToolCalls(
                        reply.content(), reply.toolCalls()));
                written += runToolCalls(context, tools, reply.toolCalls(), messages, sink, touched);
                appendNarration(narration, reply.content());
                if (round >= MAX_ROUNDS) {
                    hitRoundLimit = true;
                    break;
                }
                continue;
            }

            if (usedTools) {
                // 工具循环已经干完活，这一轮的文字就是总结 —— 不要再拿"文件块"去要求它
                finalText = reply.content();
                break;
            }

            // ---- 以下是没有工具调用的模型：走旧的文件块协议（兜底）----
            ParseResult parsed = parse(reply.content());
            if (parsed.files().isEmpty() && parsed.dropped().isEmpty()) {
                if (retriedWithoutBlocks) {
                    throw new IllegalStateException(noFilesAfterRetryMessage(
                            firstReply, reply, parsed, maxOutputTokens));
                }
                // ★ 一个文件块都没有：不能用同一份请求重打一次（同样的提示词、同样的参数，
                //   结果不会变，只会再烧一个满额 token）。改用"简短模式"重试一次：
                //   思考强度降到 minimal + 提示词前加强指令。只重试这一种情况 ——
                //   网络错误 / 401 / 超时在 call() 里就已经抛出去了，重试也没用。
                log.warn("[agent] 第 {} 轮没有工具调用也没有产出文件块（输出 {} 字、思考 {} 字，"
                                + "finish_reason={}），改用简短模式重试一次",
                        round, reply.content().length(), reply.thinkingChars(),
                        reply.finishReason() == null ? "（无）" : reply.finishReason());
                sink.status("第 1 次没写出文件，已改用简短模式重试");
                retriedWithoutBlocks = true;
                firstReply = reply;
                String secondEffort = retryEffort();
                log.info("[agent] 重试：reasoning_effort={}（原 {}），提示词前加了「【重试】」强指令",
                        secondEffort, effort);
                // 重试用的是"不要工具"的请求：既然它不认工具，就让它一次把文件块写全
                reply = call(plan, context, retryMessages(messages), secondEffort, sink, List.of());
                // 重试多花的那一次 token 也是真花掉了，一起记账
                sink.usage(reply.totalTokens());
                tokens += reply.totalTokens();
                parsed = parse(reply.content());
                if (parsed.files().isEmpty() && parsed.dropped().isEmpty()) {
                    throw new IllegalStateException(noFilesAfterRetryMessage(
                            firstReply, reply, parsed, maxOutputTokens));
                }
            }
            if (parsed.files().isEmpty()) {
                // 走到这里只剩"输出被长度上限截断"这一种：完整块 0 个，但有半截块。
                // 不重试：半截块说明模型已经在写文件了，问题出在预算不够，而不是格式不对。
                throw new IllegalStateException(
                        "模型的输出被长度上限截断了（" + maxOutputTokens
                                + " tokens），文件「" + String.join("、", parsed.dropped())
                                + "」没有写完。这次改动没有落盘 —— 可以把需求拆小一点，"
                                + "或者让它只改一个文件。");
            }

            written += writeBlocks(context.publicDir(), parsed, sink, touched);
            if (written == 0) {
                throw new IllegalStateException("没有成功写入任何文件");
            }
            sink.tool(event(ToolEvent.KIND_CHECK, "路径与安全检查",
                    written + " 个文件通过 · 无外部脚本", 90));

            String replyText = replyText(reply.content(), parsed.files());
            if (!parsed.dropped().isEmpty()) {
                log.warn("[agent] 输出被截断，未完成的文件已跳过: {}", parsed.dropped());
                replyText += "\n\n（注意：这次输出被长度上限截断，未完成的文件已跳过："
                        + String.join("、", parsed.dropped())
                        + "。可以让 AI 只改一个文件，再补上这些。）";
            }
            streamText(sink, replyText);
            log.info("[agent] LLM 适配器完成（文件块协议）：写入 {} 个文件，{} tokens",
                    written, tokens);
            return;
        }

        // ------------------------------------------------------------ 工具循环的收尾
        if (hitRoundLimit) {
            // 不报错：可能已经写了不少文件，那些改动是真的。说清发生了什么就停。
            log.warn("[agent] 已达到 {} 轮工具调用上限，停止循环（本次已写 {} 个文件）",
                    MAX_ROUNDS, written);
            sink.status("已达到 " + MAX_ROUNDS + " 轮上限，先停在这里");
        }
        if (written == 0) {
            if (hitRoundLimit) {
                // 触到上限且一个文件都没写：仍然不报错，但必须让用户知道这次没有落地改动
                streamText(sink, "已达到 " + MAX_ROUNDS + " 轮上限，先停在这里。"
                        + "这一轮没有写入任何文件，站点保持原样。");
                log.warn("[agent] 达到轮数上限但没有写入任何文件，站点未改动");
                return;
            }
            throw new IllegalStateException("这一轮没有写入任何文件（模型调用了工具，"
                    + "但没有 write_file），站点没有任何变化。可以再说一次你想要的结果，"
                    + "或者换一个更愿意动手的模型。");
        }

        sink.tool(event(ToolEvent.KIND_CHECK, "路径与安全检查",
                written + " 个文件通过 · 全部在站点目录内", 90));

        StringBuilder out = new StringBuilder();
        if (narration.length() > 0) {
            out.append(narration).append("\n\n");
        }
        out.append(summaryText(finalText, touched));
        if (hitRoundLimit) {
            out.append("\n\n（已达到 ").append(MAX_ROUNDS)
                    .append(" 轮工具调用上限，先停在这里。想要继续的话，告诉我先改哪一部分。）");
        }
        streamText(sink, out.toString());
        log.info("[agent] 自研 loop 完成：{} 轮、写入 {} 个文件、{} tokens", round, written, tokens);
    }

    /**
     * 这一轮的图片 → 协议无关的 {@link ModelClient.ImagePart}。
     *
     * <p>base64 在<b>这里</b>读（而不是更早）：一张 8 MB 的图编成 base64 是 10.7 MB，
     * 而这个方法的返回值只活在一次请求里。提前读等于让"用户在输入框里打字"的那几秒
     * 一直占着几十 MB 内存。
     *
     * <p>格式（{@code mime}）来自 {@code AttachmentFile}，那是<b>上传时按文件头判出来的</b>：
     * 客户端声明的 content-type 从来没有被信任过。
     */
    private static List<ModelClient.ImagePart> imageParts(RunContext context) {
        if (!context.hasImages()) {
            return List.of();
        }
        List<ModelClient.ImagePart> parts = new ArrayList<>();
        for (com.loom.agent.model.AttachmentFile image : context.images()) {
            parts.add(new ModelClient.ImagePart(image.mime(), image.base64()));
        }
        log.info("[agent] 这一轮带 {} 张图（共 {} 字节）一起发给模型", parts.size(),
                context.images().stream().mapToLong(com.loom.agent.model.AttachmentFile::bytes).sum());
        return parts;
    }

    /** 一次请求里那些"跟这一轮内容无关"的参数（协议、地址、上限、Key） */
    private record Plan(
            String protocol, String baseUrl, String upstreamModel, int maxOutputTokens, String apiKey
    ) {
    }

    /**
     * 执行这一轮模型要求的工具，并把每条结果作为消息追加进对话。
     *
     * @return 这一轮成功写入了多少个文件
     */
    private int runToolCalls(
            RunContext context, SiteTools tools, List<ModelClient.ToolCall> calls,
            List<ModelClient.Message> messages, EventSink sink, Set<String> touched
    ) {
        int written = 0;
        int executed = 0;
        for (int index = 0; index < calls.size(); index++) {
            ModelClient.ToolCall call = calls.get(index);
            if (context.isCancelled()) {
                throw new RunCancelledException();
            }
            SiteTools.ToolResult result;
            if (executed >= MAX_TOOL_CALLS_PER_ROUND) {
                // 协议要求每个 tool_call 都有结果 —— 超出上限的也要回一条，只是不执行
                result = new SiteTools.ToolResult(false,
                        "工具错误：一轮里最多执行 " + MAX_TOOL_CALLS_PER_ROUND
                                + " 个工具调用，这一条没有执行。下一轮少调几个。",
                        "", 0);
            } else {
                executed++;
                result = tools.execute(call.name(), call.arguments());
            }
            messages.add(ModelClient.Message.toolResult(call.id(), result.text()));

            boolean write = SiteTools.WRITE_FILE.equals(SiteTools.normalizeToolName(call.name()));
            if (result.ok() && write) {
                written++;
                touched.add(result.path());
            }
            // 界面上的卡片单独设上限：一次要 20 个工具时，界面不该被刷 20 行
            if (index < MAX_TOOL_EVENTS_PER_ROUND) {
                sink.tool(toolEvent(call, result));
            }
        }
        return written;
    }

    /**
     * 一次工具调用 → 一张工具卡片。
     *
     * <p>{@code kind} 只有 {@code read} / {@code write} 两种（这个引擎没有命令执行，
     * 所以永远不会出现 {@code run}），{@code detail} 写清<b>文件路径与字节数</b> ——
     * 用户扫一眼就知道它在动哪个文件。
     */
    private static ToolEvent toolEvent(ModelClient.ToolCall call, SiteTools.ToolResult result) {
        String tool = SiteTools.normalizeToolName(call.name());
        String path = result.path() == null || result.path().isBlank() ? "public/" : result.path();
        boolean ok = result.ok();
        return switch (tool) {
            case SiteTools.LIST_FILES -> ok
                    ? event(ToolEvent.KIND_READ, "列出站点文件",
                    "public/ · 合计 " + result.bytes() + " 字节", 60)
                    : failed(ToolEvent.KIND_READ, "列出站点文件失败", path);
            case SiteTools.READ_FILE -> ok
                    ? event(ToolEvent.KIND_READ, "读取文件", path + " · " + result.bytes() + " 字节", 80)
                    : failed(ToolEvent.KIND_READ, "读取被拒绝", reason(path, result));
            case SiteTools.WRITE_FILE -> ok
                    ? event(ToolEvent.KIND_WRITE, "写入文件", path + " · " + result.bytes() + " 字节", 140)
                    : failed(ToolEvent.KIND_WRITE, "写入被拒绝", reason(path, result));
            // 认不出来的工具名：SiteTools 已经把它拒了，这里只把它显出来（不猜、不执行）
            default -> failed(ToolEvent.KIND_CHECK,
                    "不支持的工具：" + (call.name() == null ? "" : call.name()), path);
        };
    }

    /** 失败卡片的详情：一句话，别把整段错误（可能有几百字）塞进界面 */
    private static String reason(String path, SiteTools.ToolResult result) {
        String text = result.text() == null ? "" : result.text();
        text = text.replace("工具错误：", "").replace("\n", " ").trim();
        if (text.length() > 120) {
            text = text.substring(0, 120) + "…";
        }
        return path + " · " + text;
    }

    /** 中间轮次的正文：工具循环里模型常说的"我先看看现有页面" */
    private static void appendNarration(StringBuilder narration, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        if (narration.length() >= MAX_INTERMEDIATE_CHARS) {
            return;
        }
        if (narration.length() > 0) {
            narration.append('\n');
        }
        String trimmed = text.trim();
        int room = MAX_INTERMEDIATE_CHARS - narration.length();
        narration.append(trimmed.length() <= room ? trimmed : trimmed.substring(0, room));
    }

    /** 收尾时给用户的那段话：优先用模型自己的总结，没有就按改过的文件生成一句 */
    private static String summaryText(String finalText, Set<String> touched) {
        if (finalText != null && !finalText.isBlank()) {
            return finalText.trim();
        }
        StringBuilder out = new StringBuilder("改好了。");
        for (String path : touched) {
            out.append("\n· ").append(path);
        }
        out.append("\n\n右侧预览已刷新；满意的话可以点右上角「发布」。");
        return out.toString();
    }

    // ------------------------------------------------------------ 一次模型调用

    /**
     * 发一次请求。
     *
     * <p>正文增量不往前端推（输出里混着整站代码，见类注释的取舍说明），
     * 但思考内容要<b>立刻</b>推：它只是给人看的进度，不含代码，而且绝不写进站点文件。
     *
     * <p>异常在这里原样往上抛（只包一层 {@link IllegalStateException}）——
     * 网络错误 / 401 / 超时都是"重试也没用"的失败，由调用方直接失败，<b>不重试</b>。
     */
    private ModelClient.ChatReply call(
            Plan plan, RunContext context, List<ModelClient.Message> messages,
            String reasoningEffort, EventSink sink, List<ModelClient.ToolSpec> tools
    ) {
        ModelClient.ChatRequest request = new ModelClient.ChatRequest(
                context.model().getProvider(),
                plan.upstreamModel(),
                ModelClient.Protocol.parse(plan.protocol()),
                plan.baseUrl(),
                systemPrompt(context),
                messages,
                plan.maxOutputTokens(),
                settings.intValue(AppSetting.MODEL_TIMEOUT_SECONDS),
                settings.intValue(AppSetting.MODEL_CONNECT_TIMEOUT_SECONDS),
                reasoningEffort,
                tools);
        try {
            return clients.forProtocol(plan.protocol()).chat(request,
                    plan.apiKey(), new ModelClient.StreamListener() {
                        @Override
                        public void text(String delta) {
                            // 见上：正文等解析完再以"说明文字"的形式推
                        }

                        @Override
                        public void thinking(String delta) {
                            sink.thinking(delta);
                        }
                    });
        } catch (RuntimeException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * 重试用的提示词：<b>只把最后一条用户消息</b>前面加上 {@link #RETRY_INSTRUCTION}。
     *
     * <p>系统提示词那份格式约定（{@link #INSTRUCTIONS}）保持不变 —— 重试要改的是
     * "这次别啰嗦"，不是把整站规则推翻重来。
     *
     * <p><b>图片必须原样带过去</b>：重试的是同一次请求的第二次尝试，用户没有重新选图。
     * 如果这里只重建正文，第二次尝试就变成"没有图片的文字请求"——
     * 模型会开始凭空编页面，而那正是重试要避免的结果。
     */
    static List<ModelClient.Message> retryMessages(List<ModelClient.Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of(ModelClient.Message.user(RETRY_INSTRUCTION));
        }
        int lastUser = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).role())) {
                lastUser = i;
                break;
            }
        }
        List<ModelClient.Message> retried = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            ModelClient.Message message = messages.get(i);
            retried.add(i == lastUser
                    ? ModelClient.Message.user(RETRY_INSTRUCTION + "\n\n" + message.content(),
                    message.images())
                    : message);
        }
        return retried;
    }

    /**
     * 重试时加在提示词最前面的强指令（<b>只对第 2 次尝试生效</b>）。
     *
     * <p>为什么要有它：第 1 次失败最常见的原因不是"模型不会写"，而是它把回答写成了
     * "我来帮你设计……首先我们要考虑……"这种复述需求的长篇解释，或者干脆把整段预算
     * 花在思考上。同一份提示词再打一次只会得到同样的东西，所以要显式改掉这个行为：
     * 不要解释、不要复述、不要思考，直接给文件块。
     */
    static final String RETRY_INSTRUCTION = """
            【重试】上一次回答没有产出任何文件。这一次请直接输出文件块，
            不要解释、不要复述需求、不要输出思考过程。格式严格如下：
            <<<FILE index.html>>>
            ……完整内容……
            <<<END>>>
            """;

    /**
     * 重试用的思考强度：固定降到最低档 {@code minimal}（词表顺序见
     * {@link AppSetting#MODEL_REASONING_EFFORT}，{@code minimal} 是第一项）。
     *
     * <p>为什么"设置项本来更低就不动"在这条代码里是恒成立的：{@code minimal}
     * 已经是词表里最低的一档，配置成 {@code minimal} 时降到 {@code minimal} 等于没动；
     * 配得更高（{@code low}/{@code medium}/…）才真的降。
     */
    static String retryEffort() {
        return AppSetting.MODEL_REASONING_EFFORT.choices().get(0);
    }

    /**
     * 两次尝试都没有文件块时的错误信息。
     *
     * <p>必须回答三个问题，否则用户只能看到一句"没有按约定返回文件块"：
     * <ol>
     *   <li><b>试了几次</b>（两次，第 2 次用的是简短模式）；</li>
     *   <li><b>每次输出了什么</b>（正文多少字、思考多少字、finish_reason）；</li>
     *   <li><b>根因是什么</b> —— 撞上长度上限 + 有思考内容，就是"思考把预算吃光了"，
     *       这时要说清预算是多少、思考占了多少，并给出可执行的建议。</li>
     * </ol>
     */
    static String noFilesAfterRetryMessage(
            ModelClient.ChatReply first, ModelClient.ChatReply retry,
            ParseResult retried, int maxOutputTokens
    ) {
        StringBuilder out = new StringBuilder("两次尝试都没有产出文件块，这次改动没有落盘");
        boolean budgetEaten = (first.hadThinking() && first.stoppedByLength())
                || (retry.hadThinking() && retry.stoppedByLength());
        if (budgetEaten) {
            out.append("：").append(ModelDiagnostics.thinkingBudgetExhausted(
                    maxOutputTokens,
                    Math.max(first.outputTokens(), retry.outputTokens()),
                    Math.max(first.thinkingChars(), retry.thinkingChars())));
        }
        if (!retried.dropped().isEmpty()) {
            out.append("；第 2 次写起了文件块但在长度上限处被截断（")
                    .append(String.join("、", retried.dropped())).append("）");
        }
        out.append("。第 1 次：").append(summary(first))
                .append("；第 2 次（简短模式）：").append(summary(retry))
                .append("。建议：").append(ModelDiagnostics.EFFORT_ADVICE);
        return out.toString();
    }

    /** 一次回复的摘要，形如 {@code 输出 132 字、思考 16374 字、finish_reason=length} */
    static String summary(ModelClient.ChatReply reply) {
        StringBuilder out = new StringBuilder("输出 ").append(reply.content().length()).append(" 字");
        if (reply.hadThinking()) {
            out.append("、思考 ").append(reply.thinkingChars()).append(" 字");
        }
        if (reply.finishReason() != null) {
            out.append("、finish_reason=").append(reply.finishReason());
        }
        return out.toString();
    }

    /**
     * 单次输出上限：<b>模型自己填了就用它的</b>，否则用全局设置
     * （{@code app_settings} 的 {@code model.max-output-tokens}，默认 65536）。
     *
     * <p>"模型表里的值优先"是有意的：不同上游的硬上限差别很大（有的只认 8K），
     * 管理员给某个模型单独填一个更小的值，比为了它把全平台默认值调低更合理。
     */
    private int resolveMaxOutputTokens(ModelDef model) {
        Integer own = model.getMaxOutputTokens();
        return own != null && own > 0 ? own : settings.intValue(AppSetting.MODEL_MAX_OUTPUT_TOKENS);
    }

    private String systemPrompt(RunContext context) {
        return INSTRUCTIONS + (context.systemPrompt() == null || context.systemPrompt().isBlank()
                ? "" : "\n\n用户额外要求：\n" + context.systemPrompt());
    }

    // ------------------------------------------------------------ 提示词：文件清单优先

    /**
     * 提示词的裁剪档位：正常 / 上下文吃紧（更激进）。
     *
     * <p>判据只用两个数：会话上一次调用花了多少 token（{@link RunContext#contextUsed}）
     * 和这个模型的上下文窗口（{@link ModelDef#getContextWindow()}）。
     * 超过 60% 就把历史压到 1 条、文件只留清单 —— 再往里塞只会先撞窗口上限。
     * 窗口没填（老数据 / 管理员没填）时一律按正常档：编不出比例就不猜。
     */
    record PromptMode(boolean tight, int maxHistory, int fileHeadChars) {

        static PromptMode of(RunContext context) {
            Integer window = context.model().getContextWindow();
            int used = context.contextUsed();
            boolean tight = window != null && window > 0 && used > 0
                    && used >= window * CONTEXT_PRESSURE;
            return tight
                    ? new PromptMode(true, MAX_HISTORY_TIGHT, 0)
                    : new PromptMode(false, MAX_HISTORY, FILE_HEAD_CHARS);
        }
    }

    private static PromptMode promptMode(RunContext context) {
        return PromptMode.of(context);
    }

    /**
     * 拼这一轮的提示词（用户消息的正文）。
     *
     * <p>顺序就是重要性顺序：<b>现有文件清单</b> → 只在预算内给的摘要 →
     * 最近几条历史 → 这次的要求。文件清单是"磁盘上的真相"，历史只是陪衬。
     */
    String buildPrompt(RunContext context, List<SiteFileInfo> existing, PromptMode mode) {
        StringBuilder prompt = new StringBuilder();

        if (existing.isEmpty()) {
            prompt.append("当前站点还是空的（public/ 里一个文件都没有），请从 index.html 开始建。\n\n");
        } else {
            prompt.append("当前站点已有文件（这是磁盘上的真实状态，比聊天记录权威）：\n");
            if (mode.tight()) {
                prompt.append("（上下文已用掉 ").append(context.contextUsed())
                        .append(" tokens，这一次只列清单；要看具体内容请自己 read_file）\n");
            }
            int budget = PROMPT_FILE_BUDGET;
            int withContent = 0;
            for (SiteFileInfo file : existing) {
                String head = file.heading(mode.fileHeadChars(), FILE_HEAD_LINES);
                if (head.isEmpty()) {
                    prompt.append("- ").append(file.name()).append(" · ")
                            .append(file.bytes()).append(" 字节\n");
                    continue;
                }
                String line = "- " + file.name() + " · " + file.bytes() + " 字节\n  "
                        + head.replace("\n", "\n  ");
                if (line.length() > budget) {
                    // 预算用完了：后面的文件只留"路径 · 字节数"，内容摘要留到运行时 read_file
                    prompt.append("- ").append(file.name()).append(" · ")
                            .append(file.bytes()).append(" 字节（摘要已省略，需要就 read_file）\n");
                    continue;
                }
                budget -= line.length();
                withContent++;
                prompt.append(line).append('\n');
            }
            prompt.append("合计 ").append(existing.size()).append(" 个文件");
            if (withContent < existing.size()) {
                prompt.append("，其中 ").append(withContent).append(" 个给了开头摘要");
            }
            prompt.append("。\n\n");
        }

        if (context.history() != null && !context.history().isEmpty()) {
            List<ChatMessage> history = context.history();
            int from = Math.max(0, history.size() - mode.maxHistory());
            prompt.append("最近聊过（只带最近 ").append(history.size() - from).append(" 条）：\n");
            for (ChatMessage message : history.subList(from, history.size())) {
                prompt.append(ChatMessage.ROLE_USER.equals(message.getRole()) ? "用户：" : "你：")
                        .append(clipHistory(message.getContent()))
                        .append("\n");
            }
            prompt.append("\n");
        }

        prompt.append("这次的要求：\n").append(context.userContent());
        return prompt.toString();
    }

    /**
     * 历史消息的单条上限。
     *
     * <p>历史是<b>陪衬</b>：一条几千字的旧对话会把文件清单挤出去。只留一句开头，
     * 让模型知道"之前聊过什么主题"就够了，具体要改什么看这一条要求和磁盘现状。
     */
    private static String clipHistory(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 300 ? oneLine : oneLine.substring(0, 300) + "…";
    }

    // ------------------------------------------------------------ 读写

    /**
     * 读现有站点：文件名、字节数、以及一段开头（给提示词用）。
     *
     * <p>二进制资源（png/woff…）只记字节数、不读内容：把图片按 UTF-8 读成字符串
     * 只会得到一堆乱码，塞进提示词是纯浪费。文本文件也只读开头几 KB ——
     * 提示词里最多露 {@link #FILE_HEAD_CHARS} 个字，剩下的交给 {@code read_file}。
     */
    private List<SiteFileInfo> readExisting(Path publicDir) {
        List<SiteFileInfo> files = new ArrayList<>();
        if (!Files.isDirectory(publicDir)) {
            return files;
        }
        try (var walk = Files.walk(publicDir)) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                if (Files.isSymbolicLink(path)) {
                    continue;
                }
                String name = relativeName(publicDir, path);
                if (!ContentTypes.isAllowed(name)) {
                    continue;
                }
                long bytes = Files.size(path);
                String content = SiteTools.isTextExtension(name) ? readHead(path) : "";
                files.add(new SiteFileInfo(name, bytes, content));
            }
        } catch (IOException e) {
            log.warn("[agent] 读取站点文件失败: {}", e.getMessage());
        }
        // 清单按路径排序：顺序稳定，提示词才有可比性（否则每次读盘顺序都可能不同）
        files.sort((left, right) -> left.name().compareTo(right.name()));
        return files;
    }

    /** 只读文件开头几 KB，读不全也无所谓（提示词里只要"一眼"） */
    private static String readHead(Path path) {
        try (var in = Files.newInputStream(path)) {
            return new String(in.readNBytes(HEAD_READ_BYTES), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("[agent] 读取 {} 失败: {}", path.getFileName(), e.getMessage());
            return "";
        }
    }

    private static String relativeName(Path base, Path path) {
        return base.relativize(path).toString().replace('\\', '/');
    }

    /** 旧协议（文件块）落盘：路径校验复用 {@link SiteTools#resolve}，安全规则只有一份 */
    private int writeBlocks(Path publicDir, ParseResult parsed, EventSink sink, Set<String> touched) {
        int written = 0;
        for (SiteFile file : parsed.files()) {
            if (written >= MAX_BLOCK_FILES) {
                break;
            }
            Path target = SiteTools.resolve(publicDir, file.name());
            if (target == null) {
                log.warn("[agent] 拒绝写入可疑路径: {}", file.name());
                continue;
            }
            try {
                Files.createDirectories(target.getParent());
                Files.writeString(target, file.content(), StandardCharsets.UTF_8);
                written++;
                touched.add(normalize(file.name()));
                sink.tool(event(ToolEvent.KIND_WRITE,
                        "写入文件",
                        normalize(file.name()) + " · " + file.content().length() + " 字符", 200));
            } catch (IOException e) {
                throw new IllegalStateException("写入 " + file.name() + " 失败: " + e.getMessage(), e);
            }
        }
        return written;
    }

    // ------------------------------------------------------------ 解析（旧协议兜底）

    /** 是否还有未闭合的文件块（模型输出被 max_tokens 截断时的典型形态） */
    private static final Pattern OPEN_BLOCK = Pattern.compile("<<<\\s*FILE\\s+([^>\\s]+)\\s*>>>");

    /**
     * 解析模型输出。
     *
     * <p>除了完整块，还要识别"被截断的尾巴"：模型输出撞上长度上限时，
     * 最后一个 {@code <<<FILE x>>>} 不会有对应的 {@code <<<END>>>}。
     * 这种不完整的文件<b>绝对不能写盘</b>（会得到半截 HTML），
     * 但必须让调用方知道，好给用户一句可执行的提示。
     */
    static ParseResult parse(String raw) {
        List<SiteFile> files = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return new ParseResult(files, dropped);
        }

        int lastEnd = 0;
        Matcher matcher = FILE_BLOCK.matcher(raw);
        while (matcher.find()) {
            String name = normalize(matcher.group(1));
            String content = matcher.group(2);
            if (content.startsWith("\r\n")) {
                content = content.substring(2);
            } else if (content.startsWith("\n")) {
                content = content.substring(1);
            }
            files.add(new SiteFile(name, content));
            lastEnd = matcher.end();
        }

        if (lastEnd < raw.length()) {
            Matcher open = OPEN_BLOCK.matcher(raw.substring(lastEnd));
            if (open.find()) {
                dropped.add(normalize(open.group(1)));
            }
        }
        return new ParseResult(files, dropped);
    }

    /** 只要完整块的便捷方法 */
    static List<SiteFile> parseFiles(String raw) {
        return parse(raw).files();
    }

    /** 解析结果：完整块 + 因截断被丢弃的块 */
    record ParseResult(List<SiteFile> files, List<String> dropped) {
    }

    /** 把文件块之外的文字当作给用户的说明 */
    static String replyText(String raw, List<SiteFile> parsed) {
        if (raw == null) {
            return "";
        }
        String text = FILE_BLOCK.matcher(raw).replaceAll("").trim();
        if (text.isEmpty()) {
            StringBuilder builder = new StringBuilder("改好了。");
            for (SiteFile file : parsed) {
                builder.append("\n· ").append(file.name());
            }
            builder.append("\n\n右侧预览已刷新；满意的话可以点右上角「发布」。");
            return builder.toString();
        }
        return text;
    }

    private static String normalize(String name) {
        String cleaned = name == null ? "" : name.trim().replace('\\', '/');
        while (cleaned.startsWith("./")) {
            cleaned = cleaned.substring(2);
        }
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned;
    }

    // ------------------------------------------------------------ 辅助

    private static void streamText(EventSink sink, String text) {
        for (String chunk : text.split("(?<=。)|(?<=！)|(?<=？)|(?<=\\n)")) {
            if (chunk.isBlank()) {
                continue;
            }
            sink.delta(chunk);
            try {
                Thread.sleep(35);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static ToolEvent event(String kind, String title, String detail, int duration) {
        return new ToolEvent(IdGen.of("e"), kind, title, detail, "done", duration);
    }

    private static ToolEvent failed(String kind, String title, String detail) {
        return new ToolEvent(IdGen.of("e"), kind, title, detail, "failed", 60);
    }

    /** 站点里的一个文件（旧协议解析出来的整段内容） */
    record SiteFile(String name, String content) {
        String lowerName() {
            return name.toLowerCase(Locale.ROOT);
        }
    }

    /**
     * 提示词里的一个文件：路径 + 字节数 + 磁盘上的开头内容（详情留给工具去读）。
     *
     * @param name    相对 {@code public/} 的路径
     * @param bytes   磁盘上的字节数
     * @param content 文本文件的开头几 KB；二进制资源是空串
     */
    record SiteFileInfo(String name, long bytes, String content) {

        /**
         * 提示词里那"一眼"：最多 {@code maxChars} 个字符，且不超过 {@code maxLines} 行。
         *
         * @param maxChars 0 = 不给摘要（上下文吃紧时的激进档）
         */
        String heading(int maxChars, int maxLines) {
            if (maxChars <= 0 || content == null || content.isBlank()) {
                return "";
            }
            int cut = content.length();
            int lines = 0;
            for (int i = 0; i < content.length(); i++) {
                if (content.charAt(i) == '\n') {
                    lines++;
                    if (lines >= maxLines) {
                        cut = i;
                        break;
                    }
                }
            }
            String head = content.substring(0, Math.min(cut, Math.min(maxChars, content.length())))
                    .stripTrailing();
            return head.isEmpty() ? "" : head;
        }
    }
}
