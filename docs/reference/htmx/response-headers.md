---
id: response-headers
title: Request and Response Headers
---

`zio.http.htmx.headers` provides typed HTTP headers for the request/response side of an HTMX exchange: the headers HTMX sends with every request, and the headers a handler sets to steer the client afterward. Each header follows the same `Header` / `Header.Typed` pattern that `zio.http` applies everywhere else, so reading one from a `Request` or `Response` returns a parsed domain value instead of a raw string, and several response headers reuse the same `HxSwap`, `HxTarget`, and `HxUrlUpdate` types that back the attribute DSL, keeping the two sides of an interaction consistent.

Here are the core patterns for reading and writing HTMX headers:

```scala mdoc:compile-only
import zio.http.{Header, Headers, Request, Response, URL}
import zio.http.htmx.headers._

// Reading a request header HTMX sent
def handle(request: Request): Boolean =
  request.header(HxRequest).exists(_.enabled)

// Setting response headers that steer the client afterward
val response = Response.ok.addHeaders(
  Headers(HxRefresh.name -> "true", HxTriggerHeader.name -> "orderPlaced")
)
```

## Overview

The module splits into two directions and reuses supporting types from the attribute DSL for structured values:

| Direction | Type                     | Wire name                   | Shape                                             |
| --------- | ------------------------ | ---------------------------- | -------------------------------------------------- |
| Request   | `HxRequest`               | `hx-request`                 | `Boolean`, always `true` on an HTMX request         |
| Request   | `HxBoosted`                | `hx-boosted`                 | `Boolean`, set when the request came from `hxBoost` |
| Request   | `HxHistoryRestoreRequest`  | `hx-history-restore-request` | `Boolean`                                           |
| Request   | `HxCurrentUrl`             | `hx-current-url`             | non-empty `String` or `URL`                         |
| Request   | `HxTargetId`               | `hx-target`                  | non-empty `String` (target element id)              |
| Request   | `HxTriggerId`              | `hx-trigger`                 | non-empty `String` (triggering element id)          |
| Request   | `HxTriggerName`            | `hx-trigger-name`            | non-empty `String`                                  |
| Request   | `HxPrompt`                 | `hx-prompt`                  | `String`, trimmed                                   |
| Response  | `HxRedirect`               | `hx-redirect`                | non-empty `String` or `URL`                         |
| Response  | `HxRefresh`                | `hx-refresh`                 | `Boolean`                                           |
| Response  | `HxPushUrl`                | `hx-push-url`                | `HxUrlUpdate` (URL or `Disabled`)                   |
| Response  | `HxReplaceUrl`             | `hx-replace-url`             | `HxUrlUpdate` (URL or `Disabled`)                   |
| Response  | `HxReswap`                 | `hx-reswap`                  | `HxSwap`                                            |
| Response  | `HxRetarget`               | `hx-retarget`                | `CssSelector`                                       |
| Response  | `HxReselect`               | `hx-reselect`                | `CssSelector`                                       |
| Response  | `HxTriggerHeader`          | `hx-trigger`                 | `HxEventPayload`                                    |
| Response  | `HxTriggerAfterSettle`     | `hx-trigger-after-settle`    | `HxEventPayload`                                    |
| Response  | `HxTriggerAfterSwap`       | `hx-trigger-after-swap`      | `HxEventPayload`                                    |
| Response  | `HxLocation`               | `hx-location`                | `Json.Object` or plain URL, built from path/target/swap |

`HxTriggerId` (request) and `HxTriggerHeader` (response) share the wire name `hx-trigger` but read in opposite directions—one reports which element fired the request, the other tells the client which events to dispatch after the response arrives.

## Reading Request Headers

These headers describe the HTMX request itself: whether it came from HTMX at all, which element and value triggered it, and what the browser's current URL was. All of them parse from plain strings with no structured payload.

### Presence Flags

