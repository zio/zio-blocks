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

/**
 * Reads and writes trace context in the W3C Trace Context headers,
 * `traceparent` and `tracestate`, the format OpenTelemetry uses by default. Use
 * it unless the services you call expect B3 ([[B3Propagator]]).
 *
 * `traceparent` holds the version, the trace id, the parent span id and the
 * trace flags: `00-<32 hex digits>-<16 hex digits>-<2 hex digits>`.
 * `tracestate` holds vendor data: this propagator validates and normalizes it
 * (at most 32 members and 512 characters, W3C key and value grammar, duplicate
 * keys collapsed to the first) and copies it to and from
 * `SpanContext#traceState`. An invalid `tracestate` is dropped without
 * affecting `traceparent`.
 *
 * {{{
 * val get = (headers: Map[String, String], name: String) => headers.get(name)
 * val set = (headers: Map[String, String], name: String, value: String) => headers + (name -> value)
 *
 * val incoming = Map(
 *   "traceparent" -> "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
 *   "tracestate"  -> "checkout=eu-west"
 * )
 * val parent = W3CTraceContextPropagator.extract(incoming, get)
 * parent.map(ctx => (ctx.traceIdHex, ctx.isSampled, ctx.isRemote))
 * // Some((4bf92f3577b34da6a3ce929d0e0e4736,true,true))
 *
 * val outgoing = parent.map(ctx => W3CTraceContextPropagator.inject(ctx, Map.empty[String, String], set))
 * // Some(Map(traceparent -> 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01, tracestate -> checkout=eu-west))
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/telemetry/otel/ OTLP Export]]
 * @see
 *   [[https://www.w3.org/TR/trace-context/ W3C Trace Context]]
 */
object W3CTraceContextPropagator extends Propagator {

  private val TraceparentHeader        = "traceparent"
  private val TracestateHeader         = "tracestate"
  private val Version                  = "00"
  private val TraceparentLength        = 55 // 2 + 1 + 32 + 1 + 16 + 1 + 2
  private val MaxTraceparentLength     = 512
  private val MaxTracestateLength      = 512
  private val MaxTracestateMembers     = 32
  private val MaxTracestateKeyLength   = 256
  private val MaxTracestateValueLength = 256

  /** Returns `traceparent` and `tracestate`. */
  override val fields: Seq[String] = Seq(TraceparentHeader, TracestateHeader)

  /**
   * Returns the context in the `traceparent` header of `carrier`, with the
   * normalized `tracestate` header (or empty when absent or invalid) as its
   * trace state and `isRemote` set to `true`. Leading and trailing HTTP OWS
   * (spaces and tabs) is ignored. Returns `None` when `traceparent` is absent,
   * longer than 512 characters, has upper-case or non-hex digits, has dashes
   * elsewhere, has version `ff`, has extra data for version `00`, has an
   * all-zero trace or span id, or is otherwise malformed.
   *
   * Higher versions `01` through `fe` are accepted, reading the first four
   * fields and allowing additional data after the flags when it starts with
   * `-`. The returned context always uses version `00` on `inject`.
   *
   * {{{
   * def spanIdOf(traceparent: String): Option[String] =
   *   W3CTraceContextPropagator
   *     .extract[Map[String, String]](Map("traceparent" -> traceparent), (headers, name) => headers.get(name))
   *     .map(_.spanId.toHex)
   *
   * spanIdOf("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00") // Some(00f067aa0ba902b7)
   * spanIdOf("00-00000000000000000000000000000000-00f067aa0ba902b7-01") // None
   * spanIdOf("01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01") // Some(00f067aa0ba902b7)
   * spanIdOf("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-extra") // None
   * }}}
   */
  override def extract[C](carrier: C, getter: (C, String) => Option[String]): Option[SpanContext] =
    getter(carrier, TraceparentHeader).flatMap { raw =>
      parseTraceparent(raw).map { context =>
        val traceState =
          getter(carrier, TracestateHeader).flatMap(normalizeTracestate).getOrElse("")
        context.copy(traceState = traceState)
      }
    }

