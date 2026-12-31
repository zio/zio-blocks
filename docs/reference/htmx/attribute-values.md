---
id: attribute-values
title: Attribute Values and Infrastructure
---

This section documents supporting attribute value types and infrastructure for the HTMX DSL. These types handle specialized data encoding, configuration, and type-class infrastructure that enables extensibility.

## Attribute Value Types

These types enable specialized data encoding and configuration:

### HxVals — Custom Values

`HxVals` represents the `hx-vals` attribute, allowing you to send custom data alongside form parameters. It accepts both schema-backed values (automatically JSON-encoded) and raw JSON:

```scala
import zio.http.htmx._
import zio.blocks.schema._
import zio.blocks.schema.json.Json

// From a schema-backed value
case class Extra(userId: Int, role: String)
HxVals.from(Extra(123, "admin"))

// From raw JSON
HxVals.json(Json.Object(Chunk("userId" -> Json.Number(123))))
```

Use `HxVals.from[T](value)` with an implicit `Schema[T]` to automatically encode any data type to JSON. First, set up a schema for your data type:

```scala mdoc:silent
import zio.blocks.html._
import zio.http.htmx._
import zio.blocks.schema._

case class RequestContext(userId: Int, sessionId: String)
object RequestContext {
  implicit val schema: Schema[RequestContext] = Schema.derived
}
```

Then use it in your form:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

form(
  hxPost := "/api/action",
  hxVals := HxVals.from(RequestContext(42, "abc123")),
  button("Submit")
)
```

Or use `HxVals.json(json)` when you already have JSON. Set up the imports first:

```scala mdoc:silent
import zio.blocks.schema.json.Json
import zio.blocks.chunk.Chunk
```

Then construct the JSON:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._
import zio.blocks.schema.json.Json
import zio.blocks.chunk.Chunk

form(
  hxPost := "/api/action",
  hxVals := HxVals.json(Json.Object(Chunk("priority" -> Json.String("high")))),
  button("Submit")
)
```

### HxHeadersValue — Custom Headers

`HxHeadersValue` represents the `hx-headers` attribute, sending custom HTTP headers with HTMX requests. Like `HxVals`, it accepts schema-backed values or raw JSON:

```scala mdoc:silent
import zio.http.htmx._
import zio.blocks.schema.json.Json
import zio.blocks.chunk.Chunk

// From raw JSON object
val example1 = HxHeadersValue.json(Json.Object(Chunk(
  "X-Custom-Header" -> Json.String("value"),
  "X-Request-ID" -> Json.String("12345")
)))

// From a schema-backed value
import zio.blocks.schema._
case class Headers(traceId: String)
object Headers {
  implicit val schema: Schema[Headers] = Schema.derived
}
val example2 = HxHeadersValue.from(Headers("xyz789"))
```

Add custom headers to all requests within an element:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._
import zio.blocks.schema.json.Json
import zio.blocks.chunk.Chunk

div(
  hxHeaders := HxHeadersValue.json(Json.Object(Chunk(
    "X-API-Key" -> Json.String("secret123"),
    "X-Client-Version" -> Json.String("2.0")
  ))),
  button(hxPost := "/action", "Request (with custom headers)")
)
```

### HxSwapOob — Out-of-Bounds Swaps

`HxSwapOob` represents the `hx-swap-oob` attribute, enabling out-of-bounds swaps that update content outside the primary request target. This allows a single response to update multiple DOM regions simultaneously.

Use `HxSwapOob(true)` for the boolean flag. `HxSwapOob(false)` and `HxSwapOob.False` leave the attribute out, so the element stays in the main response: htmx 2 has no `false` value for `hx-swap-oob`, and writing `false` would still swap the element out of band:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

div(
  id := "status-badge",
  hxSwapOob := HxSwapOob(true),
  "Ready"
)
```

Or use `HxSwapOob.using(swap)` to specify a swap strategy. htmx 2 accepts only a bare strategy or `strategy:CSS-selector` in `hx-swap-oob`, so a modifier-bearing `HxSwap`, such as `HxSwap.InnerHTML.swap(1.second)`, is rejected with an `IllegalArgumentException` instead of rendering a value htmx cannot parse:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

div(
  id := "notification",
  hxSwapOob := HxSwapOob.using(HxSwap.BeforeEnd),
  span("New notification")
)
```

Combine with a target selector:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

div(
  hxSwapOob := HxSwapOob.using(
    HxSwap.InnerHTML,
    HxTarget.css("#status")
  ),
  "Updated Status"
)
```

There is also a CSS-only overload taking a `CssSelector`, `HxSwapOob.using(HxSwap.InnerHTML, selector"#status")`. htmx resolves the `hx-swap-oob` selector from the document with no element context, so relative `HxTarget` forms (`closest`, `find`, `next`, `previous`) and `HxTarget.This` are rejected with an `IllegalArgumentException`, as is an empty selector; pass `HxTarget.css("#status")` or a non-empty `CssSelector` instead. `HxSwapOob.parse` reads the accepted forms back and rejects relative selectors, unknown strategies and modifiers.

### HxExtensions — HTMX Extensions

`HxExtensions` represents the `hx-ext` attribute, enabling HTMX extensions. Pass extension names as comma-separated values:

```scala
import zio.http.htmx._

// Enable multiple extensions
HxExtensions("json-enc", "class-tools")
```

Use in elements to opt in to extensions:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

form(
  hxPost := "/api/submit",
  hxExt := HxExtensions("json-enc", "debug"),
  button("Submit")
)
```

The `hxExt` attribute key provides a convenience builder to construct extensions:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

form(
  hxExt("json-enc", "class-tools"),
  button("Submit")
)
```