`HxRequest`, `HxBoosted`, and `HxHistoryRestoreRequest` are boolean headers—present with value `"true"` or `"false"`, parsed case-insensitively. Checking `HxRequest` tells you whether a request came from HTMX at all, which is the first step when a route answers with a fragment for htmx and a full page for the browser. It is not enough on its own, because htmx also sends `HX-Request: true` in two cases that need the full page:

- a link inside an `hx-boost` element sends `HX-Boosted: true`, and htmx swaps the response into `<body>` and takes the page title from it;
- a Back-button request that misses htmx's history cache sends `HX-History-Restore-Request: true`, and htmx swaps the response into `<body>` as well.

```scala mdoc:silent
import zio.http.{Headers, Request, URL}
import zio.http.htmx.headers._

val boosted = Request.get(URL.root).addHeaders(Headers(HxRequest.name -> "true", HxBoosted.name -> "true"))
```

Reading each flag back through `Request#header` parses the stored string into the typed value:

```scala mdoc
boosted.header(HxRequest)
boosted.header(HxBoosted)
```

A route that answers a fragment only when `HX-Request` is `true` must also check the other two flags:

```scala mdoc:compile-only
def wantsFragment(request: Request): Boolean =
  request.header(HxRequest).exists(_.enabled) &&
    !request.header(HxBoosted).exists(_.enabled) &&
    !request.header(HxHistoryRestoreRequest).exists(_.enabled)
```

The [Add Interactivity to a Page with HTMX](../../guides/add-interactivity-with-htmx.md) tutorial checks `HxRequest` and `HxHistoryRestoreRequest` only, which is enough for a page without `hxBoost`. [How to Return HTMX Fragments, Full Pages and Response Headers](../../guides/return-htmx-fragments-and-response-headers.md) shows the full check in a browser.

### Identifiers and Text Values

`HxTargetId`, `HxTriggerId`, and `HxTriggerName` carry the id or name of the element involved in the request; `HxCurrentUrl` carries the browser's current URL. All four trim their value and reject blank input except `HxPrompt`, which passes through any trimmed string including an empty one:

```scala mdoc:silent
import zio.http.{Headers, Request, URL}
import zio.http.htmx.headers._

val request = Request
  .get(URL.root)
  .addHeaders(Headers(HxTriggerName.name -> "search", HxCurrentUrl.name -> "https://zio.dev/blocks"))
```

Reading them back gives the trimmed values as typed headers:

```scala mdoc
request.header(HxTriggerName)
request.header(HxCurrentUrl)
```

`HxCurrentUrl` also accepts a `zio.http.URL` directly at construction time, encoding it to a string: `HxCurrentUrl(URL.parse("https://zio.dev/htmx").toOption.get)`.

## Setting Response Headers

Response headers tell HTMX what to do with a response: redirect, refresh, change what gets swapped or where, fire client-side events, or update the URL bar. Redirect, location and refresh act before any swap happens. The after-swap and after-settle triggers fire from the swap. Several reuse types already documented for the attribute DSL, so the same modifiers and constructors apply on both sides of the exchange.

### Redirecting and Refreshing

`HxRedirect` sends the browser to a new URL with a full page load, and `HxRefresh` forces a full page reload of the current URL:

```scala mdoc:silent:reset
import zio.http.{Headers, Response, URL}
import zio.http.htmx.headers._

val redirect = Response.ok.addHeaders(Headers(HxRedirect.name -> "/login", HxRefresh.name -> "true"))
```

Reading them back through `Response#header` gives the parsed values:

```scala mdoc
redirect.header(HxRedirect)
redirect.header(HxRefresh)
```

`HxRedirect` also has a `URL` constructor—`HxRedirect(URL.parse("https://zio.dev/login").toOption.get)`—that encodes the URL before storing it.

### Controlling the URL Bar

