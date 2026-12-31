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

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Queues items and passes them to `exportFn` in batches of at most
 * `maxBatchSize`: every `flushIntervalMillis` on `executor`, and on the
 * caller's thread in `forceFlush` and `shutdown`. A full queue drops its oldest
 * item; a retryable failure, or an exception, is retried up to `maxRetries`
 * times after a delay that doubles from `retryBaseMillis` (at most 30 s), slept
 * on the exporting thread, and the batch is dropped after that. A
 * `Failure#retryAfter` delay replaces the exponential backoff for that attempt
 * (also capped at 30 s). A `PartialSuccess` response is logged with its
 * rejected count and message and is not retried.
 */
private[otel] final class BatchProcessor[A](
  exportFn: Seq[A] => ExportResult,
  executor: ScheduledExecutorService,
  maxQueueSize: Int = 2048,
  maxBatchSize: Int = 512,
  flushIntervalMillis: Long = 5000,
  maxRetries: Int = 5,
  retryBaseMillis: Long = 1000L
) extends AutoCloseable {
  private val queue: ConcurrentLinkedQueue[A] = new ConcurrentLinkedQueue[A]()
  private val queueSize: AtomicInteger        = new AtomicInteger(0)
  private val isShutdown: AtomicBoolean       = new AtomicBoolean(false)

  private val flushTask: Runnable = new Runnable {
    def run(): Unit = doFlush()
  }

  private val scheduledFuture: ScheduledFuture[?] =
    executor.scheduleAtFixedRate(flushTask, flushIntervalMillis, flushIntervalMillis, TimeUnit.MILLISECONDS)

  def enqueue(item: A): Unit =
    if (!isShutdown.get()) {
      queue.add(item)
      val size = queueSize.incrementAndGet()
      if (size > maxQueueSize) {
        val removed = queue.poll()
        if (removed != null) {
          queueSize.decrementAndGet()
          System.err.println(
            "[zio-blocks-telemetry] BatchProcessor queue full (" + maxQueueSize + "). Dropping oldest item."
          )
        }
      }
    }

  def forceFlush(): Unit = doFlush()

  def shutdown(): Unit =
    if (isShutdown.compareAndSet(false, true)) {
      scheduledFuture.cancel(false)
      doFlush()
    }

  override def close(): Unit = shutdown()

  private def doFlush(): Unit = {
    var hasMore = true
    while (hasMore) {
      val batch = drain(maxBatchSize)
      hasMore = batch.nonEmpty
      if (hasMore) exportWithRetry(batch, 0)
    }
  }

  private def drain(max: Int): Seq[A] = {
    val builder = Seq.newBuilder[A]
    var count   = 0
    while (count < max) {
      val item = queue.poll()
      if (item == null) {
        count = max // exit loop
      } else {
        builder += item
        queueSize.decrementAndGet()
        count += 1
      }
    }
    builder.result()
  }

  private def exportWithRetry(batch: Seq[A], attempt: Int): Unit =
    (try exportFn(batch)
    catch {
      case e if scala.util.control.NonFatal(e) =>
        ExportResult.Failure(retryable = true, message = e.getMessage)
    }) match {
      case ExportResult.Success                           => ()
      case ExportResult.PartialSuccess(rejected, message) =>
        System.err.println(
          "[zio-blocks-telemetry] BatchProcessor export partially succeeded: " + rejected + " items rejected" +
            (if (message.isEmpty) "" else ": " + BatchProcessor.logSafe(message)) + "."
        )
      case ExportResult.Failure(retryable, message, retryAfter) =>
        if (!retryable) {
          System.err.println(
            "[zio-blocks-telemetry] BatchProcessor export failed (non-retryable): " + BatchProcessor.logSafe(
              message
            ) + ". Dropping " + batch.size + " items."
          )
        } else if (attempt >= maxRetries) {
          System.err.println(
            "[zio-blocks-telemetry] BatchProcessor export failed after " + (attempt + 1) + " attempts: " + BatchProcessor
              .logSafe(message) + ". Dropping " + batch.size + " items."
          )
        } else if (isShutdown.get()) {
          System.err.println(
            "[zio-blocks-telemetry] BatchProcessor shutting down, not retrying. Dropping " + batch.size + " items."
          )
        } else {
          val delayMs = BatchProcessor.retryDelayMillis(attempt, retryBaseMillis, retryAfter)
          if (isShutdown.get()) {
            System.err.println(
              "[zio-blocks-telemetry] BatchProcessor shutting down, not retrying. Dropping " + batch.size + " items."
            )
          } else {
            try Thread.sleep(delayMs)
            catch { case _: InterruptedException => Thread.currentThread().interrupt() }
            exportWithRetry(batch, attempt + 1)
          }
        }
    }
}

private[otel] object BatchProcessor {

  /**
   * The wait before retrying `attempt`: the server's `Retry-After` delay when
   * present, or `baseMillis` doubled once per attempt otherwise, capped at 30
   * seconds.
   */
  private[otel] def retryDelayMillis(attempt: Int, baseMillis: Long, retryAfter: Option[java.time.Duration]): Long =
    retryAfter match {
      case Some(delay) =>
        if (delay.isNegative || delay.isZero) 0L
        else if (delay.getSeconds > 30L) 30000L
        else math.min(delay.toMillis, 30000L)
      case None =>
        val shift = math.min(attempt, 30)
        math.min(baseMillis * (1L << shift), 30000L)
    }

  /**
   * Makes a server-supplied message safe for one log line, truncated to 1000
   * characters.
   */
  private[otel] def logSafe(message: String): String =
    if (message == null) ""
    else {
      val sb = new StringBuilder(math.min(message.length, 1000))
      val n  = math.min(message.length, 1000)
      var i  = 0
      while (i < n) {
        val c = message.charAt(i)
        sb.append(if (c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == 0x2028 || c == 0x2029) '?' else c)
        i += 1
      }
      if (message.length > 1000) sb.append("...")
      sb.toString
    }
}
