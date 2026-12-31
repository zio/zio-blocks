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

/**
 * Renders one log record as text, appended to a `StringBuilder`; `log.writer`
 * pairs a formatter with a [[LogWriter]]. The built-in ones are
 * [[TextLogFormatter]] and [[JsonLogFormatter]].
 *
 * Each call receives a new, empty `StringBuilder`, which the caller writes out
 * afterwards. An output added with `log.writer` calls only `formatRecord`.
 *
 * @see
 *   [[https://zioblocks.com/reference/telemetry/logging/log-formatter/ LogFormatter]]
 */
trait LogFormatter {

  /**
   * Renders a log call from its raw values, without a [[LogRecord]]. Only the
   * library's default console output calls it, always with
   * [[TextLogFormatter]], so a custom formatter can mirror `formatRecord` for
   * the scalar fields here.
   */
  def format(
    sb: StringBuilder,
    timestampNanos: Long,
    severity: Severity,
    severityText: String,
    body: String,
    builder: Attributes.AttributesBuilder,
    traceIdHi: Long,
    traceIdLo: Long,
    spanId: Long,
    traceFlags: Byte,
    throwable: Option[Throwable]
  ): Unit

  /**
   * Appends `record`, rendered, to `sb`; outputs added with `log.writer` call
   * it.
   */
  def formatRecord(sb: StringBuilder, record: LogRecord): Unit
}

/**
 * Renders a record as one human-readable line: the UTC timestamp, the severity
 * text padded to five characters, the source location, the message and the
 * other attributes, as in
 * `2026-11-06T18:43:36.815Z WARN  [Checkout.reserve:42] stock low {sku="sku-42", left=3}`.
 * A record with an exception adds its stack trace on the following lines.
 *
 * Logged data cannot start a new line or send terminal escapes. In the severity
 * text, the location, the message and the attribute keys and values, control
 * characters (CR, LF and tab included) and the Unicode line and paragraph
 * separators are written as `\n`, `\r`, `\t`, `\b`, `\f` or a backslash, `u`
 * and four hex digits, so a multi-line message stays on one line. A stack trace
 * stays on several lines: tabs and line breaks are kept, other control
 * characters are escaped, and a line that is neither indented nor starts with
 * `Caused by: ` (such as a later line of a multi-line exception message) is
 * indented with a tab. The header line is indented too when it does not start
 * with the exception's class name. Backslashes and quotes are not escaped, so
 * the text is for reading, not for decoding; use [[JsonLogFormatter]] when a
 * program reads the logs.
 *
 * The location is the part of `code.namespace` after the last dot, then
 * `code.function` and `code.lineno`. A known bug: for a class in a package it
 * prints the full name and two numbers instead, as in
 * `[(shop.Checkout,5,13).reserve:42]`. Trace and span ids are not printed.
 *
 * The date and time up to the second are cached between calls as one immutable
 * snapshot, so a line never carries the date and time of another record.
 */
object TextLogFormatter extends LogFormatter {

  @volatile private var cachedSecond: Long   = 0L
  @volatile private var cachedPrefix: String = ""
  private final class PrefixCache(val second: Long, val prefix: String)
  @volatile private var prefixCache: PrefixCache = new PrefixCache(0L, "")

  private def prefixFor(epochSecond: Long): String = {
    val cache = prefixCache
    if (cache.second == epochSecond && cachedSecond == cache.second && cachedPrefix == cache.prefix) cache.prefix
    else {
      val prefix  = formatDateTimePrefix(epochSecond)
      val updated = new PrefixCache(epochSecond, prefix)
      prefixCache = updated
      cachedSecond = epochSecond
      cachedPrefix = prefix
      prefix
    }
  }

