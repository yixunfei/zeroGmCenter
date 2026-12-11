package com.gmweb.queryexecution;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.gmweb.datasource.DataContract.Field;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 受限 JSON 流式 writer（JSON-WRITER-CONTRACT R3）。
 *
 * <p>文档是 UTF-8、无 BOM 的顶层数组：根起始 {@code [}，首行前缀 {@code \n}、后续
 * {@code ,\n}，收尾 {@code \n]\n}；空结果恰为 {@code [\n]\n}（4 字节）。每行先在有界
 * buffer 内完整生成对象字节，再做含固定收尾的预算写前检查，因此任何行级失败都不会让
 * 半行进入暂存文件。值类型、时间语义与嵌套 Map 键规则严格按 R3 D-2/D-4/D-5 执行。
 */
final class ExportJsonWriter extends AbstractArtifactWriter {
  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .addModule(new JavaTimeModule())
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
          .enable(SerializationFeature.WRITE_DATES_WITH_ZONE_ID)
          .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
          .disable(JsonGenerator.Feature.QUOTE_NON_NUMERIC_NUMBERS)
          .build();
  private static final byte[] ROOT_START = {'['};
  private static final byte[] FIRST_PREFIX = {'\n'};
  private static final byte[] NEXT_PREFIX = {',', '\n'};
  private static final byte[] FOOTER = {'\n', ']', '\n'};
  /**
   * 行级预检允许的最大容器嵌套深度，含行对象本身。R4：Jackson 2.17.2 的序列化器以 Java 方法
   * 递归实现（{@code MapSerializer}/{@code CollectionSerializer}），其栈消耗依赖当前线程栈容量；
   * surefire fork（-Xss160k）实测总深度 191 抛 {@code StackOverflowError}、190 通过，且失败点
   * 在同栈不同 fork 间抖动。R3 的 256 上限在 160k 下会先耗尽 JVM 栈而非触发 {@code StreamConstraintsException}，
   * 而 Runner 只捕获 {@code Exception}。故上限收紧为 160：比实测失败边界 191 低 31 层，覆盖
   * Map/Collection 帧差异与栈抖动；显式迭代预检不依赖 JVM 栈，任何超过 160 层的值都在
   * 序列化/写行字节前以普通 {@code IllegalArgumentException} 失败闭合。合法导出嵌套远超真实场景需求。
   */
  private static final int MAX_CONTAINER_DEPTH = 160;

  private final long budget;
  private final int maxRowBytes;
  private List<String> schema;
  private Set<String> schemaNames;
  private long rows;

  ExportJsonWriter(
      Path directory, String base, long budget, long maxRowBytes, Runnable release)
      throws IOException {
    super(directory, base, release);
    this.budget = budget;
    this.maxRowBytes = (int) Math.min(maxRowBytes, Integer.MAX_VALUE - 8);
  }

  @Override
  public void batch(List<Field> fields) throws IOException {
    List<String> names = fields.stream().map(Field::name).toList();
    if (schema == null) {
      Set<String> unique = new HashSet<>();
      for (String name : names)
        if (!unique.add(name)) throw new IllegalArgumentException("导出列名重复，无法生成 JSON 对象");
      schema = names;
      schemaNames = unique;
      requireBudget(ROOT_START.length + FOOTER.length);
      writeBytes(ROOT_START);
      return;
    }
    if (!schema.equals(names))
      throw new IllegalStateException("导出字段结构在批次间发生变化，请重新创建导出");
  }

  @Override
  public void row(List<?> cells) {
    throw new UnsupportedOperationException("JSON writer 只接受键值行");
  }

  @Override
  public void row(Map<String, Object> values) throws IOException {
    if (schema == null) throw new IllegalStateException("导出 schema 尚未建立");
    for (String key : values.keySet())
      if (!schemaNames.contains(key))
        throw new IllegalStateException("导出行的字段与冻结 schema 不一致，请重新创建导出");
    Map<String, Object> object = new LinkedHashMap<>(schema.size() * 2);
    for (String name : schema) object.put(name, values.get(name));
    validate(object);
    byte[] body = serialize(object);
    byte[] prefix = rows == 0 ? FIRST_PREFIX : NEXT_PREFIX;
    requireBudget(prefix.length + body.length + FOOTER.length);
    writeBytes(prefix);
    writeBytes(body);
    rows++;
  }

  @Override
  public String publish() throws IOException {
    if (schema == null) {
      // 防御：未收到任何批次时仍产出合法空数组，而不是残缺的根结构。
      schema = List.of();
      schemaNames = Set.of();
      requireBudget(ROOT_START.length + FOOTER.length);
      writeBytes(ROOT_START);
    }
    requireBudget(FOOTER.length);
    writeBytes(FOOTER);
    return publishTo(".json");
  }

  private void requireBudget(long required) {
    if (bytes() + required > budget) throw new IllegalArgumentException("导出文件超过大小预算，请缩小范围");
  }

  private byte[] serialize(Map<String, Object> object) throws IOException {
    BoundedBuffer buffer = new BoundedBuffer(maxRowBytes);
    MAPPER.writeValue(buffer, object);
    return buffer.toByteArray();
  }