### HxAttributeNames — Attribute Disinheritance and Inheritance

`HxAttributeNames` represents the `hx-disinherit` and `hx-inherit` attributes, preventing child elements from inheriting specific HTMX attributes from their ancestors, or enabling inheritance of specific attributes when `htmx.config.disableInheritance` is on. Pass attribute names as space-separated values, or `*` for all of them:

```scala
import zio.http.htmx._

// Prevent inheriting these attributes
HxAttributeNames("hx-trigger", "hx-swap")
```

Use to override inherited attributes:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

div(
  hxPost := "/parent-action",
  hxTrigger := HxTrigger.click,
  button(
    hxDisinherit := HxAttributeNames("hx-post", "hx-trigger"),
    hxPost := "/child-action",
    hxTrigger := HxTrigger.submit,
    "Child (overrides parent)"
  )
)
```

The `hxDisinherit` attribute key provides a convenience builder:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

div(
  hxPost := "/parent-action",
  button(
    hxDisinherit("hx-post", "hx-trigger"),
    hxPost := "/child-action",
    "Child"
  )
)
```

`hxInherit` is the complement used when `htmx.config.disableInheritance` is enabled, with the same builder shape:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

div(
  hxTarget := HxTarget.css("#panel"),
  hxInherit("hx-target"),
  button(hxGet := "/panel", "Open")
)
```

### Boolean Attribute Keys

htmx 2 reads some boolean attributes by the literal value and others only by presence:

- `hxDisable` and `hxPreserve` are presence-only. `hxDisable := true` renders `hx-disable="true"` and `hxPreserve := true` renders `hx-preserve="true"`; `false` leaves the attribute out, because htmx activates them whenever the attribute is present, including `="false"`.
- `hxBoost`, `hxValidate` and `hxHistory` compare the value, so `hxBoost := true` renders `hx-boost="true"` (`false` renders `hx-boost="false"`, which overrides an inherited boost), `hxValidate := false` renders `hx-validate="false"` (the same as leaving it out), and `hxHistory := false` renders `hx-history="false"` (which keeps the page out of htmx's history cache).

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

div(
  hxDisable := false,  // no hx-disable attribute
  hxPreserve := false, // no hx-preserve attribute
  hxBoost := true
)
```

## Infrastructure Types

These types provide the internal machinery for the HTMX DSL:

### HtmxAttrKey — Typed Attribute Keys

`HtmxAttrKey[-A]` is the typed attribute key binding an attribute name to its expected value type. Unlike plain HTML attributes, HTMX attributes carry compile-time type information, preventing type mismatches.

The `HtmxAttributes` mixin provides predefined keys like `hxPost`, `hxSwap`, `hxTarget`, etc.; use these rather than constructing `HtmxAttrKey` directly. Each key enforces the correct value type:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

// hxSwap expects HxSwap; this compiles
div(hxSwap := HxSwap.InnerHTML)

// hxTarget expects HxTarget; this compiles
div(hxTarget := HxTarget.This)

// hxPost expects UrlLike (String | Path | URL); this compiles
div(hxPost := "/api/endpoint")
```

### ToHtmxValue — Type Class for Rendering

`ToHtmxValue[-A]` is the type class that renders HTMX domain values to attribute strings. It's automatically derived for types like `HxSwap`, `HxTarget`, `HxTrigger`, and basic primitives.

The module provides instances for common types out of the box:

- **Primitives:** `String`, `Boolean`, `Int`, `Long`, `Double` render to their string representations
- **Selectors:** `CssSelector` renders via its `render` method
- **URLs:** `Path` and `URL` render to encoded strings
- **HTMX domain types:** `HxSwap`, `HxTarget`, `HxTrigger`, `HxParams`, etc. render via their `render` methods
- **Schema-backed types:** `Schema[A]` instances enable `HxVals.from()` to encode any data to JSON

#### The Closed Set of Keys

The type class is for rendering the built-in value types. Each HTMX attribute key is created with a fixed value type, and `:=` takes exactly that type, so defining a `ToHtmxValue` instance for your own type does not make it assignable to any key. To render a domain value, convert it to a `String` (or to the key's value type) yourself, or call `ToHtmxValue#toHtmxValue` by hand:

```scala mdoc:compile-only
import zio.http.htmx._

val rendered: String = ToHtmxValue[String].toHtmxValue("hello")
```

#### Implicit Resolution

When you assign a value to an HTMX attribute, the type class is summoned implicitly:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

// Implicit ToHtmxValue[HxSwap] is summoned
div(hxSwap := HxSwap.InnerHTML)

// Implicit ToHtmxValue[String] is summoned
div(hxPost := "/endpoint")
```

## Integration

These types work together to provide a complete, extensible HTMX DSL. For example, a form might use multiple attribute value types:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._
import zio.blocks.schema.json.Json
import zio.blocks.chunk.Chunk
import scala.concurrent.duration._

form(
  hxPost := "/api/submit",
  hxTrigger := HxTrigger.submit,
  hxTarget := HxTarget.closest("form"),
  hxSwap := HxSwap.InnerHTML.settle(250.millis),
  hxParams := HxParams.only("name", "email"),
  hxEncoding := HxEncoding.Multipart,
  hxHeaders := HxHeadersValue.json(Json.Object(Chunk(
    "X-Request-ID" -> Json.String("12345")
  ))),
  hxVals := HxVals.from(RequestContext(42, "session-abc")),
  button("Submit")
)
```

Each attribute key is type-safe, and the `ToHtmxValue` type class ensures values render correctly to HTMX syntax.