  override def format(
    sb: StringBuilder,
    timestampNanos: Long,
    severity: Severity,
    severityText: String,
    body: String,
    builder: Attributes.AttributesBuilder,
    traceIdHi: Long,
    traceIdLo: Long,
    spanId: Long,
    traceFlags: Byte,
    throwable: Option[Throwable]
  ): Unit = {
    // Timestamp — manual UTC formatting, cached per second
    val epochMillis = timestampNanos / 1000000L
    val epochSecond = epochMillis / 1000L
    val millis      = (epochMillis % 1000L).toInt

    sb.append(prefixFor(epochSecond))
    appendPadded(sb, millis, 3)
    sb.append("Z ")

    // Severity — pad to 5
    TextEscaping.append(sb, severityText)
    var pad = 5 - severityText.length
    while (pad > 0) { sb.append(' '); pad -= 1 }

    // Source location from builder arrays
    sb.append(" [")
    val keys    = builder.builderKeys
    val longs   = builder.builderLongs
    val strings = builder.builderStrings
    val len     = builder.builderLen

    var namespace = ""
    var method    = ""
    var lineNo    = 0L
    var i         = 0
    while (i < len && i < 4) {
      keys(i) match {
        case "code.namespace" => if (strings(i) != null) namespace = TextEscaping.escaped(strings(i))
        case "code.function"  => if (strings(i) != null) method = TextEscaping.escaped(strings(i))
        case "code.lineno"    => lineNo = longs(i)
        case _                => ()
      }
      i += 1
    }

    if (namespace.nonEmpty) {
      val lastDot = namespace.lastIndexOf('.')
      if (lastDot >= 0) sb.append(namespace, lastDot + 1, namespace.length)
      else sb.append(namespace)
    }
    if (method.nonEmpty) { sb.append('.'); sb.append(method) }
    if (lineNo > 0) { sb.append(':'); sb.append(lineNo) }
    sb.append("] ")

    // Body
    TextEscaping.append(sb, body)

    // User attributes (after source location, index 4+)
    val types        = builder.builderTypes
    val seqs         = builder.builderSeqs
    var hasUserAttrs = false
    i = 4
    while (i < len) {
      if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
      else sb.append(", ")
      TextEscaping.append(sb, keys(i)); sb.append('=')
      (types(i): @scala.annotation.switch) match {
        case 0 /* STRING */      => sb.append('"'); TextEscaping.append(sb, strings(i)); sb.append('"')
        case 1 /* LONG */        => sb.append(longs(i))
        case 2 /* DOUBLE */      => sb.append(java.lang.Double.longBitsToDouble(longs(i)))
        case 3 /* BOOLEAN */     => sb.append(if (longs(i) != 0L) "true" else "false")
        case 4 /* STRING_SEQ */  => appendStringSeq(sb, seqValueAt(seqs, i))
        case 5 /* LONG_SEQ */    => appendScalarSeq(sb, seqValueAt(seqs, i))
        case 6 /* DOUBLE_SEQ */  => appendScalarSeq(sb, seqValueAt(seqs, i))
        case 7 /* BOOLEAN_SEQ */ => appendScalarSeq(sb, seqValueAt(seqs, i))
        case _                   => sb.append("?")
      }
      i += 1
    }
    if (hasUserAttrs) sb.append('}')

    // Throwable
    throwable.foreach { t =>
      sb.append('\n')
      TextEscaping.appendStackTrace(sb, t)
    }
  }

