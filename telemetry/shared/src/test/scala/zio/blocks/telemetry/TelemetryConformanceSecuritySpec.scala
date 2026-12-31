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

object TelemetryConformanceSecuritySpec extends ZIOSpecDefault {

  private final class FixedThrowable(message: String, trace: String) extends RuntimeException(message) {
    override def printStackTrace(s: java.io.PrintWriter): Unit = s.print(trace)
  }

  private def histogramPoints(data: MetricData): List[HistogramDataPoint] = data match {
    case MetricData.HistogramData(points) => points
    case _                                => Nil
  }

  private def rejectsBoundaries(boundaries: Array[Double]): Boolean =
    try {
      Histogram("h", "d", "u", boundaries)
      false
    } catch {
      case _: IllegalArgumentException => true
    }

  def spec = suite("Telemetry conformance and security")(
    suite("identifier parsing")(
      test("rejects signs and whitespace in TraceId, SpanId and TraceFlags hex") {
        assertTrue(
          TraceId.fromHex("+bf92f3577b34da6a3ce929d0e0e4736").isEmpty,
          TraceId.fromHex("-bf92f3577b34da6a3ce929d0e0e4736").isEmpty,
          TraceId.fromHex("4bf92f3577b34da6a3ce929d0e0e473+").isEmpty,
          TraceId.fromHex(" 4bf92f3577b34da6a3ce929d0e0e4736").isEmpty,
          TraceId.fromHex(null).isEmpty,
          SpanId.fromHex("+0f067aa0ba902b7").isEmpty,
          SpanId.fromHex("-0f067aa0ba902b7").isEmpty,
          SpanId.fromHex("0f067aa0ba902b7 ").isEmpty,
          SpanId.fromHex(null).isEmpty,
          TraceFlags.fromHex("-1").isEmpty,
          TraceFlags.fromHex("+1").isEmpty,
          TraceFlags.fromHex("1 ").isEmpty,
          TraceFlags.fromHex(null).isEmpty
        )
      },
      test("still accepts uppercase hex digits") {
        val trace = TraceId.fromHex("4BF92F3577B34DA6A3CE929D0E0E4736")
        val span  = SpanId.fromHex("00F067AA0BA902B7")
        val flags = TraceFlags.fromHex("F1")
        assertTrue(
          trace.map { case (hi, lo) => TraceId.toHex(hi, lo) }.contains("4bf92f3577b34da6a3ce929d0e0e4736"),
          span.map(_.toHex).contains("00f067aa0ba902b7"),
          flags.map(_.toHex).contains("f1")
        )
      }
    ),
    suite("Histogram robustness")(
      test("ignores NaN and infinite measurements without corrupting count, sum, extrema or buckets") {
        val histogram = Histogram("latency", "latency", "ms", Array(5.0, 10.0))
        histogram.record(3.0)
        histogram.record(7.0)
        histogram.record(Double.NaN)
        histogram.record(Double.PositiveInfinity)
        histogram.record(Double.NegativeInfinity)

        val points = histogramPoints(histogram.collect())
        assertTrue(
          points.size == 1 &&
            points.head.count == 2L &&
            points.head.sum == 10.0 &&
            points.head.min == 3.0 &&
            points.head.max == 7.0 &&
            points.head.bucketCounts.toList == List(1L, 1L, 0L)
        )
      },
      test("a non-finite first measurement does not create a series") {
        val histogram = Histogram("latency", "latency", "ms")
        histogram.record(Double.NaN)
        histogram.record(Double.PositiveInfinity)
        assertTrue(histogramPoints(histogram.collect()).isEmpty)
      },
      test("a bound series ignores non-finite measurements") {
        val histogram = Histogram("latency", "latency", "ms")
        val bound     = histogram.bind(Attributes.empty)
        bound.record(Double.NaN)
        bound.record(Double.NegativeInfinity)

        val points = histogramPoints(histogram.collect())
        assertTrue(
          points.size == 1 &&
            points.head.count == 0L &&
            points.head.sum == 0.0 &&
            points.head.bucketCounts.forall(_ == 0L)
        )
      },
      test("rejects unsorted, duplicate and non-finite boundaries") {
        assertTrue(
          rejectsBoundaries(Array(10.0, 5.0)),
          rejectsBoundaries(Array(5.0, 5.0)),
          rejectsBoundaries(Array(5.0, Double.NaN)),
          rejectsBoundaries(Array(5.0, Double.PositiveInfinity)),
          rejectsBoundaries(Array(Double.NegativeInfinity, 5.0))
        )
      },
      test("accepts finite negative boundaries in increasing order") {
        val histogram = Histogram("h", "d", "u", Array(-10.0, 0.0, 10.0))
        histogram.record(-5.0)
        val points = histogramPoints(histogram.collect())
        assertTrue(points.size == 1 && points.head.bucketCounts.toList == List(0L, 1L, 0L, 0L))
      },
      test("copies the boundaries array and is unaffected by later mutation") {
        val boundaries = Array(10.0, 20.0)
        val histogram  = Histogram("h", "d", "u", boundaries)
        boundaries(0) = 1.0
        boundaries(1) = 2.0
        histogram.record(5.0)

        val points = histogramPoints(histogram.collect())
        assertTrue(
          points.size == 1 &&
            points.head.boundaries.sameElements(Array(10.0, 20.0)) &&
            points.head.bucketCounts.toList == List(1L, 0L, 0L)
        )
      }
    ),
    suite("JsonLogFormatter validity")(
      test("formatRecord emits valid JSON with attributes, exception, traceId and spanId") {
        val throwable = new FixedThrowable("boom", "top\nline2")
        val record    = LogRecord(
          timestampNanos = 1719792600123000000L,
          observedTimestampNanos = 1719792600123000000L,
          severity = Severity.Warn,
          severityText = "WARN",
          body = LogMessage.Simple("body"),
          attributes = Attributes.builder.put("user", "v").build,
          traceIdHi = 0x0123456789abcdefL,
          traceIdLo = 0x0fedcba987654321L,
          spanId = 0x1234abcd5678ef90L,
          traceFlags = 1.toByte,
          resource = Resource.empty,
          instrumentationScope = InstrumentationScope("test"),
          throwable = Some(throwable)
        )
        val sb = new StringBuilder

        JsonLogFormatter.formatRecord(sb, record)

        val expected =
          "{\"timeUnixNano\":\"1719792600123000000\",\"severityNumber\":13,\"severityText\":\"WARN\"," +
            "\"body\":{\"stringValue\":\"body\"},\"attributes\":[" +
            "{\"key\":\"user\",\"value\":{\"stringValue\":\"v\"}}," +
            "{\"key\":\"exception.stacktrace\",\"value\":{\"stringValue\":\"top\\nline2\"}}]," +
            "\"traceId\":\"0123456789abcdef0fedcba987654321\",\"spanId\":\"1234abcd5678ef90\"}"
        assertTrue(sb.toString == expected)
      },
      test("format emits valid JSON with builder attributes, exception, traceId and spanId") {
        val throwable = new FixedThrowable("boom", "top\nline2")
        val builder   = Attributes.builder.put("user", "v")
        val sb        = new StringBuilder

        JsonLogFormatter.format(
          sb,
          1719792600123000000L,
          Severity.Warn,
          "WARN",
          "body",
          builder,
          0x0123456789abcdefL,
          0x0fedcba987654321L,
          0x1234abcd5678ef90L,
          1.toByte,
          Some(throwable)
        )

        val expected =
          "{\"timeUnixNano\":\"1719792600123000000\",\"severityNumber\":13,\"severityText\":\"WARN\"," +
            "\"body\":{\"stringValue\":\"body\"},\"attributes\":[" +
            "{\"key\":\"user\",\"value\":{\"stringValue\":\"v\"}}," +
            "{\"key\":\"exception.stacktrace\",\"value\":{\"stringValue\":\"top\\nline2\"}}]," +
            "\"traceId\":\"0123456789abcdef0fedcba987654321\",\"spanId\":\"1234abcd5678ef90\"}"
        assertTrue(sb.toString == expected)
      },
      test("escapes non-finite doubles as protobuf JSON strings") {
        val builder = Attributes.builder
          .put("nan", Double.NaN)
          .put("pos", Double.PositiveInfinity)
          .put("neg", Double.NegativeInfinity)
        val sb = new StringBuilder

        JsonLogFormatter.format(sb, 1000L, Severity.Info, "INFO", "n", builder, 0L, 0L, 0L, 0.toByte, None)

        val expected =
          "{\"timeUnixNano\":\"1000\",\"severityNumber\":9,\"severityText\":\"INFO\"," +
            "\"body\":{\"stringValue\":\"n\"},\"attributes\":[" +
            "{\"key\":\"nan\",\"value\":{\"doubleValue\":\"NaN\"}}," +
            "{\"key\":\"pos\",\"value\":{\"doubleValue\":\"Infinity\"}}," +
            "{\"key\":\"neg\",\"value\":{\"doubleValue\":\"-Infinity\"}}]}"
        assertTrue(sb.toString == expected)
      }
    )
  )
}
