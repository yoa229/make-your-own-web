package com.loom.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loom.agent.model.Attachment;
import com.loom.agent.model.AttachmentFile;
import com.loom.agent.repository.AttachmentMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.IdGen;
import com.loom.common.util.ImageTypes;
import com.loom.common.util.Timestamps;
import com.loom.common.workspace.WorkspaceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 会话图片（附件）的上传、读取与绑定。
 *
 * <h3>校验只在<b>一处</b>，且判的是文件本身</h3>
 * <ol>
 *   <li><b>大小</b>：单张 ≤ {@value #MAX_BYTES} 字节（8 MB）。厂商的上限是单图 32 MiB、
 *       请求体 48 MiB；我们收得比它紧，理由见 {@link #MAX_BYTES}；</li>
 *   <li><b>格式</b>：按<b>文件头魔数</b>判断（{@link ImageTypes}），只放行 JPEG/PNG/GIF/WebP。
 *       扩展名与客户端声明的 content-type <b>一概不作数</b> —— 把一段文本改名成
 *       {@code .png} 必须被拒；</li>
 *   <li><b>数量</b>：一条消息最多 {@value #MAX_PER_MESSAGE} 张。
 *       上传时按"这个会话还攒着多少张没发的"判，发送时再按 id 个数判一次。</li>
 * </ol>
 *
 * <h3>文件落在哪、为什么不落 public/</h3>
 * {@code {dataRoot}/uploads/{sessionId}/{uuid}.{ext}}，路径相对 {@code dataRoot} 入库。
 * 它<b>不是</b>站点内容：放 {@code public/} 会被发布到公网、还会被 AI 当成站点文件改写。
 * 读它只有一条路 —— {@code GET /api/attachments/{id}}，每次校验会话归属；
 * 这个目录<b>绝不</b>映射成静态资源目录（那样权限就没人管了）。
 *
 * <h3>文件名不参与路径</h3>
 * 磁盘名是 {@code uuid + 服务器判定的扩展名}，用户给的 {@code filename} 只存进库里做展示。
 * 直接把用户文件名拼进路径是路径穿越最经典的入口（{@code ../../.secret-key}）。
 */
@Service
public class AttachmentService {

    private static final Logger log = LoggerFactory.getLogger(AttachmentService.class);

    /**
     * 单张图片的上限：<b>8 MB</b>。
     *
     * <p>厂商给的数是"单图 32 MiB / 请求体 48 MiB"，我们收得更紧，因为：
     * base64 会把字节数放大 4/3，8 MB 的图进请求体就是 10.7 MB ——
     * 一条消息 4 张也才 42.7 MB，仍在 48 MiB 之内；而按厂商的 32 MiB 收，
     * <b>两张</b>就会把整个请求体撑爆，错误发生在模型调用那一步，
     * 用户看到的是一句跟"上传"毫无关系的失败。
     * 另外每张图的 token 上限是 1024（大图会被自动缩到约 1300×1300），
     * 所以更大的原图<b>换不来更多信息</b>，只会更难传。
     */
    public static final long MAX_BYTES = 8L * 1024 * 1024;

    /**
     * 一条消息最多几张图。
     *
     * <p>4 张是"够用"和"不烧钱"之间的一条线：每张图最多 1024 token，
     * 4 张就是 4096 —— 已经顶得上一段很长的提示词了。再多的参考图，
     * 收益远小于它挤掉的上下文。
     */
    public static final int MAX_PER_MESSAGE = 4;

    private final AttachmentMapper attachments;
    private final WorkspaceStore workspace;

    public AttachmentService(AttachmentMapper attachments, WorkspaceStore workspace) {
        this.attachments = attachments;
        this.workspace = workspace;
    }

    // ------------------------------------------------------------ 上传

    /**
     * 收下一张图：校验 → 落盘 → 入库（{@code message_id} 留空 = 还没发出去）。
     *
     * @param sessionId 会话 id（调用方已校验过归属，这里只负责这个会话自己那点事）
     * @param file      上传的文件
     * @throws BizException {@link ErrorCode#ATTACHMENT_INVALID} 空文件 / 太大 / 格式不认识 / 攒太多
     */
    @Transactional
    public Attachment upload(String sessionId, MultipartFile file) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new BizException(ErrorCode.SESSION_NOT_FOUND);
        }
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.ATTACHMENT_INVALID, "请选择要上传的图片");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new BizException(ErrorCode.ATTACHMENT_INVALID,
                    "这张图 " + humanSize(file.getSize()) + "，超过单张 " + humanSize(MAX_BYTES)
                            + " 的上限。可以压缩一下再传。");
        }
        // 先按"还没发出去的数量"卡一道：否则用户能一口气传 200 张，
        // 既占磁盘，也让"每条消息最多 4 张"失去意义（那 200 张会一直挂在会话上）
        long pending = countPending(sessionId);
        if (pending >= MAX_PER_MESSAGE) {
            throw new BizException(ErrorCode.ATTACHMENT_INVALID,
                    "一个会话里最多同时挂 " + MAX_PER_MESSAGE + " 张待发送的图片"
                            + "（现在已经有 " + pending + " 张）。先发出去，或者删掉几张再传。");
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BizException(ErrorCode.ATTACHMENT_INVALID, "读取上传内容失败：" + e.getMessage());
        }

        // ★ 唯一的格式判据：文件头魔数。扩展名 / content-type 都不作数
        ImageTypes.Detected detected = ImageTypes.detect(head(bytes));
        if (detected == null) {
            throw new BizException(ErrorCode.ATTACHMENT_INVALID,
                    "这个文件不是图片（按文件内容判断，改扩展名不算）。"
                            + "支持 " + ImageTypes.supportedLabel() + "。");
        }

        String id = IdGen.of("att");
        String diskName = id + "." + detected.extension();
        Path target = workspace.uploadSessionDir(sessionId).resolve(diskName);
        try {
            Files.write(target, bytes);
        } catch (IOException e) {
            throw new IllegalStateException("保存图片失败：" + e.getMessage(), e);
        }

        Attachment attachment = new Attachment();
        attachment.setId(id);
        attachment.setSessionId(sessionId);
        attachment.setMessageId(null);
        attachment.setFilename(displayName(file.getOriginalFilename()));
        attachment.setMime(detected.mime());
        attachment.setBytes(bytes.length);
        attachment.setPath(workspace.relativeToDataRoot(target));
        attachment.setCreatedAt(Timestamps.now());
        attachments.insert(attachment);
        log.info("[agent] 会话 {} 收下图片 {}（{}，{}，{}）",
                sessionId, attachment.getId(), attachment.getFilename(),
                attachment.getMime(), humanSize(attachment.getBytes()));
        return attachment;
    }

    // ------------------------------------------------------------ 查询 / 鉴权

    /** 按 id 取一张图；不存在就 404 */
    public Attachment require(String attachmentId) {
        Attachment attachment = attachmentId == null || attachmentId.isBlank()
                ? null : attachments.selectById(attachmentId);
        if (attachment == null) {
            throw new BizException(ErrorCode.ATTACHMENT_NOT_FOUND);
        }
        return attachment;
    }

    /** 某个会话有哪些还没发出去的图片（前端刷新后可以据此恢复待发列表） */
    public List<Attachment> pending(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return attachments.selectList(new LambdaQueryWrapper<Attachment>()
                .eq(Attachment::getSessionId, sessionId)
                .isNull(Attachment::getMessageId)
                .orderByAsc(Attachment::getCreatedAt)
                .orderByAsc(Attachment::getId));
    }

    /** 某条消息带了哪些图（按上传顺序） */
    public List<Attachment> ofMessage(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return List.of();
        }
        return attachments.selectList(new LambdaQueryWrapper<Attachment>()
                .eq(Attachment::getMessageId, messageId)
                .orderByAsc(Attachment::getCreatedAt)
                .orderByAsc(Attachment::getId));
    }

    /**
     * 一次取出多条消息的图片，按消息分组（会话历史用，一次查询而不是 N 次）。
     *
     * <p>返回的 Map 里<b>没有</b>的键表示那条消息没有图（绝大多数情况）。
     */
    public java.util.Map<String, List<Attachment>> byMessage(List<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return java.util.Map.of();
        }
        List<Attachment> rows = attachments.selectList(new LambdaQueryWrapper<Attachment>()
                .in(Attachment::getMessageId, messageIds)
                .orderByAsc(Attachment::getCreatedAt)
                .orderByAsc(Attachment::getId));
        java.util.Map<String, List<Attachment>> grouped = new java.util.LinkedHashMap<>();
        for (Attachment row : rows) {
            grouped.computeIfAbsent(row.getMessageId(), key -> new ArrayList<>()).add(row);
        }
        return grouped;
    }

    /** 磁盘上的真实路径（过 uploads 越界校验） */
    public Path fileOf(Attachment attachment) {
        return workspace.uploadFile(attachment.getPath());
    }

    /** 读出文件内容（{@code GET /api/attachments/{id}} 用） */
    public byte[] bytesOf(Attachment attachment) {
        try {
            return Files.readAllBytes(fileOf(attachment));
        } catch (IOException e) {
            // 库里有行、盘上没文件：这是数据不一致，不是"图片不存在"
            throw new IllegalStateException("读取附件失败：" + attachment.getId(), e);
        }
    }

    /** 把库里的行变成适配器能用的句柄（路径已解析好） */
    public List<AttachmentFile> filesOf(List<Attachment> rows) {
        List<AttachmentFile> files = new ArrayList<>();
        for (Attachment row : rows) {
            files.add(new AttachmentFile(row.getId(), row.getFilename(), row.getMime(),
                    row.getBytes(), fileOf(row)));
        }
        return files;
    }

    // ------------------------------------------------------------ 发送时绑定

    /**
     * 发送前校验一批附件 id：<b>都属于这个会话、都还没绑到别的消息</b>，且不超过上限。
     *
     * <p>三条都必须查，缺一条就有真实后果：
     * <ul>
     *   <li>不属于本会话 → 别人会话里的图片能被拿去问模型（越权读图）；</li>
     *   <li>已经绑过消息 → 同一张图能被二次发送，额度和上下文都白烧一遍；</li>
     *   <li>超过 4 张 → 直接把上游的上限和我们的提示词预算一起撑爆。</li>
     * </ul>
     *
     * @return 按<b>请求给的顺序</b>排列的附件行（用户传图的先后就是他要表达的顺序）
     * @throws BizException {@link ErrorCode#ATTACHMENT_INVALID} 不合法 / 太多，
     *                      {@link ErrorCode#ATTACHMENT_NOT_FOUND} 某个 id 不存在
     */
    public List<Attachment> requireBindable(String sessionId, List<String> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return List.of();
        }
        // 去重后再数：同一个 id 传两遍不该算两张
        Set<String> ids = new LinkedHashSet<>();
        for (String id : attachmentIds) {
            if (id != null && !id.isBlank()) {
                ids.add(id.trim());
            }
        }
        if (ids.isEmpty()) {
            return List.of();
        }
        if (ids.size() > MAX_PER_MESSAGE) {
            throw new BizException(ErrorCode.ATTACHMENT_INVALID,
                    "一条消息最多带 " + MAX_PER_MESSAGE + " 张图片，这次给了 " + ids.size() + " 张。");
        }
        List<Attachment> rows = attachments.selectBatchIds(ids);
        if (rows.size() != ids.size()) {
            // 不区分"不存在"与"不是你的"：两种情况都不该让这张图发出去
            throw new BizException(ErrorCode.ATTACHMENT_NOT_FOUND);
        }
        List<Attachment> ordered = new ArrayList<>();
        for (String id : ids) {
            Attachment row = rows.stream()
                    .filter(item -> item.getId().equals(id))
                    .findFirst()
                    .orElseThrow(() -> new BizException(ErrorCode.ATTACHMENT_NOT_FOUND));
            if (!sessionId.equals(row.getSessionId())) {
                // 别人的会话里的图：口径与"不存在"一致，不暴露"这个 id 是存在的"
                throw new BizException(ErrorCode.ATTACHMENT_NOT_FOUND);
            }
            if (!row.isPending()) {
                throw new BizException(ErrorCode.ATTACHMENT_INVALID,
                        "图片「" + row.getFilename() + "」已经发过了，不能再发一次。");
            }
            ordered.add(row);
        }
        return ordered;
    }

    /**
     * 把这些图绑到刚落库的那条用户消息上。
     *
     * <p>逐行 {@code updateById} 而不是一条批量 UPDATE：附件行有自己的字段策略
     * （{@code messageId} 是 {@code ALWAYS}，为了能写回 NULL），批量的 {@code set} 会绕过它。
     * 数量本来就只有几张，这点开销无所谓。
     */
    public void bindToMessage(String messageId, List<Attachment> rows) {
        if (messageId == null || messageId.isBlank() || rows == null || rows.isEmpty()) {
            return;
        }
        for (Attachment row : rows) {
            row.setMessageId(messageId);
            attachments.updateById(row);
        }
    }

    /** 这个会话里还没发出去的图片有几张 */
    public long countPending(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0L;
        }
        Long count = attachments.selectCount(new LambdaQueryWrapper<Attachment>()
                .eq(Attachment::getSessionId, sessionId)
                .isNull(Attachment::getMessageId));
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------ 辅助

    /** 只取前 {@link ImageTypes#HEAD_BYTES} 个字节去判格式（不把 8 MB 全交给判定函数） */
    private static byte[] head(byte[] bytes) {
        int length = Math.min(bytes.length, ImageTypes.HEAD_BYTES);
        byte[] head = new byte[length];
        System.arraycopy(bytes, 0, head, 0, length);
        return head;
    }

    /**
     * 用户原始文件名的展示版本：去路径、去控制字符、截断。
     *
     * <p>它<b>只</b>进库做展示，永远不参与磁盘路径 —— 见类注释。
     * 这里仍然要洗一遍：有人会把 {@code ../../../etc/passwd} 当文件名传上来，
     * 哪怕只是显示在界面上也不该原样出现。
     */
    private static String displayName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "image";
        }
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.isEmpty()) {
            return "image";
        }
        return name.length() <= 120 ? name : name.substring(0, 120);
    }

    static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        return String.format(Locale.ROOT, "%.1f MB", kb / 1024.0);
    }
}