  /**
   * Returns `carrier` with `traceparent` set from `spanContext` (version `00`,
   * the trace id, the span id and all eight flag bits), and with `tracestate`
   * set when the context's trace state is not empty. Returns `carrier`
   * unchanged when `spanContext` is invalid. It never removes a header, so a
   * `tracestate` already in `carrier` stays when the context has none.
   *
   * {{{
   * import zio.blocks.telemetry._
   *
   * val set     = (headers: Map[String, String], name: String, value: String) => headers + (name -> value)
   * val request = Map("accept" -> "application/json")
   *
   * val ctx = SpanContext.create(
   *   traceIdHi = 0x4bf92f3577b34da6L,
   *   traceIdLo = 0xa3ce929d0e0e4736L,
   *   spanId = SpanId(0x00f067aa0ba902b7L),
   *   traceFlags = TraceFlags.none,
   *   traceState = "",
   *   isRemote = false
   * )
   * W3CTraceContextPropagator.inject(ctx, request, set)
   * // Map(accept -> application/json, traceparent -> 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00)
   * W3CTraceContextPropagator.inject(SpanContext.invalid, request, set) // Map(accept -> application/json)
   * }}}
   */
  override def inject[C](spanContext: SpanContext, carrier: C, setter: (C, String, String) => C): C =
    if (!spanContext.isValid) carrier
    else {
      val traceparent =
        s"$Version-${spanContext.traceIdHex}-${spanContext.spanId.toHex}-${spanContext.traceFlags.toHex}"
      val withParent = setter(carrier, TraceparentHeader, traceparent)
      normalizeTracestate(spanContext.traceState) match {
        case Some(traceState) if traceState.nonEmpty => setter(withParent, TracestateHeader, traceState)
        case _                                       => withParent
      }
    }

  private def trimOws(s: String): String = {
    var start = 0
    var end   = s.length
    while (start < end && (s.charAt(start) == ' ' || s.charAt(start) == '\t')) start += 1
    while (end > start && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) end -= 1
    if (start == 0 && end == s.length) s else s.substring(start, end)
  }

  private def parseTraceparent(raw: String): Option[SpanContext] = {
    val traceparent = trimOws(raw)
    if (traceparent.length < TraceparentLength || traceparent.length > MaxTraceparentLength) None
    else if (!TraceId.isLowerHex(traceparent, 0, 2)) None
    else {
      val version = traceparent.substring(0, 2)
      if (version == "ff") None
      else if (traceparent.charAt(2) != '-' || traceparent.charAt(35) != '-' || traceparent.charAt(52) != '-') None
      else if (version == Version && traceparent.length != TraceparentLength) None
      else if (
        version != Version && traceparent.length > TraceparentLength && traceparent.charAt(TraceparentLength) != '-'
      ) None
      else if (
        !TraceId.isLowerHex(traceparent, 3, 35) ||
        !TraceId.isLowerHex(traceparent, 36, 52) ||
        !TraceId.isLowerHex(traceparent, 53, 55)
      ) None
      else {
        for {
          (tidHi, tidLo) <- TraceId.fromHex(traceparent.substring(3, 35))
          _              <- if (TraceId.isValid(tidHi, tidLo)) Some(()) else None
          spanId         <- SpanId.fromHex(traceparent.substring(36, 52))
          _              <- if (spanId.isValid) Some(()) else None
          flags          <- TraceFlags.fromHex(traceparent.substring(53, 55))
        } yield SpanContext.create(tidHi, tidLo, spanId, flags, traceState = "", isRemote = true)
      }
    }
  }

  private def isValidTracestateKey(key: String): Boolean = {
    val n = key.length
    if (n == 0 || n > MaxTracestateKeyLength || key.charAt(0) == '@') false
    else {
      var i = 0
      while (i < n) {
        val c  = key.charAt(i)
        val ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
          c == '_' || c == '-' || c == '*' || c == '/' || c == '@'
        if (!ok) return false
        i += 1
      }
      true
    }
  }

  private def isValidTracestateValue(value: String): Boolean = {
    val n = value.length
    if (n == 0 || n > MaxTracestateValueLength) false
    else {
      var i = 0
      while (i < n) {
        val c  = value.charAt(i)
        val ok = c >= 0x20 && c <= 0x7e && c != ',' && c != '='
        if (!ok) return false
        if (i == n - 1 && c < 0x21) return false
        i += 1
      }
      true
    }
  }

  private def normalizeTracestate(raw: String): Option[String] = {
    val tracestate = trimOws(raw)
    if (tracestate.length > MaxTracestateLength) None
    else if (tracestate.isEmpty) Some("")
    else {
      val members = tracestate.split(",", -1)
      val seen    = new java.util.HashSet[String]()
      val out     = new StringBuilder
      var count   = 0
      var i       = 0
      while (i < members.length) {
        val member = trimOws(members(i))
        if (member.nonEmpty) {
          val eq = member.indexOf('=')
          if (eq <= 0) return None
          val key   = member.substring(0, eq)
          val value = member.substring(eq + 1)
          if (!isValidTracestateKey(key) || !isValidTracestateValue(value)) return None
          count += 1
          if (count > MaxTracestateMembers) return None
          if (!seen.contains(key)) {
            seen.add(key)
            if (out.nonEmpty) out.append(',')
            out.append(key).append('=').append(value)
          }
        }
        i += 1
      }
      Some(out.toString)
    }
  }
}