  override def formatRecord(sb: StringBuilder, record: LogRecord): Unit = {
    // Timestamp — manual UTC formatting, cached per second
    val epochMillis = record.timestampNanos / 1000000L
    val epochSecond = epochMillis / 1000L
    val millis      = (epochMillis % 1000L).toInt

    sb.append(prefixFor(epochSecond))
    appendPadded(sb, millis, 3)
    sb.append("Z ")

    // Severity — pad to 5
    TextEscaping.append(sb, record.severityText)
    var pad = 5 - record.severityText.length
    while (pad > 0) { sb.append(' '); pad -= 1 }

    // Source location from record attributes
    sb.append(" [")
    var namespace = ""
    var method    = ""
    var lineNo    = 0L
    record.attributes.accept(new AttributeVisitor {
      override def visitString(key: String, value: String): Unit =
        key match {
          case "code.namespace" => namespace = TextEscaping.escaped(value)
          case "code.function"  => method = TextEscaping.escaped(value)
          case _                => ()
        }

      override def visitLong(key: String, value: Long): Unit =
        if (key == "code.lineno") lineNo = value

      override def visitDouble(key: String, value: Double): Unit           = ()
      override def visitBoolean(key: String, value: Boolean): Unit         = ()
      override def visitStringSeq(key: String, value: Seq[String]): Unit   = ()
      override def visitLongSeq(key: String, value: Seq[Long]): Unit       = ()
      override def visitDoubleSeq(key: String, value: Seq[Double]): Unit   = ()
      override def visitBooleanSeq(key: String, value: Seq[Boolean]): Unit = ()
    })

    if (namespace.nonEmpty) {
      val lastDot = namespace.lastIndexOf('.')
      if (lastDot >= 0) sb.append(namespace, lastDot + 1, namespace.length)
      else sb.append(namespace)
    }
    if (method.nonEmpty) { sb.append('.'); sb.append(method) }
    if (lineNo > 0) { sb.append(':'); sb.append(lineNo) }
    sb.append("] ")

    // Body
    TextEscaping.append(sb, record.body.value)

    // User attributes (skip code.* attributes)
    var hasUserAttrs = false
    record.attributes.accept(new AttributeVisitor {
      override def visitString(key: String, value: String): Unit =
        if (!key.startsWith("code.")) {
          if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
          else sb.append(", ")
          TextEscaping.append(sb, key)
          sb.append("=\"")
          TextEscaping.append(sb, value)
          sb.append('"')
        }

      override def visitLong(key: String, value: Long): Unit =
        if (!key.startsWith("code.")) {
          if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
          else sb.append(", ")
          TextEscaping.append(sb, key)
          sb.append('=').append(value)
        }

      override def visitDouble(key: String, value: Double): Unit =
        if (!key.startsWith("code.")) {
          if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
          else sb.append(", ")
          TextEscaping.append(sb, key)
          sb.append('=').append(value)
        }

      override def visitBoolean(key: String, value: Boolean): Unit =
        if (!key.startsWith("code.")) {
          if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
          else sb.append(", ")
          TextEscaping.append(sb, key)
          sb.append('=').append(value)
        }

      override def visitStringSeq(key: String, value: Seq[String]): Unit =
        if (!key.startsWith("code.")) {
          if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
          else sb.append(", ")
          TextEscaping.append(sb, key)
          sb.append('=')
          appendStringSeq(sb, value)
        }

      override def visitLongSeq(key: String, value: Seq[Long]): Unit =
        if (!key.startsWith("code.")) {
          if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
          else sb.append(", ")
          TextEscaping.append(sb, key)
          sb.append('=')
          appendScalarSeq(sb, value)
        }

      override def visitDoubleSeq(key: String, value: Seq[Double]): Unit =
        if (!key.startsWith("code.")) {
          if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
          else sb.append(", ")
          TextEscaping.append(sb, key)
          sb.append('=')
          appendScalarSeq(sb, value)
        }

      override def visitBooleanSeq(key: String, value: Seq[Boolean]): Unit =
        if (!key.startsWith("code.")) {
          if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
          else sb.append(", ")
          TextEscaping.append(sb, key)
          sb.append('=')
          appendScalarSeq(sb, value)
        }
    })
    if (hasUserAttrs) sb.append('}')

    // Throwable
    record.throwable.foreach { t =>
      sb.append('\n')
      TextEscaping.appendStackTrace(sb, t)
    }
  }

  private def formatDateTimePrefix(epochSecond: Long): String = {
    // Civil date calculation from epoch seconds (Rata Die / Howard Hinnant algorithm)
    val totalDays = Math.floorDiv(epochSecond, 86400L).toInt + 719468
    val era       = (if (totalDays >= 0) totalDays else totalDays - 146096) / 146097
    val doe       = totalDays - era * 146097
    val yoe       = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val y         = yoe + era * 400
    val doy       = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp        = (5 * doy + 2) / 153
    val d         = doy - (153 * mp + 2) / 5 + 1
    val m         = if (mp < 10) mp + 3 else mp - 9
    val year      = if (m <= 2) y + 1 else y

    val secondOfDay = ((epochSecond % 86400L) + 86400L) % 86400L
    val hour        = (secondOfDay / 3600).toInt
    val minute      = ((secondOfDay % 3600) / 60).toInt
    val second      = (secondOfDay  % 60).toInt

    val csb = new StringBuilder(24)
    appendPadded(csb, year, 4); csb.append('-')
    appendPadded(csb, m, 2); csb.append('-')
    appendPadded(csb, d, 2); csb.append('T')
    appendPadded(csb, hour, 2); csb.append(':')
    appendPadded(csb, minute, 2); csb.append(':')
    appendPadded(csb, second, 2); csb.append('.')
    csb.toString
  }

  private def appendPadded(sb: StringBuilder, value: Int, width: Int): Unit = {
    val s = value.toString
    var i = s.length
    while (i < width) { sb.append('0'); i += 1 }
    sb.append(s)
  }

