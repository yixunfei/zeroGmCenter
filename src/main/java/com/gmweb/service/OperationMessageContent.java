package com.gmweb.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Renders a bounded message as plain text for the existing game adapter content field. */
final class OperationMessageContent {
  static final String BLOCKS = "contentBlocks";
  private static final Set<String> TYPES = Set.of("HEADING", "PARAGRAPH", "BULLET");

  private OperationMessageContent() {}

  static String render(Map<String, Object> request) {
    Object plain = request.get("content");
    if (plain != null && (!(plain instanceof String text) || !text.isBlank()))
      throw new IllegalArgumentException("请选择纯文本或结构化正文");
    if (!(request.get(BLOCKS) instanceof List<?> blocks) || blocks.isEmpty() || blocks.size() > 20)
      throw new IllegalArgumentException("结构化正文需要 1 到 20 个段落");
    List<String> rendered = new ArrayList<>();
    int length = 0;
    for (Object entry : blocks) {
      if (!(entry instanceof Map<?, ?> block) || !block.keySet().equals(Set.of("type", "text"))
          || !(block.get("type") instanceof String type) || !TYPES.contains(type)
          || !(block.get("text") instanceof String value) || value.length() > 4000)
        throw new IllegalArgumentException("结构化正文段落无效");
      String text = value.replace("\r\n", "\n").replace('\r', '\n').strip();
      if (text.isEmpty() || (!"PARAGRAPH".equals(type) && text.contains("\n"))
          || text.codePoints().anyMatch(point -> Character.isISOControl(point) && point != '\n' && point != '\t'))
        throw new IllegalArgumentException("请填写有效的结构化正文段落");
      String line = "BULLET".equals(type) ? "• " + text : text;
      length += line.length() + (rendered.isEmpty() ? 0 : 2);
      if (length > 4000) throw new IllegalArgumentException("正文最多 4000 个字符");
      rendered.add(line);
    }
    return String.join("\n\n", rendered);
  }
}
