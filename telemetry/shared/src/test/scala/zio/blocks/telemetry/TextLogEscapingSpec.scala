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

import zio.test._

object TextLogEscapingSpec extends ZIOSpecDefault {

  private final class FixedTrace(trace: FixedTrace => String) extends RuntimeException("fixed") {
    override def printStackTrace(s: java.io.PrintWriter): Unit = s.print(trace(this))
  }

  private val timestamp = 1719792600123000000L
  private val prefix    = "2024-07-01T00:10:00.123Z INFO  [Svc.run:1] "

  private val forged  = "bob\r\n2024-07-01T00:10:00.123Z ERROR forged\u001b[2J"
  private val escaped = "bob\\r\\n2024-07-01T00:10:00.123Z ERROR forged\\u001b[2J"

  // every C0 control, DEL, C1 controls and the Unicode line separators
  private val controls        = "\u0000\u0007\b\t\n\u000b\f\r\u001f\u007f\u0085\u009b\u2028\u2029"
  private val escapedControls =
    "\\u0000\\u0007\\b\\t\\n\\u000b\\f\\r\\u001f\\u007f\\u0085\\u009b\\u2028\\u2029"

  // ordinary text that must come out exactly as it went in
  private val ordinary = "héllo wörld 😀 \"quoted\" C:\\new\\table {a=1} ~\u00a0"

  private def builder(message: (String, String)*): Attributes.AttributesBuilder = {
    val b = Attributes.builder
      .put("code.filepath", "Svc.scala")
      .put("code.namespace", "Svc")
      .put("code.function", "run")
      .put("code.lineno", 1L)
    message.foreach { case (k, v) => b.put(k, v) }
    b
  }

  private def record(
    body: String,
    attributes: Attributes,
    severityText: String = "INFO",
    throwable: Option[Throwable] = None
  ): LogRecord =
    LogRecord(
      timestampNanos = timestamp,
      observedTimestampNanos = timestamp,
      severity = Severity.Info,
      severityText = severityText,
      body = LogMessage.Simple(body),
      attributes = attributes,
      traceIdHi = 0L,
      traceIdLo = 0L,
      spanId = 0L,
      traceFlags = 0.toByte,
      resource = Resource.empty,
      instrumentationScope = InstrumentationScope("test"),
      throwable = throwable
    )

  private def format(
    body: String,
    attributes: Attributes.AttributesBuilder,
    throwable: Option[Throwable] = None
  ): String = {
    val sb = new StringBuilder
    TextLogFormatter.format(
      sb,
      timestamp,
      Severity.Info,
      "INFO",
      body,
      attributes,
      0L,
      0L,
      0L,
      0.toByte,
      throwable
    )
    sb.toString
  }

  private def formatRecord(r: LogRecord): String = {
    val sb = new StringBuilder
    TextLogFormatter.formatRecord(sb, r)
    sb.toString
  }

  private def stackTrace(t: Throwable): String = {
    val sw = new java.io.StringWriter()
    t.printStackTrace(new java.io.PrintWriter(sw))
    sw.toString
  }

  private def printed(r: LogRecord): String = {
    val out = new java.io.ByteArrayOutputStream()
    Console.withOut(out)(new StdoutLogRecordProcessor().onEmit(r))
    new String(out.toByteArray, java.nio.charset.Charset.defaultCharset())
      .stripSuffix(java.lang.System.lineSeparator())
  }

  /** The three ways text reaches a reader. */
  private def renderAll(
    body: String,
    attributes: Attributes.AttributesBuilder,
    throwable: Option[Throwable] = None
  ): List[String] =
    List(
      format(body, attributes, throwable),
      formatRecord(record(body, attributes.build, throwable = throwable)),
      printed(record(body, attributes.build, throwable = throwable))
    )

  private def all(rendered: List[String], expected: String): TestResult =
    assertTrue(rendered == List.fill(rendered.size)(expected))

