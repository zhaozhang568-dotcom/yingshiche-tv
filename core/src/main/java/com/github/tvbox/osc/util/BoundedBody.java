package com.github.tvbox.osc.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import okhttp3.MediaType;
import okhttp3.ResponseBody;

/**
 * 网络正文限长读取：源站返回超大正文时在读入内存前截断报错，
 * 避免 32 位盒子被一份几百 MB 的响应撑爆堆。超限抛 IOException，
 * 各调用方原有的异常处理（当作拉取失败）直接生效。
 */
public final class BoundedBody {
    /** 文本正文上限：配置/直播表/分类 JSON 再大也远小于此。 */
    public static final int MAX_TEXT_BYTES = 24 * 1024 * 1024;
    /** 二进制正文上限：字幕/弹幕/JS buffer 用。 */
    public static final int MAX_BYTES = 32 * 1024 * 1024;

    private BoundedBody() {}

    public static String string(ResponseBody body) throws IOException {
        return string(body, MAX_TEXT_BYTES);
    }

    public static String string(ResponseBody body, int maxBytes) throws IOException {
        if (body == null) return "";
        Charset charset = StandardCharsets.UTF_8;
        MediaType type = body.contentType();
        if (type != null) {
            Charset declared = type.charset(StandardCharsets.UTF_8);
            if (declared != null) charset = declared;
        }
        return new String(bytes(body, maxBytes), charset);
    }

    public static byte[] bytes(ResponseBody body) throws IOException {
        return bytes(body, MAX_BYTES);
    }

    public static byte[] bytes(ResponseBody body, int maxBytes) throws IOException {
        if (body == null) return new byte[0];
        long declared = body.contentLength();
        if (declared > maxBytes) throw new IOException("响应正文过大: " + declared);
        return read(body.byteStream(), maxBytes);
    }

    /** 流式限长读：读满上限再多读 1 字节确认是否超限，超限抛错不返回半截。 */
    public static byte[] read(InputStream input, int maxBytes) throws IOException {
        if (input == null) return new byte[0];
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 64 * 1024));
        byte[] buffer = new byte[16 * 1024];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) throw new IOException("数据过大，超过上限 " + maxBytes);
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }
}
