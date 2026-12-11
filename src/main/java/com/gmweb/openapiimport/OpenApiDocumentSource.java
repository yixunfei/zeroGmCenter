package com.gmweb.openapiimport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 唯一输入读取边界：仅此处接收调用者提供的字节/流。
 * 流式读满 max+1 即拒绝，不继续无界读流；documentSha256 仅对完整读取的原始上传字节计算。
 */
public final class OpenApiDocumentSource {

    /** 已完整获得并验证的输入：原始字节（未剥 BOM）、内容字符（已剥 BOM）、摘要与大小。 */
    public record RawInput(byte[] rawBytes, char[] content, String documentSha256, int size) {
    }

    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private OpenApiDocumentSource() {
    }

    public static RawInput fromBytes(byte[] bytes, OpenApiParseLimits limits) {
        if (bytes == null) {
            throw new IllegalArgumentException("bytes must not be null");
        }
        if (bytes.length > limits.maxBytes()) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_INPUT_TOO_LARGE, null, null));
        }
        return finalizeInput(bytes, limits);
    }

    public static RawInput fromStream(InputStream in, OpenApiParseLimits limits) {
        if (in == null) {
            throw new IllegalArgumentException("input stream must not be null");
        }
        BoundedRead read = readBounded(in, limits.maxBytes());
        if (read.tooLarge) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_INPUT_TOO_LARGE, null, null));
        }
        return finalizeInput(read.bytes, limits);
    }

    private static RawInput finalizeInput(byte[] rawBytes, OpenApiParseLimits limits) {
        checkEncoding(rawBytes);
        int offset = utf8BomLength(rawBytes);
        int contentLength = rawBytes.length - offset;
        char[] content = decodeUtf8(rawBytes, offset, contentLength);
        return new RawInput(rawBytes, content, OpenApiDigests.sha256Hex(rawBytes), rawBytes.length);
    }

    /** 严格 UTF-8 解码；UTF-16/32 BOM 与无效字节序列一律拒绝。 */
    private static void checkEncoding(byte[] bytes) {
        if (hasUtf16Or32Bom(bytes)) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_ENCODING_UNSUPPORTED, 1, null));
        }
    }

    private static char[] decodeUtf8(byte[] bytes, int offset, int length) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            // 只取返回缓冲的有效字符范围：多字节解码后底层数组可能含未使用尾部，
            // 直接 array() 会把 NUL 尾巴传给下游读取器（CORE-UTF8-01）
            java.nio.CharBuffer decoded = decoder.decode(java.nio.ByteBuffer.wrap(bytes, offset, length));
            char[] content = new char[decoded.remaining()];
            decoded.get(content);
            return content;
        } catch (CharacterCodingException e) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_ENCODING_UNSUPPORTED, 1, null));
        }
    }

    private static int utf8BomLength(byte[] bytes) {
        if (bytes.length >= 3 && bytes[0] == UTF8_BOM[0] && bytes[1] == UTF8_BOM[1] && bytes[2] == UTF8_BOM[2]) {
            return 3;
        }
        return 0;
    }

    private static boolean hasUtf16Or32Bom(byte[] bytes) {
        int b0 = bytes.length > 0 ? (bytes[0] & 0xFF) : -1;
        int b1 = bytes.length > 1 ? (bytes[1] & 0xFF) : -1;
        int b2 = bytes.length > 2 ? (bytes[2] & 0xFF) : -1;
        int b3 = bytes.length > 3 ? (bytes[3] & 0xFF) : -1;
        if (b0 == 0xFE && b1 == 0xFF) {
            return true; // UTF-16BE
        }
        if (b0 == 0xFF && b1 == 0xFE) {
            return true; // UTF-16LE（含 FF FE 00 00 的 UTF-32LE 形态，一并拒绝）
        }
        if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) {
            return true; // UTF-32BE
        }
        return b0 == 0x00 && b1 == 0x00 && b2 == 0x00 && b3 == 0x00; // 无 BOM 的 UTF-32 形态
    }

    private static BoundedRead readBounded(InputStream in, int maxBytes) {
        int cap = maxBytes + 1;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.min(cap, 64 * 1024));
        byte[] chunk = new byte[8192];
        try {
            int total = 0;
            while (total < cap) {
                int wanted = Math.min(chunk.length, cap - total);
                int read = in.read(chunk, 0, wanted);
                if (read < 0) {
                    return new BoundedRead(buffer.toByteArray(), false);
                }
                buffer.write(chunk, 0, read);
                total += read;
            }
            return new BoundedRead(buffer.toByteArray(), true);
        } catch (IOException e) {
            // 读取失败不是文档格式问题：不带任何文档内容的常规包装异常。
            throw new UncheckedIOException("failed to read input stream", e);
        }
    }

    private record BoundedRead(byte[] bytes, boolean tooLarge) {
    }
}
