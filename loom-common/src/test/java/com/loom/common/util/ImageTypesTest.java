package com.loom.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 图片格式识别：<b>只按文件头魔数</b>。
 *
 * <p>这一层的价值全在"不信客户端"上，所以用例的重点是<b>反面</b>：
 * 扩展名对、content-type 对、内容不对的文件必须被拒。
 * 一旦这里放行，"把一段文本改名成 .png"就能一路走到 base64、走到模型请求里，
 * 花真钱让模型读一段垃圾。
 */
class ImageTypesTest {

    /** 一张 1×1 PNG 的前若干字节（够判断，不需要整张图） */
    private static final byte[] PNG_HEAD = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};

    private static final byte[] JPEG_HEAD = {
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 'J', 'F', 'I', 'F', 0x00, 0x01};

    @Test
    @DisplayName("PNG / JPEG / GIF / WebP 四种认得出，扩展名也一并给出")
    void detectsSupportedFormats() {
        assertThat(ImageTypes.detect(PNG_HEAD)).isEqualTo(new ImageTypes.Detected("image/png", "png"));
        assertThat(ImageTypes.detect(JPEG_HEAD)).isEqualTo(new ImageTypes.Detected("image/jpeg", "jpg"));

        // GIF87a / GIF89a 两种都算（第 5 个字节 7 或 9）
        assertThat(ImageTypes.detect(ascii("GIF87a..."))).isEqualTo(new ImageTypes.Detected("image/gif", "gif"));
        assertThat(ImageTypes.detect(ascii("GIF89a..."))).isEqualTo(new ImageTypes.Detected("image/gif", "gif"));

        // WebP：RIFF + 4 字节长度 + "WEBP"
        byte[] webp = new byte[] {
                'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'W', 'E', 'B', 'P'};
        assertThat(ImageTypes.detect(webp)).isEqualTo(new ImageTypes.Detected("image/webp", "webp"));
    }

    @Test
    @DisplayName("★ 伪装成图的文本被拒：判定只看文件内容，不看扩展名/声明类型")
    void rejectsTextThatPretendsToBeAnImage() {
        assertThat(ImageTypes.detect(ascii("这不是图片，只是一段文字"))).isNull();
        assertThat(ImageTypes.detect(ascii("<html><body>hi"))).isNull();
        assertThat(ImageTypes.detect(ascii("<?xml version=\"1.0\"?><svg"))).isNull();
        assertThat(ImageTypes.detect(ascii("PK\u0003\u0004 zip"))).isNull();
    }

    @Test
    @DisplayName("★ 只有 RIFF 不算 WebP：WAV / AVI 也是 RIFF 容器")
    void riffWithoutWebpIsNotAnImage() {
        byte[] wav = new byte[] {'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'W', 'A', 'V', 'E'};
        assertThat(ImageTypes.detect(wav)).isNull();
        byte[] avi = new byte[] {'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'A', 'V', 'I', ' '};
        assertThat(ImageTypes.detect(avi)).isNull();
    }

    @Test
    @DisplayName("字节太少（连魔数都不完整）时判不出来，不猜")
    void tooShortHeadIsRejected() {
        assertThat(ImageTypes.detect(null)).isNull();
        assertThat(ImageTypes.detect(new byte[0])).isNull();
        assertThat(ImageTypes.detect(new byte[] {(byte) 0xFF, (byte) 0xD8})).isNull();
        // PNG 只给 4 个字节：前 4 个已经对上了，但后面那段防传输损坏的没看到 —— 仍然不算
        assertThat(ImageTypes.detect(new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47})).isNull();
    }

    @Test
    @DisplayName("isSupportedMime 只认那四种（大小写无关），给用户看的文案只有一份")
    void supportedMimeAndLabel() {
        assertThat(ImageTypes.isSupportedMime("image/png")).isTrue();
        assertThat(ImageTypes.isSupportedMime("IMAGE/WEBP")).isTrue();
        assertThat(ImageTypes.isSupportedMime("image/svg+xml")).isFalse();
        assertThat(ImageTypes.isSupportedMime("text/plain")).isFalse();
        assertThat(ImageTypes.isSupportedMime(null)).isFalse();

        assertThat(ImageTypes.supportedLabel()).isEqualTo("JPEG、PNG、GIF、WebP");
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
