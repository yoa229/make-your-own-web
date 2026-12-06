package com.loom.agent.model;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * 一张已经落盘、可以送去模型（或交给 harness）的图片。
 *
 * <p>它是 {@link Attachment}（库里的一行）与"请求里怎么表达"之间的<b>唯一</b>桥梁：
 * 适配器拿到这个对象，想要 base64 就 {@link #base64()}，想要本地路径就 {@link #path()}。
 * 于是协议编码（{@code image_url} / {@code image} 块）完全留在两个客户端里，
 * 适配器不需要知道 base64 是怎么来的、也不需要注入任何服务。
 *
 * <p><b>为什么不直接把 {@code byte[]} 传下去</b>：一次最多 4 张、每张最多 8 MB，
 * 4 张就是 32 MB 常驻内存；而 base64 还要再涨 33%。真正需要明文的只有
 * "拼请求体"那一刻，所以这里拿着<b>路径</b>，按需读取。
 *
 * <p>{@link #filename} 是给模型看的原始文件名（可选信息），
 * <b>不参与任何路径拼接</b> —— 真正的磁盘位置由 {@link #path} 决定。
 *
 * @param id       附件 id（{@code att_...}），前端用它显示图片
 * @param filename 用户上传时的文件名，只做展示
 * @param mime     服务器按文件头判出来的 MIME（{@code image/png} 等）
 * @param bytes    字节数
 * @param path     磁盘上的真实路径（已经过 uploads 目录越界校验）
 */
public record AttachmentFile(String id, String filename, String mime, long bytes, Path path) {

    /**
     * 读全文并 base64 编码（不带 {@code data:} 前缀）。
     *
     * <p>失败时抛 {@link UncheckedIOException}：附件在"上传成功"之后又不见了，
     * 这是磁盘层面的异常状态，不该被悄悄当成"没有图片"继续跑 —— 那样用户会收到
     * 一段完全没看图就写出来的回复，而且没有任何报错。
     */
    public String base64() {
        try {
            return Base64.getEncoder().encodeToString(Files.readAllBytes(path));
        } catch (IOException e) {
            throw new UncheckedIOException("读取附件失败：" + path.getFileName(), e);
        }
    }

    /** OpenAI 的 {@code image_url.url} 形态：{@code data:image/png;base64,...} */
    public String dataUrl() {
        return "data:" + mime + ";base64," + base64();
    }
}
