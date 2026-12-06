package com.loom.agent.controller;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.model.Attachment;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.service.AttachmentService;
import com.loom.agent.service.RunService;
import com.loom.agent.service.SessionService;
import com.loom.common.api.GlobalExceptionHandler;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 图片两个接口的 HTTP 契约：上传（{@code POST /api/sessions/{id}/attachments}）
 * 与读图（{@code GET /api/attachments/{id}}）。
 *
 * <p>真正的重点在<b>鉴权</b>上：读图不带信封、直接吐二进制，所以"别人的图"必须和
 * "不存在的图"给<b>同一个 404</b> —— 一旦两者可分，就等于给了一份"哪些附件 id 存在"
 * 的探测接口。这条只能靠真 Controller + 真 SessionService 验，假实现验不出来。
 *
 * <p>另一个重点是<b>历史消息里的图</b>：{@code GET /api/sessions/{id}} 只在
 * {@code role=user} 的消息上带附件。{@code assistant} 上的图一律不下发
 * （厂商对 assistant 带图直接 400，回灌历史时不能把它带回去）。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class AttachmentControllerTest {

    private static final String OWNER = "u_att_http_owner";
    private static final String OTHER = "u_att_http_other";

    /** 真 PNG 的文件头（后面补零凑长度） */
    private static final byte[] PNG_HEAD = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};

    @Autowired
    private SessionService sessions;

    @Autowired
    private AttachmentService attachments;



    @Autowired
    private WorkspaceStore workspace;

    private MockMvc ownerMvc;
    private MockMvc otherMvc;
    private ChatSession session;
    private final List<String> createdSessionIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        ownerMvc = mvcFor(OWNER);
        otherMvc = mvcFor(OTHER);
        session = sessions.create("site_att_http", OWNER, "识图会话",
                "api-direct", "deepseek-flash", "");
        createdSessionIds.add(session.getId());
    }

    @AfterEach
    void cleanUp() throws IOException {
        for (String id : createdSessionIds) {
            Path dir = workspace.uploadsRoot().resolve(id);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (var walk = Files.walk(dir)) {
                for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
        createdSessionIds.clear();
    }

    // ------------------------------------------------------------ 上传

    @Test
    @DisplayName("上传合法 PNG：200 + {id, filename, mime, bytes, url}")
    void uploadsRealPng() throws Exception {
        ownerMvc.perform(multipart("/api/sessions/{id}/attachments", session.getId())
                        .file(pngFile("参考图.png")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(org.hamcrest.Matchers.startsWith("att_")))
                .andExpect(jsonPath("$.data.filename").value("参考图.png"))
                .andExpect(jsonPath("$.data.mime").value("image/png"))
                .andExpect(jsonPath("$.data.bytes").value(pngBytes().length))
                .andExpect(jsonPath("$.data.url")
                        .value(org.hamcrest.Matchers.matchesPattern("/api/attachments/att_[0-9a-f]+")));
    }

    @Test
    @DisplayName("★ 伪装成 .png 的文本被拒（40019）：判定按文件内容，不按文件名/mime")
    void rejectsTextPretendingToBePng() throws Exception {
        MockMultipartFile fake = new MockMultipartFile(
                "file", "cat.png", "image/png", "只是一段文字".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        ownerMvc.perform(multipart("/api/sessions/{id}/attachments", session.getId()).file(fake))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40019))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("不是图片")));
    }

    @Test
    @DisplayName("上传到别人的会话 → 404（与'会话不存在'同一个口径）")
    void uploadToSomeoneElsesSessionIs404() throws Exception {
        otherMvc.perform(multipart("/api/sessions/{id}/attachments", session.getId())
                        .file(pngFile("偷偷传.png")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40006));
    }

    // ------------------------------------------------------------ 读图

    @Test
    @DisplayName("★ 所有者能读：二进制 + 判定出来的 Content-Type + 长缓存头")
    void ownerCanReadImage() throws Exception {
        Attachment saved = uploadImage("参考图.png");

        byte[] body = ownerMvc.perform(get("/api/attachments/{id}", saved.getId()))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(header().string("Cache-Control",
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("private"),
                                org.hamcrest.Matchers.containsString("immutable"))))
                // 图片是二进制，不能被浏览器"猜"成别的类型
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andReturn().getResponse().getContentAsByteArray();

        assertThat(body)
                .as("读回来的必须是当初写进去的那几个字节")
                .isEqualTo(pngBytes());
    }

    @Test
    @DisplayName("★ 别人的图 → 404（与'不存在'同一个错误：不泄露任何存在性信息）")
    void othersCannotReadImage() throws Exception {
        Attachment saved = uploadImage("参考图.png");

        otherMvc.perform(get("/api/attachments/{id}", saved.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40018))
                .andExpect(jsonPath("$.message").value("图片不存在"));
    }

    @Test
    @DisplayName("不存在的图 → 404（同一个错误码）")
    void unknownImageIs404() throws Exception {
        ownerMvc.perform(get("/api/attachments/{id}", "att_000000000000"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40018));
    }

    // ------------------------------------------------------------ 历史回灌

    @Test
    @DisplayName("★ 会话详情：只有 user 消息带附件，assistant 上的图一律不下发")
    void sessionDetailOnlyShowsAttachmentsOnUserMessages() throws Exception {
        Attachment image = uploadImage("参考图.png");
        ChatMessage user = sessions.appendMessage(
                session.getId(), ChatMessage.ROLE_USER, "图里有什么", List.of());
        // 把它绑到 user 那条消息上（正常路径）
        attachments.bindToMessage(user.getId(),
                attachments.requireBindable(session.getId(), List.of(image.getId())));

        // 再造一条"带图的 assistant"（模拟脏数据 / 未来可能出现的误放）
        ChatMessage assistant = sessions.appendMessage(
                session.getId(), ChatMessage.ROLE_ASSISTANT, "我看到了一只猫", List.of());
        Attachment stray = attachments.upload(session.getId(), pngFile("stray.png"));
        attachments.bindToMessage(assistant.getId(), List.of(stray));

        ownerMvc.perform(get("/api/sessions/{id}", session.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages[0].role").value("user"))
                .andExpect(jsonPath("$.data.messages[0].attachments[0].id").value(image.getId()))
                .andExpect(jsonPath("$.data.messages[1].role").value("assistant"))
                .andExpect(jsonPath("$.data.messages[1].attachments.length()").value(0));
    }

    // ------------------------------------------------------------ 辅助

    private MockMvc mvcFor(String userId) {
        AuthService auth = mock(AuthService.class);
        when(auth.requireCurrent()).thenReturn(user(userId));
        RunService runs = mock(RunService.class);
        return MockMvcBuilders
                .standaloneSetup(
                        new SessionController(auth, sessions, runs, attachments),
                        new AttachmentController(auth, sessions, attachments))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static User user(String id) {
        User user = new User();
        user.setId(id);
        user.setEmail(id + "@loom.local");
        user.setNickname("测试用户");
        return user;
    }

    private Attachment uploadImage(String name) {
        return attachments.upload(session.getId(), pngFile(name));
    }

    private static MockMultipartFile pngFile(String name) {
        return new MockMultipartFile("file", name, "image/png", pngBytes());
    }

    private static byte[] pngBytes() {
        byte[] bytes = new byte[64];
        System.arraycopy(PNG_HEAD, 0, bytes, 0, PNG_HEAD.length);
        return bytes;
    }


}
