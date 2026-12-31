---
id: path-codec
title: "PathCodec"
---

`PathCodec[A]` is a composable descriptor for URL path structures. It holds a tree of segment codecs connected by concatenation and fallback nodes, and provides bidirectional path conversion: `PathCodec#decode` extracts a typed value from a `Path`, returning `Either[String, A]` (the typed value or error), and `PathCodec#format` formats a typed value back to a `Path`, returning `Either[String, Path]` (the path or error). Its definition begins:

```scala
sealed trait PathCodec[A]
```

## Motivation

URL paths need both matching and generation. A routing library that only matches paths requires a separate URL-builder for links and redirects, leading to duplication and drift. `PathCodec` is bidirectional: every codec that can decode `/users/42` into `42: Int` can also format `42` back into `/users/42`. This makes it safe to use the same path definition for routing, link generation, and OpenAPI path parameter documentation.

## Structure

`PathCodec` is an ADT with four node types:

| Node        | Meaning                                                        |
| ----------- | -------------------------------------------------------------- |
| `Segment`   | A single path segment, described by a `SegmentCodec[A]`        |
| `Concat`    | Two path codecs composed sequentially with `/` or `++`         |
| `Transform` | Bidirectional type mapping over an existing codec              |
| `Fallback`  | Two literal alternatives (applies only with `orElse`)          |

## Construction

We build a `PathCodec` from smart constructors that produce typed segment nodes, from a path string, or by wrapping a `SegmentCodec` directly.

### Predefined segment constructors

The most common path building blocks are available as smart constructors on the companion:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._

val literalUsers: PathCodec[Unit]          = PathCodec.literal("users")
val intId: PathCodec[Int]                  = PathCodec.int("id")
val longId: PathCodec[Long]               = PathCodec.long("id")
val stringSlug: PathCodec[String]         = PathCodec.string("slug")
val uuidId: PathCodec[java.util.UUID]     = PathCodec.uuid("id")
val boolFlag: PathCodec[Boolean]          = PathCodec.bool("enabled")
val rest: PathCodec[zio.http.Path]        = PathCodec.trailing
```

`PathCodec.literal` validates the value — it rejects empty strings and strings containing `/` or characters requiring URL encoding.

### From a string

To build a codec from a slash-separated string of literal segments, use `PathCodec.apply`:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._

val path: PathCodec[Unit] = PathCodec("/api/v1/users")
```

This is equivalent to concatenating `PathCodec.literal` for each segment.

### From a `SegmentCodec`

To wrap a custom `SegmentCodec[A]` into a `PathCodec[A]`, use `PathCodec.apply(segment)`:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._

val combined = PathCodec(SegmentCodec.literal("v") ~ SegmentCodec.int("version"))
```

There is also an implicit conversion from `SegmentCodec[A]` to `PathCodec[A]` and from `String` to `PathCodec[Unit]`, so both can appear directly in `/` expressions.

## Marking a capture as unused with `.unused`

Sometimes a route needs to capture a segment for matching or formatting, but a downstream handler intentionally does not consume that variable. `PathCodec` instances expose `.unused`, which converts the value type to `Unit` while keeping the same path shape:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._

val userId: PathCodec[Int] = PathCodec.int("id")
val ignoredUserId: PathCodec[Unit] = PathCodec.int("id").unused
```

`.unused` converts the path codec's value type to `Unit`: the route still matches the same shape and renders `{name}` placeholders, but decoding yields `Unit` instead of the captured value, so no handler parameter is required. `format` on an unused path fails because there is no value to encode back into the ignored segment.

`PathCodec.unused` composes normally with `/` and is unaffected by `transform` / `transformOrFail` lifting.

## Composition

Path codecs compose in two ways: sequential concatenation with `/` or `++`, and literal alternatives with `orElse`.

### Sequential composition with `/` and `++`

`/` and `++` are equivalent: both concatenate two path codecs. The result type is flattened automatically (so `Unit / Int` gives `Int`, not `(Unit, Int)`), eliminating `Unit` components:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._

val route: PathCodec[Int] = PathCodec.literal("users") / PathCodec.int("id")
```

In the context of a `RoutePattern`, the same operator works directly:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._
import zio.http.Method

val pattern = Method.GET / "users" / PathCodec.int("id") / "posts"
```

### Literal alternatives with `orElse`

To match either of two literal segments, use `orElse`:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._

val either: PathCodec[Unit] =
  PathCodec.literal("users").orElse(PathCodec.literal("members"))
```

`orElse` is for literal alternatives only. Both branches must be `PathCodec[Unit]` with no captured path variables, and `PathCodec#alternatives` still validates at runtime that the branches are genuinely literal-only. In practice, use `orElse` only with `PathCodec.literal(...)` or string-literal path codecs.

## Decoding and Formatting

`PathCodec` is bidirectional: `PathCodec#decode` turns a runtime `Path` into a typed value, and `PathCodec#format` turns a typed value back into a `Path`.

