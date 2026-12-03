package com.loom.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.ChatMessage;
import com.loom.domain.ChatSession;
import com.loom.domain.Site;
import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.repo.ChatMessageRepository;
import com.loom.repo.ChatSessionRepository;
import com.loom.repo.SiteRepository;
import com.loom.repo.UserAccountRepository;
import com.loom.service.CatalogService;
import com.loom.service.GitService;
import com.loom.service.SiteGenerator;
import com.loom.service.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Component
public class SeedData implements CommandLineRunner {
    private static final Logger log = LoggerFactory.getLogger(SeedData.class);

    private final UserAccountRepository users;
    private final SiteRepository sites;
    private final ChatSessionRepository sessions;
    private final ChatMessageRepository messages;
    private final PasswordEncoder encoder;
    private final SiteGenerator generator;
    private final WorkspaceService workspace;
    private final GitService git;
    private final ObjectMapper objectMapper;

    public SeedData(
            UserAccountRepository users, SiteRepository sites,
            ChatSessionRepository sessions, ChatMessageRepository messages,
            PasswordEncoder encoder, SiteGenerator generator,
            WorkspaceService workspace, GitService git, ObjectMapper objectMapper
    ) {
        this.users = users;
        this.sites = sites;
        this.sessions = sessions;
        this.messages = messages;
        this.encoder = encoder;
        this.generator = generator;
        this.workspace = workspace;
        this.git = git;
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional
    public void run(String... args) throws Exception {
        if (users.count() > 0) {
            return;
        }
        log.info("Seeding Loom demo data");
        UserAccount lin = user("u_lin", "lin@loom.local", "林知夏", "zhixia", "林", UserAccount.Role.ADMIN);
        UserAccount zhou = user("u_zhou", "zhou@loom.local", "周野", "zhouye", "周", UserAccount.Role.USER);
        UserAccount chen = user("u_chen", "chen@loom.local", "陈屿", "chenyu", "陈", UserAccount.Role.USER);
        UserAccount amelie = user("u_amelie", "amelie@loom.local", "Amélie", "amelie", "A", UserAccount.Role.USER);
        UserAccount kai = user("u_kai", "kai@loom.local", "开开", "kaikai", "开", UserAccount.Role.USER);
        UserAccount kongshan = user("u_kongshan", "kongshan@loom.local", "空山", "kongshan", "空", UserAccount.Role.USER);
        users.saveAll(List.of(lin, zhou, chen, amelie, kai, kongshan));

        Site mori = site("site_mori", lin, "森野花房", "mori", "把山野的花，带回日常。",
                "一间只卖当季野花的小花房。安静、克制，有一点手作感。",
                "生活方式", "#3F5B45", "#F1EDE3", "florist", 8, 2841, 252);
        Site noise = site("site_noise", zhou, "NOISE 独立电台", "noise", "在噪声里，听见自己。",
                "一档不追热点的独立电台。把麦克风放在巷口、天台和末班车上。",
                "音乐文化", "#D9FF45", "#10110F", "radio", 12, 12840, 311);
        Site shanwu = site("site_shanwu", chen, "山雾咖啡", "shanwu", "一杯山雾，半日留白。",
                "一间把时间煮慢的咖啡店。靠窗的位置留给一个人来的人。",
                "咖啡与食物", "#B85C38", "#EFE6D6", "cafe", 19, 3910, 188);
        Site forma = site("site_forma", amelie, "Forma 空间事务所", "forma", "空间是光的容器。",
                "一个关注光、材料与日常动线的空间工作室。",
                "建筑空间", "#1F2A24", "#E6E2D8", "studio", 24, 1760, 344);
        Site night = site("site_nightflight", kai, "夜航星座馆", "nightflight", "为迷路的人，保存一整片星空。",
                "一座城市里的小型星空馆。关灯之后，只剩星光。",
                "数字艺术", "#C4B5FD", "#090A12", "cosmos", 31, 5210, 276);
        Site paper = site("site_paperplane", kongshan, "纸间书店", "paperplane", "书页之间，有一架纸飞机。",
                "一家不卖畅销榜的独立书店，留一块地方给慢慢读的人。",
                "阅读出版", "#D84A3A", "#F4EFE2", "bookstore", 36, 2280, 211);
        sites.saveAll(List.of(mori, noise, shanwu, forma, night, paper));

        for (Site site : List.of(mori, noise, shanwu, forma, night, paper)) {
            seedWorkspace(site);
        }

        ChatSession session = new ChatSession();
        session.setId("s_mori");
        session.setOwner(lin);
        session.setSite(mori);
        session.setTitle("森野花房 · 春季改版");
        session.setAgentId("claude");
        session.setModelId("claude-sonnet-4.5");
        session.setSystemPrompt(CatalogService.DEFAULT_SYSTEM_PROMPT);
        session.setStatus(ChatSession.SessionStatus.DONE);
        session.setTokens(18420);
        session.setContextUsed(38);
        session.setCreatedAt(Instant.now().minus(3, ChronoUnit.DAYS));
        session.setUpdatedAt(Instant.now().minus(2, ChronoUnit.HOURS));
        sessions.save(session);
        mori.setMainSessionId(session.getId());
        sites.save(mori);

        message(session, 1, "user", "我想把首屏换成一束正在打开的芍药，颜色不要太饱和。整体再安静一点，像早上还没开门的花房。", null);
        String events = objectMapper.writeValueAsString(List.of(
                new Dtos.ToolEventView("e1", "read", "读取现有页面", "index.html, styles.css", "done", 420),
                new Dtos.ToolEventView("e2", "write", "修改首屏", "styles.css +18 −6", "done", 680),
                new Dtos.ToolEventView("e3", "run", "构建预览", "vite build · 2.4s", "done", 2400),
                new Dtos.ToolEventView("e4", "check", "安全检查", "4 项通过", "done", 310)
        ));
        message(session, 2, "assistant",
                "我把主视觉换成了低饱和的芍药，留白多了一些，首屏文案也收短了。\n\n现在它更像早上还没开门的花房：光进来，花在暗处慢慢打开。你可以先在右侧预览，满意的话直接发布。",
                events);
        log.info("Seeded {} public sites and demo account {}", sites.count(), lin.getEmail());
    }

    private UserAccount user(String id, String email, String name, String handle, String initial, UserAccount.Role role) {
        UserAccount user = new UserAccount();
        user.setId(id);
        user.setEmail(email);
        user.setPasswordHash(encoder.encode("loom1234"));
        user.setName(name);
        user.setHandle(handle);
        user.setInitial(initial);
        user.setRole(role);
        user.setCreatedAt(Instant.now().minus(60, ChronoUnit.DAYS));
        return user;
    }

    private Site site(String id, UserAccount owner, String name, String slug, String tagline,
                      String description, String category, String accent, String surface,
                      String template, int daysAgo, long visits, int buildSeconds) {
        Site site = new Site();
        site.setId(id);
        site.setOwner(owner);
        site.setName(name);
        site.setSlug(slug);
        site.setTagline(tagline);
        site.setDescription(description);
        site.setCategory(category);
        site.setAccent(accent);
        site.setSurface(surface);
        site.setTemplate(template);
        site.setAgentId("dsh");
        site.setModelId("deepseek-v3.2");
        site.setStatus(Site.SiteStatus.RUNNING);
        site.setVisibility(Site.Visibility.PUBLIC);
        site.setCreatedAt(Instant.now().minus(daysAgo, ChronoUnit.DAYS));
        site.setUpdatedAt(Instant.now().minus(daysAgo / 2, ChronoUnit.DAYS));
        site.setPublishedAt(Instant.now().minus(daysAgo / 2, ChronoUnit.DAYS));
        site.setVisits(visits);
        site.setBuildSeconds(buildSeconds);
        site.setSizeKb(184 + daysAgo);
        return site;
    }

    private void seedWorkspace(Site site) {
        workspace.prepareSite(site.getId());
        generator.generate(site.getId(), new SiteGenerator.Content(
                site.getName(), site.getTagline(), site.getDescription(), site.getCategory(),
                site.getAccent(), site.getSurface(), site.getTemplate(), site.getOwner().getName()
        ), workspace);
        workspace.copyPublicToPreview(site.getId());
        try {
            git.ensureRepository(site.getId());
            git.commitAll(site.getId(), "Initial site · " + site.getName());
        } catch (Exception e) {
            log.warn("Git seed skipped for {}: {}", site.getId(), e.getMessage());
        }
    }

    private void message(ChatSession session, int seq, String role, String content, String events) {
        ChatMessage message = new ChatMessage();
        message.setId("m_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        message.setSession(session);
        message.setSeq(seq);
        message.setRole(role);
        message.setContent(content);
        message.setEventsJson(events);
        message.setCreatedAt(Instant.now().minus(2, ChronoUnit.HOURS).plusSeconds(seq * 30L));
        messages.save(message);
    }
}
