---
id: index
title: "ZIO Blocks"
---

**Modular building blocks for modern Scala applications—no effect system required.**

@PROJECT_BADGES@

## Getting Started

Add a block and use it. Nothing else to wire up—no runtime to install, no effect
type to adopt:

```scala
// ZIO Blocks schema module
libraryDependencies += "dev.zio" %% "zio-blocks-schema" % "@VERSION@"
```

That line is for Scala 2.13 and Scala 3.9. On Scala 3.10 and newer, use `zio-blocks-next-schema` and add `scalacOptions += "-experimental"`. See [How to Add ZIO Blocks to Your Build](./getting-started/installation.md) for Scala.js, scala-cli, and cross-building.

```scala mdoc:compile-only
import zio.blocks.schema._

case class Person(name: String, age: Int)

object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val alice = Person("Alice", 30)

// One schema, every format
val jsonStr = alice.toJsonString                      // {"name":"Alice","age":30}
val parsed  = """{"name":"Bob","age":25}""".fromJson[Person]
```

New to ZIO Blocks? Start with [Getting Started](./getting-started/index.md), a short tour of the core ideas, and then read the [Your First Schema](./guides/your-first-schema.md) tutorial for the first hands-on lesson.

To call ZIO Blocks from a ZIO or cats-effect application, see [How to Use ZIO Blocks in a ZIO or cats-effect Application](./guides/use-zio-blocks-in-zio-or-cats-effect.md).

Every block is listed in the catalog below. Each row links to its own reference page, and the [Getting Started](./getting-started/index.md) tour explains the ideas the blocks share.

## All Blocks

Every block is published under the `dev.zio` organization. Most build for **Scala 3.9 and 3.10**
on **JVM and Scala.js**. The six foundation modules — `bytes`, `chunk`, `typeid`, `maybe`, `markdown` and
`schema` — additionally build for **Scala 2.13, on the JVM only**; every other module is Scala 3
only. Each row records its own versions.

### Web & APIs

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [MediaType](./reference/media-type.md) | `zio-blocks-mediatype` | JVM · JS | 3.x | Type-safe IANA media types with 2,600+ predefined types |
| [HTTP Model](./reference/http-model/index.md) | `zio-blocks-http-model` | JVM · JS | 3.x | Pure HTTP data model with URL parsing, headers, cookies, and forms |
| [HTTP Model Schema](./reference/http-model/schema.md) | `zio-blocks-http-model-schema` | JVM · JS | 3.x | Schema-based typed access to the HTTP model |
| [Endpoint](./reference/endpoint/index.md) | `zio-blocks-endpoint` | JVM · JS | 3.x | Type-safe HTTP endpoint descriptors with composable codecs and typed auth |
| [OpenAPI](./reference/openapi.md) | `zio-blocks-openapi` | JVM · JS | 3.x | Type-safe OpenAPI 3.1 specification generation and rendering |
| [JWT](./reference/jwt.md) | `zio-blocks-jwt` | JVM · JS | 3.x | Zero-dependency JWT signing and verification with HMAC, RSA, ECDSA and EdDSA support |
| [HTML](./reference/html.md) | `zio-blocks-html` | JVM · JS | 3.x | Type-safe HTML templating with XSS protection |
| [Datastar](./reference/datastar/index.md) | `zio-blocks-datastar` | JVM · JS | 3.x | Typed Datastar attribute and signal DSL, plus the SSE events that patch a live page |
| [HTMX](./reference/htmx/index.md) | `zio-blocks-http-htmx` | JVM · JS | 3.x | Typed HTMX DSL for compile-time-checked HTMX attributes |

### Data Access

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [SQL Module](./reference/sql/index.md) | `zio-blocks-sql` | JVM · JS | 3.x | Type-safe JDBC wrapper with schema-derived codecs and a CRUD repository |
| [ZIO Integration](./reference/sql-zio.md) | `zio-blocks-sql-zio` | JVM | 3.x | ZIO integration with `ZIO.attemptBlocking` and `ZLayer` |
| [Data Migration](./reference/data-migration.md) | `zio-blocks-data-migration` | JVM · JS | 3.x | Typed, online database schema migrations in three execution models, with no hand-written SQL |
| [Projection](./reference/projection/index.md) | `zio-blocks-projection` | JVM | 3.x | Event-sourced projections with per-entity SQLite storage |

### Streaming & Messaging

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Streams](./reference/streams/index.md) | `zio-blocks-streams` | JVM · JS | 3.x | Pull-based streaming with typed errors, zero boxing, and synchronous or asynchronous execution |

### Schemas & Serialization

