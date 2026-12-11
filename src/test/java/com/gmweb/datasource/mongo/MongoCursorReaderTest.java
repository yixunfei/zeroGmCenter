package com.gmweb.datasource.mongo;

import com.mongodb.client.MongoCursor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class MongoCursorReaderTest {
  @Test void closeInterruptsTheReadBeforeClosingTheCursor() throws Exception {
    @SuppressWarnings("unchecked")
    MongoCursor<Document> source = mock(MongoCursor.class);
    var reading = new CountDownLatch(1);
    var readStopped = new CountDownLatch(1);
    when(source.hasNext()).thenAnswer(invocation -> {
      reading.countDown();
      try {
        if (!readStopped.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Read was left waiting");
        return false;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Read interrupted", interrupted);
      }
    });
    var cursor = new MongoCursorReader(source);
    var worker = Executors.newSingleThreadExecutor();
    try {
      var failure = worker.submit(() -> {
        try {
          cursor.next();
          return null;
        } catch (IllegalStateException cancelled) {
          assertThat(Thread.currentThread().isInterrupted()).isFalse();
          return cancelled;
        }
      });
      assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
      cursor.close();
      assertThat(failure.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(InterruptedException.class);
      cursor.close();
      assertThat(cursor.next()).isNull();
      var order = inOrder(source);
      order.verify(source).hasNext();
      order.verify(source).close();
      verifyNoMoreInteractions(source);
    } finally {
      readStopped.countDown();
      worker.shutdownNow();
      cursor.close();
    }
  }
}
