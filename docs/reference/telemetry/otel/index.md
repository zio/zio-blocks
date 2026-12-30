---
id: index
title: "OTLP Export"
description: "Send recorded telemetry out of your process to an OpenTelemetry collector, and carry trace context across service boundaries."
keywords:
  - "OpenTelemetry Protocol"
  - "Telemetry Export"
  - "Trace Propagation"
  - "OTLP"
---

The core telemetry module records signals inside your process. This module gets them out: it speaks OTLP over HTTP, so anything that accepts OpenTelemetry data — a collector, Jaeger, Tempo, a vendor's endpoint — can receive your traces, logs, and metrics.

It also carries trace context *between* processes. A trace that stops at your service boundary isn't much use, so a propagator reads and writes the standard headers that let two services contribute spans to the same trace.

## Installation

Add the module to your build file:

```scala
// ZIO Blocks telemetry otel module
libraryDependencies += "dev.zio" %% "zio-blocks-telemetry-otel" % "@VERSION@"
```

## Configuring the Endpoint and Batching

One `ExporterConfig` answers two questions for an exporter: where to send data, and how much to hold before sending it. Both matter for the same reason — a collector is a network hop away, so sending one span per request would add a round trip to every request you were trying to measure. Records accumulate and go out in batches instead.

```scala
final case class ExporterConfig(
  endpoint: String             = "http://localhost:4318",
  headers: Map[String, String] = Map.empty,
  timeout: Duration            = Duration.ofSeconds(30),
  maxQueueSize: Int            = 2048,
  maxBatchSize: Int            = 512,
  flushIntervalMillis: Long    = 5000,
  maxPayloadSizeBytes: Int     = 4 * 1024 * 1024,
  compression: Compression     = Compression.None
)
```

Every field has a default, so `ExporterConfig()` is valid and points at a collector on localhost — the usual local development setup. `endpoint` is the collector's base URL, `headers` carries whatever it needs to accept you (typically an API key or bearer token), and `timeout` is the value to pass to `HttpSender.jdk`, which bounds a single send attempt (nothing else reads it):

```scala mdoc:compile-only
import zio.blocks.telemetry.otel._
import java.time.Duration

val config = ExporterConfig(
  endpoint = "https://otlp.example.com:4318",
  headers = Map("Authorization" -> "Bearer <token>"),
  timeout = Duration.ofSeconds(10)
)
```

Headers are treated as sensitive: `toString` prints their count, never their contents, so a config logged at startup can't leak a token.

The three batching fields trade latency against overhead. `flushIntervalMillis` is how long a partial batch waits before going out anyway — lower it to see data sooner, raise it to send fewer, larger requests. `maxBatchSize` is how many records go in one request; filling a batch does not trigger a send, it only chunks what the next flush drains, so the interval is what determines when data leaves. `maxQueueSize` is how many records may be waiting at once: once the queue is over that limit each new record evicts the oldest one still queued, so recording never blocks and the queue never grows without bound. The defaults suit a service with steady moderate traffic; a high-throughput one should raise `maxQueueSize` before it starts dropping.

`maxPayloadSizeBytes` bounds the uncompressed OTLP JSON body of one request (default 4 MiB); a batch whose encoded body is over the limit is split in half and sent as several requests, and an item that alone exceeds it fails as non-retryable without being sent. `compression` is `Compression.None` by default; `Compression.Gzip` compresses request bodies and sets `Content-Encoding: gzip`. `Compression` is public so a custom loop can use `Compression#compress` and `contentEncoding` directly.

## Sending the Bytes

`HttpSender` is the one piece of the export path that actually touches the network. An exporter hands it a URL, headers, and a body of OTLP bytes; it performs the request and returns the response.

It's a separate trait so the network is replaceable. Real deployments need things a fixed HTTP client can't know about — an outbound proxy, request signing, a corporate TLS setup — and tests need the opposite: no network at all.

```scala
trait HttpSender {
  def send(url: String, headers: Map[String, String], body: Array[Byte]): HttpResponse
  def shutdown(): Unit
}

object HttpSender {
  def jdk(timeout: Duration = Duration.ofSeconds(30)): HttpSender
}

final case class HttpResponse(statusCode: Int, body: Array[Byte], headers: Map[String, Seq[String]]) {
  def firstHeader(name: String): Option[String]
  def retryAfter: Option[Duration]
  def retryAfter(clock: Clock): Option[Duration]
}
```

