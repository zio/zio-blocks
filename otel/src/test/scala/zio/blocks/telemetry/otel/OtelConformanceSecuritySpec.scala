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

import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

object OtelConformanceSecuritySpec extends ZIOSpecDefault {

  private type Headers = Map[String, String]
  private val get: (Headers, String) => Option[String]  = (carrier, key) => carrier.get(key)
  private val set: (Headers, String, String) => Headers = (carrier, key, value) => carrier + (key -> value)

  private val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
  private val spanId  = "00f067aa0ba902b7"
  private val tp      = s"00-$traceId-$spanId-01"

  private def extractW3c(headers: Headers): Option[SpanContext] =
    W3CTraceContextPropagator.extract(headers, get)

  private def traceStateOf(raw: String): Option[String] =
    extractW3c(Map("traceparent" -> tp, "tracestate" -> raw)).map(_.traceState)

  private def context(traceState: String): SpanContext = {
    val (hi, lo) = TraceId.fromHex(traceId).get
    SpanContext.create(hi, lo, SpanId.fromHex(spanId).get, TraceFlags.sampled, traceState, isRemote = false)
  }

  private def json(bytes: Array[Byte]): String = new String(bytes, StandardCharsets.UTF_8)

  private final class FixedThrowable(trace: String) extends RuntimeException("boom") {
    override def printStackTrace(s: java.io.PrintWriter): Unit = s.print(trace)
  }

