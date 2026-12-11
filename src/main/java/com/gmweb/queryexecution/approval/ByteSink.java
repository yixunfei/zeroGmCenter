package com.gmweb.queryexecution.approval;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 规范字节汇（R5 §3.2）。只追加、不回读；长度前缀为十进制 ASCII 后跟 ':'，
 * 元素计数为十进制 ASCII。不提供会泄露内容的 toString/日志输出。
 *
 * <p>本类包内可见：协议细节是编码器内部实现，外部只消费
 * {@link ApprovalFingerprintCalculator} 的哈希结果。
 */
final class ByteSink {

  private byte[] buffer = new byte[256];
  private int length;

  void tag(byte tag) {
    ensure(1);
    buffer[length++] = tag;
  }

  /** 十进制字节长度前缀 + ':' 边界（长度为 UTF-8 字节数）。 */
  void length(int byteCount) {
    appendAscii(Integer.toString(byteCount));
    ensure(1);
    buffer[length++] = ':';
  }

  void field(String name) {
    byte[] bytes = ApprovalCanonicalEncoder.strictUtf8(name);
    appendAscii("f");
    appendAscii(Integer.toString(bytes.length));
    ensure(1);
    buffer[length++] = ':';
    append(bytes);
  }

  void beginRecord(int fieldCount) {
    tag(ApprovalCanonicalEncoder.TAG_MAP); // 结构化 record 复用 map 语法
    appendAscii(Integer.toString(fieldCount));
    ensure(1);
    buffer[length++] = ':';
  }

  void beginList(int size) {
    tag(ApprovalCanonicalEncoder.TAG_LIST);
    appendAscii(Integer.toString(size));
    ensure(1);
    buffer[length++] = ':';
  }

  void beginMap(int size) {
    tag(ApprovalCanonicalEncoder.TAG_MAP);
    appendAscii(Integer.toString(size));
    ensure(1);
    buffer[length++] = ':';
  }

  void raw(byte[] bytes) {
    append(bytes);
  }

  byte[] toBytes() {
    return Arrays.copyOf(buffer, length);
  }

  private void appendAscii(String text) {
    append(text.getBytes(StandardCharsets.US_ASCII));
  }

  private void append(byte[] bytes) {
    ensure(bytes.length);
    System.arraycopy(bytes, 0, buffer, length, bytes.length);
    length += bytes.length;
  }

  private void ensure(int extra) {
    if (length + extra > buffer.length) buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, length + extra));
  }
}