`HttpSender.jdk` wraps `java.net.http.HttpClient`, which ships with the JVM, so nothing is added to your dependencies. The timeout applies to both connecting and completing a request, and response bodies are read up to 64 KiB (larger bodies are truncated). `shutdown()` is where a sender releases what it holds — the JDK one holds nothing that needs closing, so its implementation does nothing:

```scala mdoc:compile-only
import zio.blocks.telemetry.otel._
import java.time.Duration

val sender = HttpSender.jdk(Duration.ofSeconds(10))
```

`send` reports a rejected export as an `HttpResponse` with a non-`2xx` status rather than as an exception, so an exporter can decide whether a failure is worth retrying. A connection that never completes still throws — `HttpSender.jdk` lets `IOException` out — and the batching layer treats such a throw as a retryable failure. Its `firstHeader(name)` looks a header up case-insensitively, and `retryAfter` parses `Retry-After` as either a count of seconds or an RFC 1123 HTTP-date (relative to the current time, or to a `Clock` for deterministic tests); a date in the past gives `Duration.ZERO`. Before opening a connection, `HttpSender.jdk` validates that the URL is an absolute `http` or `https` URL and that header names and values contain no control characters (including CR and LF); an invalid URL or header throws `IllegalArgumentException` without echoing configured header values in the message.

To write your own, implement the two methods: return a `2xx` status for a send the exporter should treat as delivered, anything else to mark it failed. Most custom senders are wrappers rather than replacements — sign the request, pick a proxy, count attempts, then delegate to `HttpSender.jdk(...)` and pass its response back.

## Propagating Context Across Services

One request usually touches several services. Your API calls an inventory service, which calls a database proxy — and you want that whole journey to read as *one* trace, not three unrelated ones.

That doesn't happen by itself. Each service starts a fresh trace unless the caller tells it which trace it is already part of, and an HTTP call carries nothing but headers. So the caller writes the current trace's identity into a header, and the receiver reads it back out and continues that trace instead of beginning its own.

A propagator does that writing and reading. The identity travels as text in a standard header, which is what lets it cross between services written in different languages:

```scala
trait Propagator {
  def extract[C](carrier: C, getter: (C, String) => Option[String]): Option[SpanContext]
  def inject[C](spanContext: SpanContext, carrier: C, setter: (C, String, String) => C): C
  def fields: Seq[String]
}
```

The carrier is whatever holds your headers — a `Map`, your framework's request type — and you supply the accessor, so no HTTP library is assumed. `fields` names the headers a propagator touches, which is what you pass to a CORS or header-allowlist configuration.

Use `W3CTraceContextPropagator` unless something upstream requires otherwise: it implements the W3C `traceparent` standard, which is what OpenTelemetry emits by default and what most backends expect. It accepts versions `00` through `fe` (rejecting `ff`), requires lowercase hex ids and flags, rejects over-long headers (over 512 characters), and validates and normalizes `tracestate` (32 members, 512 characters, W3C key/value grammar, duplicate keys collapsed); an invalid `tracestate` is dropped without losing `traceparent`, and `inject` omits invalid `tracestate`. `B3Propagator` covers Zipkin's format in two shapes — `B3Propagator.single` puts everything in one `b3` header, `B3Propagator.multi` splits it across `X-B3-TraceId`, `X-B3-SpanId`, and `X-B3-Sampled`, and also reads `X-B3-Flags`, where `1` marks a debug trace that is always sampled.

On the way out, take the active span's context and write it into a header map:

```scala mdoc:compile-only
import zio.blocks.telemetry._
import zio.blocks.telemetry.otel._

val tracer = trace.get("api-service")

tracer.span("call-inventory", SpanKind.Client) { span =>
  val headers = W3CTraceContextPropagator.inject(
    span.spanContext,
    Map.empty[String, String],
    (carrier: Map[String, String], k: String, v: String) => carrier + (k -> v)
  )
  // headers now holds "traceparent" -> "00-<traceId>-<spanId>-01"
  headers
}
```

On the way in, `extract` returns `None` for a missing header or one it cannot parse; check `SpanContext#isValid`, since `B3Propagator.single` returns an invalid context for a sampling-only header. A request without trace context simply starts its own trace. An extracted context is marked `isRemote = true`, which is how you tell a continued trace from one that started locally.

