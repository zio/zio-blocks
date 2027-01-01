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
 * Prints records as text lines; [[ConsoleLogRecordProcessor]] delegates to it.
 */
private[telemetry] class StdoutLogRecordProcessor extends LogRecordProcessor {

  private def appendPadded(sb: StringBuilder, value: Int, width: Int): Unit = {
    val s = value.toString
    var i = s.length
    while (i < width) { sb.append('0'); i += 1 }
    sb.append(s)
  }

  override def onEmit(logRecord: LogRecord): Unit = {
    val sb = new StringBuilder(128)

    // Timestamp — cross-platform ISO-8601 formatting without JVM-only Calendar
    val epochMillis = logRecord.timestampNanos / 1000000L
    val epochSecond = Math.floorDiv(epochMillis, 1000L)
    val millis      = Math.floorMod(epochMillis, 1000L).toInt
    val totalDays   = Math.floorDiv(epochSecond, 86400L).toInt + 719468
    val era         = (if (totalDays >= 0) totalDays else totalDays - 146096) / 146097
    val doe         = totalDays - era * 146097
    val yoe         = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val y           = yoe + era * 400
    val doy         = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp          = (5 * doy + 2) / 153
    val day         = doy - (153 * mp + 2) / 5 + 1
    val month       = if (mp < 10) mp + 3 else mp - 9
    val year        = if (month <= 2) y + 1 else y
    val secondOfDay = Math.floorMod(epochSecond, 86400L).toInt
    val hour        = secondOfDay / 3600
    val minute      = (secondOfDay % 3600) / 60
    val second      = secondOfDay  % 60
    appendPadded(sb, year, 4); sb.append('-')
    appendPadded(sb, month, 2); sb.append('-')
    appendPadded(sb, day, 2); sb.append('T')
    appendPadded(sb, hour, 2); sb.append(':')
    appendPadded(sb, minute, 2); sb.append(':')
    appendPadded(sb, second, 2); sb.append('.')
    appendPadded(sb, millis, 3); sb.append('Z')

    // Severity — padded to 5 chars
    sb.append(' ')
    val sevText = logRecord.severityText
    TextEscaping.append(sb, sevText)
    var pad = 5 - sevText.length
    while (pad > 0) { sb.append(' '); pad -= 1 }

    // Source location — [Namespace.method:line]
    sb.append(" [")
    var namespace = ""
    var method    = ""
    var line      = 0L
    logRecord.attributes.foreach { (key, value) =>
      key match {
        case "code.namespace" =>
          value match { case AttributeValue.StringValue(v) => namespace = TextEscaping.escaped(v); case _ => }
        case "code.function" =>
          value match { case AttributeValue.StringValue(v) => method = TextEscaping.escaped(v); case _ => }
        case "code.lineno" =>
          value match { case AttributeValue.LongValue(v) => line = v; case _ => }
        case _ => ()
      }
    }
    if (namespace.nonEmpty) {
      val lastDot = namespace.lastIndexOf('.')
      if (lastDot >= 0) sb.append(namespace.substring(lastDot + 1))
      else sb.append(namespace)
    }
    if (method.nonEmpty) { sb.append('.'); sb.append(method) }
    if (line > 0) { sb.append(':'); sb.append(line) }
    sb.append("] ")

    // Body
    TextEscaping.append(sb, logRecord.body.value)

    // User attributes (skip source location keys)
    var hasUserAttrs = false
    logRecord.attributes.foreach { (key, value) =>
      if (
        key != "code.filepath" && key != "code.namespace" &&
        key != "code.function" && key != "code.lineno"
      ) {
        if (!hasUserAttrs) { sb.append(" {"); hasUserAttrs = true }
        else sb.append(", ")
        TextEscaping.append(sb, key)
        sb.append('=')
        value match {
          case AttributeValue.StringValue(v)      => sb.append('"'); TextEscaping.append(sb, v); sb.append('"')
          case AttributeValue.LongValue(v)        => sb.append(v)
          case AttributeValue.DoubleValue(v)      => sb.append(v)
          case AttributeValue.BooleanValue(v)     => sb.append(v)
          case AttributeValue.StringSeqValue(vs)  => appendStringSeq(sb, vs)
          case AttributeValue.LongSeqValue(vs)    => appendScalarSeq(sb, vs)
          case AttributeValue.DoubleSeqValue(vs)  => appendScalarSeq(sb, vs)
          case AttributeValue.BooleanSeqValue(vs) => appendScalarSeq(sb, vs)
        }
      }
    }
    if (hasUserAttrs) sb.append('}')

    // Throwable (if present)
    logRecord.throwable.foreach { t =>
      sb.append('\n')
      TextEscaping.appendStackTrace(sb, t)
    }

    println(sb.toString)
  }

  override def shutdown(): Unit   = ()
  override def forceFlush(): Unit = ()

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