JSON support is built into `zio-blocks-schema`; the modules below add further formats.

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Schema](./reference/schema/index.md) | `zio-blocks-schema` | JVM · JS | 2.13 (JVM) · 3.x | Type-safe schemas with automatic codec, optic, and validator derivation |
| [Avro Codec](./reference/schema/built-in-codecs/avro.md) | `zio-blocks-schema-avro` | JVM | 3.x | Apache Avro binary serialization with automatic schema generation |
| [BSON Codec](./reference/schema/built-in-codecs/bson.md) | `zio-blocks-schema-bson` | JVM | 3.x | MongoDB-compatible BSON serialization with native type support |
| [CSV Codec](./reference/schema/built-in-codecs/csv.md) | `zio-blocks-schema-csv` | JVM · JS | 3.x | RFC 4180-compliant CSV serialization |
| [MessagePack Codec](./reference/schema/built-in-codecs/messagepack.md) | `zio-blocks-schema-messagepack` | JVM · JS | 3.x | Compact binary serialization with optimized streaming |
| [Thrift Codec](./reference/schema/built-in-codecs/thrift.md) | `zio-blocks-schema-thrift` | JVM | 3.x | Apache Thrift binary serialization with TBinaryProtocol |
| [TOON Codec](./reference/schema/built-in-codecs/toon.md) | `zio-blocks-schema-toon` | JVM · JS | 3.x | Token-oriented notation 30–60% smaller than JSON, tuned for LLM prompts |
| [XML Codec](./reference/schema/built-in-codecs/xml.md) | `zio-blocks-schema-xml` | JVM · JS | 3.x | Zero-dependency XML serialization with fluent navigation and patching |
| [YAML Codec](./reference/schema/built-in-codecs/yaml.md) | `zio-blocks-schema-yaml` | JVM · JS | 3.x | Human-readable YAML serialization with JSON interop |

### Observability

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Telemetry](./reference/telemetry/index.md) | `zio-blocks-telemetry` | JVM · JS | 3.x | Zero-dependency OpenTelemetry-aligned tracing, logging, and metrics |
| [OTLP Export](./reference/telemetry/otel/index.md) | `zio-blocks-telemetry-otel` | JVM | 3.x | OTLP exporters bridging telemetry signals to an OpenTelemetry collector |

### Configuration & CLI

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Configuration](./reference/config/index.md) | `zio-blocks-config` | JVM · JS | 3.x | Typed configuration loading, feature flags, and rollout rules |
| [Config YAML](./reference/config/formats.md) | `zio-blocks-config-yaml` | JVM · JS | 3.x | YAML source adapter for `ConfigSource` |
| [Config JSON](./reference/config/formats.md) | `zio-blocks-config-json` | JVM · JS | 3.x | JSON source adapter for `ConfigSource` |
| [Config HOCON](./reference/config/formats.md) | `zio-blocks-config-hocon` | JVM · JS | 3.x | HOCON source adapter for `ConfigSource` |

### Resource Management

All of these ship in `zio-blocks-scope`.

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Scope](./reference/resource-management/index.md) | `zio-blocks-scope` | JVM · JS | 3.x | Compile-time safe resource boundaries that keep values from escaping their lifetime |
| [Resource](./reference/resource-management/resource.md) | `zio-blocks-scope` | JVM · JS | 3.x | Lazy recipes that pair acquisition with finalization, composable with `map`, `flatMap`, and `zip` |
| [Unscoped](./reference/resource-management/unscoped.md) | `zio-blocks-scope` | JVM · JS | 3.x | Marker typeclass for plain data that can safely leave a scope |
| [DeferHandle](./reference/resource-management/defer-handle.md) | `zio-blocks-scope` | JVM · JS | 3.x | Handle returned by `Scope.defer` for cancelling a registered finalizer |
| [Finalizer](./reference/resource-management/finalizer.md) | `zio-blocks-scope` | JVM · JS | 3.x | Minimal capability interface for registering cleanup actions |
| [Finalization](./reference/resource-management/finalization.md) | `zio-blocks-scope` | JVM · JS | 3.x | Result of running a scope's finalizers, including any cleanup errors |

### Dependency Injection

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Wire](./reference/resource-management/wire.md) | `zio-blocks-scope` | JVM · JS | 3.x | Compile-time safe recipes for constructing a service and its dependencies |
| [Context](./reference/context.md) | `zio-blocks-context` | JVM · JS | 3.x | Type-indexed heterogeneous collections |

### Concurrency & Resilience

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Async](./reference/async.md) | `zio-blocks-async` | JVM · JS | 3.x | Zero-allocation asynchronous effect type with direct-style `await` |
| [Mux](./reference/mux.mdx) | `zio-blocks-mux` | JVM · JS | 3.x | Thread-safe multiplexer for HTTP/2, QUIC, and WebSocket-style protocols |
| [RingBuffer](./reference/ringbuffer/index.mdx) | `zio-blocks-ringbuffer` | JVM · JS | 3.x | Lock-free bounded ring buffers (SPSC, SPMC, MPSC, MPMC) |