Extracting isn't enough on its own, though — the context has to be *active* while your handler runs, or the span you open won't attach to it. Hold the `ContextStorage` you gave the provider and scope the remote context around the work:

```scala mdoc:compile-only
import zio.blocks.telemetry._
import zio.blocks.telemetry.otel._

val storage = ContextStorage.create[Option[SpanContext]](None)
trace.install(TracerProvider.builder.setContextStorage(storage).build())

val tracer = trace.get("api-service")

val parent: Option[SpanContext] =
  W3CTraceContextPropagator.extract(
    Map("traceparent" -> "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"),
    (m: Map[String, String], k: String) => m.get(k)
  )

storage.scoped(parent) {
  tracer.span("handle-checkout", SpanKind.Server) { span =>
    span.setAttribute("http.route", "/checkout")
  }
}
```

Create the storage yourself: a provider's own is internal, so there's no reaching it after the fact. Note also that `trace.get` binds to whichever provider is installed when it runs, so take your tracers after `trace.install`.

## Exporting Traces, Logs, and Metrics

The exporters that carry each signal to a collector are internal to this module: `OtlpJsonTraceExporter`, `OtlpJsonLogExporter`, and `OtlpJsonMetricExporter` are `private[otel]`, as is the `BatchProcessor` that batches records before a send. There is no public way to construct one yet.

The pieces they are built from *are* public, though, so exporting does not have to wait for that entry point. `OtlpJsonEncoder` produces OTLP JSON bytes from recorded signals, `HttpSender` transmits them, and `ExportResult` says whether a failed send is worth retrying and whether a `2xx` response reported partial success (rejected items). See [Building an Exporter](./custom-exporter.md) for the encoder, the result type, and a worked flush function.

For development and testing, the core module's in-process destinations avoid the network entirely: [`log.writer`](../logging/index.md) for formatted output, [`trace.collectedSpans`](../tracing/index.md) for recorded spans, and [`metric.reader`](../metrics/index.md) for measurement snapshots. The [Telemetry Guide](../../../guides/telemetry-guide.md) sketches the intended shape of the wiring once a public exporter lands.

## Threading Context Through `Context[R]`

`Propagator` moves trace context between processes. `OtelContext` moves it *within* one, across code that threads dependencies through `Context[R]` rather than reading an ambient storage:

```scala
final case class OtelContext(spanContext: Option[SpanContext])

object OtelContext {
  def current(storage: ContextStorage[Option[SpanContext]]): OtelContext
  def withSpan[A](span: Span, storage: ContextStorage[Option[SpanContext]])(f: => A): A
}
```

`OtelContext.current` snapshots whatever span context is active in a storage, giving a plain value that can be placed into a `Context[R & OtelContext]` and passed along like any other dependency:

```scala mdoc:compile-only
import zio.blocks.telemetry._
import zio.blocks.telemetry.otel._

val storage = ContextStorage.create[Option[SpanContext]](None)
val snapshot = OtelContext.current(storage)
```

`OtelContext.withSpan` is the inverse: it makes a span's context active for the duration of a block and restores the previous value afterwards, including when the block throws:

```scala mdoc:compile-only
import zio.blocks.telemetry._
import zio.blocks.telemetry.otel._

val storage = ContextStorage.create[Option[SpanContext]](None)
val tracer  = trace.get("api-service")

tracer.span("handle-request", SpanKind.Server) { span =>
  OtelContext.withSpan(span, storage) {
    // anything reading `storage` here sees this span's context
    OtelContext.current(storage)
  }
}
```

An `IsNominalType[OtelContext]` instance is provided, which is what lets the type be used as a `Context` key.

## See Also

- [How to Correlate Logs and Traces Across Services](../../../guides/correlate-logs-and-traces.md) — inject and extract `traceparent` on an http-model `Request`, continue the trace in the receiving service, and keep log lines correlated across threads
- [Building an Exporter](./custom-exporter.md) — `OtlpJsonEncoder`, `ExportResult`, and a worked flush function
- [AttributeValue](../common/any-value.md) — the eight attribute kinds this exporter maps onto OTLP's `AnyValue` JSON shape
- [Tracing](../tracing/index.md) — opening the spans this module exports, and [`SpanContext`](../tracing/span-context.md), the identity a propagator moves
- [Telemetry Reference](../index.md) — the core module that records what this one exports
