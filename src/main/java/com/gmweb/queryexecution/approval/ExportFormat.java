package com.gmweb.queryexecution.approval;

/**
 * 导出格式及可执行性事实（R5 §3.1 F-7/F-9）。
 *
 * <p>可执行性绑定 writer 能力：CSV 与 JSON writer 均已落地，故两者可执行；任何未知或
 * 尚未实现 writer 的格式仍不可执行，受理判定 REJECT、执行侧格式门 fail-closed，不存在
 * "先批准后跑别的格式"的空洞。新增格式时先扩展本枚举并保持可执行性显式。
 */
public enum ExportFormat {
  CSV(true),
  JSON(true);

  private final boolean executable;

  ExportFormat(boolean executable) {
    this.executable = executable;
  }

  /** 格式当前是否具备执行能力（writer 已落地）。 */
  public boolean executable() {
    return executable;
  }

  /**
   * 只读能力解析：NULL 或未知值返回 null，仅表示“无法给出能力注解”。调用方不得据此判定
   * 存储列缺失——列存在性以原始字符串是否为 NULL 为准（R3 §1.1.2）；未知非 NULL 值必须
   * 原样保留，也不让能力映射抛出未受控异常。
   */
  public static ExportFormat parseOrNull(String value) {
    if (value == null) return null;
    try {
      return valueOf(value);
    } catch (IllegalArgumentException unknown) {
      return null;
    }
  }
}
