---
id: schema
title: "Schema-Based Typed Access"
---

`zio-blocks-http-model-schema` adds **type-safe, validated extraction** of query parameters and headers to the core HTTP model. It provides extension methods on `QueryParams`, `Headers`, `Request`, and `Response` that automatically decode string values to typed objects using schema-based decoding with comprehensive error reporting.

Core features are built on **extension methods** — `QueryParamsSchemaOps`, `HeadersSchemaOps`, `RequestSchemaOps`, `ResponseSchemaOps` — which add typed, schema-based extraction to query parameters and headers. Complemented by error types `QueryParamError` and `HeaderError`, the module provides automatic decoding for all 30 primitive types, including `java.time`, `Currency` and `Unit`, and checks a primitive schema's `Validation` (see [Supported Types](#supported-types)).

This page covers extraction one field at a time. The module also derives whole-value codecs — a `QueryCodec[A]` or `HeaderCodec[A]` that encodes and decodes an entire case class in one call — which are documented in [Codecs](./schema-codecs.md). An absent field with a declared default, such as `limit: Int = 20`, takes that default when decoding.

## Motivation

Building HTTP handlers often requires extracting and validating query parameters or headers — "get the `userId` query parameter as a `UUID`." Without schema-based extraction, this becomes tedious and error-prone:

```scala mdoc:compile-only
import zio.http.QueryParams

// Manual extraction (error-prone, repetitive)
val params = QueryParams("userId" -> "550e8400-e29b-41d4-a716-446655440000")
val userIdStr = params.getFirst("userId")
val userId = userIdStr.fold[Either[String, java.util.UUID]](Left("Missing userId")) { s =>
  try Right(java.util.UUID.fromString(s))
  catch { case e: IllegalArgumentException => Left(s"Invalid UUID format: ${e.getMessage}") }
}
```

Every parameter requires 8+ lines of boilerplate with manual exception handling, error message creation, and type-specific parsing. UUID parsing alone involves `IllegalArgumentException` handling; multiply this across dozens of handlers extracting `UUID`, `Int`, `Boolean` parameters, and you have duplicated extraction logic everywhere — inconsistent error messages, risk of forgotten error handling, and no compile-time guarantees on correctness.

The solution is to use schema-based extraction for clean, declarative code:

```scala mdoc:compile-only
import zio.http.QueryParams
import zio.http.schema._

val params = QueryParams("userId" -> "550e8400-e29b-41d4-a716-446655440000")
val userId = params.query[java.util.UUID]("userId")  // 1 line, automatic UUID parsing + errors
```

`zio-blocks-http-model-schema` separates **extraction logic from business logic**. The module achieves this through:

