package com.gmweb.queryexecution.approval;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * F-5 规范标量/容器值域（R5 §3.6）。封闭不可变值模型：只接受明确列出的
 * 精确类型，编码器按精确运行时类型派发，拒绝未知 Number 子类/任意对象
 * toString 生成身份（错误消息不含原始值）。
 *
 * <p>类型语义：整数用 long；小数用 {@link BigDecimal}（构造时按数值规范化：
 * 去除无意义标度，所有零统一为零——1.0 与 1.00 是同一规范值；与整数 1、
 * 字符串 "1" 仍由编码类型标签区分）；时间为 {@link Instant}（编码取 epochMilli，
 * 等价时刻稳定）；字符串严格 UTF-8；null 是显式值形态（判空过滤、无字段
 * 指标），与缺失必需结构不同；多重集为无序集合值（元素按规范字节排序、
 * 重复保留），语义由调用方显式声明，不凭容器实现猜测。
 *
 * <p>默认字符串表示（R5 §3.6 安全边界）：各值 record 的 toString 只输出
 * 受控类别标记，不输出值、规范字节或完整结构；类型化访问器不受影响。
 */
public sealed interface CanonicalValue {

  record OfInt(long value) implements CanonicalValue {
    @Override public String toString() { return "OfInt[protected]"; }
  }

  record OfDecimal(BigDecimal value) implements CanonicalValue {
    public OfDecimal {
      Objects.requireNonNull(value, "小数值缺失");
      // BigDecimal 本身不可变，但可被子类化（H07 AEF 同源问题）：以精确类型
      // 检查 + 深层重建取得所有权，拒绝未知可变子类进入编码身份
      if (value.getClass() != BigDecimal.class)
        throw new IllegalArgumentException("小数值必须是精确 BigDecimal，拒绝子类");
      value = canonicalDecimal(value);
    }

    @Override public String toString() { return "OfDecimal[protected]"; }

    /**
     * 规范化十进制值（R5 §3.6）：数值等价的小数消除无意义标度差异——
     * stripTrailingZeros 后同值同字节；所有零（0、0.0、0.00；BigDecimal 无
     * 负零符号）统一为标度 0 的零。保留 BigDecimal 类型与 'd' 编码标签。
     */
    static BigDecimal canonicalDecimal(BigDecimal value) {
      if (value.signum() == 0) return BigDecimal.ZERO;
      return value.stripTrailingZeros();
    }
  }

  record OfBool(boolean value) implements CanonicalValue {
    @Override public String toString() { return "OfBool[protected]"; }
  }

  record OfInstant(Instant value) implements CanonicalValue {
    public OfInstant {
      Objects.requireNonNull(value, "时间值缺失");
    }

    @Override public String toString() { return "OfInstant[protected]"; }
  }

  record OfString(String value) implements CanonicalValue {
    public OfString {
      Objects.requireNonNull(value, "字符串值缺失");
    }

    @Override public String toString() { return "OfString[protected]"; }
  }

  /** 显式 null 值（如判空过滤操作符的值形态）。 */
  record OfNull() implements CanonicalValue {
    @Override public String toString() { return "OfNull"; }
  }

  /**
   * 无序多重集值：元素按各自规范字节排序后编码，重复保留次数；
   * 构造时防御复制取得所有权，来源列表事后变化不影响本值。
   */
  record OfMultiset(List<CanonicalValue> elements) implements CanonicalValue {
    public OfMultiset {
      Objects.requireNonNull(elements, "多重集元素缺失");
      elements = List.copyOf(elements);
      for (CanonicalValue element : elements)
        Objects.requireNonNull(element, "多重集元素含 null：请用 OfNull 显式表达");
    }

    @Override public String toString() { return "OfMultiset[protected]"; }
  }
}
