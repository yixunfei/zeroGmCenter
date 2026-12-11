package com.gmweb.queryexecution;

import com.gmweb.datasource.DataContract.Field;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 单次导出的行写入器（JSON-WRITER-CONTRACT R3 D-5.1）。
 *
 * <p>CSV 与 JSON 各自实现行编码；预约、命名、原子发布与清理由
 * {@link AbstractArtifactWriter} 承担。行有两种入口：{@link #row(List)} 为按首批
 * fields 顺序排列的单元格（CSV 文本语义），{@link #row(Map)} 为保留原始类型的键值行
 * （JSON 语义）。Runner 按任务冻结格式选择其一，另一种入口由实现显式拒绝，避免格式
 * 语义被静默混用。
 */
public interface ExportWriter extends AutoCloseable {
  /**
   * 声明并复核本批字段：首批建立 schema（CSV 写表头、JSON 写根起始），后续批次校验
   * 字段漂移。CSV 保持既有行为，不因漂移失败。
   */
  void batch(List<Field> fields) throws IOException;

  /** 按 schema 顺序排列的单元格（CSV）。 */
  void row(List<?> cells) throws IOException;

  /** 保留原始类型的键值行；缺键按 null 处理（JSON）。 */
  void row(Map<String, Object> values) throws IOException;

  /** 已实际写入暂存文件的累计字节数。 */
  long bytes();

  /** 收尾并原子发布，返回最终产物键。 */
  String publish() throws IOException;

  @Override
  void close() throws IOException;
}
