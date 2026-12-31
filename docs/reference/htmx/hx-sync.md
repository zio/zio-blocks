---
id: hx-sync
title: HxSync
---

`HxSync` represents the `hx-sync` attribute, coordinating multiple HTMX requests by specifying how new requests interact with pending or running requests on a target element. This prevents race conditions and ensures predictable behavior when multiple events fire in quick succession.

Create an `HxSync` by pairing an `HxTarget` (which element to synchronize) with a `HxSyncStrategy` (how to handle conflicts):

```scala
import zio.http.htmx._

// Queue requests and send them after the one in flight finishes
HxSync(HxTarget.This, HxSyncStrategy.Queue)

// Abort the request in flight and send the new one
HxSync(HxTarget.closest("form"), HxSyncStrategy.Replace)

// Drop new requests while one is in flight
HxSync(HxTarget.This, HxSyncStrategy.Drop)

// Drop the new request if one is in flight; otherwise let a later request abort it
HxSync(HxTarget.This, HxSyncStrategy.Abort)
```

## Sync Strategies

When `hx-sync` is not set, htmx sends requests concurrently. Setting it selects an element whose requests are synchronized and a strategy for conflicts:

**`HxSyncStrategy.Queue`** queues a new request until the request in flight on the synchronized element finishes. A bare `queue` is read by htmx as `queue last`; use `QueueFirst`, `QueueLast` or `QueueAll` to make the queue mode explicit:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

input(
  hxPost := "/search",
  hxSync := HxSync(HxTarget.This, HxSyncStrategy.Queue),
  placeholder := "Search..."
)
```

**`HxSyncStrategy.QueueFirst`**, **`HxSyncStrategy.QueueLast`** and **`HxSyncStrategy.QueueAll`** render `queue first`, `queue last` and `queue all`: queue the first event that arrives while a request is in flight, keep only the last, or queue every event and send them in order:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

input(
  hxPost := "/validate",
  hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.QueueAll),
  placeholder := "Every change is validated in order"
)
```

**`HxSyncStrategy.Replace`** aborts the request in flight and sends the new one. Useful for searches and filters where the latest value is all that matters:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

input(
  hxPost := "/search",
  hxSync := HxSync(HxTarget.This, HxSyncStrategy.Replace),
  placeholder := "Live Search (only latest request sent)"
)
```

**`HxSyncStrategy.Drop`** discards new requests while one is in flight. Only the first request in a burst is sent; others are ignored. Useful for expensive operations that shouldn't be duplicated:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

button(
  hxPost := "/expensive-operation",
  hxSync := HxSync(HxTarget.This, HxSyncStrategy.Drop),
  "Process (only first request sent)"
)
```

**`HxSyncStrategy.Abort`** drops the new request if one is in flight; if none is in flight, it marks this request abortable, so a later request aborts it. htmx describes this as "abort the current request if another request occurs while it is still in flight"; use `Replace` when the new request should cancel the old one and go out immediately:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

button(
  hxPost := "/time-sensitive-action",
  hxSync := HxSync(HxTarget.This, HxSyncStrategy.Abort),
  "Execute (drop while one is in flight)"
)
```

## Target Specification

The first parameter of `HxSync` is an `HxTarget` specifying which element to synchronize. This allows coordinating requests across multiple elements:

**Synchronize the current element:**

Use `HxTarget.This` to synchronize the closest element carrying `hx-sync` (normally the element itself; for an inherited attribute, the ancestor that declares it):

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

input(
  hxPost := "/search",
  hxSync := HxSync(HxTarget.This, HxSyncStrategy.Replace),
  placeholder := "Search..."
)
```

**Synchronize a parent form:**

Synchronize across all fields in a form using `HxTarget.closest()`:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

input(
  hxPost := "/validate",
  hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.Queue),
  placeholder := "Email"
)
```

**Synchronize multiple fields at once:**

Apply the same sync strategy to multiple fields within a form:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

form(
  input(
    name := "firstName",
    hxPost := "/validate",
    hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.Queue)
  ),
  input(
    name := "email",
    hxPost := "/validate",
    hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.Queue)
  )
)
```

## Rendering & Parsing

**`render: String`** produces the literal `hx-sync` attribute value string:

```scala mdoc:compile-only
import zio.http.htmx._

HxSync(HxTarget.This, HxSyncStrategy.Queue).render     // "this:queue"
HxSync(HxTarget.closest("form"), HxSyncStrategy.Replace).render  // "closest form:replace"
```

**`HxSync.parse(value: String): Either[String, HxSync]`** parses a rendered string back into a typed `HxSync`:

```scala mdoc:compile-only
import zio.http.htmx._

HxSync.parse("this:queue")             // Right(HxSync(HxTarget.This, HxSyncStrategy.Queue))
HxSync.parse("this:queue first")       // Right(HxSync(HxTarget.This, HxSyncStrategy.QueueFirst))
HxSync.parse("closest form:replace")   // Right(HxSync(HxTarget.closest("form"), HxSyncStrategy.Replace))
```

htmx separates the target and the strategy at the first `:`, so a target selector cannot contain a `:` of its own (`input:invalid` cannot be used as a target). The parser rejects such values, and requires a strategy after the colon rather than defaulting to `drop`.

## Common Patterns

Synchronization strategies prevent race conditions in interactive forms. Here are practical usage patterns:

### Search with Last-Value-Wins

Use `Replace` to ensure only the most recent search is sent when typing quickly:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._
import scala.concurrent.duration._

input(
  hxPost := "/search",
  hxTrigger := HxTrigger.input.delay(300.millis),
  hxSync := HxSync(HxTarget.This, HxSyncStrategy.Replace),
  hxTarget := HxTarget.css("#results"),
  placeholder := "Search (only latest request sent)"
)
```

### Ordered Form Validation

Use `QueueAll` to validate form fields in the order they were changed, preventing race conditions:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

form(
  input(
    name := "username",
    hxPost := "/validate/username",
    hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.QueueAll)
  ),
  input(
    name := "email",
    hxPost := "/validate/email",
    hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.QueueAll)
  )
)
```

### Prevent Double-Submit

Use `Drop` to prevent duplicate submissions when users click a button repeatedly:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

form(
  button(
    hxPost := "/submit",
    hxSync := HxSync(HxTarget.This, HxSyncStrategy.Drop),
    "Submit (first click only)"
  )
)
```

### Replace Slow Requests

Use `Replace` for requests that shouldn't queue up, aborting the old request and sending the latest immediately:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._

button(
  hxPost := "/fetch-latest",
  hxSync := HxSync(HxTarget.This, HxSyncStrategy.Replace),
  "Fetch Latest (aborts previous)"
)
```

## Integration with Other Attributes

`HxSync` works alongside trigger and timing attributes to coordinate complex request patterns:

```scala mdoc:compile-only
import zio.blocks.html._
import zio.http.htmx._
import scala.concurrent.duration._

input(
  hxPost := "/search",
  hxTrigger := HxTrigger.input.delay(500.millis).changed,
  hxSync := HxSync(HxTarget.This, HxSyncStrategy.Replace),
  hxParams := HxParams.only("query"),
  hxTarget := HxTarget.css("#results"),
  placeholder := "Search"
)
```

The `ToHtmxValue[HxSync]` instance renders automatically, so `HxSync` values work seamlessly with the `hxSync` attribute key.
