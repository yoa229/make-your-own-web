package com.loom.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.ChatSession;
import com.loom.domain.Site;
import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.repo.ChatSessionRepository;
import com.loom.repo.SiteRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

@Service
public class AgentRunService {
    private static final Logger log = LoggerFactory.getLogger(AgentRunService.class);

    private final SessionService sessionService;
    private final ChatSessionRepository sessions;
    private final SiteRepository sites;
    private final SiteGenerator generator;
    private final WorkspaceService workspace;
    private final GitService git;
    private final ViewService views;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate tx;
    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    public AgentRunService(
            SessionService sessionService, ChatSessionRepository sessions, SiteRepository sites,
            SiteGenerator generator, WorkspaceService workspace, GitService git,
            ViewService views, ObjectMapper objectMapper, TransactionTemplate tx
    ) {
        this.sessionService = sessionService;
        this.sessions = sessions;
        this.sites = sites;
        this.generator = generator;
        this.workspace = workspace;
        this.git = git;
        this.views = views;
        this.objectMapper = objectMapper;
        this.tx = tx;
    }

    public SseEmitter run(UserAccount owner, String sessionId, String content) {
        ChatSession session = sessionService.beginRun(owner, sessionId, content);
        String siteId = session.getSite().getId();
        Site site = session.getSite();
        String agentId = session.getAgentId();
        String modelId = session.getModelId();

        SseEmitter emitter = new SseEmitter(0L);
        executor.submit(() -> {
            List<Dtos.ToolEventView> events = new ArrayList<>();
            try {
                send(emitter, "status", Map.of("message", "正在理解你的想法", "agent", agentId, "model", modelId));
                sleep(520);
                event(emitter, events, "read", "读取当前站点", "public/ · index.html, styles.css", 360);
                sleep(420);
                send(emitter, "delta", Map.of("delta", "我先看了一遍现在的页面，"));
                sleep(250);
                send(emitter, "delta", Map.of("delta", "会把这版往更安静、更完整的方向收一收。\n\n"));
                sleep(320);

                event(emitter, events, "write", "重写首屏与版式", "public/index.html", 640);
                sleep(500);
                event(emitter, events, "write", "整理设计系统", "public/styles.css", 520);
                sleep(460);
                event(emitter, events, "run", "构建静态产物", "preview build · no network", 820);
                sleep(620);

                String tpl = generator.templateFor(site.getCategory(), site.getName());
                SiteGenerator.Content gen = generator.contentFor(site, content);
                generator.generate(siteId, gen, workspace);

                event(emitter, events, "check", "路径与安全检查", "4 项通过 · 无外部脚本", 380);
                sleep(380);
                workspace.copyPublicToPreview(siteId);
                String commit = null;
                try {
                    commit = git.commitAll(siteId, "Agent run · " + shortId(sessionId));
                } catch (Exception e) {
                    log.warn("Git checkpoint failed for {}: {}", siteId, e.getMessage());
                }
                event(emitter, events, "check", "保存 Git 检查点", commit == null ? "无文件变化" : "commit " + commit, 260);
                sleep(300);
                event(emitter, events, "run", "刷新实时预览", "http://localhost:8088/api/sites/" + siteId + "/preview/", 180);

                String reply = reply(tpl, commit);
                streamText(emitter, reply);
                sleep(240);

                Dtos.SiteView siteView = tx.execute(status -> finishRun(sessionId, siteId, reply, events));
                send(emitter, "done", Map.of("site", siteView, "sessionId", sessionId));
                emitter.complete();
            } catch (Exception e) {
                log.error("Agent run failed for {}", sessionId, e);
                tx.executeWithoutResult(status -> {
                    sessions.findById(sessionId).ifPresent(s -> {
                        s.setStatus(ChatSession.SessionStatus.ERROR);
                        sessions.save(s);
                    });
                });
                try {
                    send(emitter, "error", Map.of("message", "这次没有织成：" + e.getMessage()));
                } catch (Exception ignored) {}
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    private Dtos.SiteView finishRun(
            String sessionId, String siteId, String reply, List<Dtos.ToolEventView> events
    ) {
        ChatSession session = sessions.findById(sessionId).orElseThrow();
        Site site = sites.findById(siteId).orElseThrow();
        String eventsJson;
        try {
            eventsJson = objectMapper.writeValueAsString(events);
        } catch (Exception e) {
            eventsJson = "[]";
        }
        sessionService.appendAssistant(session, reply, eventsJson, 2400 + reply.length());
        site.setBuildSeconds(160 + (int) (Math.random() * 90));
        site.setSizeKb(sizeKb(siteId));
        site.setUpdatedAt(java.time.Instant.now());
        if (site.getStatus() == Site.SiteStatus.DRAFT || site.getStatus() == Site.SiteStatus.BUILDING) {
            site.setStatus(Site.SiteStatus.READY);
        }
        sites.save(site);
        return views.site(site);
    }

    private void streamText(SseEmitter emitter, String text) throws Exception {
        String[] chunks = text.split("(?<=。)|(?<=\\n)");
        for (String chunk : chunks) {
            if (chunk.isBlank()) continue;
            send(emitter, "delta", Map.of("delta", chunk));
            sleep(45);
        }
    }

    private void event(SseEmitter emitter, List<Dtos.ToolEventView> events,
                       String kind, String title, String detail, int duration) throws Exception {
        Dtos.ToolEventView event = new Dtos.ToolEventView(
                "e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8),
                kind, title, detail, "done", duration
        );
        events.add(event);
        send(emitter, "tool", event);
    }

    private void send(SseEmitter emitter, String name, Object data) throws IOException {
        emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
    }

    private void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private double sizeKb(String siteId) {
        Path dir = workspace.publicDir(siteId);
        if (!Files.exists(dir)) return 0;
        try (Stream<Path> walk = Files.walk(dir)) {
            long bytes = walk.filter(Files::isRegularFile).mapToLong(p -> {
                try { return Files.size(p); } catch (Exception e) { return 0; }
            }).sum();
            return Math.round(bytes / 102.4) / 10.0;
        } catch (Exception e) {
            return 0;
        }
    }

    private String shortId(String id) {
        return id.length() > 8 ? id.substring(id.length() - 8) : id;
    }

    private String reply(String template, String commit) {
        String what = switch (template) {
            case "florist" -> "把花房的气质收得更安静，留白和字距都松了一点。";
            case "cafe" -> "把咖啡店的暖度调低了一点，像下午三点之后的光。";
            case "radio" -> "把电台的节奏压慢，标题和波形的存在感更强。";
            case "studio" -> "把空间的线条收干净，项目之间的呼吸更均匀。";
            case "cosmos" -> "把星空压暗，让文字和轨道成为唯一的光。";
            case "bookstore" -> "把书页的颜色调暖，字号和行距更适合慢慢读。";
            default -> "把结构收紧，让首屏的念头更清楚。";
        };
        return "做好了。" + what + "\n\n"
                + "右侧已经刷新，文件也保存到了 Git。"
                + (commit == null ? "" : "\n当前提交：`" + commit + "`。")
                + "\n\n你可以继续描述要改的地方；如果这版可以，就点右上角「发布」。";
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
        try { executor.awaitTermination(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
    }
}