### Types & Abstractions

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Bytes](./reference/bytes.md) | `zio-blocks-bytes` | JVM · JS | 2.13 (JVM) · 3.x | Effect-free region-oriented byte sources and sinks with explicit ownership |
| [Chunk](./reference/chunk.md) | `zio-blocks-chunk` | JVM · JS | 2.13 (JVM) · 3.x | High-performance immutable indexed sequences with zero-boxing builders |
| [Maybe](./reference/maybe.md) | `zio-blocks-maybe` | JVM · JS | 2.13 (JVM) · 3.x | Optional values that store a present reference as is, without a wrapper object (Scala 3) |
| [Combinators](./reference/combinators.md) | `zio-blocks-combinators` | JVM · JS | 3.x | Compile-time composition and decomposition of tuples, eithers, and unions |
| [TypeId](./reference/typeid.md) | `zio-blocks-typeid` | JVM · JS | 2.13 (JVM) · 3.x | Compile-time type identity with rich metadata |

### Tooling & Testing

| Block | Artifact | Platform | Scala | Description |
|-------|----------|----------|-------|-------------|
| [Code Generation](./reference/codegen/index.md) | `zio-blocks-codegen` | JVM | 3.x | Generic Scala code generation IR and emitter |
| [Docs](./reference/docs.md) | `zio-blocks-markdown` | JVM · JS | 2.13 (JVM) · 3.x | GitHub Flavored Markdown parsing, rendering, and programmatic construction |
| [Smithy](./reference/smithy.md) | `zio-blocks-smithy` | JVM | 3.x | Smithy IDL parser and AST library for API modeling |

---

## Guides

- [How to Add ZIO Blocks to Your Build](./getting-started/installation.md) - Pick the modules you need and add them to an sbt or scala-cli build, for any Scala version and for Scala.js
- [Your First Schema: Round-Trip a Type Through JSON](./guides/your-first-schema.md) - Describe a type once with `Schema`, then encode, decode, and read errors
- [Your First Streaming Pipeline: Turn a Sales Log into a Report](./guides/your-first-streaming-pipeline.md) - Read a sales log with a `Stream`, parse, filter and batch it, sum it with a `Sink`, and recover from a bad line
- [Build Your First Database Repository on SQLite](./guides/your-first-sqlite-repository.md) - Connect to SQLite, derive a table and `Repo` from one schema, write your own queries, and roll back a transaction
- [Instrument a Program with Logs, Traces and Metrics](./guides/instrument-a-program-with-logs-traces-and-metrics.md) - Add structured logs, nested spans, a counter and a histogram to a batch job, switch to JSON logs, and test the spans
- [Build a Small JSON Backend from Blocks](./guides/small-json-backend-from-blocks.md) - Capstone: combine schema, config, scope, SQL, the HTTP model and telemetry into one small JSON backend
- [Share One Model Between a Scala.js Page and a JVM Server](./guides/share-one-model-between-scala-js-and-the-jvm.md) - Describe one model with `Schema`, encode it on a JVM server and decode it in Scala.js

These guides follow the learning path, from installing the library to a small working backend. The [guides index](https://zioblocks.com/guides/) on the website lists every tutorial, how-to guide, migration guide and deep dive.

## Full API Reference

Every block in the catalog above links to its own reference page. The blocks
large enough to have several pages start from an overview:

- [Schema](./reference/schema/index.md) - core type system, dynamic values, optics, validation, and schema evolution
  - [Built-in Codecs](./reference/schema/built-in-codecs/index.md) - JSON, Avro, BSON, CSV, MessagePack, Thrift, TOON, XML, and YAML
  - [Schema Evolution](./reference/schema/schema-evolution/index.md) - one-way and bidirectional type-safe conversions
- [Telemetry](./reference/telemetry/index.md) - tracing, logging, metrics, and OTLP export
- [SQL](./reference/sql/index.md) - codecs, fragments, tables, repositories, transactors, and dialects
- [Projection](./reference/projection/index.md) - event-sourced read models: `Projection[A]`, `ProjectionEngine`, and per-entity SQLite stores
- [Resource Management](./reference/resource-management/index.md) - `Scope`, `Resource`, `Wire`, `Unscoped`, and finalization
- [Streams](./reference/streams/index.md) - `Stream`, `Pipeline`, `Sink`, and the low-level readers and writers
- [Endpoint](./reference/endpoint/index.md) - endpoint descriptors, HTTP codecs, route patterns, and typed auth
- [HTTP Model](./reference/http-model/index.md) - the pure HTTP data model and its schema-based typed access
- [HTMX](./reference/htmx/index.md) - the typed HTMX attribute DSL
- [Ring Buffer](./reference/ringbuffer/index.mdx) - the SPSC, SPMC, MPSC, and MPMC variants
- [Code Generation](./reference/codegen/index.md) - the Scala code generation IR and emitter