- **Automatic decoding** — Pass a `Schema[T]`, get `Either[Error, T]` back. Works for all 30 primitive types out of the box, including `java.time`, `Currency` and `Unit`, and checks `Validation`. Other shapes compile but do not decode; see [Supported Types](#supported-types).
- **Explicit error handling** — `Either` forces error handling. `QueryParamError` and `HeaderError` distinguish "missing" from "malformed" cases.
- **Composable** — Works directly on `QueryParams`, `Headers`, `Request`, `Response` with zero configuration.
- **Zero-dependency** — Pure extraction layer; doesn't pull in ZIO, async runtimes, or HTTP client libraries.

This keeps HTTP request handling clean, testable, and portable across different effect systems.

```scala mdoc:invisible:reset
```

## Installation

Add the following to your `build.sbt`:

```
// ZIO Blocks http model schema module
libraryDependencies += "dev.zio" %% "zio-blocks-http-model-schema" % "@VERSION@"
```

For cross-platform projects (Scala.js):

```
// ZIO Blocks http model schema module
libraryDependencies += "dev.zio" %%% "zio-blocks-http-model-schema" % "@VERSION@"
```

Supported Scala versions: Scala 3.9 and 3.10. Scala 3.9 use `zio-blocks-http-model-schema`. On Scala 3.10 and newer, use `zio-blocks-next-http-model-schema` and add `scalacOptions += "-experimental"`, because the `zio-blocks-next-*` artifacts are compiled with `-experimental` (see [How to Add ZIO Blocks to Your Build](../../getting-started/installation.md)). It brings in `zio-blocks-http-model` and `zio-blocks-schema` transitively.

## How They Work Together

To understand how the module works, we add a **schema-based extraction layer** on top of core HTTP model types:

```
HTTP Model Types (from zio-blocks-http-model)
    ├─ QueryParams: raw string key-value pairs
    ├─ Headers: raw string header name-value pairs
    ├─ Request: contains queryParams and headers
    └─ Response: contains headers

Schema-Based Extraction (this module)
    ├─ QueryParamsSchemaOps.query[T](key) ─────┐
    ├─ HeadersSchemaOps.header[T](name) ───────┼──> primitive string codec + Validation
    ├─ RequestSchemaOps.query[T](key) ─────────┤   ├─> Right(typedValue)
    ├─ request.headers.header[T](name) ────────┤   └─> Left(error)
    └─ response.headers.header[T](name) ───────┘

Typical Workflow:
1. Parse URL or receive Request (core HTTP model)
2. Extract queryParams or headers (access raw strings)
3. Use schema methods to decode to typed values (this module)
4. Handle Either[Error, T] in business logic
```

```scala mdoc:invisible:reset
// Scope reset before Quick Showcase
```

## Quick Showcase

Setting up and extracting query parameters with type safety:

```scala mdoc
import zio.http.{Request, URL}
import zio.http.schema._

val url = URL.parse("/api/users?page=2&limit=50&sort=name").toOption.get
val request = Request.get(url)

// Extract query parameters
val pageResult = request.query[Int]("page")
val limitResult = request.query[Int]("limit")
val sortResult = request.query[String]("sort")

// Results are properly typed and decoded
(pageResult, limitResult, sortResult)

// Handle errors with pattern matching
pageResult match {
  case Right(page) => s"Page: $page"
  case Left(QueryParamError.Missing(key)) => s"Missing $key"
  case Left(QueryParamError.Malformed(key, value, cause)) => s"Bad $key: $cause"
}
```

```scala mdoc:invisible:reset
// Scope reset before Extension Classes
```

## Extension Classes

### QueryParamsSchemaOps

Extension methods for `QueryParams` to extract and decode query parameters with type safety.

#### `QueryParams#query[T]`

Extract a single query parameter value and decode it to type `T`.

**Signature:** `query[T](key: String): Either[QueryParamError, T]`

Returns `Right(value)` if the parameter exists and decoding succeeds. Returns `Left(QueryParamError.Missing(key))` if the parameter is missing. Returns `Left(QueryParamError.Malformed(...))` if the parameter exists but decoding fails, including when the primitive schema's `Validation` rejects the value. Decoding works for primitive schemas only; see [Supported Types](#supported-types).

When a query parameter is required, use `query[T]` and handle the error:

```scala mdoc
import zio.http.{URL}
import zio.http.schema._

val url = URL.parse("/search?q=zio").toOption.get
val params = url.queryParams

params.query[String]("q") match {
  case Right(q) => s"Search for: $q"
  case Left(error) => s"Error: ${error.message}"
}
```

```scala mdoc:invisible:reset
// Scope reset for next section
```

#### `QueryParams#queryAll[T]`

Extract all values for a query parameter key and decode them to type `T`.

**Signature:** `queryAll[T](key: String): Either[QueryParamError, Chunk[T]]`

Returns `Right(chunk)` with all decoded values if parameter exists and all values decode successfully. Returns `Left(QueryParamError.Missing(key))` if no values exist for the key. Returns `Left(QueryParamError.Malformed(...))` if any value fails to decode.

**Pattern: Extract Multiple Values for Same Parameter**

When a query parameter appears multiple times (e.g., `?tag=scala&tag=fp`), use `queryAll[T]`:

```scala mdoc
import zio.http.{URL}
import zio.http.schema._

val url = URL.parse("/search?tag=scala&tag=functional&tag=zio").toOption.get
val params = url.queryParams
```

Extract all values for a multi-valued parameter:

```scala mdoc
params.queryAll[String]("tag") match {
  case Right(tags) => s"Tags: ${tags.toList}"
  case Left(error) => s"Error: ${error.message}"
}
```

```scala mdoc:invisible:reset
// Scope reset for next section
```

**Short-circuit behavior:** Decoding stops at the first malformed value; only the first error is reported.

#### `QueryParams#queryOrElse[T]`

Extract a query parameter with a default fallback.

**Signature:** `queryOrElse[T](key: String, default: => T): T`

Returns the decoded value if the parameter exists and decodes successfully. Returns `default` if the parameter is missing. If the parameter exists but decoding fails, including a value rejected by the schema's `Validation`, `queryOrElse` throws `IllegalArgumentException` carrying the `QueryParamError.Malformed` message, so `?limit=abc` is not silently ignored; use `query[T]` when you want to handle the error as a value.

**Pattern: Extract with Default Fallback**

When a query parameter is optional with a sensible default, use `queryOrElse`:

```scala mdoc
import zio.http.{URL}
import zio.http.schema._

val url = URL.parse("/api/items?page=2").toOption.get
val params = url.queryParams
```

Extract with fallback defaults:

```scala mdoc
val page = params.queryOrElse[Int]("page", 1)
val limit = params.queryOrElse[Int]("limit", 20)
(page, limit)
```

```scala mdoc:invisible:reset
// Scope reset for next section
```

### HeadersSchemaOps

Extension methods for `Headers` to extract and decode header values with type safety. Uses `rawGet`/`rawGetAll` internally for raw string header access. The methods mirror those of `QueryParamsSchemaOps`, with `name` in place of `key`.

#### `Headers#header[T]`

Extract a single header value and decode it to type `T`.

**Signature:** `header[T](name: String): Either[HeaderError, T]`

Header name matching is **case-insensitive** (HTTP spec). Returns `Right(value)` on success, `Left(HeaderError.Missing(name))` if header not found, or `Left(HeaderError.Malformed(...))` if decoding fails.

Here's how to use `header[T]`:

```scala mdoc
import zio.http.Headers
import zio.http.schema._

val headers = Headers("x-user-id" -> "42", "x-api-version" -> "2")
```

Calling `header[T]` returns an `Either` with the decoded value or an error:

```scala mdoc
headers.header[Int]("x-user-id")
```

Header names are **case-insensitive**:

```scala mdoc
headers.header[Int]("X-User-ID")
```

Missing headers produce a `Missing` error:

```scala mdoc
headers.header[Int]("x-missing")
```

You can also decode with a custom `Header.Codec[A]` when the header type belongs to your domain instead of the core HTTP model:

```scala mdoc
import zio.http.{Header, Headers, ParseError}
import zio.http.schema._

object TraceIdHeader extends Header.Codec[String] {
  def name: String = "x-trace-id"
  def parse(value: String): String | ParseError =
    if (value.startsWith("trace-")) value else ParseError("trace id must start with trace-")
  def render(value: String): String = value
}

val customHeaders = Headers("x-trace-id" -> "trace-123")
customHeaders.header(TraceIdHeader)
```

```scala mdoc:invisible:reset
// Scope reset for next section
```

#### `Headers#headerAll[T]`

Extract all values for a header name and decode them to type `T`.

**Signature:** `headerAll[T](name: String): Either[HeaderError, Chunk[T]]`

HTTP allows multiple headers with the same name; this method collects and decodes all of them. Returns `Right(chunk)` with all decoded values, `Left(HeaderError.Missing(name))` if no headers exist for the name, or `Left(HeaderError.Malformed(...))` if any value fails to decode.

Here's how to extract multiple headers:

```scala mdoc
import zio.http.Headers
import zio.http.schema._

val headers = Headers("x-tag" -> "scala", "x-tag" -> "functional", "x-tag" -> "zio")
```

Extract all values for a header:

```scala mdoc
headers.headerAll[String]("x-tag")
```

Missing headers return a `Missing` error:

```scala mdoc
headers.headerAll[String]("x-missing")
```

The codec-based overload works for repeated headers as well and reports the first malformed value as `HeaderError.Malformed`:

```scala mdoc
import zio.http.{Header, Headers, ParseError}
import zio.http.schema._

object TraceIdHeader extends Header.Codec[String] {
  def name: String = "x-trace-id"
  def parse(value: String): String | ParseError =
    if (value.startsWith("trace-")) value else ParseError("trace id must start with trace-")
  def render(value: String): String = value
}

val repeatedHeaders = Headers("x-trace-id" -> "trace-1", "x-trace-id" -> "trace-2")
repeatedHeaders.headerAll(TraceIdHeader)
```

```scala mdoc:invisible:reset
// Scope reset for next section
```

#### `Headers#headerOrElse[T]`

Extract a header with a default fallback. Like `queryOrElse`, it returns `default` only when the header is missing; a value that does not decode, including one rejected by `Validation`, throws `IllegalArgumentException` carrying the `HeaderError.Malformed` message.

**Signature:** `headerOrElse[T](name: String, default: => T): T`

Use `headerOrElse[T]` when a header is optional with a sensible default:

```scala mdoc
import zio.http.Headers
import zio.http.schema._

val headers = Headers("x-count" -> "5")
```

When the header exists, it's decoded and returned:

```scala mdoc
headers.headerOrElse[Int]("x-count", 0)
```

When missing, the default is used:

```scala mdoc
headers.headerOrElse[Int]("x-missing", 0)
```

```scala mdoc:invisible:reset
// Scope reset for next section
```

### RequestSchemaOps

Extension methods for `Request` to extract query parameters and headers using the same schema-based API.

Exposes the query methods from `QueryParamsSchemaOps` and the header methods from `HeadersSchemaOps` on `Request`. The query methods and `headerAll`/`headerOrElse` work as they do on `QueryParams` and `Headers`; `header[T]` does not (see the caution below).

:::caution[Known bug in 0.0.56]
`request.header[T](name)` does not compile. `Request` already has a `header` method that takes a `Header.Codec`, and Scala uses that member instead of the extension, so the call fails with "Required: zio.http.Header.Codec[T]". Call the typed accessor on the headers instead: `request.headers.header[T](name)`. `request.headerAll[T]` and `request.headerOrElse[T]` do not clash and work on `Request`. The examples below use `request.headers`.
:::

Query parameters and headers are extracted identically; use `request.query[T]` for a query parameter and `request.headers.header[T]` or `request.headers.headerAll[T]` for a header:

```scala mdoc
import zio.http.{Request, URL}
import zio.http.schema._

val request = Request.get(URL.parse("/").toOption.get)
  .addHeader("x-user-id", "42")
  .addHeader("x-api-version", "2")
```

Extract headers from the request using the headers API:

```scala mdoc
val userId = request.headers.header[Int]("x-user-id")
val apiVersion = request.headers.headerOrElse[Int]("x-api-version", 1)
(userId, apiVersion)
```

```scala mdoc:invisible:reset
// Scope reset for next section
```

### ResponseSchemaOps

Extension methods for `Response` to extract headers using the schema-based API.

Exposes the header methods from `HeadersSchemaOps` on `Response`, except that `header[T]` does not compile (see below). Note: `Response` does not have `query*` methods (responses don't have query parameters). As with `Request`, `response.header[T](name)` does not compile in 0.0.56 (the same known bug), so use `response.headers.header[T](name)`.

`Response` provides the same header extraction methods through its headers:

```scala mdoc
import zio.http.Response
import zio.http.schema._

val response = Response.ok
  .addHeader("x-request-id", "req-12345")
  .addHeader("x-ratelimit-remaining", "99")
```

Extract a header from the response using the headers API:

```scala mdoc
response.headers.header[String]("x-request-id")
```

Use a default if the header is missing:

```scala mdoc
response.headers.headerOrElse[Int]("x-ratelimit-remaining", 100)
```

```scala mdoc:invisible:reset
// Scope reset for next section
```

## Composing Multiple Extractions

Extract multiple parameters or headers in a single operation using `Either`'s monadic operations:

```scala mdoc
import zio.http.{Request, URL}
import zio.http.schema._

val request = Request.get(URL.parse("/api/posts?userId=5&page=2").toOption.get)
```

Combine multiple extractions with a for-comprehension:

```scala mdoc
val result = for {
  userId <- request.query[Int]("userId")
  page <- request.query[Int]("page")
} yield (userId, page)
```

Handle the combined result:

```scala mdoc
result match {
  case Right((userId, page)) => s"User $userId, page $page"
  case Left(error) => s"Extraction failed: ${error.message}"
}
```

The for-comprehension short-circuits on the first error, so only the first error is reported if any extraction fails. This pattern is useful when you need multiple parameters to be present and valid before proceeding with business logic.

```scala mdoc:invisible:reset
// Scope reset before Error Handling section
```

## Error Handling

The module provides two error types for explicit error handling: `QueryParamError` and `HeaderError`.

### QueryParamError

Error type for query parameter extraction failures:

```scala mdoc:compile-only
sealed trait QueryParamError extends Product with Serializable {
  def message: String
}

object QueryParamError {
  final case class Missing(key: String) extends QueryParamError {
    def message: String = s"Missing query parameter: $key"
  }
  final case class Malformed(key: String, value: String, cause: String) extends QueryParamError {
    def message: String = s"Malformed query parameter '$key' value '$value': $cause"
  }
}
```

**Variants:**

- **`Missing(key)`** — Query parameter with name `key` is not present in the parameters
  - Example: `QueryParamError.Missing("page")` when accessing a non-existent parameter
  - Message: `"Missing query parameter: page"`

- **`Malformed(key, value, cause)`** — Query parameter with name `key` is present but decoding the `value` to the requested type fails
  - Example: `QueryParamError.Malformed("age", "abc", "Cannot parse 'abc' as Int")` when `age=abc` but `Int` was requested
  - Message: `"Malformed query parameter 'age' value 'abc': Cannot parse 'abc' as Int"`

**Accessing error messages:**

All `QueryParamError` subtypes have a `message` property for user-friendly error reporting:

```scala mdoc
import zio.http.schema._

val error: QueryParamError = QueryParamError.Malformed("page", "invalid", "Cannot parse 'invalid' as Int")
```

The message provides detailed error information:

```scala mdoc
error.message
```

### HeaderError

Error type for header extraction failures. Structurally identical to `QueryParamError`, with `name` replacing `key` and header-specific message prefixes:

```scala mdoc:compile-only
sealed trait HeaderError extends Product with Serializable {
  def message: String
}

object HeaderError {
  final case class Missing(name: String) extends HeaderError {
    def message: String = s"Missing header: $name"
  }
  final case class Malformed(name: String, value: String, cause: String) extends HeaderError {
    def message: String = s"Malformed header '$name' value '$value': $cause"
  }
}
```

**Handling patterns:**

Pattern-match on error type to distinguish "missing" from "malformed":

```scala mdoc
import zio.http.{Request, URL}
import zio.http.schema._

val request = Request.get(URL.parse("/").toOption.get)
  .addHeader("x-token", "invalid-token")
```

When you extract a header with the wrong type, you get a `Malformed` error:

```scala mdoc
request.headers.header[Int]("x-token") match {
  case Right(token) => s"Token: $token"
  case Left(HeaderError.Missing(name)) => s"Missing required header: $name"
  case Left(HeaderError.Malformed(name, value, cause)) => s"Bad header: $cause"
}
```

## Supported Types

The decoders in this module handle primitive schemas. `query[T]` and `header[T]` accept any `Schema[T]` at compile time, but a type that is not a primitive, such as `Option[T]`, a `List[T]` or a wrapper built with `Schema#transform`, still returns `Malformed` with the message "Unsupported schema type for string decoding", even for a valid value such as `?limit=5`. Decode the primitive and convert it yourself, or derive a [`QueryCodec` or `HeaderCodec`](./schema-codecs.md), which handles `Option` fields and wrappers.

The decoders check the `Validation` a primitive schema can carry after parsing. A `Schema[Int]` with a range of 1 to 100 rejects `?limit=500` with `Malformed(limit,500,Validation failed: value 500 not in range)`, and the same applies to `queryAll`, `header`, `headerAll` and the derived codecs. `queryOrElse` and `headerOrElse` throw for such a value rather than returning the default. The `Validation` string constraints (`NonEmpty`, `Empty`, `Blank`, `NonBlank`, `Length`, `Pattern`) and numeric constraints (`Positive`, `Negative`, `NonPositive`, `NonNegative`, `Range`, `Set`) are all checked.

Built-in primitive support includes:

### Primitives

- **`String`** — No decoding, raw string value
- **`Int`** — Parsed via `String#toInt`, error on invalid format
- **`Long`** — Parsed via `String#toLong`, error on invalid format
- **`Boolean`** — Parsed via `String#toBoolean` (case-insensitive; accepts "true"/"True"/"TRUE" → true and "false"/"False"/"FALSE" → false; any other value produces a Malformed error)
- **`Double`** — Parsed via `String#toDouble`, error on invalid format
- **`Float`** — Parsed via `String#toFloat`, error on invalid format
- **`Short`** — Parsed via `String#toShort`, error on invalid format
- **`Byte`** — Parsed via `String#toByte`, error on invalid format
- **`Char`** — Parses single character; returns a `Left` with error message `"Expected single character but got 'value'"` if string length ≠ 1 (differs from standard error pattern)

### Big Numbers

- **`BigInt`** — Parsed via `scala.BigInt(string)`, error on invalid format
- **`BigDecimal`** — Parsed via `scala.BigDecimal(string)`, error on invalid format

### UUID and Currency

- **`java.util.UUID`** — Parsed via `java.util.UUID.fromString(string)`, error on invalid format. On the JVM, `java.util.UUID.fromString` also accepts shortened groups such as `1-2-3-4-5`
- **`java.util.Currency`** — Parsed via `Currency.getInstance(code)` from its ISO 4217 code such as `EUR`, rendered with `toString`. On Scala.js, add the `locales-full-currencies-db` artifact to the classpath so valid ISO codes resolve, as with the `schema` module's JSON codec; otherwise every code (and even `getInstance`) fails.

### Unit

- **`Unit`** — The canonical string form `()`

### java.time

Each `java.time` type uses its canonical ISO-8601 (or enum name) string form on both decode and encode:

- **`DayOfWeek`**, **`Month`** — the enum name, such as `THURSDAY` and `NOVEMBER`
- **`Duration`** — `PT1H30M`, **`Period`** — `P1Y2M3D`
- **`Instant`** — `2026-11-05T09:15:30Z`
- **`LocalDate`** — `2026-11-05`, **`LocalTime`** — `10:15:30`, **`LocalDateTime`** — `2026-11-05T10:15:30`
- **`OffsetTime`** — `10:15:30+01:00`, **`OffsetDateTime`** — `2026-11-05T10:15:30+01:00`
- **`ZonedDateTime`** — `2026-11-05T10:15:30+01:00[Europe/Paris]`
- **`MonthDay`** — `--11-05`, **`Year`** — `2026`, **`YearMonth`** — `2026-11`
- **`ZoneId`** — `Europe/Paris`, **`ZoneOffset`** — `+01:00`

### Error Messages

Most decoding errors follow the pattern: `"Cannot parse 'value' as TypeName"`. Example error messages:

Here are common error message formats:

```
Cannot parse 'abc' as Int
Cannot parse 'notaboolean' as Boolean
Cannot parse 'not-a-uuid' as UUID
Cannot parse '12.34.56' as BigDecimal
Cannot parse 'not-a-date' as LocalDate
Validation failed: value 500 not in range
Validation failed: string does not match pattern '^[a-z]+$'
```

**Exception:** `Char` parsing uses a different error message format:

```
Expected single character but got 'multichar'
Expected single character but got ''
```

### Custom Types

In 0.0.56 only the primitive types listed above decode through `query[T]` and `header[T]`. A custom type, including one built with `Schema#transform`, returns `Malformed` (see [Supported Types](#supported-types)). To read a custom type, decode the primitive and convert it yourself, or derive a whole-value codec instead — see [Codecs](./schema-codecs.md), which maps a case class onto a whole collection of parameters or headers rather than a single value.

## See Also

- [How to Validate Query Parameters and Headers and Answer 400](../../guides/validate-query-parameters-and-headers.md) — A worked bookstore API that reads typed query parameters and headers, checks ranges, and answers bad input with a JSON 400 that names every problem
- [Codecs](./schema-codecs.md) — `QueryCodec` and `HeaderCodec`, derived from a schema, for encoding and decoding a whole value rather than one field
- [Combinators](../combinators.md) — Systematically compose and canonicalize Either types for uniform error handling across multiple query parameter or header extractions. The `Eithers` combinator canonicalizes nested Either types, making error accumulation consistent.
