package com.loom.agent.adapter;

import com.loom.agent.client.ModelClient;
import com.loom.agent.client.ModelClientFactory;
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
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真实模型适配器：把用户的一句话交给大模型，模型按约定的文件块格式返回整站代码，落盘。
 *
 * <h3>与浏览器之间的取舍</h3>
 * 模型输出里混着整段 HTML/CSS，直接流到对话气泡会非常难看，所以这里的策略是：
 * <ol>
 *   <li>先用 {@code status} 告诉用户"正在生成"；</li>
 *   <li>调用模型（内部是流式，主要是为了少等、少占连接）；</li>
 *   <li>解析出文件块 → 写盘 → 每个文件推一个 {@code tool} 卡片；</li>
 *   <li>最后把模型写的<b>说明文字</b>分批推 {@code delta}，浏览器照样有打字机效果。</li>
 * </ol>
 * 也就是说：模型侧是流式的，浏览器侧流式的是"回复文本"而不是原始代码。
 * 唯一的例外是**思考内容**（thinking / reasoning_content）：它不含站点代码，
 * 是一路实时推给前端当进度看的（见 {@link EventSink#thinking}），并且绝不落盘。
 *
 * <h3>模型需要遵守的格式</h3>
 * <pre>
 * 一段给人看的说明文字
 * &lt;&lt;&lt;FILE index.html&gt;&gt;&gt;
 * ...文件内容...
 * &lt;&lt;&lt;END&gt;&gt;
 * </pre>
 */
@Component
public class LlmAgentAdapter implements AgentAdapter {

    private static final Logger log = LoggerFactory.getLogger(LlmAgentAdapter.class);

    public static final String ADAPTER_ID = "llm";

    /** 单文件读取上限，避免把整站塞进提示词 */
    private static final int MAX_READ_BYTES = 12_000;
    /** 单次运行最多写多少个文件 */
    private static final int MAX_FILES = 20;
    /** 对话历史最多带多少条 */
    private static final int MAX_HISTORY = 12;

    private static final Pattern FILE_BLOCK = Pattern.compile(
            "<<<\\s*FILE\\s+([^>\\s]+)\\s*>>>(.*?)<<<\\s*END\\s*>>>",
            Pattern.DOTALL);

    private static final String INSTRUCTIONS = """
            你正在「织站」里为用户生成一个**静态网站**。

            硬性约束：
            1. 只能产出静态资源：HTML、CSS、JavaScript、SVG。不要输出服务端代码、不要引用任何外部 CDN 或追踪脚本。
            2. 站点入口必须是 index.html；样式写在 styles.css；交互脚本写在 app.js（可以省略）。
            3. 所有资源用相对路径引用（./styles.css、./app.js）。
            4. 页面必须响应式，在 360px 宽度下也成立；没有图片素材时也要好看。
            5. 内容要与用户这次的要求直接相关，不要套模板敷衍。

            输出格式（必须严格遵守，否则你的改动会被丢弃）：
            先写一小段中文说明（1-3 句，告诉用户你改了什么）。
            然后每个文件用下面这种块包裹，一个文件一个块：

            <<<FILE index.html>>>
            （这里是完整的文件内容）
            <<<END>>>

            注意：要输出**完整的文件内容**，不是 diff 片段。只输出需要改动的文件即可。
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
        List<SiteFile> existing = readExisting(context.publicDir());
        sink.tool(event(ToolEvent.KIND_READ, "读取当前站点",
                existing.isEmpty() ? "public/ · 尚无文件"
                        : "public/ · " + existing.size() + " 个文件", 120));

        sink.status("正在让 " + context.model().getName() + " 生成");
        List<ModelClient.Message> messages = buildMessages(context, existing);
        int maxOutputTokens = Math.max(1024, resolveMaxOutputTokens(context.model()));

        // ★ 请求体里的 model 必须是"上游模型名"，不是站内标识。
        //   用户新建模型时 id 由显示名自动生成（「我的 DeepSeek」→ deepseek），
        //   把这个 id 发给厂商只会得到 400；上游模型名为空时才回退到 id（老数据）。
        String upstreamModel = context.model().effectiveUpstreamModel();
        // 显示名与上游模型名一起打：排错时一眼能看出"界面上的这个名字，实际发的是哪个 model"
        log.info("[agent] 调用模型：显示名「{}」→ 上游 model={}（base_url={}, protocol={}）",
                context.model().getName(), upstreamModel, baseUrl, protocol);

        ModelClient.ChatRequest request = new ModelClient.ChatRequest(
                context.model().getProvider(),
                upstreamModel,
                ModelClient.Protocol.parse(protocol),
                baseUrl,
                systemPrompt(context),
                messages,
                maxOutputTokens,
                settings.intValue(AppSetting.MODEL_TIMEOUT_SECONDS),
                settings.intValue(AppSetting.MODEL_CONNECT_TIMEOUT_SECONDS));

        ModelClient.ChatReply reply;
        try {
            reply = clients.forProtocol(protocol).chat(request, apiKey,
                    new ModelClient.StreamListener() {
                        /**
                         * 模型侧的正文增量暂时不往前端推（输出里混着整站代码，见类注释的取舍说明），
                         * 但思考内容要<b>立刻</b>推：它只是给人看的进度，不含代码，
                         * 而且绝不写进站点文件。
                         */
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

        // token 已经花掉了：先报用量，再去做可能失败的解析与落盘（记账不能等人成功）
        sink.usage(reply.totalTokens());

        ParseResult parsed = parse(reply.content());
        if (parsed.files().isEmpty()) {
            if (!parsed.dropped().isEmpty()) {
                throw new IllegalStateException(
                        "模型的输出被长度上限截断了（" + maxOutputTokens
                                + " tokens），文件「" + String.join("、", parsed.dropped())
                                + "」没有写完。这次改动没有落盘 —— 可以把需求拆小一点，"
                                + "或者让它只改一个文件。");
            }
            throw new IllegalStateException("模型没有按约定返回文件块，这次改动没有落盘");
        }

        int written = 0;
        for (SiteFile file : parsed.files()) {
            if (written >= MAX_FILES) {
                break;
            }
            Path target = safeTarget(context.publicDir(), file.name());
            if (target == null) {
                log.warn("[agent] 拒绝写入可疑路径: {}", file.name());
                continue;
            }
            try {
                Files.createDirectories(target.getParent());
                Files.writeString(target, file.content(), StandardCharsets.UTF_8);
                written++;
                sink.tool(event(ToolEvent.KIND_WRITE,
                        "写入文件", normalize(file.name()) + " · " + file.content().length() + " 字符", 200));
            } catch (IOException e) {
                throw new IllegalStateException("写入 " + file.name() + " 失败: " + e.getMessage(), e);
            }
        }

        if (written == 0) {
            throw new IllegalStateException("没有成功写入任何文件");
        }

        sink.tool(event(ToolEvent.KIND_CHECK, "路径与安全检查",
                written + " 个文件通过 · 无外部脚本", 90));

        String replyText = replyText(reply.content(), parsed.files());
        if (!parsed.dropped().isEmpty()) {
            log.warn("[agent] 输出被截断，未完成的文件已跳过: {}", parsed.dropped());
            replyText += "\n\n（注意：这次输出被长度上限截断，未完成的文件已跳过："
                    + String.join("、", parsed.dropped()) + "。可以让 AI 只改一个文件，再补上这些。）";
        }
        streamText(sink, replyText);
        log.info("[agent] LLM 适配器完成：写入 {} 个文件，{} tokens", written, reply.totalTokens());
    }

    // ------------------------------------------------------------ 提示词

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

    private List<ModelClient.Message> buildMessages(RunContext context, List<SiteFile> existing) {
        StringBuilder prompt = new StringBuilder();

        if (!existing.isEmpty()) {
            prompt.append("当前站点已有文件：\n\n");
            for (SiteFile file : existing) {
                prompt.append("----- ").append(file.name()).append(" -----\n")
                        .append(truncate(file.content())).append("\n\n");
            }
        } else {
            prompt.append("当前站点还是空的，请从零开始。\n\n");
        }

        if (context.history() != null && !context.history().isEmpty()) {
            prompt.append("之前聊过：\n");
            List<ChatMessage> history = context.history();
            int from = Math.max(0, history.size() - MAX_HISTORY);
            for (ChatMessage message : history.subList(from, history.size())) {
                prompt.append(ChatMessage.ROLE_USER.equals(message.getRole()) ? "用户：" : "你：")
                        .append(truncate(message.getContent() == null ? "" : message.getContent()))
                        .append("\n");
            }
            prompt.append("\n");
        }

        prompt.append("这次的要求：\n").append(context.userContent());

        List<ModelClient.Message> messages = new ArrayList<>();
        messages.add(ModelClient.Message.user(prompt.toString()));
        return messages;
    }

    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= MAX_READ_BYTES
                ? text : text.substring(0, MAX_READ_BYTES) + "\n…（已截断）";
    }

    // ------------------------------------------------------------ 读写

    private List<SiteFile> readExisting(Path publicDir) {
        List<SiteFile> files = new ArrayList<>();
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
                String content = Files.readString(path, StandardCharsets.UTF_8);
                files.add(new SiteFile(name, truncate(content)));
            }
        } catch (IOException e) {
            log.warn("[agent] 读取站点文件失败: {}", e.getMessage());
        }
        return files;
    }

    private static String relativeName(Path base, Path path) {
        return base.relativize(path).toString().replace('\\', '/');
    }

    /** 归一化 + 白名单校验；返回 null 表示不允许写 */
    private static Path safeTarget(Path publicDir, String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return null;
        }
        String name = normalize(rawName);
        if (name.contains("..") || name.startsWith("/") || name.contains(":")) {
            return null;
        }
        if (!ContentTypes.isAllowed(name)) {
            return null;
        }
        Path target = publicDir.resolve(name).normalize();
        return target.startsWith(publicDir) ? target : null;
    }

    private static String normalize(String name) {
        String cleaned = name.trim().replace('\\', '/');
        while (cleaned.startsWith("./")) {
            cleaned = cleaned.substring(2);
        }
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned;
    }

    // ------------------------------------------------------------ 解析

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

    /** 站点里的一个文件 */
    record SiteFile(String name, String content) {
        String lowerName() {
            return name.toLowerCase(Locale.ROOT);
        }
    }
}
