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

package zio.blocks.telemetry

import scala.util.control.NonFatal

/**
 * A logger bound to one instrumentation scope, created by `LoggerProvider#get`.
 * Pass one to library code that should log without depending on the global
 * [[log]].
 *
 * Its level methods take attributes as [[AttributeValue]]s and send each record
 * to the provider's processors, with the trace and span ids of the current
 * span. Unlike the `log.*` calls, they record no source location or
 * `log.annotated` pairs, and `log.setMinSeverity` does not filter them: only
 * the processors' `minimumLevel` does.
 *
 * @see
 *   [[https://zioblocks.com/reference/telemetry/logging/logger/ Logger]]
 */
final class Logger private[telemetry] (
  private[telemetry] val instrumentationScope: InstrumentationScope,
  private[telemetry] val resource: Resource,
  private[telemetry] val processors: Array[LogRecordProcessor],
  private[telemetry] val contextStorage: ContextStorage[Option[SpanContext]]
) {

  /**
   * Returns the span context held by this logger's context storage, or `None`
   * outside a span. `log.*` calls read it to stamp trace and span ids.
   */
  def currentSpanContext(): Option[SpanContext] = contextStorage.get()

  private[telemetry] val baseProcessors: Array[LogRecordProcessor] =
    processors.filterNot(_.isInstanceOf[FormattedLogRecordProcessor])

  private val processorMinLevels: Array[Int] = {
    val levels = new Array[Int](processors.length)
    var i      = 0
    while (i < processors.length) {
      levels(i) = processors(i).minimumLevel
      i += 1
    }
    levels
  }

  private val processorMinLevel: Int = {
    var min = Int.MaxValue
    var i   = 0
    while (i < processorMinLevels.length) {
      val level = processorMinLevels(i)
      if (level < min) min = level
      i += 1
    }
    min
  }

  // Emitter strategy — chosen once at construction.
  // When the only processor is ConsoleLogRecordProcessor and it accepts every
  // severity, use the fast FormattedLogEmitter that formats directly from
  // builder arrays (no LogRecord).
  private[telemetry] val emitter: LogEmitter =
    if (
      processors.length == 1 &&
      processors(0).isInstanceOf[ConsoleLogRecordProcessor] &&
      processorMinLevel <= Severity.Trace.number
    )
      new FormattedLogEmitter(TextLogFormatter, StdoutWriter)
    else
      new StandardLogEmitter(processors, processorMinLevel, processorMinLevels)

  /**
   * Raw emit — called by macro-generated code. Passes raw values to the
   * emitter.
   */
  private[telemetry] def emitRaw(
    timestampNanos: Long,
    severity: Severity,
    severityText: String,
    body: String,
    builder: Attributes.AttributesBuilder,
    traceIdHi: Long,
    traceIdLo: Long,
    spanId: Long,
    traceFlags: Byte,
    resource: Resource,
    instrumentationScope: InstrumentationScope,
    throwable: Option[Throwable]
  ): Unit = emitter.emit(
    timestampNanos,
    severity,
    severityText,
    body,
    builder,
    traceIdHi,
    traceIdLo,
    spanId,
    traceFlags,
    resource,
    instrumentationScope,
    throwable
  )

  /**
   * Sends `logRecord`, unchanged, to every processor whose `minimumLevel` is at
   * or below its severity.
   *
   * An exception from a processor is caught and its message printed to standard
   * error, with control characters escaped; the other processors still receive
   * the record.
   */
  def emit(logRecord: LogRecord): Unit = {
    val severityNumber = logRecord.severity.number
    if (severityNumber >= processorMinLevel) {
      var i = 0
      while (i < processors.length) {
        if (severityNumber >= processorMinLevels(i)) {
          try {
            processors(i).onEmit(logRecord)
          } catch {
            case NonFatal(e) =>
              InternalErrors.print("logging", e)
          }
        }
        i += 1
      }
    }
  }

  /**
   * Logs `body` at `Severity.Trace`, with `attrs` as the record's attributes.
   */
  def trace(body: String, attrs: (String, AttributeValue)*): Unit =
    log(Severity.Trace, body, attrs)

  /**
   * Logs `body` at `Severity.Debug`, with `attrs` as the record's attributes.
   */
  def debug(body: String, attrs: (String, AttributeValue)*): Unit =
    log(Severity.Debug, body, attrs)

  /**
   * Logs `body` at `Severity.Info`, with `attrs` as the record's attributes.
   */
  def info(body: String, attrs: (String, AttributeValue)*): Unit =
    log(Severity.Info, body, attrs)

  /**
   * Logs `body` at `Severity.Warn`, with `attrs` as the record's attributes.
   */
  def warn(body: String, attrs: (String, AttributeValue)*): Unit =
    log(Severity.Warn, body, attrs)

  /**
   * Logs `body` at `Severity.Error`, with `attrs` as the record's attributes.
   */
  def error(body: String, attrs: (String, AttributeValue)*): Unit =
    log(Severity.Error, body, attrs)

  /**
   * Logs `body` at `Severity.Fatal`, with `attrs` as the record's attributes.
   */
  def fatal(body: String, attrs: (String, AttributeValue)*): Unit =
    log(Severity.Fatal, body, attrs)

  private def log(severity: Severity, body: String, attrs: Seq[(String, AttributeValue)]): Unit = {
    val now        = EpochClock.epochNanos()
    val spanCtxOpt = contextStorage.get()

    val attrBuilder = Attributes.builder
    attrs.foreach { case (k, v) =>
      v match {
        case AttributeValue.StringValue(s)     => attrBuilder.put(k, s)
        case AttributeValue.BooleanValue(b)    => attrBuilder.put(k, b)
        case AttributeValue.LongValue(l)       => attrBuilder.put(k, l)
        case AttributeValue.DoubleValue(d)     => attrBuilder.put(k, d)
        case AttributeValue.StringSeqValue(s)  => attrBuilder.put(AttributeKey.stringSeq(k), s)
        case AttributeValue.LongSeqValue(s)    => attrBuilder.put(AttributeKey.longSeq(k), s)
        case AttributeValue.DoubleSeqValue(s)  => attrBuilder.put(AttributeKey.doubleSeq(k), s)
        case AttributeValue.BooleanSeqValue(s) => attrBuilder.put(AttributeKey.booleanSeq(k), s)
      }
    }

    val (tidHi, tidLo, sid, tf) = spanCtxOpt match {
      case Some(ctx) if ctx.isValid =>
        (ctx.traceIdHi, ctx.traceIdLo, ctx.spanId.value, ctx.traceFlags.byte)
      case _ =>
        (0L, 0L, 0L, 0.toByte)
    }

    val record = LogRecord(
      timestampNanos = now,
      observedTimestampNanos = now,
      severity = severity,
      severityText = severity.text,
      body = LogMessage(body),
      attributes = attrBuilder.build,
      traceIdHi = tidHi,
      traceIdLo = tidLo,
      spanId = sid,
      traceFlags = tf,
      resource = resource,
      instrumentationScope = instrumentationScope
    )

    emit(record)
  }
}