  /** R3 D-2.1/D-2.3/D-2.5/D-2.6：白名单之外的任何值都让整次导出失败。 */
  private static void validate(Object root) {
    // 显式工作栈的迭代 DFS：预检不再消耗 JVM 调用栈，任何合法线程栈容量下，环/超深/非法值
    // 都先到达普通 IllegalArgumentException 拒绝条件，再进入序列化。环检测只看当前 DFS 路径
    // 上的对象身份（IdentityHashMap）：兄弟位置重复出现的同一无环子对象仍被允许；深度对 Map
    // 与 Collection 一视同仁，每进入一层容器加一。帧分三类：待处理值（PENDING）、容器展开后
    // 的子值续迭代（RESUME）、路径出栈哨兵（EXIT）。
    Deque<Frame> work = new ArrayDeque<>();
    Map<Object, Boolean> path = new IdentityHashMap<>();
    work.push(Frame.pending(root, 1));
    while (!work.isEmpty()) {
      Frame frame = work.pop();
      switch (frame.kind()) {
        case EXIT -> path.remove(frame.owner());
        case RESUME -> {
          if (frame.children().hasNext()) {
            Object next = frame.children().next();
            work.push(frame); // 先压回续迭代帧，再压子值，保证子值在栈顶先处理（DFS）
            pushValue(work, next, frame.depth() + 1, path);
          } else {
            path.remove(frame.owner());
          }
        }
        case PENDING -> visit(frame.value(), frame.depth(), path, work);
      }
    }
  }

  /** 值入栈：容器留待 RESUME 展开，标量直接校验。深度/环检查统一在 PENDING 处理。 */
  private static void pushValue(
      Deque<Frame> work, Object value, int depth, Map<Object, Boolean> path) {
    if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
      work.push(Frame.pending(value, depth));
    } else {
      visit(value, depth, path, work);
    }
  }

  private static void visit(Object value, int depth, Map<Object, Boolean> path, Deque<Frame> work) {
    if (value == null
        || value instanceof String
        || value instanceof Character
        || value instanceof Boolean
        || value instanceof Byte
        || value instanceof Short
        || value instanceof Integer
        || value instanceof Long
        || value instanceof BigInteger
        || value instanceof BigDecimal
        || value instanceof Enum<?>
        || value instanceof Instant
        || value instanceof OffsetDateTime
        || value instanceof ZonedDateTime
        || value instanceof LocalDate
        || value instanceof LocalDateTime
        || value instanceof LocalTime) return;
    if (value instanceof Float number) {
      if (!Float.isFinite(number)) throw new IllegalArgumentException("导出数据包含非有限浮点数");
      return;
    }
    if (value instanceof Double number) {
      if (!Double.isFinite(number)) throw new IllegalArgumentException("导出数据包含非有限浮点数");
      return;
    }
    if (value instanceof Map<?, ?> map) {
      enterContainer(map, depth, path);
      Set<String> keys = new HashSet<>();
      List<Object> values = new java.util.ArrayList<>(map.size());
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String key))
          throw new IllegalArgumentException("导出对象的键必须为字符串");
        if (!keys.add(key)) throw new IllegalArgumentException("导出对象包含重复的字段名");
        values.add(entry.getValue());
      }
      work.push(Frame.exit(map));
      work.push(Frame.resume(map, depth, values.iterator()));
      return;
    }
    if (value instanceof Collection<?> items) {
      enterContainer(items, depth, path);
      Iterator<?> iterator = items.iterator();
      work.push(Frame.exit(items));
      work.push(Frame.resume(items, depth, iterator));
      return;
    }
    throw new IllegalArgumentException("导出数据包含不支持的值类型");
  }

  private static void enterContainer(Object container, int depth, Map<Object, Boolean> path) {
    // 环检查先于深度检查：自引用/环在深度 2 即按身份命中，不会先触深度上限而误报「嵌套」；
    // 无环超深值仍由深度上限拒绝。两者都是普通 IllegalArgumentException，顺序只影响消息。
    if (path.put(container, Boolean.TRUE) != null)
      throw new IllegalArgumentException("导出数据包含循环引用");
    if (depth > MAX_CONTAINER_DEPTH) {
      path.remove(container); // 保持路径不变量，尽管调用方随后即失败
      throw new IllegalArgumentException("导出数据嵌套层级超过上限");
    }
  }

  private enum FrameKind { PENDING, RESUME, EXIT }

  /**
   * 迭代 DFS 工作栈帧。{@code PENDING} 待校验值；{@code RESUME} 容器子值续迭代；
   * {@code EXIT} 路径出栈哨兵。{@code container()} 对三种帧都返回所属容器身份。
   */
  private record Frame(FrameKind kind, Object value, int depth, Object container, Iterator<?> children) {
    static Frame pending(Object value, int depth) {
      return new Frame(FrameKind.PENDING, value, depth, null, null);
    }

    static Frame resume(Object container, int depth, Iterator<?> children) {
      return new Frame(FrameKind.RESUME, null, depth, container, children);
    }

    static Frame exit(Object container) {
      return new Frame(FrameKind.EXIT, null, 0, container, null);
    }

    /** 三种帧的所属容器身份：EXIT/RESUME 用显式 container，PENDING 用 value。 */
    Object owner() {
      return container != null ? container : value;
    }
  }

  /** 有界行 buffer：超单行上限时在写文件前失败，避免无上限 byte[] 缓冲。 */
  private static final class BoundedBuffer extends ByteArrayOutputStream {
    private final int limit;

    BoundedBuffer(int limit) {
      super(Math.min(limit, 8192));
      this.limit = limit;
    }

    @Override
    public void write(int value) {
      ensure(1);
      super.write(value);
    }

    @Override
    public void write(byte[] data, int offset, int length) {
      ensure(length);
      super.write(data, offset, length);
    }

    private void ensure(int extra) {
      if (count + (long) extra > limit)
        throw new IllegalArgumentException("导出单行超过大小上限，请缩小查询范围");
    }
  }
}
