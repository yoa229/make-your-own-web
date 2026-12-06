package com.loom.agent.service;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.model.Attachment;
import com.loom.agent.model.AttachmentFile;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.workspace.WorkspaceStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 上传 / 读图 / 绑定三个动作的契约测试（真实 Spring + 真 MySQL {@code loom_test}）。
 *
 * <p>这里最要紧的断言全是<b>反例</b>：
 * <ul>
 *   <li>改名成 {@code .png} 的文本必须被拒（按文件头判，不按扩展名）；</li>
 *   <li>超过 8 MB 必须被拒；</li>
 *   <li>一个会话攒到第 5 张待发图片必须被拒；</li>
 *   <li>别的会话的图片、已经发过的图片、超过 4 个 id 都必须被拒。</li>
 * </ul>
 * 正例（合法 PNG 传上去成功）只说明"能跑"，反例才说明"跑不歪"。
 *
 * <p><b>落盘文件要自己清</b>：{@code @Transactional} 只回滚数据库，
 * 回滚不了 {@code uploads/} 下的二进制文件。所以 {@link #cleanUp()} 会把本用例
 * 造出来的会话目录整个删掉（账号/会话的库行由事务回滚负责）。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class AttachmentServiceTest {

    private static final String OWNER = "u_att_owner";

    /** 一张真 PNG 的文件头（后面补零凑长度；格式判定只看文件头） */
    private static final byte[] PNG_HEAD = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};

    @Autowired
    private AttachmentService attachments;

    @Autowired
    private SessionService sessions;

    @Autowired
    private WorkspaceStore workspace;

    private final List<String> createdSessionIds = new ArrayList<>();
    private ChatSession session;
    private ChatSession otherSession;

    @BeforeEach
    void setUp() {
        session = newSession(OWNER, "识图会话");
        otherSession = newSession(OWNER, "另一个会话");
    }

    @AfterEach
    void cleanUp() throws IOException {
        // 库行由 @Transactional 回滚；磁盘上的图片得自己删（回滚不覆盖文件系统）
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
    @DisplayName("合法 PNG 上传成功：mime 按文件头判定、路径在 uploads 下、还没绑定消息")
    void uploadsRealPng() {
        Attachment saved = attachments.upload(session.getId(), png("参考图.png", 2_048));

        assertThat(saved.getId()).startsWith("att_");
        assertThat(saved.getMime()).isEqualTo("image/png");
        assertThat(saved.getBytes()).isEqualTo(pngBytes(2_048).length);
        assertThat(saved.getFilename()).isEqualTo("参考图.png");
        assertThat(saved.isPending()).as("刚上传的图片还没发出去").isTrue();
        assertThat(saved.getSessionId()).isEqualTo(session.getId());
        // ★ 路径必须落在 uploads/{sessionId}/ 下，而且扩展名是服务端判定的
        assertThat(saved.getPath())
                .startsWith("uploads/" + session.getId() + "/")
                .endsWith(".png");
        assertThat(attachments.fileOf(saved))
                .as("真实路径必须在 uploads 目录里（不是 public/，也不是站点目录）")
                .exists()
                .startsWith(workspace.uploadsRoot());
        assertThat(attachments.bytesOf(saved)).isEqualTo(pngBytes(2_048));
    }

    @Test
    @DisplayName("★ 伪装成 .png 的文本文件被拒：判定按文件头魔数，扩展名与 content-type 都不作数")
    void rejectsTextPretendingToBePng() {
        MockMultipartFile fake = new MockMultipartFile(
                "file", "cat.png", "image/png",
                "这根本不是图片，只是一段文字".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> attachments.upload(session.getId(), fake))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不是图片")
                .hasMessageContaining("JPEG、PNG、GIF、WebP")
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ATTACHMENT_INVALID));

        assertThat(attachments.pending(session.getId())).isEmpty();
        assertThat(attachments.countPending(session.getId())).isZero();
    }

    @Test
    @DisplayName("★ 超过 8 MB 被拒（我们自己的上限，比厂商的 32 MiB 保守）")
    void rejectsOversizedImage() {
        int size = (int) AttachmentService.MAX_BYTES + 1;
        MockMultipartFile huge = new MockMultipartFile(
                "file", "big.png", "image/png", pngBytes(size));

        assertThatThrownBy(() -> attachments.upload(session.getId(), huge))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("8.0 MB")
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ATTACHMENT_INVALID));

        assertThat(attachments.pending(session.getId())).isEmpty();
    }

    @Test
    @DisplayName("★ 超过 4 张待发图片被拒：会话里最多同时挂 4 张（每张最多 1024 token）")
    void rejectsMoreThanFourPendingImages() {
        for (int i = 0; i < AttachmentService.MAX_PER_MESSAGE; i++) {
            attachments.upload(session.getId(), png("图" + i + ".png", 256));
        }
        assertThat(attachments.countPending(session.getId())).isEqualTo(4);

        assertThatThrownBy(() -> attachments.upload(session.getId(), png("图5.png", 256)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最多同时挂 4 张")
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ATTACHMENT_INVALID));

        assertThat(attachments.countPending(session.getId())).isEqualTo(4);
    }

    @Test
    @DisplayName("空文件被拒（不做'空图'这种假兜底）")
    void rejectsEmptyFile() {
        MockMultipartFile empty = new MockMultipartFile("file", "empty.png", "image/png", new byte[0]);
        assertThatThrownBy(() -> attachments.upload(session.getId(), empty))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请选择要上传的图片");
    }

    // ------------------------------------------------------------ 发送前校验

    @Test
    @DisplayName("绑定：有效图片挂到消息上之后再拿它发送会被拒（同一张图不能发两次）")
    void bindsThenRejectsRebinding() {
        Attachment saved = attachments.upload(session.getId(), png("a.png", 128));
        List<Attachment> rows = attachments.requireBindable(session.getId(), List.of(saved.getId()));
        assertThat(rows).hasSize(1);

        ChatMessage message = sessions.appendMessage(
                session.getId(), ChatMessage.ROLE_USER, "看图", List.of());
        attachments.bindToMessage(message.getId(), rows);

        assertThat(attachments.ofMessage(message.getId()))
                .extracting(Attachment::getId).containsExactly(saved.getId());
        assertThat(attachments.pending(session.getId())).isEmpty();

        assertThatThrownBy(() ->
                attachments.requireBindable(session.getId(), List.of(saved.getId())))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已经发过了");
    }

    @Test
    @DisplayName("★ 别的会话的图片不能拿到这个会话里发（口径与'不存在'一致）")
    void rejectsAttachmentFromAnotherSession() {
        Attachment foreign = attachments.upload(otherSession.getId(), png("x.png", 64));

        assertThatThrownBy(() ->
                attachments.requireBindable(session.getId(), List.of(foreign.getId())))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ATTACHMENT_NOT_FOUND));
    }

    @Test
    @DisplayName("★ 一条消息最多 4 张：给 5 个 id 直接拒（不静默只取前 4 个）")
    void rejectsMoreThanFourIdsAtSendTime() {
        List<String> ids = new ArrayList<>();
        // 每张都上传到不同会话，绕开"待发 4 张"的上传侧限制，专门验发送侧的上限
        for (int i = 0; i < 5; i++) {
            ChatSession extra = newSession(OWNER, "会话" + i);
            ids.add(attachments.upload(extra.getId(), png("p" + i + ".png", 64)).getId());
        }

        assertThatThrownBy(() -> attachments.requireBindable(session.getId(), ids))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最多带 4 张")
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ATTACHMENT_INVALID));
    }

    @Test
    @DisplayName("不存在的附件 id → 404 口径（ATTACHMENT_NOT_FOUND，不暴露'存在但不是你的'）")
    void rejectsUnknownAttachmentId() {
        assertThatThrownBy(() ->
                attachments.requireBindable(session.getId(), List.of("att_doesnotexist")))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ATTACHMENT_NOT_FOUND));
    }

    @Test
    @DisplayName("filesOf 交给适配器的是'路径 + mime'句柄，base64 按需读（不带 data: 前缀）")
    void filesOfGivesPathHandleAndBase64() {
        Attachment saved = attachments.upload(session.getId(), png("b.png", 512));
        List<AttachmentFile> files = attachments.filesOf(attachments.pending(session.getId()));

        assertThat(files).hasSize(1);
        AttachmentFile file = files.get(0);
        assertThat(file.id()).isEqualTo(saved.getId());
        assertThat(file.mime()).isEqualTo("image/png");
        assertThat(file.path()).exists();
        // 裸 base64（OpenAI 的 data: 前缀由 dataUrl() 现拼，Anthropic 要的就是裸值）
        assertThat(file.base64()).doesNotStartWith("data:");
        assertThat(file.dataUrl()).startsWith("data:image/png;base64,");
        assertThat(file.base64()).isEqualTo(file.dataUrl().substring("data:image/png;base64,".length()));
    }

    // ------------------------------------------------------------ 辅助

    private ChatSession newSession(String ownerId, String title) {
        ChatSession created = sessions.create("site_att", ownerId, title,
                "api-direct", "deepseek-flash", "");
        createdSessionIds.add(created.getId());
        return created;
    }

    private static MockMultipartFile png(String name, int size) {
        return new MockMultipartFile("file", name, "image/png", pngBytes(size));
    }

    /** 文件头是真的 PNG 魔数，后面补零 —— 判定只看头，不需要真画一张图 */
    private static byte[] pngBytes(int size) {
        byte[] bytes = new byte[Math.max(size, PNG_HEAD.length)];
        System.arraycopy(PNG_HEAD, 0, bytes, 0, PNG_HEAD.length);
        return bytes;
    }
}