`HxPushUrl` and `HxReplaceUrl` decide whether the browser's URL bar updates after a swap. They reuse `HxUrlUpdate`, but htmx 2 reads these headers as a URL or the literal `false`; unlike the `hx-push-url` and `hx-replace-url` attributes, the headers have no `true` value and htmx would treat `true` as the relative URL `true`. `HxUrlUpdate.Enabled` is therefore rejected with an `IllegalArgumentException`; use `HxUrlUpdate.Disabled` or a `String`/`Path`/`URL`:

```scala mdoc:compile-only
import zio.http.Path
import zio.http.htmx.HxUrlUpdate
import zio.http.htmx.headers.HxPushUrl

HxPushUrl(HxUrlUpdate.Disabled)
HxPushUrl(HxUrlUpdate(Path("/orders/42")))
```

### Overriding the Swap Strategy

`HxReswap` lets a response override the `hx-swap` strategy the requesting element declared, using the identical `HxSwap` DSL—including its timing and animation modifiers—documented in [HxSwap](./hx-swap.md):

```scala mdoc:silent:reset
import scala.concurrent.duration._
import zio.http.htmx.HxSwap
import zio.http.htmx.headers.HxReswap

val header = HxReswap(HxSwap.InnerHTML.swap(1.second).settle(250.millis))
```

Rendering reproduces the raw `hx-swap` syntax, and parsing that string round-trips it back to the same header:

```scala mdoc
HxReswap.render(header)
HxReswap.parse(HxReswap.render(header)) == Right(header)
```

### Retargeting and Reselecting

`HxRetarget` overrides where the response swaps in, and `HxReselect` overrides which part of the response fragment the client applies—both take a `CssSelector` from `zio.blocks.html`, the same type `hxTarget` and `hxSelect` accept:

```scala mdoc:compile-only
import zio.blocks.html.CssSelector
import zio.http.htmx.headers.{HxReselect, HxRetarget}

HxRetarget(CssSelector.id("result"))
HxReselect(CssSelector.raw(".items > li"))
```

### Triggering Client-Side Events

`HxTriggerHeader`, `HxTriggerAfterSettle`, and `HxTriggerAfterSwap` fire HTMX events on the client—before, after settle, and after swap respectively. Each carries an `HxEventPayload`: either a plain event name or a JSON object forwarded to listeners as `event.detail`:

```scala mdoc:silent:reset
import zio.blocks.schema.json.Json
import zio.http.htmx.headers.{HxEventPayload, HxTriggerAfterSwap}

val plain = HxTriggerAfterSwap(HxEventPayload.Event("orderPlaced"))
val withDetail = HxTriggerAfterSwap(HxEventPayload.JsonValue(Json.Object("orderId" -> Json.Number(42))))
```

Rendering shows the two payload shapes side by side—a bare event name and a JSON object:

```scala mdoc
HxTriggerAfterSwap.render(plain)
HxTriggerAfterSwap.render(withDetail)
```

`HxEventPayload.parse` decides which shape it saw by inspecting the value: a leading `{` parses as a JSON object, anything else—including a leading `[`—is treated as a plain event name, and a blank value is rejected. htmx 2 reads the header as JSON only when it starts with `{`, so `HxEventPayload.JsonValue` accepts only `Json.Object`.

:::note[Why `HxTriggerHeader`, not `HxTrigger`]
The response header is named `HxTriggerHeader` rather than `HxTrigger` to avoid colliding with the attribute-DSL type documented in [HxTrigger](./hx-trigger.md)—`zio.http.htmx.HxTrigger` declares which client event fires a request, while `zio.http.htmx.headers.HxTriggerHeader` tells the client which events to dispatch after a response. Both share the wire name `hx-trigger` but never appear in the same import.
:::

### Redirecting Without a Full Navigation

`HxLocation` triggers a client-side navigation to a new path without a full page load, optionally specifying where to swap the result and how—reusing `HxTarget` and `HxSwap` from the attribute DSL:

```scala mdoc:silent:reset
import zio.blocks.maybe.Maybe
import zio.http.htmx.{HxSwap, HxTarget}
import zio.http.htmx.headers.HxLocation

val location = HxLocation(
  "/next",
  target = Maybe.present(HxTarget.css("#main")),
  swap = Maybe.present(HxSwap.AfterEnd)
)
```

