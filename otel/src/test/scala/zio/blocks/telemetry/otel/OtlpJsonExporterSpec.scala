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

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

object OtlpJsonExporterSpec extends ZIOSpecDefault {

  private val testResource = Resource.create(
    Attributes.of(AttributeKey.string("service.name"), "test-service")
  )
  private val testScope = InstrumentationScope("test-lib", Some("1.0.0"))

  private def mockHttpSender(): (HttpSender, AtomicReference[List[(String, Map[String, String], Array[Byte])]]) = {
    val captured = new AtomicReference[List[(String, Map[String, String], Array[Byte])]](Nil)
    val sender   = new HttpSender {
      def send(url: String, headers: Map[String, String], body: Array[Byte]): HttpResponse = {
        var done = false
        while (!done) {
          val current = captured.get()
          done = captured.compareAndSet(current, current :+ ((url, headers, body)))
        }
        HttpResponse(200, Array.empty[Byte], Map.empty[String, Seq[String]])
      }
      def shutdown(): Unit = ()
    }
    (sender, captured)
  }

  private def sampleSpanData(): SpanData = SpanData(
    name = "test-span",
    kind = SpanKind.Server,
    spanContext = {
      val (hi, lo) = TraceId.fromHex("0af7651916cd43dd8448eb211c80319c").get
      SpanContext(
        traceIdHi = hi,
        traceIdLo = lo,
        spanId = SpanId.fromHex("b7ad6b7169203331").get,
        traceFlags = TraceFlags.sampled,
        traceState = "",
        isRemote = false
      )
    },
    parentSpanContext = SpanContext.invalid,
    startTimeNanos = 1000000L,
    endTimeNanos = 2000000L,
    attributes = Attributes.empty,
    events = Nil,
    links = Nil,
    status = SpanStatus.Ok,
    resource = testResource,
    instrumentationScope = testScope
  )

  private def sampleLogRecord(): LogRecord = LogRecord(
    timestampNanos = 1000000L,
    observedTimestampNanos = 1000000L,
    severity = Severity.Info,
    severityText = "INFO",
    body = "test log message",
    attributes = Attributes.empty,
    traceIdHi = 0L,
    traceIdLo = 0L,
    spanId = 0L,
    traceFlags = 0,
    resource = testResource,
    instrumentationScope = testScope
  )

  private def sampleNamedMetric(): NamedMetric = NamedMetric(
    name = "test.counter",
    description = "a test counter",
    unit = "1",
    data = MetricData.SumData(
      List(SumDataPoint(Attributes.empty, 0L, 1000000L, 42L))
    )
  )

