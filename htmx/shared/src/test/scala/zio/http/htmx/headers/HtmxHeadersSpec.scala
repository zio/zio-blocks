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

package zio.http.htmx.headers

import scala.concurrent.duration.DurationInt

import _root_.zio.blocks.html.CssSelector
import _root_.zio.blocks.maybe.Maybe
import _root_.zio.blocks.schema.json.Json
import _root_.zio.http.htmx.{HxSwap, HxTarget, HxUrlUpdate}
import _root_.zio.http.{Headers, ParseError, Path, Request, Response, URL}
import _root_.zio.test._

object HtmxHeadersSpec extends ZIOSpecDefault {
  def spec = suite("HtmxHeaders")(
    suite("request headers")(
      test("HxRequest parses and renders") {
        val parsed = HxRequest.parse("true")
        assertTrue(parsed == (HxRequest(true))) &&
        assertTrue(HxRequest.render(HxRequest(true)) == "true")
      },
      test("request header booleans and urls reject invalid values") {
        assertTrue(HxBoosted.parse("false") == (HxBoosted(false))) &&
        assertTrue(HxHistoryRestoreRequest.parse("TRUE") == (HxHistoryRestoreRequest(true))) &&
        assertTrue(HxRequest.parse("maybe") == ParseError("Invalid HTMX boolean header value: maybe")) &&
        assertTrue(HxCurrentUrl.parse("   ") == ParseError("Empty URL value"))
      },
      test("typed codecs expose their names, render both states and reject blank strings") {
        assertTrue(
          HxRequest(false).headerName == "hx-request",
          HxRequest(false).renderedValue == "false",
          HxBoosted(false).headerName == "hx-boosted",
          HxBoosted(false).renderedValue == "false",
          HxTargetId("panel").headerName == "hx-target",
          HxTargetId.parse("  ") == ParseError("HX-Target must be non-empty"),
          HxTargetId.render(HxTargetId("panel")) == "panel",
          HxTriggerId.parse(" ") == ParseError("HX-Trigger must be non-empty"),
          HxTriggerId.render(HxTriggerId("refresh")) == "refresh",
          HxTriggerName.parse("  ") == ParseError("HX-Trigger-Name must be non-empty"),
          HxTriggerName.render(HxTriggerName("click")) == "click"
        )
      },
      test("request boolean headers render both states") {
        assertTrue(HxBoosted.render(HxBoosted(true)) == "true") &&
        assertTrue(HxHistoryRestoreRequest.render(HxHistoryRestoreRequest(false)) == "false")
      },
      test("HxCurrentUrl parses URL-like strings") {
        val parsed = HxCurrentUrl.parse("https://zio.dev/blocks")
        assertTrue(parsed == (HxCurrentUrl("https://zio.dev/blocks"))) &&
        assertTrue(HxCurrentUrl(URL.parse("https://zio.dev/htmx").toOption.get).renderedValue == "https://zio.dev/htmx")
      },
      test("simple request headers trim values") {
        assertTrue(HxTargetId.parse(" result ") == (HxTargetId("result"))) &&
        assertTrue(HxTriggerId.parse(" trigger ") == (HxTriggerId("trigger"))) &&
        assertTrue(HxTriggerName.parse(" search ") == (HxTriggerName("search"))) &&
        assertTrue(HxPrompt.parse(" confirm delete ") == (HxPrompt("confirm delete")))
      },
      test("typed request access works through http-model") {
        val request =
          Request.get(URL.root).addHeaders(Headers(HxRequest.name -> "true", HxTriggerName.name -> "search"))
        assertTrue(request.header(HxRequest).contains(HxRequest(true))) &&
        assertTrue(request.header(HxTriggerName).contains(HxTriggerName("search")))
      }
    ),
    suite("response headers")(
      test("HxPushUrl and HxReplaceUrl parse URLs and only literal false disables") {
        assertTrue(HxPushUrl.parse("true") == (HxPushUrl(HxUrlUpdate("true")))) &&
        assertTrue(HxPushUrl.parse("/next") == (HxPushUrl(HxUrlUpdate("/next")))) &&
        assertTrue(HxReplaceUrl.parse("false") == (HxReplaceUrl(HxUrlUpdate.Disabled))) &&
        assertTrue(HxReplaceUrl.parse("FALSE") == (HxReplaceUrl(HxUrlUpdate("FALSE")))) &&
        assertTrue(HxPushUrl.parse("   ") == ParseError("Empty URL value")) &&
        assertTrue(scala.util.Try(HxPushUrl(HxUrlUpdate.Enabled)).isFailure) &&
        assertTrue(scala.util.Try(HxReplaceUrl(HxUrlUpdate.Enabled)).isFailure)
      },
      test("response boolean headers render both states") {
        assertTrue(HxRefresh.render(HxRefresh(true)) == "true") &&
        assertTrue(HxRefresh.render(HxRefresh(false)) == "false")
      },
      test("HxReswap reuses the typed swap DSL") {
        val header   = HxReswap(HxSwap.InnerHTML.swap(1.second).settle(250.millis))
        val rendered = HxReswap.render(header)
        assertTrue(rendered == "innerHTML swap:1s settle:250ms") &&
        assertTrue(HxReswap.parse(rendered) == (header))
      },
      test("HxReswap surfaces HTMX swap parse failures") {
        assertTrue(HxReswap.parse("innerHTML focus-scroll:later") == ParseError("Invalid boolean value: later"))
      },
      test("HxRetarget and HxReselect render CSS selectors") {
        assertTrue(HxRetarget.render(HxRetarget(CssSelector.id("result"))) == "#result") &&
        assertTrue(HxReselect.render(HxReselect(CssSelector.raw(".items > li"))) == ".items > li") &&
        assertTrue(HxRetarget.parse("  .panel ") == (HxRetarget(CssSelector.raw(".panel")))) &&
        assertTrue(HxReselect.parse("  #messages > li ") == (HxReselect(CssSelector.raw("#messages > li"))))
      },
      test("HxTrigger supports string and JSON payloads") {
        val jsonPayload = HxTriggerAfterSwap(HxEventPayload.JsonValue(Json.Object("message" -> Json.String("done"))))
        val rendered    = HxTriggerAfterSwap.render(jsonPayload)
        assertTrue(rendered == "{\"message\":\"done\"}") &&
        assertTrue(HxTriggerAfterSwap.parse(rendered) == (jsonPayload)) &&
        assertTrue(HxTriggerHeader.parse("refresh") == (HxTriggerHeader(HxEventPayload.Event("refresh"))))
      },
      test("HxTrigger payload parser treats only leading brace as JSON") {
        assertTrue(
          HxTriggerAfterSettle.parse("[1,2]") == (HxTriggerAfterSettle(HxEventPayload.Event("[1,2]")))
        ) &&
        assertTrue(
          HxTriggerAfterSettle.parse("{\"a\":1}") ==
            HxTriggerAfterSettle(HxEventPayload.JsonValue(Json.Object("a" -> Json.Number(1))))
        ) &&
        assertTrue(HxTriggerHeader.parse("{invalid").isInstanceOf[ParseError]) &&
        assertTrue(HxTriggerHeader.parse("   ") == ParseError("HTMX event name must be non-empty"))
      },
      test("HxLocation renders typed JSON with a CSS target") {
        val header =
          HxLocation(
            "/next",
            target = Maybe.present(HxTarget.css("#main")),
            swap = Maybe.present(HxSwap.AfterEnd)
          )
        assertTrue(
          HxLocation.render(header) == "{\"path\":\"/next\",\"target\":\"#main\",\"swap\":\"afterend\"}"
        ) && assertTrue(HxLocation.parse(HxLocation.render(header)) == (header))
      },
      test("HxLocation rejects relative or blank targets and missing path") {
        assertTrue(
          scala.util.Try(HxLocation("/next", target = Maybe.present(HxTarget.closest("section")))).isFailure
        ) &&
        assertTrue(scala.util.Try(HxLocation("/next", target = Maybe.present(HxTarget.This))).isFailure) &&
        assertTrue(
          scala.util.Try(HxLocation("/next", target = Maybe.present(HxTarget.css(CssSelector.raw(""))))).isFailure
        ) &&
        assertTrue(
          scala.util
            .Try(HxLocation(Json.Object("path" -> Json.String("/next"), "target" -> Json.String("closest section"))))
            .isFailure
        ) &&
        assertTrue(scala.util.Try(HxLocation(Json.Object("target" -> Json.String("#main")))).isFailure) &&
        assertTrue(
          HxLocation.parse("{\"path\":\"/next\",\"target\":\"closest section\"}") ==
            ParseError("HX-Location target must be a CSS selector: closest section")
        ) &&
        assertTrue(
          HxLocation.parse("{\"path\":\"/next\",\"target\":\"this\"}") ==
            ParseError("HX-Location target must be a CSS selector: this")
        ) &&
        assertTrue(
          HxLocation.parse("{\"path\":\"/next\",\"target\":1}") ==
            ParseError("HX-Location target must be a string")
        ) &&
        assertTrue(HxLocation.parse("{}") == ParseError("HX-Location must have a string path field")) &&
        assertTrue(HxLocation.parse("{\"path\":1}") == ParseError("HX-Location must have a string path field"))
      },
      test("HxLocation supports plain strings, Path and URL overloads") {
        val fromPath =
          HxLocation(
            Path("/items/1"),
            target = Maybe.present(HxTarget.css("#main")),
            swap = Maybe.present(HxSwap.Delete)
          )
        val fromUrl =
          HxLocation(URL.parse("https://zio.dev/items/1").toOption.get, target = Maybe.absent, swap = Maybe.absent)
        val fromPlain = HxLocation.parse("  /orders/1 ")
        assertTrue(
          fromPath.renderedValue == "{\"path\":\"/items/1\",\"target\":\"#main\",\"swap\":\"delete\"}"
        ) &&
        assertTrue(fromUrl.renderedValue == "{\"path\":\"https://zio.dev/items/1\"}") &&
        assertTrue(fromPlain == HxLocation("/orders/1")) &&
        assertTrue(HxLocation.parse("[(1,2)]") == HxLocation("[(1,2)]")) &&
        assertTrue(HxLocation.parse("   ") == ParseError("Empty URL value")) &&
        assertTrue(HxLocation.parse("{invalid").isInstanceOf[ParseError])
      },
      test("redirect-like response headers support trimming and URL constructors") {
        assertTrue(HxRedirect.parse(" /login ") == (HxRedirect("/login"))) &&
        assertTrue(
          HxRedirect(URL.parse("https://zio.dev/login").toOption.get).renderedValue == "https://zio.dev/login"
        ) &&
        assertTrue(HxRedirect.parse("   ") == ParseError("Empty URL value"))
      },
      test("typed response access works through http-model") {
        val response = Response.ok.addHeaders(
          Headers(HxRefresh.name -> "true", HxRedirect.name -> "/login", HxTriggerAfterSettle.name -> "done")
        )
        assertTrue(response.header(HxRefresh).contains(HxRefresh(true))) &&
        assertTrue(response.header(HxRedirect).contains(HxRedirect("/login"))) &&
        assertTrue(response.header(HxTriggerAfterSettle).contains(HxTriggerAfterSettle(HxEventPayload.Event("done"))))
      }
    )
  )
}
