package com.loom.agent.model;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.loom.common.repository.Identifiable;
import com.loom.common.repository.InstantTypeHandler;
import com.loom.common.util.Timestamps;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 一张随消息发出去的图片（会话附件）。落地在 {@code attachments} 表。
 *
 * <h3>为什么是一张表，而不是 {@code messages.attachments} 这个 JSON 列</h3>
 * 三个理由，都来自"图片比消息<b>先</b>存在"这件事：
 * <ol>
 *   <li><b>上传早于消息</b>：{@code POST /api/sessions/{id}/attachments} 先把文件落盘、
 *       返回 id，用户可能删掉、可能一直不发。这一刻<b>没有 message 行可以挂</b> ——
 *       {@link #messageId} 就是为这个中间态留的（{@code NULL} = 还没发出去）。
 *       一个 JSON 列只能表达"已经发出去的消息带了哪些图"，
 *       表达不了"这个会话还攒着几张没发的图"，那"超过 4 张要报错"就无处判断；</li>
 *   <li><b>读图要单独鉴权</b>：{@code GET /api/attachments/{id}} 得先按 id 找到这一行、
 *       再按 {@link #sessionId} 找到会话、最后比 {@code owner_id}。
 *       存在 JSON 列里就得把整张 {@code messages} 表扫一遍才能定位；</li>
 *   <li><b>assistant 绝不能带图</b>：厂商对 {@code assistant} 消息里的图片直接回 400。
 *       列在这里是"图片挂在 user 消息上"，回灌历史时按 {@code role} 一过滤就干净了。</li>
 * </ol>
 *
 * <h3>文件在哪</h3>
 * {@link #path} 是<b>相对 {@code dataRoot} 的路径</b>（{@code uploads/{sessionId}/{uuid}.png}），
 * 不是绝对路径 —— 换机器、改 {@code data-dir} 之后老记录还指得对。
 * 真正的读取一律过 {@code WorkspaceStore.uploadFile(...)}，它保证解析结果落在 uploads 里。
 *
 * <p><b>uploads 不是静态资源目录</b>：它既不是站点内容（不该被发布出去），
 * 也不能绕过权限 —— 唯一的读法是走接口，那里每次校验归属。
 *
 * <h3>三个"类型"字段都是判定结果，不是客户端说了算的</h3>
 * {@link #mime} 与 {@link #filename} 里落的是<b>服务器按文件头判出来的</b>格式
 * （见 {@code ImageTypes}），扩展名也由判定结果决定。用户原始文件名只做展示，
 * 永远不会参与磁盘路径的拼接 —— 那正是路径穿越最常见的入口。
 */
@Data
@NoArgsConstructor
@TableName(value = "attachments", autoResultMap = true)
public class Attachment implements Identifiable {

    @TableId(type = IdType.INPUT)
    private String id;

    private String sessionId;

    /**
     * 挂在哪条消息上；{@code NULL} = <b>已上传、还没发出去</b>。
     *
     * <p>它能被写回 {@code NULL}（{@link FieldStrategy#ALWAYS}）：发送失败回滚时，
     * 图片要回到"未发送"状态，否则它就永远绑在一条不存在的消息上，谁也再用不了。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String messageId;

    /** 用户上传时的文件名，<b>只用于展示</b>（不参与任何路径拼接） */
    private String filename;

    /** 判定出来的 MIME（{@code image/png} 等），不是客户端声明的那个 */
    private String mime;

    /** 文件真实字节数 */
    private long bytes;

    /** 相对 {@code dataRoot} 的路径，形如 {@code uploads/{sessionId}/{uuid}.png} */
    private String path;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();

    /** 还没绑定到消息（= 用户传了但还没点发送） */
    public boolean isPending() {
        return messageId == null || messageId.isBlank();
    }
}
