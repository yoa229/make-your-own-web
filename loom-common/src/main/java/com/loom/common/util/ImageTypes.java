package com.loom.common.util;

/**
 * 图片格式识别：<b>只按文件头的魔数（magic number）判断</b>。
 *
 * <h3>为什么不能信扩展名和 content-type</h3>
 * 这两样都是<b>客户端说了算</b>的：
 * <ul>
 *   <li>{@code curl -F "file=@notes.txt;filename=cat.png"} —— 扩展名与 content-type 一起改掉了；</li>
 *   <li>浏览器上传时给的 {@code Content-Type} 也只是{@code File.type}，它来自扩展名猜测。</li>
 * </ul>
 * 把一段文本（或一个 zip、一个 HTML）改名成 {@code .png} 就"通过校验"，
 * 后面还会被 base64 塞进模型请求 —— 那是在花真金白银请模型读垃圾。
 * 厂商那边也是<b>按内容判断</b>的（见 DeepSeek 图像理解文档："格式由文件实际内容判断，
 * 而非文件名或声明的 MIME 类型"），所以这里必须与它对齐：判不出来就当场拒绝，
 * 不要先用扩展名放行、再让上游回一个 400。
 *
 * <h3>认哪几种</h3>
 * 只有上游认的四种（JPEG / PNG / GIF / WebP）。<b>刻意不认</b> BMP、TIFF、HEIC、SVG：
 * <ul>
 *   <li>SVG 根本不是位图，它是一段可执行得起来的 XML；</li>
 *   <li>其余几种上游不接受，放行只会换来一次必然失败的调用。</li>
 * </ul>
 *
 * <h3>魔数表</h3>
 * <pre>
 *   JPEG  FF D8 FF                          （SOI + 第一个段标记）
 *   PNG   89 50 4E 47 0D 0A 1A 0A           （"\\x89PNG\\r\\n\\x1a\\n"，8 字节，含防传输损坏）
 *   GIF   47 49 46 38 (37|39) 61            （"GIF87a" / "GIF89a"）
 *   WebP  52 49 46 46 xx xx xx xx 57 45 42 50  （"RIFF" + 4 字节长度 + "WEBP"）
 * </pre>
 * 其中 WebP 的判断<b>必须</b>看到偏移 8 处的 {@code WEBP}：只认 {@code RIFF} 会把
 * WAV、AVI、以及任何 RIFF 容器都当成 WebP。
 */
public final class ImageTypes {

    /** 判一种格式最多要看多少字节（WebP 需要看到第 12 个字节） */
    public static final int HEAD_BYTES = 12;

    private ImageTypes() {
    }

    /**
     * 一种被支持的图片格式。
     *
     * @param mime      标准 MIME，例如 {@code image/png} —— <b>这是判定结果，不是输入</b>
     * @param extension 落盘用的扩展名（不含点），例如 {@code png}
     */
    public record Detected(String mime, String extension) {
    }

    /**
     * 读文件头判格式。
     *
     * @param head 文件开头的若干字节（建议 {@link #HEAD_BYTES}；多了不影响，少了可能判不出）
     * @return 认出来的格式；<b>不认识时为 {@code null}</b>（调用方负责拒绝，不要自己编一个默认值）
     */
    public static Detected detect(byte[] head) {
        if (head == null || head.length < 3) {
            return null;
        }
        if (startsWith(head, 0xFF, 0xD8, 0xFF)) {
            return new Detected("image/jpeg", "jpg");
        }
        if (head.length >= 8 && startsWith(head, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) {
            return new Detected("image/png", "png");
        }
        // "GIF87a" / "GIF89a"：前 4 字节 GIF8，第 5 字节 7 或 9，第 6 字节 'a'
        if (head.length >= 6 && startsWith(head, 0x47, 0x49, 0x46, 0x38)
                && (head[4] == 0x37 || head[4] == 0x39) && head[5] == 0x61) {
            return new Detected("image/gif", "gif");
        }
        if (head.length >= 12 && startsWith(head, 0x52, 0x49, 0x46, 0x46)
                && matchesAt(head, 8, 0x57, 0x45, 0x42, 0x50)) {
            return new Detected("image/webp", "webp");
        }
        return null;
    }

    /** 这个 MIME 是不是我们放行的四种之一（读老数据时用得上） */
    public static boolean isSupportedMime(String mime) {
        if (mime == null) {
            return false;
        }
        return switch (mime.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "image/jpeg", "image/png", "image/gif", "image/webp" -> true;
            default -> false;
        };
    }

    /** 给用户看的一句"支持哪些格式"，前后端文案共用一份 */
    public static String supportedLabel() {
        return "JPEG、PNG、GIF、WebP";
    }

    private static boolean startsWith(byte[] data, int... prefix) {
        return matchesAt(data, 0, prefix);
    }

    /** {@code data} 从 {@code offset} 开始是不是 {@code prefix}（越界一律不算） */
    private static boolean matchesAt(byte[] data, int offset, int... prefix) {
        if (data.length < offset + prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((data[offset + i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }
}
