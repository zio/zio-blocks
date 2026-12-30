/*
 * Copyright 2024-2026 John A. De Goes and the ZIO Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package zio.blocks.telemetry.otel

import zio.blocks.telemetry._
import zio.test._

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

object BatchProcessorSpec extends ZIOSpecDefault {

  private def collectingExporter[A](): (Seq[A] => ExportResult, AtomicReference[List[Seq[A]]]) = {
    val captured                   = new AtomicReference[List[Seq[A]]](Nil)
    val fn: Seq[A] => ExportResult = { batch =>
      var done = false
      while (!done) {
        val current = captured.get()
        done = captured.compareAndSet(current, current :+ batch)
      }
      ExportResult.Success
    }
    (fn, captured)
  }

  def spec: Spec[Any, Nothing] = suite("BatchProcessor")(
    test("enqueue items and forceFlush delivers them to exportFn") {
      val pe                   = PlatformExecutor.create()
      val (exportFn, captured) = collectingExporter[String]()
      val processor            =
        new BatchProcessor[String](exportFn, executor = pe.executor, flushIntervalMillis = 600000L)
      try {
        processor.enqueue("a")
        processor.enqueue("b")
        processor.enqueue("c")
        processor.forceFlush()
        val batches = captured.get()
        assertTrue(batches.flatten.toSet == Set("a", "b", "c"))
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("exports in batches of maxBatchSize when more items than maxBatchSize") {
      val pe                   = PlatformExecutor.create()
      val (exportFn, captured) = collectingExporter[Int]()
      val processor            =
        new BatchProcessor[Int](exportFn, executor = pe.executor, maxBatchSize = 3, flushIntervalMillis = 600000L)
      try {
        (1 to 7).foreach(processor.enqueue)
        processor.forceFlush()
        val batches = captured.get()
        assertTrue(
          batches.length >= 3 &&
            batches.forall(_.size <= 3) &&
            batches.flatten.toSet == (1 to 7).toSet
        )
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("drops oldest items when queue exceeds maxQueueSize") {
      val pe                   = PlatformExecutor.create()
      val (exportFn, captured) = collectingExporter[Int]()
      val processor            =
        new BatchProcessor[Int](
          exportFn,
          executor = pe.executor,
          maxQueueSize = 5,
          maxBatchSize = 100,
          flushIntervalMillis = 600000L
        )
      try {
        (1 to 10).foreach(processor.enqueue)
        processor.forceFlush()
        val items = captured.get().flatten
        assertTrue(items.size <= 5)
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("retries on retryable failure up to maxRetries") {
      val pe                                    = PlatformExecutor.create()
      val attempts                              = new AtomicInteger(0)
      val exportFn: Seq[String] => ExportResult = { _ =>
        val n = attempts.incrementAndGet()
        if (n < 3) ExportResult.Failure(retryable = true, message = s"fail $n")
        else ExportResult.Success
      }
      val processor =
        new BatchProcessor[String](
          exportFn,
          executor = pe.executor,
          maxRetries = 5,
          flushIntervalMillis = 600000L,
          retryBaseMillis = 1L
        )
      try {
        processor.enqueue("x")
        processor.forceFlush()
        assertTrue(attempts.get() == 3)
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("drops batch on non-retryable failure without retry") {
      val pe                                    = PlatformExecutor.create()
      val attempts                              = new AtomicInteger(0)
      val exportFn: Seq[String] => ExportResult = { _ =>
        attempts.incrementAndGet()
        ExportResult.Failure(retryable = false, message = "fatal")
      }
      val processor =
        new BatchProcessor[String](exportFn, executor = pe.executor, flushIntervalMillis = 600000L)
      try {
        processor.enqueue("x")
        processor.forceFlush()
        assertTrue(attempts.get() == 1)
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("drops batch after max retries exceeded") {
      val pe                                    = PlatformExecutor.create()
      val attempts                              = new AtomicInteger(0)
      val exportFn: Seq[String] => ExportResult = { _ =>
        attempts.incrementAndGet()
        ExportResult.Failure(retryable = true, message = "always fails")
      }
      val processor =
        new BatchProcessor[String](
          exportFn,
          executor = pe.executor,
          maxRetries = 3,
          flushIntervalMillis = 600000L,
          retryBaseMillis = 1L
        )
      try {
        processor.enqueue("x")
        processor.forceFlush()
        assertTrue(attempts.get() == 4) // 1 initial + 3 retries
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("partial success is not retried") {
      val pe                                    = PlatformExecutor.create()
      val attempts                              = new AtomicInteger(0)
      val exportFn: Seq[String] => ExportResult = { _ =>
        attempts.incrementAndGet()
        ExportResult.PartialSuccess(rejected = 1L, message = "one rejected")
      }
      val processor =
        new BatchProcessor[String](exportFn, executor = pe.executor, flushIntervalMillis = 600000L)
      try {
        processor.enqueue("x")
        processor.forceFlush()
        assertTrue(attempts.get() == 1)
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("retryAfter overrides exponential backoff") {
      val pe                                    = PlatformExecutor.create()
      val attempts                              = new AtomicInteger(0)
      val exportFn: Seq[String] => ExportResult = { _ =>
        if (attempts.incrementAndGet() == 1)
          ExportResult.Failure(retryable = true, message = "throttled", retryAfter = Some(java.time.Duration.ZERO))
        else ExportResult.Success
      }
      val processor =
        new BatchProcessor[String](
          exportFn,
          executor = pe.executor,
          maxRetries = 2,
          flushIntervalMillis = 600000L,
          retryBaseMillis = 60000L
        )
      try {
        val started = System.nanoTime()
        processor.enqueue("x")
        processor.forceFlush()
        val elapsedMillis = (System.nanoTime() - started) / 1000000L
        assertTrue(attempts.get() == 2, elapsedMillis < 5000L)
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("retryDelayMillis honors positive Retry-After and caps delays at 30 seconds") {
      import java.time.Duration
      assertTrue(
        BatchProcessor.retryDelayMillis(0, 1000L, None) == 1000L,
        BatchProcessor.retryDelayMillis(2, 1000L, None) == 4000L,
        BatchProcessor.retryDelayMillis(10, 1000L, None) == 30000L,
        BatchProcessor.retryDelayMillis(0, 60000L, Some(Duration.ofMillis(250L))) == 250L,
        BatchProcessor.retryDelayMillis(0, 60000L, Some(Duration.ofSeconds(30L))) == 30000L,
        BatchProcessor.retryDelayMillis(0, 60000L, Some(Duration.ofSeconds(120L))) == 30000L,
        BatchProcessor.retryDelayMillis(0, 60000L, Some(Duration.ofSeconds(Long.MaxValue))) == 30000L,
        BatchProcessor.retryDelayMillis(0, 60000L, Some(Duration.ZERO)) == 0L,
        BatchProcessor.retryDelayMillis(0, 60000L, Some(Duration.ofMillis(-5L))) == 0L
      )
    },
    test("logSafe strips control characters and truncates long messages") {
      val longMessage = "a" * 1500
      val safe        = BatchProcessor.logSafe("line1\nline2\r\u0000\u007f\u0085\u2028\u2029" + longMessage)
      assertTrue(
        BatchProcessor.logSafe(null) == "",
        BatchProcessor.logSafe("a\nb") == "a?b",
        !safe.exists(c =>
          c == '\n' || c == '\r' || c == '\u0000' || c == 0x7f || c == 0x85 || c == 0x2028 || c == 0x2029
        ),
        safe.endsWith("..."),
        safe.length == 1003
      )
    },
    test("shutdown flushes remaining items") {
      val pe                   = PlatformExecutor.create()
      val (exportFn, captured) = collectingExporter[String]()
      val processor            =
        new BatchProcessor[String](exportFn, executor = pe.executor, flushIntervalMillis = 600000L)
      processor.enqueue("a")
      processor.enqueue("b")
      processor.shutdown()
      pe.shutdown()
      val items = captured.get().flatten
      assertTrue(items.toSet == Set("a", "b"))
    },
    test("background flush triggers periodically") {
      val pe                                           = PlatformExecutor.create()
      val latch                                        = new CountDownLatch(1)
      val (exportFn, captured)                         = collectingExporter[String]()
      val wrappedExportFn: Seq[String] => ExportResult = { batch =>
        val result = exportFn(batch)
        latch.countDown()
        result
      }
      val processor =
        new BatchProcessor[String](wrappedExportFn, executor = pe.executor, flushIntervalMillis = 50L)
      try {
        processor.enqueue("auto")
        val flushed = latch.await(2, TimeUnit.SECONDS)
        val items   = captured.get().flatten
        assertTrue(flushed && items.contains("auto"))
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("enqueue after shutdown is silently rejected") {
      val pe                   = PlatformExecutor.create()
      val (exportFn, captured) = collectingExporter[String]()
      val processor            =
        new BatchProcessor[String](exportFn, executor = pe.executor, flushIntervalMillis = 600000L)
      processor.enqueue("before")
      processor.shutdown()
      processor.enqueue("after")
      processor.forceFlush()
      pe.shutdown()
      val items = captured.get().flatten
      assertTrue(items.contains("before") && !items.contains("after"))
    },
    test("double shutdown is idempotent and does not throw") {
      val pe                   = PlatformExecutor.create()
      val (exportFn, captured) = collectingExporter[String]()
      val processor            =
        new BatchProcessor[String](exportFn, executor = pe.executor, flushIntervalMillis = 600000L)
      processor.enqueue("x")
      processor.shutdown()
      processor.shutdown()
      pe.shutdown()
      val items = captured.get().flatten
      assertTrue(items.contains("x"))
    },
    test("concurrent enqueue and forceFlush delivers all items") {
      val pe                   = PlatformExecutor.create()
      val (exportFn, captured) = collectingExporter[Int]()
      val processor            =
        new BatchProcessor[Int](exportFn, executor = pe.executor, maxBatchSize = 10, flushIntervalMillis = 600000L)
      try {
        val threads = (1 to 4).map { t =>
          val thread = new Thread {
            override def run(): Unit =
              (1 to 250).foreach { i =>
                processor.enqueue(t * 1000 + i)
              }
          }
          thread.start()
          thread
        }
        threads.foreach(_.join(5000))
        processor.forceFlush()
        val items = captured.get().flatten
        assertTrue(items.size == 1000)
      } finally {
        processor.shutdown()
        pe.shutdown()
      }
    },
    test("shutdown during active retry terminates promptly") {
      val pe                                    = PlatformExecutor.create()
      val attempts                              = new AtomicInteger(0)
      val exportFn: Seq[String] => ExportResult = { _ =>
        attempts.incrementAndGet()
        ExportResult.Failure(retryable = true, message = "slow retry")
      }
      val processor =
        new BatchProcessor[String](
          exportFn,
          executor = pe.executor,
          maxRetries = 100,
          flushIntervalMillis = 600000L,
          retryBaseMillis = 50L
        )
      processor.enqueue("x")
      val flushThread = new Thread {
        override def run(): Unit = processor.forceFlush()
      }
      flushThread.start()
      Thread.sleep(200)
      processor.shutdown()
      flushThread.join(5000)
      pe.shutdown()
      val totalAttempts = attempts.get()
      assertTrue(totalAttempts >= 1 && totalAttempts < 100)
    }
  ) @@ TestAspect.sequential
}