htmx finds the `target` of an `HX-Location` header with `document.querySelector`, so give it a CSS selector such as `HxTarget.css("#main")`. The relative forms, `HxTarget.closest`, `find`, `next`, `previous` and `this`, cannot be resolved there: htmx fires `htmx:targetError` and does nothing, and the path is never requested. `HxLocation` rejects them with an `IllegalArgumentException` in its factories and a `ParseError` when parsing a header, so only CSS targets reach the wire.

Rendering it produces the JSON object HTMX expects on the wire:

```scala mdoc
HxLocation.render(location)
```

`HxLocation` also has overloads accepting a `zio.http.Path` or `zio.http.URL` for the first argument, encoding it the same way before building the JSON object. htmx 2 also accepts a plain URL as the header value; `HxLocation.parse` accepts both that form (turning it into a path-only object such as `{"path":"/next"}`) and a JSON object with `{"path": ..., "target": ..., "swap": ...}`. Parsing rejects malformed JSON, a missing or non-string `path`, a non-string `target`, a relative `target`, and a blank value.

## Reading and Writing Through Request and Response

Every header in this module is a `Header.Typed[H]`, so it works with the same `Request#header` / `Response#header` / `addHeader` / `addHeaders` methods `zio.http` provides everywhere else—there is no HTMX-specific accessor. Combining several response headers in one call is the common case, for example after processing a form submission:

```scala mdoc:compile-only
import zio.http.{Response, URL}
import zio.http.htmx.headers.{HxRedirect, HxTriggerHeader, HxEventPayload}

val afterSubmit = Response.ok
  .addHeader(HxRedirect(URL.parse("/orders").toOption.get))
  .addHeader(HxTriggerHeader(HxEventPayload.Event("orderPlaced")))
```

Choose the trigger header with care when the same response also carries `HX-Redirect`, `HX-Location` or `HX-Refresh`. htmx 2 handles those three before it swaps anything: it navigates or reloads and stops, so the response never reaches the swap. `HX-Trigger` still fires, but `HX-Trigger-After-Swap` and `HX-Trigger-After-Settle` never do in that case. Use `HxTriggerAfterSettle` only with a response that is swapped into the page.

Because parsing failures return `Left` rather than throwing, `Request#header`/`Response#header` return `Maybe.absent` for a header that is present but malformed, exactly as they do for any other typed header in `zio.http`—see [Header](../http-model/headers.md) for the full read/write surface these types plug into.

## Integration Points

**With the attribute DSL:** `HxReswap` and `HxLocation` reuse `HxSwap` and the CSS-only `HxTarget` forms that `hxSwap` and `hxTarget` attributes accept, and `HxRetarget` and `HxReselect` take `CssSelector` like `hxSelect`, so a value built for one side works on the other.

**With `zio.blocks.schema.json`:** `HxEventPayload.JsonValue` wraps a `zio.blocks.schema.json.Json.Object`, letting event payloads carry structured data without a separate serialization step.

**In a tutorial:** [Add Interactivity to a Page with HTMX](../../guides/add-interactivity-with-htmx.md) reads `HxRequest` and `HxHistoryRestoreRequest` to answer one URL with a full page or a fragment.

**In a how-to guide:** [How to Return HTMX Fragments, Full Pages and Response Headers](../../guides/return-htmx-fragments-and-response-headers.md) shows one URL answering with a full page or a fragment, out-of-band swaps, `HX-Trigger`, `HX-Location`, `HX-Redirect` and `HX-Refresh` after a form post, `HX-Retarget` and `HX-Reswap` for validation errors, and `HX-Replace-Url`.

**With `zio.http`:** every type here is a `Header`/`Header.Typed[H]`, the same type class the built-in HTTP headers use, so `Headers`, `Request`, and `Response` treat HTMX headers no differently than `Content-Length` or `Cache-Control`.