  /**
   * Reads a Seq value from the raw side-array, tolerating a null array or slot
   * (which never occur for a real seq-typed attribute, but keeps the hot path
   * defensive). Seq attributes are rare, so allocation here is acceptable.
   */
  private def seqValueAt(seqs: Array[AnyRef], i: Int): Seq[Any] =
    if (seqs == null || seqs(i) == null) Seq.empty
    else seqs(i).asInstanceOf[Seq[Any]]

  /** Renders a String seq as `["a", "b"]` with each element double-quoted. */
  private def appendStringSeq(sb: StringBuilder, value: Seq[Any]): Unit = {
    sb.append('[')
    var first = true
    value.foreach { v =>
      if (first) first = false else sb.append(", ")
      sb.append('"')
      TextEscaping.append(sb, v.toString)
      sb.append('"')
    }
    sb.append(']')
  }

  /** Renders a scalar (Long/Double/Boolean) seq as `[1, 2, 3]`, unquoted. */
  private def appendScalarSeq(sb: StringBuilder, value: Seq[Any]): Unit = {
    sb.append('[')
    var first = true
    value.foreach { v =>
      if (first) first = false else sb.append(", ")
      sb.append(v.toString)
    }
    sb.append(']')
  }
}

/**
 * Renders a record as one JSON object in the shape of the OTLP log data model,
 * such as
 * `{"timeUnixNano":"1793990790777118658","severityNumber":9,"severityText":"INFO","body":{"stringValue":"order placed"},"attributes":[...]}`.
 *
 * Every attribute is listed, the `code.*` source location included, followed by
 * `traceId` and `spanId` when the record has them. An exception becomes an
 * `exception.stacktrace` attribute in the attributes array. A `Double`
 * attribute that is `NaN` or infinite is written as the JSON string `"NaN"`,
 * `"Infinity"` or `"-Infinity"`, as protobuf JSON mapping specifies, so the
 * output is always valid JSON.
 */
object JsonLogFormatter extends LogFormatter {
  private sealed trait JsonAttrValue
  private object JsonAttrValue {
    final case class StringValue(value: String)             extends JsonAttrValue
    final case class IntValue(value: Long)                  extends JsonAttrValue
    final case class DoubleValue(value: Double)             extends JsonAttrValue
    final case class BoolValue(value: Boolean)              extends JsonAttrValue
    final case class ArrayValue(values: Seq[JsonAttrValue]) extends JsonAttrValue
  }

  override def format(
    sb: StringBuilder,
    timestampNanos: Long,
    severity: Severity,
    severityText: String,
    body: String,
    builder: Attributes.AttributesBuilder,
    traceIdHi: Long,
    traceIdLo: Long,
    spanId: Long,
    traceFlags: Byte,
    throwable: Option[Throwable]
  ): Unit = {
    sb.append('{')

    // Timestamp
    sb.append("\"timeUnixNano\":\""); sb.append(timestampNanos); sb.append('"')

    // Severity
    sb.append(",\"severityNumber\":"); sb.append(severity.number)
    sb.append(",\"severityText\":\""); sb.append(severityText); sb.append('"')

    // Body
    sb.append(",\"body\":{\"stringValue\":\"")
    writeJsonStringContent(sb, body)
    sb.append("\"}")

    // Attributes, including the deferred exception.stacktrace entry
    val keys    = builder.builderKeys
    val types   = builder.builderTypes
    val longs   = builder.builderLongs
    val strings = builder.builderStrings
    val seqs    = builder.builderSeqs
    val len     = builder.builderLen
    if (len > 0 || throwable.isDefined) {
      sb.append(",\"attributes\":[")
      var i = 0
      while (i < len) {
        if (i > 0) sb.append(',')
        val value: JsonAttrValue = (types(i): @scala.annotation.switch) match {
          case 0 => JsonAttrValue.StringValue(strings(i))
          case 1 => JsonAttrValue.IntValue(longs(i))
          case 2 => JsonAttrValue.DoubleValue(java.lang.Double.longBitsToDouble(longs(i)))
          case 3 => JsonAttrValue.BoolValue(longs(i) != 0L)
          case 4 => jsonStringSeq(seqValueAt(seqs, i))
          case 5 => jsonLongSeq(seqValueAt(seqs, i))
          case 6 => jsonDoubleSeq(seqValueAt(seqs, i))
          case 7 => jsonBooleanSeq(seqValueAt(seqs, i))
          case _ => JsonAttrValue.StringValue("?")
        }
        appendJsonAttribute(sb, keys(i), value)
        i += 1
      }
      throwable.foreach { t =>
        if (len > 0) sb.append(',')
        sb.append("{\"key\":\"exception.stacktrace\",\"value\":{\"stringValue\":\"")
        writeJsonStringContent(sb, stackTraceOf(t))
        sb.append("\"}}")
      }
      sb.append(']')
    }

    // Trace context
    if (traceIdHi != 0L || traceIdLo != 0L) {
      sb.append(",\"traceId\":\"")
      sb.append(TraceId.toHex(traceIdHi, traceIdLo))
      sb.append('"')
    }
    if (spanId != 0L) {
      sb.append(",\"spanId\":\"")
      sb.append(String.format("%016x", spanId: java.lang.Long))
      sb.append('"')
    }

    sb.append('}')
  }

