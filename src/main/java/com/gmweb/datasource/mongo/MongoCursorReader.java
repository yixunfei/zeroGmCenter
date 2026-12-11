package com.gmweb.datasource.mongo;

import com.mongodb.client.MongoCursor;
import org.bson.Document;

/** Interrupts the current read before letting the driver release its native cursor. */
final class MongoCursorReader implements AutoCloseable {
  private final MongoCursor<Document> cursor;
  private final Object readerState = new Object();
  private Thread reader;
  private boolean interruptedForClose;
  private boolean closed;

  MongoCursorReader(MongoCursor<Document> cursor) {
    this.cursor = cursor;
  }

  synchronized Document next() {
    synchronized (readerState) {
      if (closed) return null;
      reader = Thread.currentThread();
    }
    try {
      return cursor.hasNext() ? cursor.next() : null;
    } finally {
      synchronized (readerState) {
        // Clear our cancel signal before returning the thread to its caller.
        if (interruptedForClose) Thread.interrupted();
        reader = null;
      }
    }
  }

  @Override public void close() {
    synchronized (readerState) {
      if (closed) return;
      closed = true;
      if (reader != null && !reader.isInterrupted()) {
        interruptedForClose = true;
        reader.interrupt();
      }
    }
    synchronized (this) {
      cursor.close();
    }
  }
}
