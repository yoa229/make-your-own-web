package com.loom.agent.controller;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.Attachment;
import com.loom.agent.model.ChatSession;
import com.loom.agent.service.AttachmentService;
import com.loom.agent.service.SessionService;
import com.loom.common.api.ApiResponse;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;

/**
 * 会话图片（附件）：上传 + 读图。
 *
 * <h3>两个接口的权限口径一致：<b>只有会话所有者</b></h3>
 * <ul>
 *   <li>上传：{@code POST /api/sessions/{id}/attachments} —— 先 {@code requireOwned}，
 *       别人的会话直接 404（不是 403：不区分"没有这个会话"和"不是你的"，
 *       区分了就等于告诉别人某个 id 是存在的）；</li>
 *   <li>读图：{@code GET /api/attachments/{id}} —— 先按 id 取行，再用行上的
 *       {@code session_id} 做同一套归属校验。图不存在与图是别人的，给<b>同一个</b> 404。</li>
 * </ul>
 *
 * <h3>为什么读图<b>不能</b>靠"把 uploads 目录挂成静态资源"</h3>
 * 静态目录没有权限概念：任何知道 URL 的人都能读别人的图。
 * 而图片是用户放进自己会话里的内容（可能是截图、可能是含隐私的照片），
 * 一旦变成公开可猜的地址，就等于把"私有上传"做成了"公开图床"。
 * 所以这里只有这一个读法，且每一次都过鉴权。
 *
 * <h3>缓存</h3>
 * 图片内容<b>永不改变</b>（id 是随机 uuid，同一 id 永远对应同一份字节），
 * 所以回 {@code Cache-Control: private, max-age=31536000, immutable}：
 * 浏览器把"刷新页面"和"翻历史消息"的重复请求全部吃掉，
 * 而 {@code private} 明确禁止任何共享缓存（CDN / 反向代理）留存它 ——
 * 那是只该待在本人浏览器里的东西。
 */
@RestController
@RequestMapping("/api")
public class AttachmentController {

    /**
     * 读图缓存：一年 + {@code immutable}。
     *
     * <p>为什么要这么长：图片内容不会变（要换图就是换一个 id），
     * 而铸造台的对话区一屏可能有十几张图，刷新一次就是十几个请求。
     * {@code immutable} 让浏览器连"带上 If-None-Match 问一句"都省了。
     */
    private static final CacheControl IMAGE_CACHE =
            CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable();

    private final AuthService authService;
    private final SessionService sessions;
    private final AttachmentService attachments;

    public AttachmentController(
            AuthService authService, SessionService sessions, AttachmentService attachments
    ) {
        this.authService = authService;
        this.sessions = sessions;
        this.attachments = attachments;
    }

    /**
     * 上传一张图片（{@code multipart/form-data}，字段名 {@code file}）。
     *
     * <p>响应里的 {@code id} 就是要交给 {@code POST /api/sessions/{id}/messages} 的
     * {@code attachmentIds}；{@code url} 是立刻能预览的读图地址。
     *
     * <p>校验（大小 / 真实格式 / 数量）全部在 {@link AttachmentService#upload} 里，
     * 这一层只负责鉴权：<b>格式判定不能放在 Controller</b>，否则下一个调用点
     * （比如后台批量导入）就会漏掉它。
     */
    @PostMapping(value = "/sessions/{id}/attachments",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<AgentDtos.AttachmentView> upload(
            @PathVariable String id,
            @RequestParam("file") MultipartFile file
    ) {
        User user = authService.requireCurrent();
        ChatSession session = sessions.requireOwned(user.getId(), id);
        Attachment saved = attachments.upload(session.getId(), file);
        return ApiResponse.ok(AgentDtos.AttachmentView.of(saved));
    }

    /**
     * 读一张图（二进制 + 正确的 Content-Type + 长缓存头）。
     *
     * <p>返回的是<b>裸字节</b>而不是信封：{@code <img src>} 和 {@code fetch().blob()}
     * 都只认二进制。错误仍然是 JSON 信封（由 {@code GlobalExceptionHandler} 统一收敛）。
     */
    @GetMapping("/attachments/{id}")
    public ResponseEntity<byte[]> read(@PathVariable String id) {
        User user = authService.requireCurrent();
        Attachment attachment = attachments.require(id);
        // ★ 图的"所有者"就是它那条会话的所有者。**别人的图与不存在的图给同一个错误码**
        //   （都是 40018 / 404）：如果这里让它落到 SESSION_NOT_FOUND(40006)，
        //   攻击者只要比一下 code 就能探出"这个附件 id 到底存不存在"——
        //   而附件 id 正是不该被探的东西。
        if (sessions.findOwned(user.getId(), attachment.getSessionId()).isEmpty()) {
            throw new BizException(ErrorCode.ATTACHMENT_NOT_FOUND);
        }
        return ResponseEntity.ok()
                // Content-Type 是上传时按文件头判出来的值，不是客户端声明的那个
                .contentType(MediaType.parseMediaType(attachment.getMime()))
                .cacheControl(IMAGE_CACHE)
                .header("X-Content-Type-Options", "nosniff")
                .body(attachments.bytesOf(attachment));
    }
}