  override def formatRecord(sb: StringBuilder, record: LogRecord): Unit = {
    sb.append('{')

    // Timestamp
    sb.append("\"timeUnixNano\":\""); sb.append(record.timestampNanos); sb.append('"')

    // Severity
    sb.append(",\"severityNumber\":"); sb.append(record.severity.number)
    sb.append(",\"severityText\":\""); sb.append(record.severityText); sb.append('"')

    // Body
    sb.append(",\"body\":{\"stringValue\":\"")
    writeJsonStringContent(sb, record.body.value)
    sb.append("\"}")

    // Attributes from record, including the deferred exception.stacktrace entry
    if (record.attributes.size > 0 || record.throwable.isDefined) {
      sb.append(",\"attributes\":[")
      var first = true
      record.attributes.accept(new AttributeVisitor {
        override def visitString(key: String, value: String): Unit = {
          if (!first) sb.append(',')
          first = false
          appendJsonAttribute(sb, key, JsonAttrValue.StringValue(value))
        }

        override def visitLong(key: String, value: Long): Unit = {
          if (!first) sb.append(',')
          first = false
          appendJsonAttribute(sb, key, JsonAttrValue.IntValue(value))
        }

        override def visitDouble(key: String, value: Double): Unit = {
          if (!first) sb.append(',')
          first = false
          appendJsonAttribute(sb, key, JsonAttrValue.DoubleValue(value))
        }

        override def visitBoolean(key: String, value: Boolean): Unit = {
          if (!first) sb.append(',')
          first = false
          appendJsonAttribute(sb, key, JsonAttrValue.BoolValue(value))
        }

        override def visitStringSeq(key: String, value: Seq[String]): Unit = {
          if (!first) sb.append(',')
          first = false
          appendJsonAttribute(sb, key, jsonStringSeq(value))
        }

        override def visitLongSeq(key: String, value: Seq[Long]): Unit = {
          if (!first) sb.append(',')
          first = false
          appendJsonAttribute(sb, key, jsonLongSeq(value))
        }

        override def visitDoubleSeq(key: String, value: Seq[Double]): Unit = {
          if (!first) sb.append(',')
          first = false
          appendJsonAttribute(sb, key, jsonDoubleSeq(value))
        }

        override def visitBooleanSeq(key: String, value: Seq[Boolean]): Unit = {
          if (!first) sb.append(',')
          first = false
          appendJsonAttribute(sb, key, jsonBooleanSeq(value))
        }
      })
      record.throwable.foreach { t =>
        if (!first) sb.append(',')
        first = false
        sb.append("{\"key\":\"exception.stacktrace\",\"value\":{\"stringValue\":\"")
        writeJsonStringContent(sb, stackTraceOf(t))
        sb.append("\"}}")
      }
      sb.append(']')
    }

    // Trace context
    if (record.traceIdHi != 0L || record.traceIdLo != 0L) {
      sb.append(",\"traceId\":\"")
      sb.append(TraceId.toHex(record.traceIdHi, record.traceIdLo))
      sb.append('"')
    }
    if (record.spanId != 0L) {
      sb.append(",\"spanId\":\"")
      sb.append(String.format("%016x", record.spanId: java.lang.Long))
      sb.append('"')
    }

    sb.append('}')
  }