### `PathCodec#decode`

To extract a typed value from a runtime `Path`:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._
import zio.http.Path

val codec = PathCodec.int("id")

val result: Either[String, Int] = codec.decode(Path("/42"))
```

`PathCodec#decode` returns `Left(message)` when no segment matches or a segment cannot be parsed.

### `PathCodec#format`

To turn a typed value into a `Path`:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._
import zio.http.Path

val codec = PathCodec.uuid("id")

val path: Either[String, Path] =
  codec.format(java.util.UUID.fromString("550e8400-e29b-41d4-a716-446655440000"))
```

### `PathCodec#matches`

To test whether a `Path` matches without extracting a value:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._
import zio.http.Path

val codec   = PathCodec.literal("users")
val matched = codec.matches(Path("/users"))
```

## Type Transformations

Use these methods to map the typed value that `PathCodec` decodes or encodes without changing the underlying path structure.

### `PathCodec#transform`

To map the decoded value to a different type without changing the path structure, use `PathCodec#transform`. Both directions must be total:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._
import zio.blocks.endpoint.PathCodec._

final case class UserId(value: Int)

val userIdCodec: PathCodec[UserId] =
  PathCodec.int("id").transform(UserId(_))(_.value)
```

### `PathCodec#transformOrFail`

When decoding or encoding can fail, use `PathCodec#transformOrFail`. A `Left` from the decode function causes the path not to match:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._

val nonNegativeInt: PathCodec[Int] =
  PathCodec.int("count").transformOrFail(
    n => if (n >= 0) Right(n) else Left(s"Expected non-negative, got $n")
  )(
    (n: Int) => Right(n)
  )
```

### Typed parameters: `PathCodec.param`

`PathCodec.param[A]("name")` captures a segment as `A` using a `PathCodecOf[A]` instance. Primitive instances exist for `Boolean`, `Int`, `Long`, `String` and `java.util.UUID`:

```scala mdoc:compile-only
import zio.blocks.endpoint._

val id: PathCodec[Int] = PathCodec.param[Int]("id")
```

A single-field case class, an `AnyVal` wrapper, or an opaque type is derived from its companion's `apply` plus an accessor returning the type of the `apply` parameter. The accessor is a `val`, a method without parameters, an extension method, or a companion method that takes the value. It is chosen as follows:

- The accessor named like the `apply` parameter is used.
- If none has that name, a single accessor that fits is used, whatever its name.
- If several fit and none has that name, derivation does not compile and the error lists them: rename one, make the others private, or provide a given `PathCodecOf`.

The field of a single-field case class is one of the accessors, even when it is private. With the usual `apply` the field has the parameter's name, so other methods of the same type are ignored. With your own converting `apply`, such as `apply(euros: Long)` over a field `total`, name the reverse conversion `euros`.

Inherited members are considered only when they are named like the `apply` parameter. `private[pkg]` members are considered only when they are so named or nothing else fits.

```scala mdoc:compile-only
import zio.blocks.endpoint._

final case class CustomerId(value: java.util.UUID)
val customer: PathCodec[CustomerId] = PathCodec.param[CustomerId]("customerId")

object AccountFixture {
  opaque type AccountId = Long
  object AccountId {
    def apply(value: Long): AccountId          = value
    extension (id: AccountId) def value: Long  = id
  }
}
import AccountFixture.*
val account: PathCodec[AccountId] = PathCodec.param[AccountId]("accountId")
```

A fallible `apply` can return `Either[String, A]` or `Option[A]`; a throwing `apply` is treated as a parse failure:

```scala mdoc:compile-only
import zio.blocks.endpoint._

object EmailFixture {
  opaque type Email = String
  object Email {
    def apply(value: String): Either[String, Email] =
      if (value.contains("@")) Right(value) else Left("invalid email")
    extension (email: Email) def value: String = email
  }
}
import EmailFixture.*
val email: PathCodec[Email] = PathCodec.param[Email]("email")
```

For explicit control, use `transform` / `transformOrFail` on a codec. Transforming a **single-capture** codec also retypes its path-variable registry entry, so name-aware consumers see the domain type:

```scala mdoc:compile-only
import zio.blocks.endpoint._

final case class OrderId(value: Long)
val order: PathCodec[OrderId] =
  PathCodec.long("orderId").transform(OrderId(_))(_.value)
```

## Rendering

`PathCodec#render` produces a human-readable path string. Dynamic segments appear as `{name}` by default:

```scala mdoc:compile-only
import zio.blocks.endpoint._
import zio.blocks.endpoint.RoutePattern._

val codec = PathCodec.literal("users") / PathCodec.int("id")
val rendered: String = codec.render
```

To use a different prefix/suffix for dynamic segments (e.g., `:id` for Express-style paths), call the lower-level `PathCodec.render(codec, prefix = ":", suffix = "")`.
