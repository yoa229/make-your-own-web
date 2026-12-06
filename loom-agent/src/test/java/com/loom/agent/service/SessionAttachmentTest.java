package com.loom.agent.service;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.model.Attachment;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.RunStatus;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.workspace.WorkspaceStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * {@code SessionService.beginRun} 带图那一半的契约。
 *
 * <p>三件事必须成立：
 * <ol>
 *   <li><b>模型不支持识图就当场拒</b>（{@code 40017}），不能静默把图丢掉 ——
 *       吞掉图片会让模型答非所问，而且界面上一句提示都没有；</li>
 *   <li>支持识图时，图片在<b>同一个事务</b>里绑到刚落库的那条用户消息上，
 *       并作为 {@code AttachmentFile} 句柄交给适配器；</li>
 *   <li><b>不带图的一轮行为完全不变</b>（回归保护：既有用例全靠它）。</li>
 * </ol>
 *
 * <p>模型用的是库里的真种子：{@code deepseek-flash} 是 {@code supports_vision=1}，
 * {@code deepseek-v4-pro} 是 {@code 0}（官方文档：Pro 未开放识图）。
 * 用假对象造一个"支持识图"的模型是测不出真问题的 —— 真正的依据是库里那一列。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class SessionAttachmentTest {

    private static final String OWNER = "u_vis_owner";

    /** 真 PNG 的文件头（后面补零凑长度；格式判定只看头） */
    private static final byte[] PNG_HEAD = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};

    @Autowired
    private SessionService sessions;

    @Autowired
    private AttachmentService attachments;

    @Autowired
    private WorkspaceStore workspace;

    private final List<String> createdSessionIds = new ArrayList<>();

    @AfterEach
    void cleanUp() throws IOException {
        // 库行由 @Transactional 回滚；磁盘上的图片要自己删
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

    @Test
    @DisplayName("★ 模型不支持识图（deepseek-v4-pro）+ 带图 → 40017，且不落用户消息")
    void rejectsImagesWhenModelHasNoVision() {
        ChatSession session = newSession("deepseek-v4-pro");
        Attachment image = upload(session, "参考图.png");

        BizException error = catchThrowableOfType(
                () -> sessions.beginRun(OWNER, session.getId(), "图里有什么",
                        List.of(image.getId())),
                BizException.class);

        assertThat(error).isNotNull();
        assertThat(error.errorCode()).isEqualTo(ErrorCode.MODEL_NO_VISION);
        assertThat(error.getMessage())
                .as("文案要把两条出路都说出来：换模型，或者去掉图片")
                .contains("「DeepSeek V4 Pro」")
                .contains("不支持识图")
                .contains("换一个支持识图的模型")
                .contains("去掉图片");
        assertThat(sessions.history(session.getId()))
                .as("拒绝了就不该留下半截消息")
                .isEmpty();
        assertThat(sessions.requireById(session.getId()).getStatus())
                .as("拒绝了就不该把会话卡在 RUNNING")
                .isEqualTo(RunStatus.IDLE);
        assertThat(attachments.pending(session.getId()))
                .as("图片还是'待发送'，用户去掉图之后还能接着用")
                .hasSize(1);
    }

    @Test
    @DisplayName("★ deepseek-flash（supports_vision=1）+ 带图 → 图片绑到那条用户消息上，句柄交给适配器")
    void bindsImagesForVisionModel() {
        ChatSession session = newSession("deepseek-flash");
        Attachment image = upload(session, "参考图.png");

        SessionService.BeginRun begin = sessions.beginRun(
                OWNER, session.getId(), "图里有什么", List.of(image.getId()));

        assertThat(begin.hasImages()).isTrue();
        assertThat(begin.images()).hasSize(1);
        assertThat(begin.images().get(0).mime()).isEqualTo("image/png");
        assertThat(begin.images().get(0).path()).exists();
        assertThat(begin.session().getStatus()).isEqualTo(RunStatus.RUNNING);

        List<ChatMessage> history = sessions.history(session.getId());
        assertThat(history).hasSize(1);
        assertThat(history.get(0).getRole()).isEqualTo(ChatMessage.ROLE_USER);
        assertThat(attachments.ofMessage(history.get(0).getId()))
                .as("图片必须绑在这一条用户消息上")
                .extracting(Attachment::getId)
                .containsExactly(image.getId());
        assertThat(attachments.pending(session.getId()))
                .as("绑过之后就不该还算作'待发送'")
                .isEmpty();
    }

    @Test
    @DisplayName("不带图的一轮：行为与加图片之前完全一致（消息照落、图片列表为空）")
    void plainRunIsUnchanged() {
        ChatSession session = newSession("deepseek-flash");

        SessionService.BeginRun begin = sessions.beginRun(
                OWNER, session.getId(), "你好", List.of());

        assertThat(begin.hasImages()).isFalse();
        assertThat(begin.session().getStatus()).isEqualTo(RunStatus.RUNNING);
        List<ChatMessage> history = sessions.history(session.getId());
        assertThat(history).hasSize(1);
        assertThat(history.get(0).getContent()).isEqualTo("你好");
        assertThat(attachments.ofMessage(history.get(0).getId())).isEmpty();
    }

    // ------------------------------------------------------------ 辅助

    private ChatSession newSession(String modelId) {
        ChatSession created = sessions.create("site_vis", OWNER, "识图会话",
                "api-direct", modelId, "");
        createdSessionIds.add(created.getId());
        return created;
    }

    /** 往这个会话里放一张真 PNG（只为了拿一个"未发送"的附件） */
    private Attachment upload(ChatSession session, String name) {
        MockMultipartFile file = new MockMultipartFile("file", name, "image/png", pngBytes());
        return attachments.upload(session.getId(), file);
    }

    private static byte[] pngBytes() {
        byte[] bytes = new byte[64];
        System.arraycopy(PNG_HEAD, 0, bytes, 0, PNG_HEAD.length);
        return bytes;
    }
}
