package com.gmweb.queryexecution;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * CSV/JSON writer 共享的产物生命周期（R3 D-5.2）：打开 {@code <base>.part}、累计写入
 * 字节、原子发布到指定后缀、未发布关闭时删除暂存文件，并且只释放一次创建时固定的
 * 预约量。行编码与预算检查留在各自 writer，本类不感知格式。
 */
abstract class AbstractArtifactWriter implements ExportWriter {
  private final Path directory;
  private final String base;
  private final Runnable release;
  private final OutputStream output;
  private long bytes;
  private boolean closed;
  private boolean published;

  AbstractArtifactWriter(Path directory, String base, Runnable release) throws IOException {
    this.directory = directory;
    this.base = base;
    this.release = release;
    this.output = Files.newOutputStream(part(), StandardOpenOption.CREATE_NEW);
  }

  protected final void writeBytes(byte[] data) throws IOException {
    output.write(data);
    bytes += data.length;
  }

  @Override
  public final long bytes() {
    return bytes;
  }

  /** 关闭输出流并原子移动到 {@code <base><suffix>}；失败时暂存文件留给 close 清理。 */
  protected final String publishTo(String suffix) throws IOException {
    output.close();
    Files.move(part(), directory.resolve(base + suffix), StandardCopyOption.ATOMIC_MOVE);
    published = true;
    return base + suffix;
  }

  /** 构造期失败（如 BOM 写入）：关闭并删除暂存文件；预约由创建方回退。 */
  protected final void abortConstruction() {
    try {
      output.close();
    } catch (IOException ignored) {
      /* Construction already failed; nothing else to report. */
    }
    try {
      Files.deleteIfExists(part());
    } catch (IOException ignored) {
      /* Orphan sweep retries. */
    }
  }

  private Path part() {
    return directory.resolve(base + ".part");
  }

  @Override
  public final void close() throws IOException {
    if (closed) return;
    closed = true;
    try {
      output.close();
    } finally {
      try {
        if (!published) Files.deleteIfExists(part());
      } finally {
        release.run();
      }
    }
  }
}
