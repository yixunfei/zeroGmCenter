package com.gmweb.queryexecution;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.queryexecution.approval.ExportFormat;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Private filesystem artifacts; no public download URLs or user-supplied paths. */
@Component
public class ExportArtifacts {
  private static final List<String> ATTEMPT_SUFFIXES = List.of(".part", ".json.part", ".csv", ".json");

  private final Path root;
  private final long storageBudget;
  private final long jsonMaxRowBytes;
  private final SharedExportStorageBudget sharedBudget;
  private long reservations;
  // Test-only capture hook (H04-MYSQL-NUMERIC-READ / R2, E3-01): when set, Writer.row reports the
  // exact cells it was handed before encoding. Always null in production, so behaviour is
  // unchanged; package-private because only same-package integration tests inject it.
  private Consumer<List<?>> rowObserver;

  @Autowired
  public ExportArtifacts(
      @Value("${app.data-platform.export.directory:./data/dataset-exports}") String directory,
      @Value("${app.data-platform.export.storage-bytes:1000000000}") long storageBudget,
      @Value("${app.data-platform.export-json.max-row-bytes:1048576}") long jsonMaxRowBytes,
      ExecutionLimits limits,
      @Value("${app.data-platform.export.shared-budget:false}") boolean useSharedBudget)
      throws IOException {
    this.root =
        Files.createDirectories(Path.of(directory).toAbsolutePath().normalize()).toRealPath();
    this.storageBudget = storageBudget;
    this.jsonMaxRowBytes = jsonMaxRowBytes;
    // 启动期配置自检：至少容纳一个当前配置上限的产物；在途预算按任务冻结列单独预约。
    if (storageBudget < limits.bytes())
      throw new IllegalArgumentException("Export storage budget is smaller than one artifact");
    if (jsonMaxRowBytes < 1) throw new IllegalArgumentException("JSON row limit must be positive");
    this.sharedBudget = useSharedBudget ? new SharedExportStorageBudget(root, storageBudget) : null;
  }

  public ExportArtifacts(String directory, long storageBudget, long jsonMaxRowBytes, ExecutionLimits limits)
      throws IOException {
    this(directory, storageBudget, jsonMaxRowBytes, limits, false);
  }

  /** 程序化构造（测试/受控 worker）：JSON 单行上限使用 R3 D-4.2 的默认 1 MiB。 */
  public ExportArtifacts(String directory, long storageBudget, ExecutionLimits limits)
      throws IOException {
    this(directory, storageBudget, 1_048_576L, limits);
  }

  /**
   * 预约并按任务冻结字节预算创建 Writer（R5 §4.3/§4.3.1）。
   *
   * <p>{@code reservedBytes} 是调用方从任务行冻结列取得的字节预算，本实例把它固定为
   * reservedAmount：预约量、容量判断与释放量同源同值，创建失败只回退一次，后续配置变化
   * 不会改变已在途 Writer 的释放量。
   */
  public synchronized Writer create(long id, String token, long reservedBytes) throws IOException {
    return (Writer) create(id, token, reservedBytes, ExportFormat.CSV);
  }

  /** 格式感知创建入口（R3 D-5.2）：CSV 与 JSON 共用同一预约/命名/发布/清理机制。 */
  public synchronized ExportWriter create(
      long id, String token, long reservedBytes, ExportFormat format) throws IOException {
    if (format == null || !format.executable())
      throw new IllegalArgumentException("导出格式不具备执行能力");
    Runnable release = sharedBudget == null ? reserveLocal(reservedBytes) : sharedBudget.reserve(reservedBytes);
    String base = id + "-" + token;
    try {
      return switch (format) {
        case CSV -> new Writer(base, reservedBytes, release);
        case JSON -> new ExportJsonWriter(root, base, reservedBytes, jsonMaxRowBytes, release);
      };
    } catch (IOException | RuntimeException | Error failure) {
      release.run();
      throw failure;
    }
  }

  private Runnable reserveLocal(long reservedBytes) throws IOException {
    if (reservedBytes < 1) throw new IllegalArgumentException("导出预算无效");
    long used = 0;
    try (var files = Files.list(root)) {
      for (Path file : files.filter(Files::isRegularFile).toList()) used += Files.size(file);
    }
    if (used + reservations + reservedBytes > storageBudget
        || Files.getFileStore(root).getUsableSpace() < reservedBytes)
      throw new IllegalStateException("导出存储空间不足，请清理已过期文件或扩容");
    reservations += reservedBytes;
    return () -> releaseReservation(reservedBytes);
  }

