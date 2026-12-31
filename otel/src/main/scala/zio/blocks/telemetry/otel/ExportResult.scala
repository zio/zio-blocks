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

import java.time.Duration

/**
 * The outcome of one export request. [[ExportResult.Success]] means the
 * collector accepted the whole payload; [[ExportResult.PartialSuccess]] means a
 * `2xx` response reported some items rejected through OTLP's `partialSuccess`
 * object; [[ExportResult.Failure]] carries a short message, whether sending the
 * same payload again can succeed, and the parsed `Retry-After` delay when the
 * response gave one. Retryable failures are a throttled or overloaded collector
 * (`429`, `502`, `503`, `504`); any other non-`2xx` status is not retryable.
 * `fromHttpResponse` makes these choices.
 *
 * {{{
 * def classify(status: Int): ExportResult =
 *   ExportResult.fromHttpResponse(HttpResponse(status, Array.emptyByteArray, Map.empty))
 *
 * classify(200) // Success
 * classify(503) // Failure(true,HTTP 503,None)
 * classify(500) // Failure(false,HTTP 500,None)
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/telemetry/otel/custom-exporter/ Building an Exporter]]
 */
sealed trait ExportResult

/** Holds the outcomes and `fromHttpResponse`. */
object ExportResult {
  private val retryableStatusCodes: Set[Int] = Set(429, 502, 503, 504)

  /**
   * Classifies an HTTP response. Any `2xx` is a success, unless its body holds
   * a non-empty `partialSuccess` object: then it is a [[PartialSuccess]] whose
   * `rejected` count is read from `rejectedSpans`, `rejectedLogRecords` or
   * `rejectedDataPoints` (a number or a quoted number) and whose message is
   * `errorMessage`. A malformed or oversized body is ignored and yields
   * [[Success]]. A retryable `Failure` is returned for `429`, `502`, `503` and
   * `504`, and carries the parsed `Retry-After` header, if any; every other
   * status, including `500` and redirects, is a non-retryable `Failure`. The
   * message is `HTTP <status>`.
   */
  def fromHttpResponse(response: HttpResponse): ExportResult =
    if (response.statusCode >= 200 && response.statusCode < 300)
      OtlpResponseParser.parsePartialSuccess(response.body).getOrElse(ExportResult.Success)
    else if (retryableStatusCodes.contains(response.statusCode))
      ExportResult.Failure(
        retryable = true,
        message = "HTTP " + response.statusCode,
        retryAfter = response.retryAfter
      )
    else ExportResult.Failure(retryable = false, message = "HTTP " + response.statusCode)

  /** The collector accepted the whole payload. */
  case object Success extends ExportResult

  /**
   * The collector accepted the request (`2xx`) but reported partial success:
   * some items were rejected through the response's `partialSuccess` object.
   * This is not retryable; resending the same payload would be rejected again.
   *
   * @param rejected
   *   the number of rejected spans, log records or data points reported by the
   *   collector, or `0` when only an error message was given
   * @param message
   *   the collector's `errorMessage`, empty when none was sent
   */
  final case class PartialSuccess(rejected: Long, message: String) extends ExportResult

  /**
   * The export failed.
   *
   * @param retryable
   *   whether sending the same payload again can succeed
   * @param message
   *   a short description, such as `HTTP 503`
   * @param retryAfter
   *   the server's `Retry-After` delay, when the response carried a valid one;
   *   a retry loop may wait at least this long before retrying
   */
  final case class Failure(
    retryable: Boolean,
    message: String,
    retryAfter: Option[Duration] = None
  ) extends ExportResult
}