  def spec = suite("OTel conformance and security")(
    suite("W3C traceparent")(
      test("accepts W3C-valid vectors including future versions and OWS") {
        val futureWithData = s"cc-$traceId-$spanId-01-what-the-future-will-be-like"
        val maxLength      = "01-" + traceId + "-" + spanId + "-00-" + ("a" * (512 - 56))
        assertTrue(
          extractW3c(Map("traceparent" -> tp)).exists(_.isSampled),
          extractW3c(Map("traceparent" -> s"00-$traceId-$spanId-00")).exists(c => !c.isSampled),
          extractW3c(Map("traceparent" -> s"00-$traceId-$spanId-03")).exists(_.traceFlags.toHex == "03"),
          extractW3c(Map("traceparent" -> futureWithData)).exists(_.traceIdHex == traceId),
          extractW3c(Map("traceparent" -> maxLength)).exists(_.traceIdHex == traceId),
          extractW3c(Map("traceparent" -> s" \t$tp \t ")).exists(_.traceIdHex == traceId)
        )
      },
      test("rejects W3C-invalid vectors: uppercase, signs, version ff, trailing data, oversize and control chars") {
        val invalid = List(
          s"ff-$traceId-$spanId-01",
          s"00-${traceId.toUpperCase}-$spanId-01",
          s"00-$traceId-${spanId.toUpperCase}-01",
          s"00-$traceId-$spanId-0A",
          s"00-+bf92f3577b34da6a3ce929d0e0e4736-$spanId-01",
          s"00-$traceId-+0f067aa0ba902b7-01",
          s"00-$traceId-$spanId-+1",
          s"00-$traceId-$spanId--1",
          s"00-$traceId-$spanId-01.",
          s"00-$traceId-$spanId-01-extra",
          s"00-$traceId-$spanId-01-",
          s"01-$traceId-$spanId-01X",
          s"$tp\r\nX-Evil: 1",
          s"$tp\r",
          s"00-$traceId-${spanId.dropRight(1)}\u0000-01",
          "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
          "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
          "01-" + traceId + "-" + spanId + "-00-" + ("a" * 500),
          "000-" + traceId + "-" + spanId + "-01",
          "0-" + traceId + "-" + spanId + "-01"
        )
        assertTrue(invalid.forall(raw => extractW3c(Map("traceparent" -> raw)).isEmpty))
      }
    ),
    suite("W3C tracestate")(
      test("accepts W3C-valid grammar, OWS, duplicates and 32 members") {
        val allKeyChars   = "abcdefghijklmnopqrstuvwxyz0123456789_-*/"
        val allValueChars =
          ((0x20 to 0x2b) ++ (0x2d to 0x3c) ++ (0x3e to 0x7e)).map(_.toChar).mkString
        val members32 = (0 until 32).map(i => f"k$i%02d=v$i%02d").mkString(",")
        val key256    = "z" * 256
        val value256  = "x" * 256
        assertTrue(
          traceStateOf(s"$allKeyChars=x") == Some(s"$allKeyChars=x"),
          traceStateOf(s"foo@bar@baz=1") == Some("foo@bar@baz=1"),
          traceStateOf(s"foo@=1") == Some("foo@=1"),
          traceStateOf(s"$allKeyChars=$allValueChars") == Some(s"$allKeyChars=$allValueChars"),
          traceStateOf(s"  foo=1 \t , \t bar=2  ") == Some("foo=1,bar=2"),
          traceStateOf("foo=1,") == Some("foo=1"),
          traceStateOf("foo=1,foo=2") == Some("foo=1"),
          traceStateOf(members32) == Some(members32),
          traceStateOf(s"$key256=1") == Some(s"$key256=1"),
          traceStateOf(s"foo=$value256") == Some(s"foo=$value256"),
          traceStateOf("") == Some("")
        )
      },
      test("drops invalid or oversized tracestate while preserving traceparent") {
        val members33 = (0 until 33).map(i => f"k$i%02d=v$i%02d").mkString(",")
        val invalid   = List(
          "FOO=1",
          "foo =1",
          "foo.bar=1",
          "@foo=1",
          "foo=bar=baz",
          "foo=,bar=3",
          "foo=",
          "foo=1\tbar",
          "foo=1\r\nX-Evil: 1",
          "foo=1\u0000",
          s"${"z" * 257}=1",
          s"foo=${"x" * 257}",
          members33,
          ("a=1," * 200)
        )
        assertTrue(
          invalid.forall { raw =>
            extractW3c(Map("traceparent" -> tp, "tracestate" -> raw)).exists { ctx =>
              ctx.traceIdHex == traceId && ctx.traceState == ""
            }
          }
        )
      },
      test("ignores tracestate when traceparent is invalid and injects only valid tracestate") {
        val injectedValid =
          W3CTraceContextPropagator.inject(context("  foo=1 \t , \t bar=2  "), Map.empty[String, String], set)
        val injectedInvalid =
          W3CTraceContextPropagator.inject(context("foo=1\r\nX-Evil: 1"), Map.empty[String, String], set)
        val injectedHuge = W3CTraceContextPropagator.inject(context("a=1," * 200), Map.empty[String, String], set)
        assertTrue(
          extractW3c(Map("traceparent" -> "bad", "tracestate" -> "foo=1")).isEmpty,
          injectedValid("tracestate") == "foo=1,bar=2",
          !injectedInvalid.contains("tracestate"),
          !injectedHuge.contains("tracestate")
        )
      }
    ),
    suite("B3")(
      test("rejects signs, malformed parent span ids, extra fields and control chars") {
        val invalidSingle = List(
          s"+bf92f3577b34da6a3ce929d0e0e4736-$spanId-1",
          s"$traceId-+0f067aa0ba902b7-1",
          s"$traceId-$spanId-1-bad",
          s"$traceId-$spanId-1-0000000000000000",
          s"$traceId-$spanId-1-0000000000000001-extra",
          s"$traceId-$spanId-",
          s"$traceId-$spanId-1\r\nX-Evil: 1"
        )
        val invalidMulti = List(
          Map("X-B3-TraceId" -> s"+bf92f3577b34da6a3ce929d0e0e4736", "X-B3-SpanId" -> spanId),
          Map("X-B3-TraceId" -> traceId, "X-B3-SpanId"                             -> s"+0f067aa0ba902b7"),
          Map("X-B3-TraceId" -> traceId, "X-B3-SpanId"                             -> spanId, "X-B3-Sampled" -> "1\r\n")
        )
        assertTrue(
          invalidSingle.forall(v => B3Propagator.single.extract(Map("b3" -> v), get).isEmpty),
          invalidMulti.forall(h => B3Propagator.multi.extract(h, get).isEmpty),
          B3Propagator.single.extract(Map("b3" -> s"$traceId-$spanId-1-0000000000000001"), get).isDefined,
          B3Propagator.single.extract(Map("b3" -> s" \t$traceId-$spanId-1 \t "), get).isDefined,
          B3Propagator.single.extract(Map("b3" -> s"$traceId-$spanId-x"), get).exists(c => !c.isSampled && c.isValid)
        )
      },
      test("accepts lenient sampling values from B3 conformance tests") {
        val singleD         = B3Propagator.single.extract(Map("b3" -> s"$traceId-$spanId-d"), get)
        val sampledVariants = List("1", "d", "true", "True", "TRUE")
        assertTrue(
          singleD.exists(_.isSampled),
          sampledVariants.forall { v =>
            B3Propagator.multi
              .extract(Map("X-B3-TraceId" -> traceId, "X-B3-SpanId" -> spanId, "X-B3-Sampled" -> v), get)
              .exists(_.isSampled)
          },
          List("0", "false", "False").forall { v =>
            B3Propagator.multi
              .extract(Map("X-B3-TraceId" -> traceId, "X-B3-SpanId" -> spanId, "X-B3-Sampled" -> v), get)
              .exists(!_.isSampled)
          }
        )
      }
    ),
    suite("OTLP JSON encoder")(
      test("encodes non-finite doubles as quoted protobuf JSON strings") {
        val attrs = Attributes.builder
          .put("nan", Double.NaN)
          .put("pos", Double.PositiveInfinity)
          .put("neg", Double.NegativeInfinity)
          .put(AttributeKey.doubleSeq("seq"), Seq(Double.NaN, 1.5))
          .build
        val (hi, lo) = TraceId.fromHex(traceId).get
        val span     = SpanData(
          name = "nan-span",
          kind = SpanKind.Internal,
          spanContext =
            SpanContext.create(hi, lo, SpanId.fromHex(spanId).get, TraceFlags.sampled, "", isRemote = false),
          parentSpanContext = SpanContext.invalid,
          startTimeNanos = 1L,
          endTimeNanos = 2L,
          attributes = attrs,
          events = Nil,
          links = Nil,
          status = SpanStatus.Unset,
          resource = Resource.empty,
          instrumentationScope = InstrumentationScope("s")
        )
        val traceJson = json(OtlpJsonEncoder.encodeTraces(Seq(span), Resource.empty, InstrumentationScope("s")))
        val gaugeJson = json(
          OtlpJsonEncoder.encodeMetrics(
            Seq(NamedMetric("g", "", "", MetricData.GaugeData(List(GaugeDataPoint(Attributes.empty, 1L, Double.NaN))))),
            Resource.empty,
            InstrumentationScope("s")
          )
        )
        val histPoint = HistogramDataPoint(
          Attributes.empty,
          0L,
          1L,
          count = 1L,
          sum = Double.PositiveInfinity,
          min = Double.NaN,
          max = Double.NegativeInfinity,
          bucketCounts = Array(1L, 0L),
          boundaries = Array(1.0, Double.PositiveInfinity)
        )
        val histJson = json(
          OtlpJsonEncoder.encodeMetrics(
            Seq(NamedMetric("h", "", "", MetricData.HistogramData(List(histPoint)))),
            Resource.empty,
            InstrumentationScope("s")
          )
        )
        assertTrue(
          traceJson.contains("\"doubleValue\":\"NaN\""),
          traceJson.contains("\"doubleValue\":\"Infinity\""),
          traceJson.contains("\"doubleValue\":\"-Infinity\""),
          traceJson.contains("{\"doubleValue\":\"NaN\"},{\"doubleValue\":1.5}"),
          !traceJson.contains(":NaN"),
          !traceJson.contains(":Infinity"),
          gaugeJson.contains("\"asDouble\":\"NaN\""),
          histJson.contains("\"sum\":\"Infinity\""),
          histJson.contains("\"min\":\"NaN\""),
          histJson.contains("\"max\":\"-Infinity\""),
          histJson.contains("\"explicitBounds\":[1.0,\"Infinity\"]")
        )
      },
      test("omits min and max on an empty histogram point") {
        val point = HistogramDataPoint(
          Attributes.empty,
          0L,
          1L,
          count = 0L,
          sum = 0.0,
          min = Double.MaxValue,
          max = Double.MinValue,
          bucketCounts = Array(0L, 0L),
          boundaries = Array(1.0)
        )
        val out = json(
          OtlpJsonEncoder.encodeMetrics(
            Seq(NamedMetric("empty", "", "", MetricData.HistogramData(List(point)))),
            Resource.empty,
            InstrumentationScope("s")
          )
        )
        assertTrue(
          out.contains("\"count\":\"0\""),
          out.contains("\"sum\":0.0"),
          !out.contains("\"min\""),
          !out.contains("\"max\"")
        )
      },
      test("escapes CR, NUL, lone surrogates and emoji in attributes, names, scope and log stack traces") {
        val attrs = Attributes.builder
          .put("evil\n\"\\", "a\r\nb\u0000c\ud83d\ude00d")
          .build
        val record = LogRecord(
          timestampNanos = 1L,
          observedTimestampNanos = 2L,
          severity = Severity.Error,
          severityText = "ERROR",
          body = LogMessage.Simple("body\r\n\u0000"),
          attributes = attrs,
          traceIdHi = 0L,
          traceIdLo = 0L,
          spanId = 0L,
          traceFlags = 0,
          resource = Resource.empty,
          instrumentationScope = InstrumentationScope("scope\"\n"),
          throwable = Some(new FixedThrowable("trace\r\n\t\u0000"))
        )
        val out = json(OtlpJsonEncoder.encodeLogs(Seq(record), Resource.empty, InstrumentationScope("scope\"\n")))
        assertTrue(
          out.contains("{\"key\":\"evil\\n\\\"\\\\\",\"value\":{\"stringValue\":\"a\\r\\nb\\u0000c\\ud83d\\ude00d\"}}"),
          out.contains("\"body\":{\"stringValue\":\"body\\r\\n\\u0000\"}"),
          out.contains("\"scope\":{\"name\":\"scope\\\"\\n\"}"),
          out.contains("\"stringValue\":\"trace\\r\\n\\t\\u0000\""),
          !out.exists(c => c == '\n' || c == '\r' || c == '\u0000')
        )
      }
    ),
    suite("HttpSender hardening")(
      test("rejects CRLF and invalid headers without leaking configured values") {
        val sender                                                         = HttpSender.jdk(Duration.ofSeconds(1))
        val secret                                                         = "Bearer super-secret-token"
        def failMessage(url: String, headers: Map[String, String]): String =
          try {
            sender.send(url, headers, Array.emptyByteArray)
            ""
          } catch {
            case e: IllegalArgumentException => Option(e.getMessage).getOrElse("")
          }
        val badValue = failMessage("http://127.0.0.1:1/v1/traces", Map("Authorization" -> s"$secret\r\nX-Evil: 1"))
        val badName  = failMessage("http://127.0.0.1:1/v1/traces", Map("Bad Name" -> secret))
        val badUrl   = failMessage("file:///etc/passwd?token=$secret", Map.empty)
        assertTrue(
          badValue.nonEmpty && !badValue.contains(secret) && !badValue.contains("X-Evil"),
          badName.nonEmpty && !badName.contains(secret),
          badUrl.nonEmpty && !badUrl.contains(secret)
        )
      }
    ),
    suite("BatchProcessor bounds")(
      test("retains the newest items in order when the queue overflows") {
        val pe                                 = PlatformExecutor.create()
        val captured                           = new AtomicReference[List[Seq[Int]]](Nil)
        val exportFn: Seq[Int] => ExportResult = { batch =>
          captured.updateAndGet(_ :+ batch)
          ExportResult.Success
        }
        val processor =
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
          assertTrue(captured.get().flatten == (6 to 10).toList)
        } finally {
          processor.shutdown()
          pe.shutdown()
        }
      },
      test("retries after exporter exception and then succeeds") {
        val pe                                 = PlatformExecutor.create()
        val attempts                           = new java.util.concurrent.atomic.AtomicInteger(0)
        val exportFn: Seq[Int] => ExportResult = { _ =>
          if (attempts.incrementAndGet() == 1) throw new RuntimeException("boom")
          else ExportResult.Success
        }
        val processor =
          new BatchProcessor[Int](
            exportFn,
            executor = pe.executor,
            maxRetries = 2,
            flushIntervalMillis = 600000L,
            retryBaseMillis = 1L
          )
        try {
          processor.enqueue(1)
          processor.forceFlush()
          assertTrue(attempts.get() == 2)
        } finally {
          processor.shutdown()
          pe.shutdown()
        }
      }
    )
  ) @@ TestAspect.sequential
}