  def spec = suite("Text log escaping")(
    test("escapes control characters in the message") {
      all(renderAll(forged, builder()), prefix + escaped) &&
      all(renderAll(controls, builder()), prefix + escapedControls)
    },
    test("escapes control characters in attribute keys and values") {
      all(renderAll("m", builder(forged -> forged)), prefix + "m {" + escaped + "=\"" + escaped + "\"}")
    },
    test("escapes control characters in string sequence elements") {
      val attributes = builder().put(AttributeKey.stringSeq(forged), Seq(forged, "ok"))
      all(renderAll("m", attributes), prefix + "m {" + escaped + "=[\"" + escaped + "\", \"ok\"]}")
    },
    test("escapes control characters in the keys of scalar attributes") {
      val attributes = builder()
        .put("a\n", 1L)
        .put("b\n", 2.5)
        .put("c\n", true)
        .put(AttributeKey.longSeq("d\n"), Seq(1L))
        .put(AttributeKey.doubleSeq("e\n"), Seq(2.5))
        .put(AttributeKey.booleanSeq("f\n"), Seq(true))
      all(
        renderAll("m", attributes),
        prefix + "m {a\\n=1, b\\n=2.5, c\\n=true, d\\n=[1], e\\n=[2.5], f\\n=[true]}"
      )
    },
    test("escapes control characters in the severity text and the source location") {
      val attributes = Attributes.builder
        .put("code.namespace", "Svc\n")
        .put("code.function", "run\r")
        .put("code.lineno", 1L)
        .build

      val r = record("m", attributes, severityText = "IN\nFO")
      all(List(formatRecord(r), printed(r)), "2024-07-01T00:10:00.123Z IN\\nFO [Svc\\n.run\\r:1] m")
    },
    test("leaves ordinary text unchanged") {
      all(
        renderAll(ordinary, builder("path" -> ordinary)),
        prefix + ordinary + " {path=\"" + ordinary + "\"}"
      )
    },
    test("prints an ordinary stack trace unchanged") {
      val error = new IllegalStateException("boom", new IllegalArgumentException("cause"))
      error.addSuppressed(new RuntimeException("suppressed"))
      all(renderAll("m", builder(), Some(error)), prefix + "m\n" + stackTrace(error))
    },
    test("indents the continuation lines of an exception message and escapes its control characters") {
      val error = new FixedTrace(self =>
        self.getClass.getName + ": " + forged + "\nnext\n\n\tat a.B.c(B.scala:1)\n  at d\nCaused by: e: f\rg\n"
      )
      all(
        renderAll("m", builder(), Some(error)),
        prefix + "m\n" + error.getClass.getName + ": bob\r\n\t2024-07-01T00:10:00.123Z ERROR forged\\u001b[2J" +
          "\n\tnext\n\t\n\tat a.B.c(B.scala:1)\n  at d\nCaused by: e: f\\rg\n"
      )
    },
    test("indents a stack trace header that does not start with the class name") {
      val error = new FixedTrace(_ => "2024-07-01T00:10:00.123Z ERROR forged\r\n\tat a.B.c(B.scala:1)\r\n")
      all(
        renderAll("m", builder(), Some(error)),
        prefix + "m\n\t2024-07-01T00:10:00.123Z ERROR forged\r\n\tat a.B.c(B.scala:1)\r\n"
      )
    },
    test("JSON output is escaped once") {
      val sb = new StringBuilder
      JsonLogFormatter.formatRecord(sb, record("a\nb\u001b", Attributes.builder.put("k\n", "v\r").build))

      assertTrue(
        sb.toString ==
          "{\"timeUnixNano\":\"1719792600123000000\",\"severityNumber\":9,\"severityText\":\"INFO\"," +
          "\"body\":{\"stringValue\":\"a\\nb\\u001b\"}," +
          "\"attributes\":[{\"key\":\"k\\n\",\"value\":{\"stringValue\":\"v\\r\"}}]}"
      )
    }
  )
}