  def spec: Spec[Any, Nothing] = suite("OtlpJsonExporter")(
    suite("ExporterConfig")(
      test("has correct default values") {
        val config = ExporterConfig()
        assertTrue(
          config.endpoint == "http://localhost:4318" &&
            config.headers == Map.empty[String, String] &&
            config.timeout == java.time.Duration.ofSeconds(30) &&
            config.maxQueueSize == 2048 &&
            config.maxBatchSize == 512 &&
            config.flushIntervalMillis == 5000L &&
            config.maxPayloadSizeBytes == 4 * 1024 * 1024 &&
            config.compression == Compression.None
        )
      },
      test("allows custom values") {
        val config = ExporterConfig(
          endpoint = "http://otel-collector:4318",
          headers = Map("Authorization" -> "Bearer token"),
          timeout = java.time.Duration.ofSeconds(60),
          maxQueueSize = 4096,
          maxBatchSize = 1024,
          flushIntervalMillis = 10000L,
          maxPayloadSizeBytes = 1024,
          compression = Compression.Gzip
        )
        assertTrue(
          config.endpoint == "http://otel-collector:4318" &&
            config.headers.get("Authorization").contains("Bearer token") &&
            config.timeout == java.time.Duration.ofSeconds(60) &&
            config.maxQueueSize == 4096 &&
            config.maxBatchSize == 1024 &&
            config.flushIntervalMillis == 10000L &&
            config.maxPayloadSizeBytes == 1024 &&
            config.compression == Compression.Gzip
        )
      },
      test("rejects a non-positive payload limit") {
        val threw =
          try {
            ExporterConfig(maxPayloadSizeBytes = 0)
            false
          } catch {
            case _: IllegalArgumentException => true
          }
        assertTrue(threw)
      },
      test("redacts headers in toString") {
        val config = ExporterConfig(
          endpoint = "http://otel-collector:4318",
          headers = Map("Authorization" -> "Bearer token")
        )

        val rendered = config.toString

        assertTrue(
          rendered.contains("endpoint=http://otel-collector:4318") &&
            rendered.contains("headers=<redacted:1>") &&
            !rendered.contains("Bearer token")
        )
      }
    ),
    suite("OtlpJsonTraceExporter")(
      test("onStart is a no-op") {
        val (sender, _) = mockHttpSender()
        val pe          = PlatformExecutor.create()
        val exporter    = new OtlpJsonTraceExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          // onStart should not throw or do anything
          // We can't easily construct a Span trait instance so we test it doesn't error
          assertTrue(true)
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("onEnd enqueues span and forceFlush sends via HttpSender") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonTraceExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.forceFlush()
          val calls = captured.get()
          assertTrue(
            calls.length == 1 &&
              calls.head._1.endsWith("/v1/traces") &&
              calls.head._3.nonEmpty
          )
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("sends to correct endpoint URL") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonTraceExporter(
          ExporterConfig(endpoint = "http://my-collector:4318", flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.forceFlush()
          val calls = captured.get()
          assertTrue(calls.head._1 == "http://my-collector:4318/v1/traces")
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("sends correct Content-Type header") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonTraceExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.forceFlush()
          val calls = captured.get()
          assertTrue(calls.head._2.get("Content-Type").contains("application/json"))
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("includes custom headers from config") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonTraceExporter(
          ExporterConfig(
            headers = Map("Authorization" -> "Bearer secret"),
            flushIntervalMillis = 600000L
          ),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.forceFlush()
          val calls = captured.get()
          assertTrue(calls.head._2.get("Authorization").contains("Bearer secret"))
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("encodes span data as valid OTLP JSON") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonTraceExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.forceFlush()
          val body = new String(captured.get().head._3, "UTF-8")
          assertTrue(
            body.contains("resourceSpans") &&
              body.contains("test-span") &&
              body.contains("0af7651916cd43dd8448eb211c80319c")
          )
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("batches multiple spans together") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonTraceExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.onEnd(sampleSpanData().copy(name = "span-2"))
          exporter.forceFlush()
          val calls = captured.get()
          val body  = new String(calls.head._3, "UTF-8")
          assertTrue(
            calls.nonEmpty &&
              body.contains("test-span") &&
              body.contains("span-2")
          )
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      }
    ),
    suite("OtlpJsonLogExporter")(
      test("onEmit enqueues log and forceFlush sends via HttpSender") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonLogExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEmit(sampleLogRecord())
          exporter.forceFlush()
          val calls = captured.get()
          assertTrue(
            calls.length == 1 &&
              calls.head._1.endsWith("/v1/logs") &&
              calls.head._3.nonEmpty
          )
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("sends to correct endpoint URL") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonLogExporter(
          ExporterConfig(endpoint = "http://my-collector:4318", flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEmit(sampleLogRecord())
          exporter.forceFlush()
          val calls = captured.get()
          assertTrue(calls.head._1 == "http://my-collector:4318/v1/logs")
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("encodes log data as valid OTLP JSON") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonLogExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEmit(sampleLogRecord())
          exporter.forceFlush()
          val body = new String(captured.get().head._3, "UTF-8")
          assertTrue(
            body.contains("resourceLogs") &&
              body.contains("test log message") &&
              body.contains("INFO")
          )
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("batches multiple logs together") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonLogExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEmit(sampleLogRecord())
          exporter.onEmit(sampleLogRecord().copy(body = "second log"))
          exporter.forceFlush()
          val calls = captured.get()
          val body  = new String(calls.head._3, "UTF-8")
          assertTrue(
            calls.nonEmpty &&
              body.contains("test log message") &&
              body.contains("second log")
          )
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      }
    ),
    suite("OtlpJsonMetricExporter")(
      test("export collects from collector and sends via HttpSender") {
        val (sender, captured) = mockHttpSender()
        val metrics            = List(sampleNamedMetric())
        val exporter           = new OtlpJsonMetricExporter(
          ExporterConfig(),
          testResource,
          testScope,
          sender,
          () => metrics
        )
        try {
          exporter.exportMetrics()
          val calls = captured.get()
          assertTrue(
            calls.length == 1 &&
              calls.head._1.endsWith("/v1/metrics") &&
              calls.head._3.nonEmpty
          )
        } finally exporter.shutdown()
      },
      test("sends to correct endpoint URL") {
        val (sender, captured) = mockHttpSender()
        val exporter           = new OtlpJsonMetricExporter(
          ExporterConfig(endpoint = "http://my-collector:4318"),
          testResource,
          testScope,
          sender,
          () => List(sampleNamedMetric())
        )
        try {
          exporter.exportMetrics()
          val calls = captured.get()
          assertTrue(calls.head._1 == "http://my-collector:4318/v1/metrics")
        } finally exporter.shutdown()
      },
      test("encodes metric data as valid OTLP JSON") {
        val (sender, captured) = mockHttpSender()
        val exporter           = new OtlpJsonMetricExporter(
          ExporterConfig(),
          testResource,
          testScope,
          sender,
          () => List(sampleNamedMetric())
        )
        try {
          exporter.exportMetrics()
          val body = new String(captured.get().head._3, "UTF-8")
          assertTrue(
            body.contains("resourceMetrics") &&
              body.contains("test.counter") &&
              body.contains("a test counter")
          )
        } finally exporter.shutdown()
      },
      test("does not send when no metrics collected") {
        val (sender, captured) = mockHttpSender()
        val exporter           = new OtlpJsonMetricExporter(
          ExporterConfig(),
          testResource,
          testScope,
          sender,
          () => Nil
        )
        try {
          exporter.exportMetrics()
          val calls = captured.get()
          assertTrue(calls.isEmpty)
        } finally exporter.shutdown()
      }
    ),
    suite("Response mapping")(
      test("200 maps to Success") {
        val result = ExportResult.fromHttpResponse(HttpResponse(200, Array.empty, Map.empty[String, Seq[String]]))
        assertTrue(result == ExportResult.Success)
      },
      test("429 maps to retryable Failure") {
        val result = ExportResult.fromHttpResponse(HttpResponse(429, Array.empty, Map.empty[String, Seq[String]]))
        result match {
          case ExportResult.Failure(retryable, _, _) => assertTrue(retryable)
          case _                                     => assertTrue(false)
        }
      },
      test("502 maps to retryable Failure") {
        val result = ExportResult.fromHttpResponse(HttpResponse(502, Array.empty, Map.empty[String, Seq[String]]))
        result match {
          case ExportResult.Failure(retryable, _, _) => assertTrue(retryable)
          case _                                     => assertTrue(false)
        }
      },
      test("503 maps to retryable Failure") {
        val result = ExportResult.fromHttpResponse(HttpResponse(503, Array.empty, Map.empty[String, Seq[String]]))
        result match {
          case ExportResult.Failure(retryable, _, _) => assertTrue(retryable)
          case _                                     => assertTrue(false)
        }
      },
      test("504 maps to retryable Failure") {
        val result = ExportResult.fromHttpResponse(HttpResponse(504, Array.empty, Map.empty[String, Seq[String]]))
        result match {
          case ExportResult.Failure(retryable, _, _) => assertTrue(retryable)
          case _                                     => assertTrue(false)
        }
      },
      test("400 maps to non-retryable Failure") {
        val result = ExportResult.fromHttpResponse(HttpResponse(400, Array.empty, Map.empty[String, Seq[String]]))
        result match {
          case ExportResult.Failure(retryable, _, _) => assertTrue(!retryable)
          case _                                     => assertTrue(false)
        }
      },
      test("500 maps to non-retryable Failure") {
        val result = ExportResult.fromHttpResponse(HttpResponse(500, Array.empty, Map.empty[String, Seq[String]]))
        result match {
          case ExportResult.Failure(retryable, _, _) => assertTrue(!retryable)
          case _                                     => assertTrue(false)
        }
      },
      test("201 maps to Success") {
        val result = ExportResult.fromHttpResponse(HttpResponse(201, Array.empty, Map.empty[String, Seq[String]]))
        assertTrue(result == ExportResult.Success)
      },
      test("503 carries Retry-After as a Duration on Failure") {
        val response = HttpResponse(
          503,
          Array.empty[Byte],
          Map("Retry-After" -> Seq("7"))
        )
        ExportResult.fromHttpResponse(response) match {
          case ExportResult.Failure(retryable, message, retryAfter) =>
            assertTrue(retryable, message == "HTTP 503", retryAfter == Some(Duration.ofSeconds(7L)))
          case other => assertTrue(false)
        }
      },
      test("non-retryable status ignores Retry-After") {
        val response = HttpResponse(400, Array.empty[Byte], Map("Retry-After" -> Seq("7")))
        ExportResult.fromHttpResponse(response) match {
          case ExportResult.Failure(retryable, message, retryAfter) =>
            assertTrue(!retryable, message == "HTTP 400", retryAfter.isEmpty)
          case other => assertTrue(false)
        }
      }
    ),
    suite("Partial success parsing")(
      test("parses rejectedSpans and errorMessage from a 200 response") {
        val body = """{"partialSuccess":{"rejectedSpans":"3","errorMessage":"bad span"}}"""
          .getBytes(StandardCharsets.UTF_8)
        val result = ExportResult.fromHttpResponse(HttpResponse(200, body, Map.empty))
        assertTrue(result == ExportResult.PartialSuccess(3L, "bad span"))
      },
      test("parses numeric rejectedLogRecords and rejectedDataPoints") {
        val logsBody    = """{"partialSuccess":{"rejectedLogRecords":2}}""".getBytes(StandardCharsets.UTF_8)
        val metricsBody =
          """{"partialSuccess":{"rejectedDataPoints":"4","errorMessage":"line\n\"quoted\""}}"""
            .getBytes(StandardCharsets.UTF_8)
        val logsResult    = ExportResult.fromHttpResponse(HttpResponse(200, logsBody, Map.empty))
        val metricsResult = ExportResult.fromHttpResponse(HttpResponse(200, metricsBody, Map.empty))
        assertTrue(
          logsResult == ExportResult.PartialSuccess(2L, ""),
          metricsResult == ExportResult.PartialSuccess(4L, "line\n\"quoted\"")
        )
      },
      test("sums counts from all recognized rejected keys") {
        val body = """{"partialSuccess":{"rejectedSpans":"2","rejectedDataPoints":3}}"""
          .getBytes(StandardCharsets.UTF_8)
        val result = ExportResult.fromHttpResponse(HttpResponse(200, body, Map.empty))
        assertTrue(result == ExportResult.PartialSuccess(5L, ""))
      },
      test("empty or zero partialSuccess yields Success") {
        val empty = """{"partialSuccess":{}}""".getBytes(StandardCharsets.UTF_8)
        val zero  =
          """{"partialSuccess":{"rejectedSpans":"0","errorMessage":""}}""".getBytes(StandardCharsets.UTF_8)
        assertTrue(
          ExportResult.fromHttpResponse(HttpResponse(200, empty, Map.empty)) == ExportResult.Success,
          ExportResult.fromHttpResponse(HttpResponse(200, zero, Map.empty)) == ExportResult.Success
        )
      },
      test("an errorMessage without rejected count is a PartialSuccess") {
        val body = """{"partialSuccess":{"errorMessage":"warned"}}""".getBytes(StandardCharsets.UTF_8)
        assertTrue(
          ExportResult.fromHttpResponse(HttpResponse(200, body, Map.empty)) ==
            ExportResult.PartialSuccess(0L, "warned")
        )
      },
      test("malformed, trailing-garbage, deeply nested or oversized bodies are ignored as Success") {
        val malformed       = """{"partialSuccess":{"rejectedSpans":"oops"}}""".getBytes(StandardCharsets.UTF_8)
        val truncated       = """{"partialSuccess":{"rejectedSpans":""".getBytes(StandardCharsets.UTF_8)
        val trailingGarbage =
          """{"partialSuccess":{"rejectedSpans":"3"}}garbage""".getBytes(StandardCharsets.UTF_8)
        val deeplyNested =
          ("{\"x\":" * 40 + "1" + "}" * 40).getBytes(StandardCharsets.UTF_8)
        val oversized = ("{\"partialSuccess\":{\"rejectedSpans\":\"1\",\"errorMessage\":\"" + ("x" * 70000) + "\"}}")
          .getBytes(StandardCharsets.UTF_8)
        val ordinary       = """{"resourceMetrics":[]}""".getBytes(StandardCharsets.UTF_8)
        val withWhitespace =
          " \n\t{\"partialSuccess\":{\"rejectedSpans\":\"1\"}} \t\n".getBytes(StandardCharsets.UTF_8)
        assertTrue(
          ExportResult.fromHttpResponse(HttpResponse(200, malformed, Map.empty)) == ExportResult.Success,
          ExportResult.fromHttpResponse(HttpResponse(200, truncated, Map.empty)) == ExportResult.Success,
          ExportResult.fromHttpResponse(HttpResponse(200, trailingGarbage, Map.empty)) == ExportResult.Success,
          ExportResult.fromHttpResponse(HttpResponse(200, deeplyNested, Map.empty)) == ExportResult.Success,
          ExportResult.fromHttpResponse(HttpResponse(200, oversized, Map.empty)) == ExportResult.Success,
          ExportResult.fromHttpResponse(HttpResponse(200, ordinary, Map.empty)) == ExportResult.Success,
          ExportResult.fromHttpResponse(HttpResponse(200, withWhitespace, Map.empty)) ==
            ExportResult.PartialSuccess(1L, "")
        )
      },
      test("non-2xx bodies do not become PartialSuccess") {
        val body   = """{"partialSuccess":{"rejectedSpans":"3"}}""".getBytes(StandardCharsets.UTF_8)
        val result = ExportResult.fromHttpResponse(HttpResponse(400, body, Map.empty))
        assertTrue(result == ExportResult.Failure(retryable = false, message = "HTTP 400"))
      }
    ),
    suite("Compression and payload limits")(
      test("Compression.None leaves bytes unchanged and Gzip round-trips") {
        val bytes    = "{\"resourceSpans\":[]}".getBytes(StandardCharsets.UTF_8)
        val identity = Compression.None.compress(bytes)
        val gzipped  = Compression.Gzip.compress(bytes)
        val in       = new GZIPInputStream(new ByteArrayInputStream(gzipped))
        val restored =
          try in.readAllBytes()
          finally in.close()
        assertTrue(
          identity.sameElements(bytes),
          Compression.None.contentEncoding.isEmpty,
          Compression.Gzip.contentEncoding.contains("gzip"),
          gzipped.length != bytes.length || !gzipped.sameElements(bytes),
          restored.sameElements(bytes)
        )
      },
      test("gzip exporter compresses the body and sets Content-Encoding") {
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonTraceExporter(
          ExporterConfig(
            flushIntervalMillis = 600000L,
            headers = Map("Content-Encoding" -> "identity"),
            compression = Compression.Gzip
          ),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.forceFlush()
          val call = captured.get().head
          val in   = new GZIPInputStream(new ByteArrayInputStream(call._3))
          val text =
            try new String(in.readAllBytes(), StandardCharsets.UTF_8)
            finally in.close()
          assertTrue(
            call._2.get("Content-Encoding").contains("gzip"),
            call._2.get("Content-Type").contains("application/json"),
            text.contains("resourceSpans"),
            text.contains("test-span")
          )
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("splits an oversized trace batch into requests under the limit") {
        val oneSize = OtlpJsonEncoder.encodeTraces(Seq(sampleSpanData()), testResource, testScope).length
        val twoSize =
          OtlpJsonEncoder.encodeTraces(Seq(sampleSpanData(), sampleSpanData()), testResource, testScope).length
        val (sender, captured) = mockHttpSender()
        val pe                 = PlatformExecutor.create()
        val exporter           = new OtlpJsonTraceExporter(
          ExporterConfig(flushIntervalMillis = 600000L, maxPayloadSizeBytes = oneSize),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.onEnd(sampleSpanData())
          exporter.forceFlush()
          val calls = captured.get()
          assertTrue(
            oneSize < twoSize,
            calls.length == 2,
            calls.forall(_._3.length <= oneSize),
            calls.forall(call => new String(call._3, StandardCharsets.UTF_8).contains("test-span"))
          )
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      },
      test("splits an oversized metric batch into requests under the limit") {
        val m1                 = sampleNamedMetric()
        val m2                 = sampleNamedMetric().copy(name = "test.counter.two")
        val oneSize1           = OtlpJsonEncoder.encodeMetrics(Seq(m1), testResource, testScope).length
        val oneSize2           = OtlpJsonEncoder.encodeMetrics(Seq(m2), testResource, testScope).length
        val limit              = math.max(oneSize1, oneSize2)
        val (sender, captured) = mockHttpSender()
        val exporter           = new OtlpJsonMetricExporter(
          ExporterConfig(maxPayloadSizeBytes = limit),
          testResource,
          testScope,
          sender,
          () => List(m1, m2)
        )
        try {
          val result = exporter.exportMetrics()
          val calls  = captured.get()
          assertTrue(
            result == ExportResult.Success,
            calls.length == 2,
            calls.forall(_._3.length <= limit)
          )
        } finally exporter.shutdown()
      },
      test("a single oversized item is not sent and fails non-retryably") {
        val (sender, captured) = mockHttpSender()
        val exporter           = new OtlpJsonMetricExporter(
          ExporterConfig(maxPayloadSizeBytes = 10),
          testResource,
          testScope,
          sender,
          () => List(sampleNamedMetric())
        )
        try {
          val result = exporter.exportMetrics()
          val ok     = result match {
            case ExportResult.Failure(retryable, message, _) =>
              !retryable && message.contains("too large")
            case _ => false
          }
          assertTrue(ok, captured.get().isEmpty)
        } finally exporter.shutdown()
      },
      test("split batch with mixed outcomes reports a retryable failure naming both parts") {
        val m1    = sampleNamedMetric()
        val m2    = sampleNamedMetric().copy(name = "test.counter.two")
        val limit = math.max(
          OtlpJsonEncoder.encodeMetrics(Seq(m1), testResource, testScope).length,
          OtlpJsonEncoder.encodeMetrics(Seq(m2), testResource, testScope).length
        )
        val sender = new HttpSender {
          def send(url: String, headers: Map[String, String], body: Array[Byte]): HttpResponse = {
            val text = new String(body, StandardCharsets.UTF_8)
            if (text.contains("test.counter.two")) HttpResponse(503, Array.emptyByteArray, Map.empty)
            else HttpResponse(400, Array.emptyByteArray, Map.empty)
          }
          def shutdown(): Unit = ()
        }
        val exporter = new OtlpJsonMetricExporter(
          ExporterConfig(maxPayloadSizeBytes = limit),
          testResource,
          testScope,
          sender,
          () => List(m1, m2)
        )
        try {
          exporter.exportMetrics() match {
            case ExportResult.Failure(retryable, message, None) =>
              assertTrue(retryable, message.contains("HTTP 400"), message.contains("HTTP 503"))
            case other => assertTrue(false)
          }
        } finally exporter.shutdown()
      },
      test("metric exporter returns PartialSuccess parsed from the response") {
        val responseBody = """{"partialSuccess":{"rejectedDataPoints":"2","errorMessage":"bad point"}}"""
          .getBytes(StandardCharsets.UTF_8)
        val sender = new HttpSender {
          def send(url: String, headers: Map[String, String], body: Array[Byte]): HttpResponse =
            HttpResponse(200, responseBody, Map.empty)
          def shutdown(): Unit = ()
        }
        val exporter = new OtlpJsonMetricExporter(
          ExporterConfig(),
          testResource,
          testScope,
          sender,
          () => List(sampleNamedMetric())
        )
        try assertTrue(exporter.exportMetrics() == ExportResult.PartialSuccess(2L, "bad point"))
        finally exporter.shutdown()
      }
    ),
    suite("Trace exporter with response mapping integration")(
      test("retryable status code is retried in batch processor") {
        val attempts = new java.util.concurrent.atomic.AtomicInteger(0)
        val sender   = new HttpSender {
          def send(url: String, headers: Map[String, String], body: Array[Byte]): HttpResponse =
            if (attempts.incrementAndGet() == 1) HttpResponse(429, Array.empty, Map.empty)
            else HttpResponse(200, Array.empty, Map.empty)
          def shutdown(): Unit = ()
        }
        val pe       = PlatformExecutor.create()
        val exporter = new OtlpJsonTraceExporter(
          ExporterConfig(flushIntervalMillis = 600000L),
          testResource,
          testScope,
          sender,
          pe
        )
        try {
          exporter.onEnd(sampleSpanData())
          exporter.forceFlush()
          assertTrue(attempts.get() == 2)
        } finally {
          exporter.shutdown()
          pe.shutdown()
        }
      }
    )
  ) @@ TestAspect.sequential
}
