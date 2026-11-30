package app.penpot.exporter.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 20, unit = TimeUnit.SECONDS)
class KyleExportJobQueueTest {

  private static final Duration WAIT = Duration.ofSeconds(5);
  private static final byte[] BYTES = {1, 2, 3};

  private ExportJobQueue queue;
  private final CountDownLatch release = new CountDownLatch(1);

  @AfterEach
  void tearDown() {
    release.countDown();
    if (queue != null) {
      queue.close();
    }
  }

  private static ExportRequest req(String id) {
    return new ExportRequest(id, ExportFormat.PNG);
  }

  private static void waitUntil(java.util.function.BooleanSupplier cond) throws Exception {
    long end = System.nanoTime() + WAIT.toNanos();
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > end) {
        throw new AssertionError("condition not reached in time");
      }
      Thread.sleep(5);
    }
  }

  @Test
  void jobRunsAndSucceeds() throws Exception {
    queue = new ExportJobQueue(r -> BYTES, 1, 0, Duration.ofSeconds(5));
    ExportJob job = queue.submit(req("f1"));
    assertTrue(job.awaitCompletion(WAIT));
    assertEquals(JobStatus.SUCCEEDED, job.getStatus());
    assertArrayEquals(BYTES, job.getResult());
    assertEquals(1, job.getAttempts());
  }

  @Test
  void concurrencyLimitIsRespected() throws Exception {
    AtomicInteger running = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    CountDownLatch started = new CountDownLatch(2);
    queue = new ExportJobQueue(r -> {
      peak.accumulateAndGet(running.incrementAndGet(), Math::max);
      started.countDown();
      release.await();
      running.decrementAndGet();
      return BYTES;
    }, 2, 0, Duration.ofSeconds(10));
    for (int i = 0; i < 5; i++) {
      queue.submit(req("f" + i));
    }
    assertTrue(started.await(5, TimeUnit.SECONDS));
    Thread.sleep(200);
    assertEquals(2, queue.runningCount());
    assertEquals(3, queue.pendingCount());
    assertEquals(2, peak.get());
  }

  @Test
  void queuedJobStartsWhenSlotFrees() throws Exception {
    queue = new ExportJobQueue(r -> {
      if (r.fileId().equals("first")) {
        release.await();
      }
      return BYTES;
    }, 1, 0, Duration.ofSeconds(10));
    ExportJob first = queue.submit(req("first"));
    ExportJob second = queue.submit(req("second"));
    waitUntil(() -> first.getStatus() == JobStatus.RUNNING);
    assertEquals(JobStatus.PENDING, second.getStatus());
    release.countDown();
    assertTrue(second.awaitCompletion(WAIT));
    assertEquals(JobStatus.SUCCEEDED, second.getStatus());
  }

  @Test
  void failedJobIsRetriedAndSucceeds() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    queue = new ExportJobQueue(r -> {
      if (calls.incrementAndGet() == 1) {
        throw new java.io.IOException("boom");
      }
      return BYTES;
    }, 1, 2, Duration.ofSeconds(5));
    ExportJob job = queue.submit(req("f"));
    assertTrue(job.awaitCompletion(WAIT));
    assertEquals(JobStatus.SUCCEEDED, job.getStatus());
    assertEquals(2, job.getAttempts());
  }

  @Test
  void timedOutAttemptIsRetried() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    queue = new ExportJobQueue(r -> {
      if (calls.incrementAndGet() == 1) {
        Thread.sleep(5000); // interrupted by the queue on timeout
      }
      return BYTES;
    }, 1, 1, Duration.ofMillis(100));
    ExportJob job = queue.submit(req("f"));
    assertTrue(job.awaitCompletion(WAIT));
    assertEquals(JobStatus.SUCCEEDED, job.getStatus());
    assertEquals(2, job.getAttempts());
  }

  @Test
  void retriesStopAtMax() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    queue = new ExportJobQueue(r -> {
      calls.incrementAndGet();
      throw new IllegalStateException("always fails");
    }, 1, 2, Duration.ofSeconds(5));
    ExportJob job = queue.submit(req("f"));
    assertTrue(job.awaitCompletion(WAIT));
    assertEquals(JobStatus.FAILED, job.getStatus());
    assertEquals(3, job.getAttempts()); // 1 try + 2 retries
    assertEquals(3, calls.get());
    assertInstanceOf(IllegalStateException.class, job.getLastError());
  }

  @Test
  void cancelQueuedAndRunningJobs() throws Exception {
    queue = new ExportJobQueue(r -> {
      release.await();
      return BYTES;
    }, 1, 0, Duration.ofSeconds(10));
    ExportJob running = queue.submit(req("a"));
    ExportJob queued = queue.submit(req("b"));
    waitUntil(() -> running.getStatus() == JobStatus.RUNNING);

    assertTrue(queue.cancel(queued.getId()));
    assertEquals(JobStatus.CANCELLED, queued.getStatus());

    assertTrue(queue.cancel(running.getId()));
    assertEquals(JobStatus.CANCELLED, running.getStatus());
    assertFalse(queue.cancel(running.getId())); // already final
  }
}