  private def stackTraceOf(t: Throwable): String = {
    val sw = new java.io.StringWriter()
    t.printStackTrace(new java.io.PrintWriter(sw))
    sw.toString
  }

  private def appendJsonAttribute(sb: StringBuilder, key: String, value: JsonAttrValue): Unit = {
    sb.append("{\"key\":\"")
    writeJsonStringContent(sb, key)
    sb.append("\",\"value\":{")
    value match {
      case JsonAttrValue.StringValue(stringValue) =>
        sb.append("\"stringValue\":\"")
        writeJsonStringContent(sb, stringValue)
        sb.append('"')
      case JsonAttrValue.IntValue(intValue) =>
        sb.append("\"intValue\":\"")
        sb.append(intValue)
        sb.append('"')
      case JsonAttrValue.DoubleValue(doubleValue) =>
        sb.append("\"doubleValue\":")
        appendJsonDouble(sb, doubleValue)
      case JsonAttrValue.BoolValue(boolValue) =>
        sb.append("\"boolValue\":")
        sb.append(boolValue)
      case JsonAttrValue.ArrayValue(values) =>
        sb.append("\"arrayValue\":{\"values\":[")
        var first = true
        values.foreach { element =>
          if (first) first = false else sb.append(',')
          sb.append('{')
          appendJsonScalarValue(sb, element)
          sb.append('}')
        }
        sb.append("]}")
    }
    sb.append("}}")
  }

  /** Appends the inner `"kind":value` fragment for a scalar JsonAttrValue. */
  private def appendJsonScalarValue(sb: StringBuilder, value: JsonAttrValue): Unit =
    value match {
      case JsonAttrValue.StringValue(stringValue) =>
        sb.append("\"stringValue\":\"")
        writeJsonStringContent(sb, stringValue)
        sb.append('"')
      case JsonAttrValue.IntValue(intValue) =>
        sb.append("\"intValue\":\"")
        sb.append(intValue)
        sb.append('"')
      case JsonAttrValue.DoubleValue(doubleValue) =>
        sb.append("\"doubleValue\":")
        appendJsonDouble(sb, doubleValue)
      case JsonAttrValue.BoolValue(boolValue) =>
        sb.append("\"boolValue\":")
        sb.append(boolValue)
      case JsonAttrValue.ArrayValue(_) => ()
    }

  private def appendJsonDouble(sb: StringBuilder, value: Double): Unit =
    if (value.isNaN) sb.append("\"NaN\"")
    else if (value == Double.PositiveInfinity) sb.append("\"Infinity\"")
    else if (value == Double.NegativeInfinity) sb.append("\"-Infinity\"")
    else sb.append(value)

  private def jsonStringSeq(value: Seq[Any]): JsonAttrValue =
    JsonAttrValue.ArrayValue(value.map(v => JsonAttrValue.StringValue(v.toString)))

  private def jsonLongSeq(value: Seq[Any]): JsonAttrValue =
    JsonAttrValue.ArrayValue(value.map(v => JsonAttrValue.IntValue(v.asInstanceOf[Long])))

  private def jsonDoubleSeq(value: Seq[Any]): JsonAttrValue =
    JsonAttrValue.ArrayValue(value.map(v => JsonAttrValue.DoubleValue(v.asInstanceOf[Double])))

  private def jsonBooleanSeq(value: Seq[Any]): JsonAttrValue =
    JsonAttrValue.ArrayValue(value.map(v => JsonAttrValue.BoolValue(v.asInstanceOf[Boolean])))

  private def seqValueAt(seqs: Array[AnyRef], i: Int): Seq[Any] =
    if (seqs == null || seqs(i) == null) Seq.empty
    else seqs(i).asInstanceOf[Seq[Any]]

  private[telemetry] def writeJsonStringContent(sb: StringBuilder, s: String): Unit = {
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      c match {
        case '"'  => sb.append("\\\"")
        case '\\' => sb.append("\\\\")
        case '\n' => sb.append("\\n")
        case '\r' => sb.append("\\r")
        case '\t' => sb.append("\\t")
        case '\b' => sb.append("\\b")
        case '\f' => sb.append("\\f")
        case _    =>
          if (c < 0x20 || (c >= 0xd800 && c <= 0xdfff)) {
            sb.append("\\u")
            sb.append(String.format("%04x", c.toInt))
          } else {
            sb.append(c)
          }
      }
      i += 1
    }
  }
}
