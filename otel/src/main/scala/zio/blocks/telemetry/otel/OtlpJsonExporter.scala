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

/** Helpers shared by the OTLP JSON exporters. */
private[otel] object OtlpJsonExporter {

  /**
   * Returns the config's headers with any `Content-Type` entry replaced by
   * `application/json` and any `Content-Encoding` entry replaced by the
   * configured compression's encoding, when it has one.
   */
  private[otel] def mergeHeaders(config: ExporterConfig): Map[String, String] = {
    val filtered = config.headers.filterNot { case (k, _) =>
      k.equalsIgnoreCase("Content-Type") || k.equalsIgnoreCase("Content-Encoding")
    }
    val withContentType = filtered + ("Content-Type" -> "application/json")
    config.compression.contentEncoding match {
      case Some(encoding) => withContentType + ("Content-Encoding" -> encoding)
      case None           => withContentType
    }
  }

  /**
   * Encodes `items`, applies the configured compression, and sends the result,
   * splitting an oversized batch in half and sending each part as its own
   * request. The configured limit is checked against the uncompressed OTLP JSON
   * payload. A single item over the limit is not sent and returns a
   * non-retryable failure.
   *
   * Export is at-least-once: when one part of a split batch fails retryably,
   * the outer retry may resend parts that already succeeded. That is harmless
   * for cumulative sums but can double-count
   * [[zio.blocks.telemetry.AggregationTemporality.Delta]] sums, so a delta
   * exporter should treat retries accordingly. If one part fails non-retryably
   * and another fails retryably, the merged failure is retryable so the
   * transient part can still be delivered; the permanently failing part is
   * retried with it until the retry limit is reached.
   */
  private[otel] def send[A](
    items: Seq[A],
    config: ExporterConfig,
    url: String,
    headers: Map[String, String],
    encode: Seq[A] => Array[Byte],
    httpSender: HttpSender
  ): ExportResult =
    if (items.isEmpty) ExportResult.Success
    else {
      val raw = encode(items)
      if (raw.length <= config.maxPayloadSizeBytes) {
        val body = config.compression.compress(raw)
        ExportResult.fromHttpResponse(httpSender.send(url, headers, body))
      } else if (items.size <= 1) {
        ExportResult.Failure(
          retryable = false,
          message =
            "OTLP payload too large: " + raw.length + " bytes exceeds maxPayloadSizeBytes=" + config.maxPayloadSizeBytes
        )
      } else {
        val (left, right) = items.splitAt(items.size / 2)
        merge(
          send(left, config, url, headers, encode, httpSender),
          send(right, config, url, headers, encode, httpSender)
        )
      }
    }

  private def merge(first: ExportResult, second: ExportResult): ExportResult = {
    val results  = List(first, second)
    val failures = results.collect { case f: ExportResult.Failure => f }
    if (failures.nonEmpty) {
      val retryable  = failures.exists(_.retryable)
      val message    = failures.map(_.message).distinct.mkString("; ")
      val retryAfter = failures
        .flatMap(_.retryAfter)
        .reduceOption((a, b) => if (a.compareTo(b) >= 0) a else b)
      ExportResult.Failure(retryable, message, if (retryable) retryAfter else None)
    } else {
      val partials = results.collect { case p: ExportResult.PartialSuccess => p }
      if (partials.isEmpty) ExportResult.Success
      else {
        val rejected =
          partials.map(_.rejected).foldLeft(0L)((a, b) => if (a > Long.MaxValue - b) Long.MaxValue else a + b)
        val message = partials.map(_.message).filter(_.nonEmpty).distinct.mkString("; ")
        ExportResult.PartialSuccess(rejected, message)
      }
    }
  }
}