  /** 同包测试读取的预约账本视图；生产写入只经 {@link #create} 与 {@link #close()}。 */
  synchronized long reservedBytes() {
    return sharedBudget == null ? reservations : sharedBudget.localReservedBytes();
  }

  public InputStream open(String key) throws IOException {
    return Files.newInputStream(path(key));
  }

  /** Test-only: install/remove the Writer.row capture sink; null restores production behaviour. */
  void rowObserver(Consumer<List<?>> observer) {
    this.rowObserver = observer;
  }

  public void delete(String key) throws IOException {
    if (key != null) Files.deleteIfExists(path(key));
  }

  void reclaimAbandonedAttempts(long id, String token, String referencedKey, Runnable renewLease)
      throws IOException {
    String prefix = id + "-";
    String current = prefix + token;
    Set<String> abandoned = new HashSet<>();
    try (var files = Files.newDirectoryStream(root, prefix + "*")) {
      for (Path file : files) {
        String key = file.getFileName().toString();
        if (valid(key) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
          String base = key.substring(0, key.indexOf('.'));
          if (!base.equals(current)) abandoned.add(base);
        }
      }
    }
    if (abandoned.isEmpty()) return;

    // The lease renewal fences the captured paths against a later claim.
    renewLease.run();
    for (String base : abandoned) {
      // Delete staged names first, then cover an atomic rename by the old writer.
      for (String suffix : ATTEMPT_SUFFIXES) {
        String key = base + suffix;
        if (!key.equals(referencedKey)) delete(key);
      }
    }
  }

  public List<String> staleFiles(Instant before) throws IOException {
    try (var files = Files.list(root)) {
      return files
          .filter(Files::isRegularFile)
          .filter(
              file -> {
                try {
                  return Files.getLastModifiedTime(file).toInstant().isBefore(before);
                } catch (IOException e) {
                  return false;
                }
              })
          .map(file -> file.getFileName().toString())
          .filter(this::valid)
          .toList();
    }
  }

  private boolean valid(String key) {
    return key.matches("[0-9]+-[a-f0-9-]{36}\\.(csv|json|json\\.part|part)");
  }

  private Path path(String key) {
    if (key == null || !valid(key)) throw new IllegalArgumentException("无效导出文件标识");
    return root.resolve(key);
  }

  private synchronized void releaseReservation(long amount) {
    reservations -= amount;
  }

  /** CSV writer：BOM + 表头 + CRLF 行；字节与预算语义保持既有实现不变。 */
  public final class Writer extends AbstractArtifactWriter {
    private final long frozenAmount;
    private List<String> fields;
    private boolean headerWritten;

    private Writer(String base, long reservedAmount, Runnable release) throws IOException {
      super(root, base, release);
      this.frozenAmount = reservedAmount;
      try {
        write("\ufeff");
      } catch (IOException failure) {
        abortConstruction();
        throw failure;
      }
    }

    @Override
    public void batch(List<Field> fields) throws IOException {
      if (headerWritten) return;
      headerWritten = true;
      this.fields = fields.stream().map(Field::name).toList();
      row(this.fields);
    }

    public void row(List<?> cells) throws IOException {
      Consumer<List<?>> observer = ExportArtifacts.this.rowObserver; // test-only; null in production
      if (observer != null) observer.accept(cells);
      StringJoiner row = new StringJoiner(",", "", "\r\n");
      for (Object value : cells) row.add(csv(value));
      write(row.toString());
    }

    @Override
    public void row(Map<String, Object> values) {
      throw new UnsupportedOperationException("CSV writer 只接受按列顺序的单元格");
    }

    private void write(String text) throws IOException {
      byte[] data = text.getBytes(StandardCharsets.UTF_8);
      // 写前按本 Writer 的冻结字节预算校验累计产物字节（含 BOM/表头/转义/公式前缀）。
      if (bytes() + data.length > frozenAmount)
        throw new IllegalArgumentException("导出文件超过大小预算，请缩小范围");
      writeBytes(data);
    }

    public String publish() throws IOException {
      return publishTo(".csv");
    }
  }

  static String csv(Object value) {
    String text = value == null ? "" : String.valueOf(value);
    String significant = text.stripLeading();
    if (!significant.isEmpty() && "=+-@".indexOf(significant.charAt(0)) >= 0
        || text.startsWith("\t")
        || text.startsWith("\r")
        || text.startsWith("\n")) text = "'" + text;
    return "\"" + text.replace("\"", "\"\"") + "\"";
  }
}
