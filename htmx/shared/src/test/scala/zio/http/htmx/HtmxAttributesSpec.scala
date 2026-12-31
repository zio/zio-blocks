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

package zio.http.htmx

import scala.concurrent.duration.DurationInt

import _root_.zio.blocks.html._
import _root_.zio.blocks.schema.Schema
import _root_.zio.blocks.schema.json.Json
import _root_.zio.test._
import _root_.zio.http.{Path, URL}

object HtmxAttributesSpec extends ZIOSpecDefault {

  final case class SearchInput(query: String, page: Int)
  object SearchInput {
    implicit val schema: Schema[SearchInput] = Schema.derived
  }

  def spec = suite("HtmxAttributes")(
    test("hxGet accepts relative string paths") {
      val result = div(hxGet := "/search").render
      assertTrue(result == """<div hx-get="/search"></div>""")
    },
    test("htmx URL attributes reuse HTML URL sanitization") {
      val result = div(hxGet := "javascript:alert(1)", hxReplaceUrl := HxUrlUpdate("javascript:evil()")).render
      assertTrue(
        result == """<div hx-get="unsafe:javascript:alert(1)" hx-replace-url="unsafe:javascript:evil()"></div>"""
      )
    },
    test("hxPost accepts Path values") {
      val result = form(hxPost := Path("/search")).render
      assertTrue(result == """<form hx-post="/search"></form>""")
    },
    test("hxDelete accepts URL values") {
      val result = button(hxDelete := URL.fromPath(Path("/items/1"))).render
      assertTrue(result == """<button hx-delete="/items/1"></button>""")
    },
    test("hxSwap renders typed swap modifiers") {
      val result = div(hxSwap := HxSwap.InnerHTML.swap(1.second).settle(500.millis).transition).render
      assertTrue(result == """<div hx-swap="innerHTML swap:1s settle:500ms transition:true"></div>""")
    },
    test("hxSwap parses and renders all modifier variants") {
      val parsed = HxSwap.parse(
        "outerHTML swap:2s settle:250ms transition:true scroll:bottom show:top ignoreTitle:true focus-scroll:false"
      )
      assertTrue(
        parsed == Right(
          HxSwap.OuterHTML
            .swap(2.seconds)
            .settle(250.millis)
            .transition
            .scroll(HxSwap.ScrollPosition.Bottom)
            .show(HxSwap.ShowPosition.Top)
            .ignoreTitle
            .focusScroll(false)
        )
      ) &&
      assertTrue(
        parsed.map(_.render) == Right(
          "outerHTML swap:2s settle:250ms transition:true scroll:bottom show:top ignoreTitle:true focus-scroll:false"
        )
      )
    },
    test("hxSwap parses remaining valid modifier branches") {
      val parsed = HxSwap.parse("beforeend scroll:top show:bottom focus-scroll:true")
      assertTrue(
        parsed == Right(
          HxSwap.BeforeEnd
            .scroll(HxSwap.ScrollPosition.Top)
            .show(HxSwap.ShowPosition.Bottom)
            .focusScroll(true)
        )
      ) &&
      assertTrue(HxSwap.parse("innerHTML focusScroll:true") == Right(HxSwap.InnerHTML.focusScroll(true))) &&
      assertTrue(HxSwap.parse("innerHTML transition:false ignoreTitle:false") == Right(HxSwap.InnerHTML)) &&
      assertTrue(HxSwap.parse("innerHTML show:none") == Right(HxSwap.InnerHTML.show(HxSwap.ShowPosition.None_)))
    },
    test("hxSwap renders and parses targeted scroll and show modifiers") {
      val swap = HxSwap.InnerHTML
        .scroll(HxTarget.css("#panel"), HxSwap.ScrollPosition.Bottom)
        .show(HxTarget.css("window"), HxSwap.ShowPosition.Top)
      val rendered = swap.render
      assertTrue(rendered == "innerHTML scroll:#panel:bottom show:window:top") &&
      assertTrue(HxSwap.parse(rendered) == Right(swap)) &&
      assertTrue(
        HxSwap.parse("innerHTML scroll:closest(section):top") == Right(
          HxSwap.InnerHTML.scroll(HxTarget.css("closest(section)"), HxSwap.ScrollPosition.Top)
        )
      ) &&
      assertTrue(
        HxSwap.InnerHTML.show(HxSwap.ShowPosition.None_).render == "innerHTML show:none"
      )
    },
    test("hxSwap rejects relative this and whitespace-bearing targets for targeted scroll and show") {
      assertTrue(scala.util.Try(HxSwap.InnerHTML.scroll(HxTarget.This, HxSwap.ScrollPosition.Top)).isFailure) &&
      assertTrue(scala.util.Try(HxSwap.InnerHTML.show(HxTarget.This, HxSwap.ShowPosition.Top)).isFailure) &&
      assertTrue(
        scala.util.Try(HxSwap.InnerHTML.scroll(HxTarget.closest("form"), HxSwap.ScrollPosition.Top)).isFailure
      ) &&
      assertTrue(
        scala.util.Try(HxSwap.InnerHTML.scroll(HxTarget.find(".panel"), HxSwap.ScrollPosition.Top)).isFailure
      ) &&
      assertTrue(
        scala.util.Try(HxSwap.InnerHTML.scroll(HxTarget.next(".item"), HxSwap.ScrollPosition.Top)).isFailure
      ) &&
      assertTrue(
        scala.util.Try(HxSwap.InnerHTML.show(HxTarget.previous(".item"), HxSwap.ShowPosition.Top)).isFailure
      ) &&
      assertTrue(
        scala.util.Try(HxSwap.InnerHTML.scroll(HxTarget.css("#panel tbody"), HxSwap.ScrollPosition.Top)).isFailure
      ) &&
      assertTrue(HxSwap.parse("innerHTML scroll:this:top") == Left("Invalid HTMX scroll target: this")) &&
      assertTrue(HxSwap.parse("innerHTML show:this:bottom") == Left("Invalid HTMX show target: this")) &&
      assertTrue(
        HxSwap.InnerHTML.scroll(HxTarget.next, HxSwap.ScrollPosition.Bottom).render == "innerHTML scroll:next:bottom"
      ) &&
      assertTrue(
        HxSwap.InnerHTML.show(HxTarget.previous, HxSwap.ShowPosition.Top).render == "innerHTML show:previous:top"
      ) &&
      assertTrue(
        HxSwap.parse(HxSwap.InnerHTML.scroll(HxTarget.next, HxSwap.ScrollPosition.Bottom).render) ==
          Right(HxSwap.InnerHTML.scroll(HxTarget.next, HxSwap.ScrollPosition.Bottom))
      )
    },
    test("hxSwap rendered values parse back to the same swap") {
      val modifiers: List[HxSwap => HxSwap] = List(
        identity,
        _.swap(1.second),
        _.settle(250.millis),
        _.transition,
        _.ignoreTitle,
        _.focusScroll(true),
        _.focusScroll(false),
        _.scroll(HxSwap.ScrollPosition.Top),
        _.scroll(HxSwap.ScrollPosition.Bottom),
        _.scroll(HxTarget.css("#panel"), HxSwap.ScrollPosition.Bottom),
        _.scroll(HxTarget.next, HxSwap.ScrollPosition.Bottom),
        _.show(HxSwap.ShowPosition.Top),
        _.show(HxSwap.ShowPosition.Bottom),
        _.show(HxSwap.ShowPosition.None_),
        _.show(HxTarget.css("window"), HxSwap.ShowPosition.Top),
        _.show(HxTarget.previous, HxSwap.ShowPosition.Bottom),
        s => s.swap(1.second).settle(250.millis).transition.scroll(HxSwap.ScrollPosition.Top).focusScroll(false)
      )
      val rendered = for {
        strategy <- HxSwap.Strategy.all
        modifier <- modifiers
      } yield {
        val swap = modifier(HxSwap.Value(strategy))
        swap.render -> HxSwap.parse(swap.render)
      }
      assertTrue(rendered.forall { case (text, parsed) => parsed.map(_.render) == Right(text) })
    },
    test("hxSwap parse failures are descriptive") {
      assertTrue(HxSwap.parse("") == Left("Empty HTMX swap value")) &&
      assertTrue(HxSwap.parse("bogus") == Left("Unknown HTMX swap strategy: bogus")) &&
      assertTrue(HxSwap.parse("innerHTML swap:later") == Left("Unsupported HTMX duration: later")) &&
      assertTrue(HxSwap.parse("innerHTML swap:abcms") == Left("Invalid number: abc")) &&
      assertTrue(HxSwap.parse("innerHTML swap:-1s") == Left("HTMX duration must be non-negative: -1")) &&
      assertTrue(HxSwap.parse("innerHTML settle:10m") == Left("Unsupported HTMX duration: 10m")) &&
      assertTrue(HxSwap.parse("innerHTML scroll:middle") == Left("Invalid HTMX scroll position: middle")) &&
      assertTrue(HxSwap.parse("innerHTML show:center") == Left("Invalid HTMX show position: center")) &&
      assertTrue(HxSwap.parse("innerHTML scroll::top") == Left("HTMX target selector must be non-empty")) &&
      assertTrue(HxSwap.parse("innerHTML focus-scroll:maybe") == Left("Invalid boolean value: maybe")) &&
      assertTrue(HxSwap.parse("innerHTML transition:maybe") == Left("Invalid boolean value: maybe")) &&
      assertTrue(HxSwap.parse("innerHTML morph:true") == Left("Unsupported HTMX swap modifier: morph:true"))
    },
    test("hxSwap accepts bare millisecond durations") {
      val result = div(hxSwap := HxSwap.parse("innerHTML swap:250 settle:1000").toOption.get).render
      assertTrue(result == """<div hx-swap="innerHTML swap:250ms settle:1s"></div>""")
    },
    test("hxTrigger renders chained modifiers") {
      val result = div(hxTrigger := HxTrigger.click.delay(500.millis).once.changed).render
      assertTrue(result == """<div hx-trigger="click delay:500ms once changed"></div>""")
    },
    test("hxTrigger renders filters and queue strategies") {
      val result = div(hxTrigger := HxTrigger.click.filter(js"ctrlKey").queue(HxTrigger.QueueStrategy.Last)).render
      assertTrue(result == """<div hx-trigger="click[ctrlKey] queue:last"></div>""")
    },
    test("hxTrigger renders multiple triggers") {
      val result = div(hxTrigger := HxTrigger(HxTrigger.load, HxTrigger.click.delay(1.second))).render
      assertTrue(result == """<div hx-trigger="load, click delay:1s"></div>""")
    },
    test("hxTrigger renders all supported modifiers on an event trigger") {
      val result =
        div(
          hxTrigger := HxTrigger.click
            .throttle(1.second)
            .from(HxTarget.find("button"))
            .targetRaw("#save")
            .consume
            .queue(HxTrigger.QueueStrategy.First)
            .threshold(0.5)
            .rootRaw("#viewport")
        ).render
      assertTrue(
        result == """<div hx-trigger="click throttle:1s from:find button target:#save consume queue:first threshold:0.5 root:#viewport"></div>"""
      )
    },
    test("hxTrigger polling triggers accept only a filter") {
      val result = div(hxTrigger := HxTrigger.every(2.seconds).filter(js"ctrlKey")).render
      assertTrue(
        result == """<div hx-trigger="every 2s[ctrlKey]"></div>"""
      ) &&
      assertTrue(scala.util.Try(HxTrigger.every(2.seconds).once).isFailure) &&
      assertTrue(scala.util.Try(HxTrigger.every(2.seconds).delay(1.second)).isFailure)
    },
    test("hxTrigger from rejects HxTarget.This") {
      assertTrue(scala.util.Try(HxTrigger.click.from(HxTarget.This)).isFailure)
    },
    test("hxTrigger accepts zero-length finite durations") {
      val polling = div(hxTrigger := HxTrigger.every(0.seconds)).render
      val event   = div(hxTrigger := HxTrigger.click.delay(0.millis).throttle(0.millis)).render
      assertTrue(polling == """<div hx-trigger="every 0s"></div>""") &&
      assertTrue(event == """<div hx-trigger="click delay:0s throttle:0s"></div>""")
    },
    test("hxTrigger replaces modifiers from the same group") {
      val result =
        div(
          hxTrigger := HxTrigger.click
            .delay(1.second)
            .delay(250.millis)
            .queue(HxTrigger.QueueStrategy.First)
            .queue(HxTrigger.QueueStrategy.All)
            .fromRaw("body")
            .from(HxTarget.closest("form"))
        ).render
      assertTrue(result == """<div hx-trigger="click delay:250ms queue:all from:closest form"></div>""")
    },
    test("hxTrigger replaces every remaining modifier group") {
      val result =
        div(
          hxTrigger := HxTrigger.click
            .throttle(1.second)
            .throttle(2.seconds)
            .targetRaw("#first")
            .targetRaw("#second")
            .threshold(0.25)
            .threshold(0.75)
            .rootRaw("#one")
            .rootRaw("#two")
            .once
            .once
            .changed
            .changed
            .consume
            .consume
        ).render
      assertTrue(
        result == """<div hx-trigger="click throttle:2s target:#second threshold:0.75 root:#two once changed consume"></div>"""
      )
    },
    test("hxTarget renders extended selectors") {
      val result = div(hxTarget := HxTarget.closest("div")).render
      assertTrue(result == """<div hx-target="closest div"></div>""")
    },
    test("hxTarget renders all selector variants") {
      assertTrue(div(hxTarget := HxTarget.this_).render == """<div hx-target="this"></div>""") &&
      assertTrue(div(hxTarget := HxTarget.`this`).render == """<div hx-target="this"></div>""") &&
      assertTrue(div(hxTarget := HxTarget.This).render == """<div hx-target="this"></div>""") &&
      assertTrue(div(hxTarget := HxTarget.next).render == """<div hx-target="next"></div>""") &&
      assertTrue(div(hxTarget := HxTarget.next(".item")).render == """<div hx-target="next .item"></div>""") &&
      assertTrue(div(hxTarget := HxTarget.previous).render == """<div hx-target="previous"></div>""") &&
      assertTrue(div(hxTarget := HxTarget.previous(".item")).render == """<div hx-target="previous .item"></div>""") &&
      assertTrue(div(hxTarget := HxTarget.css(selector"#result")).render == """<div hx-target="#result"></div>""")
    },
    test("hxTarget parses rendered selector forms") {
      assertTrue(HxTarget.parse("this") == Right(HxTarget.This)) &&
      assertTrue(HxTarget.parse("closest form") == Right(HxTarget.closest("form"))) &&
      assertTrue(HxTarget.parse("find .result") == Right(HxTarget.find(".result"))) &&
      assertTrue(HxTarget.parse("next") == Right(HxTarget.next)) &&
      assertTrue(HxTarget.parse("previous .panel") == Right(HxTarget.previous(".panel"))) &&
      assertTrue(HxTarget.parse("#main") == Right(HxTarget.css("#main")))
    },
    test("hxTarget rejects blank selectors") {
      assertTrue(HxTarget.parse("   ") == Left("HTMX target selector must be non-empty"))
    },
    test("hxOn renders event-specific JavaScript handlers") {
      val result = button(hxOn.click := js"doSomething()").render
      assertTrue(result == """<button hx-on:click="doSomething()"></button>""")
    },
    test("hxOn supports custom event names") {
      val result = button(hxOn("htmx:afterSwap") := js"refreshUi()").render
      assertTrue(result == """<button hx-on:htmx:afterSwap="refreshUi()"></button>""")
    },
    test("hxOn rejects blank custom event names") {
      assertTrue(scala.util.Try(hxOn("   ")).isFailure)
    },
    test("hxPushUrl accepts boolean or URL updates") {
      val result = div(hxPushUrl := HxUrlUpdate(true), hxReplaceUrl := HxUrlUpdate("/other")).render
      assertTrue(result == """<div hx-push-url="true" hx-replace-url="/other"></div>""")
    },
    test("hxPushUrl covers disabled, path, and URL values") {
      val result =
        div(
          hxPushUrl    := HxUrlUpdate(false),
          hxReplaceUrl := HxUrlUpdate(Path("/pages/2")),
          hxGet        := URL.parse("https://zio.dev/blocks?page=2").toOption.get
        ).render
      assertTrue(
        result == """<div hx-push-url="false" hx-replace-url="/pages/2" hx-get="https://zio.dev/blocks?page=2"></div>"""
      )
    },
    test("hxUrlUpdate parses booleans and non-blank paths") {
      assertTrue(HxUrlUpdate.parse("true") == Right(HxUrlUpdate.Enabled)) &&
      assertTrue(HxUrlUpdate.parse("false") == Right(HxUrlUpdate.Disabled)) &&
      assertTrue(HxUrlUpdate.parse(" /next ") == Right(HxUrlUpdate(" /next "))) &&
      assertTrue(HxUrlUpdate.parse("   ") == Left("HTMX URL update must be non-empty"))
    },
    test("hxSelect accepts CSS selectors and hxIndicator accepts HxTarget selectors") {
      val result = div(
        hxSelect      := selector"#result",
        hxIndicator   := HxTarget.css(".spinner"),
        hxDisabledElt := HxTarget.closest("form")
      ).render
      assertTrue(
        result == """<div hx-select="#result" hx-indicator=".spinner" hx-disabled-elt="closest form"></div>"""
      )
    },
    test("hxInclude reuses extended selectors") {
      val result = div(hxInclude := HxTarget.find(".extra-fields")).render
      assertTrue(result == """<div hx-include="find .extra-fields"></div>""")
    },
    test("hxParams renders typed parameter strategies") {
      val result = div(hxParams := HxParams.not("page", "sort")).render
      assertTrue(result == """<div hx-params="not page,sort"></div>""")
    },
    test("hxParams renders all parameter strategies") {
      assertTrue(div(hxParams := HxParams.All).render == """<div hx-params="*"></div>""") &&
      assertTrue(div(hxParams := HxParams.None).render == """<div hx-params="none"></div>""") &&
      assertTrue(div(hxParams := HxParams.only("page", "sort")).render == """<div hx-params="page,sort"></div>""")
    },
    test("hxParams builders reject blank names") {
      assertTrue(scala.util.Try(HxParams.not("page", " ")).isFailure) &&
      assertTrue(scala.util.Try(HxParams.only(" ")).isFailure)
    },
    test("hxParams parses rendered strategies") {
      assertTrue(HxParams.parse("*") == Right(HxParams.All)) &&
      assertTrue(HxParams.parse("none") == Right(HxParams.None)) &&
      assertTrue(HxParams.parse("not page,sort") == Right(HxParams.Not(Seq("page", "sort")))) &&
      assertTrue(HxParams.parse("page,sort") == Right(HxParams.Only(Seq("page", "sort")))) &&
      assertTrue(HxParams.parse("   ") == Left("HTMX params list must be non-empty")) &&
      assertTrue(HxParams.parse("page,") == Left("HTMX params list cannot contain empty names"))
    },
    test("hxSync renders selector plus strategy") {
      val result = div(hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.Abort)).render
      assertTrue(result == """<div hx-sync="closest form:abort"></div>""")
    },
    test("hxSync renders every strategy") {
      assertTrue(
        div(hxSync := HxSync(HxTarget.This, HxSyncStrategy.Replace)).render == """<div hx-sync="this:replace"></div>"""
      ) &&
      assertTrue(
        div(hxSync := HxSync(HxTarget.next, HxSyncStrategy.Drop)).render == """<div hx-sync="next:drop"></div>"""
      ) &&
      assertTrue(
        div(
          hxSync := HxSync(HxTarget.previous("form"), HxSyncStrategy.Queue)
        ).render == """<div hx-sync="previous form:queue"></div>"""
      ) &&
      assertTrue(
        div(hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.QueueFirst)).render ==
          """<div hx-sync="closest form:queue first"></div>"""
      ) &&
      assertTrue(
        div(hxSync := HxSync(HxTarget.This, HxSyncStrategy.QueueLast)).render ==
          """<div hx-sync="this:queue last"></div>"""
      ) &&
      assertTrue(
        div(hxSync := HxSync(HxTarget.This, HxSyncStrategy.QueueAll)).render ==
          """<div hx-sync="this:queue all"></div>"""
      )
    },
    test("hxSync parses rendered sync values") {
      assertTrue(HxSync.parse("closest form:abort") == Right(HxSync(HxTarget.closest("form"), HxSyncStrategy.Abort))) &&
      assertTrue(HxSync.parse("this:replace") == Right(HxSync(HxTarget.This, HxSyncStrategy.Replace))) &&
      assertTrue(HxSync.parse("next:drop") == Right(HxSync(HxTarget.next, HxSyncStrategy.Drop))) &&
      assertTrue(HxSync.parse("this:queue") == Right(HxSync(HxTarget.This, HxSyncStrategy.Queue))) &&
      assertTrue(HxSync.parse("this:queue first") == Right(HxSync(HxTarget.This, HxSyncStrategy.QueueFirst))) &&
      assertTrue(HxSync.parse("this:queue last") == Right(HxSync(HxTarget.This, HxSyncStrategy.QueueLast))) &&
      assertTrue(HxSync.parse("this:queue all") == Right(HxSync(HxTarget.This, HxSyncStrategy.QueueAll))) &&
      assertTrue(HxSync.parse("input:invalid:queue") == Left("Invalid HTMX sync value: input:invalid:queue")) &&
      assertTrue(HxSync.parse("oops") == Left("Invalid HTMX sync value: oops")) &&
      assertTrue(HxSync.parse("this:later") == Left("Invalid HTMX sync value: this:later"))
    },
    test("hxEncoding renders multipart form data") {
      val result = form(hxEncoding := HxEncoding.Multipart).render
      assertTrue(result == """<form hx-encoding="multipart/form-data"></form>""")
    },
    test("hxVals renders schema-backed JSON") {
      val result = div(hxVals := HxVals.from(SearchInput("zio", 2))).render
      assertTrue(result == """<div hx-vals="{&quot;query&quot;:&quot;zio&quot;,&quot;page&quot;:2}"></div>""")
    },
    test("hxHeaders renders schema-backed JSON") {
      val result = div(hxHeaders := HxHeadersValue.from(SearchInput("zio", 2))).render
      assertTrue(result == """<div hx-headers="{&quot;query&quot;:&quot;zio&quot;,&quot;page&quot;:2}"></div>""")
    },
    test("json helpers and sync strategy parsers cover direct constructors") {
      val valsResult    = div(hxVals := HxVals.json(Json.Object("query" -> Json.String("zio")))).render
      val headersResult = div(hxHeaders := HxHeadersValue.json(Json.Object("query" -> Json.String("zio")))).render
      assertTrue(valsResult == """<div hx-vals="{&quot;query&quot;:&quot;zio&quot;}"></div>""") &&
      assertTrue(headersResult == """<div hx-headers="{&quot;query&quot;:&quot;zio&quot;}"></div>""") &&
      assertTrue(HxSyncStrategy.parse("abort") == Right(HxSyncStrategy.Abort)) &&
      assertTrue(HxSyncStrategy.parse("replace") == Right(HxSyncStrategy.Replace)) &&
      assertTrue(HxSyncStrategy.parse("drop") == Right(HxSyncStrategy.Drop)) &&
      assertTrue(HxSyncStrategy.parse("queue") == Right(HxSyncStrategy.Queue)) &&
      assertTrue(HxSyncStrategy.parse("later") == Left("Unknown HTMX sync strategy: later"))
    },
    test("hxSwapOob renders swap strategy and selector") {
      val result  = div(hxSwapOob := HxSwapOob.using(HxSwap.AfterEnd, HxTarget.css("#messages"))).render
      val fromCss = div(hxSwapOob := HxSwapOob.using(HxSwap.InnerHTML, selector"#badge")).render
      assertTrue(result == """<div hx-swap-oob="afterend:#messages"></div>""") &&
      assertTrue(fromCss == """<div hx-swap-oob="innerHTML:#badge"></div>""")
    },
    test("hxSwapOob renders boolean and selector-free forms") {
      assertTrue(div(hxSwapOob := HxSwapOob(true)).render == """<div hx-swap-oob="true"></div>""") &&
      assertTrue(div(hxSwapOob := HxSwapOob.False).render == """<div></div>""") &&
      assertTrue(div(hxSwapOob := HxSwapOob(false)).render == """<div></div>""") &&
      assertTrue(HxSwapOob(false).rendered == "") &&
      assertTrue(div(hxSwapOob := HxSwapOob.using(HxSwap.Delete)).render == """<div hx-swap-oob="delete"></div>""") &&
      assertTrue(
        div(hxSwapOob := HxSwapOob.True, hxSwapOob := HxSwapOob.False).render == """<div></div>"""
      ) &&
      assertTrue(
        div(hxSwapOob := HxSwapOob.False, hxSwapOob := HxSwapOob.True).render ==
          """<div hx-swap-oob="true"></div>"""
      )
    },
    test("hxSwapOob.using rejects swap modifiers and relative targets") {
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML.swap(1.second))).isFailure) &&
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML.settle(250.millis))).isFailure) &&
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML.transition, HxTarget.css("#badge"))).isFailure) &&
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML.transition, selector"#badge")).isFailure) &&
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML, CssSelector.raw("  "))).isFailure) &&
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML, HxTarget.css(CssSelector.raw("")))).isFailure) &&
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML, HxTarget.closest("section"))).isFailure) &&
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML, HxTarget.This)).isFailure) &&
      assertTrue(scala.util.Try(HxSwapOob.using(HxSwap.InnerHTML, HxTarget.next)).isFailure)
    },
    test("hxSwapOob parse round-trips accepted values and rejects invalid ones") {
      assertTrue(HxSwapOob.parse("true") == Right(HxSwapOob.True)) &&
      assertTrue(HxSwapOob.parse(" innerHTML ") == Right(HxSwapOob.using(HxSwap.InnerHTML))) &&
      assertTrue(
        HxSwapOob.parse("beforeend:#toasts") == Right(HxSwapOob.using(HxSwap.BeforeEnd, HxTarget.css("#toasts")))
      ) &&
      assertTrue(
        HxSwapOob.parse(HxSwapOob.using(HxSwap.AfterEnd, HxTarget.css("#messages")).rendered) ==
          Right(HxSwapOob.using(HxSwap.AfterEnd, HxTarget.css("#messages")))
      ) &&
      assertTrue(HxSwapOob.parse("") == Left("Empty HTMX swap value")) &&
      assertTrue(HxSwapOob.parse("false") == Left("Unknown HTMX swap strategy: false")) &&
      assertTrue(HxSwapOob.parse("innerHTML swap:1s") == Left("Unknown HTMX swap strategy: innerHTML swap")) &&
      assertTrue(
        HxSwapOob.parse("innerHTML:closest section") ==
          Left("HTMX hx-swap-oob selector must be a CSS target: closest section")
      ) &&
      assertTrue(HxSwapOob.parse("innerHTML:") == Left("HTMX target selector must be non-empty"))
    },
    test("hxExt, hxDisinherit and hxInherit render name lists") {
      val result =
        div(hxExt("sse", "morph"), hxDisinherit("hx-target", "hx-swap"), hxInherit("hx-get", "hx-target")).render
      assertTrue(
        result == """<div hx-ext="sse,morph" hx-disinherit="hx-target hx-swap" hx-inherit="hx-get hx-target"></div>"""
      )
    },
    test("hxExt, hxDisinherit and hxInherit reject blank names") {
      assertTrue(scala.util.Try(HxExtensions("sse", " ")).isFailure) &&
      assertTrue(scala.util.Try(HxAttributeNames("hx-target", " ")).isFailure) &&
      assertTrue(scala.util.Try(hxInherit("hx-target", " ")).isFailure)
    },
    test("support helpers cover quoting and primitive conversions") {
      assertTrue(HtmxSupport.quoteJson("he said \"hi\"") == "\"he said \\\"hi\\\"\"") &&
      assertTrue(HtmxSupport.parseDuration("250") == Right(250.millis)) &&
      assertTrue(ToHtmxValue[Int].toHtmxValue(2) == "2") &&
      assertTrue(ToHtmxValue[Long].toHtmxValue(3L) == "3") &&
      assertTrue(ToHtmxValue[Double].toHtmxValue(0.5) == "0.5")
    },
    test("validation helpers reject negative durations and blank filters") {
      assertTrue(scala.util.Try(HxTrigger.every((-1).seconds)).isFailure) &&
      assertTrue(scala.util.Try(HxSwap.InnerHTML.swap((-1).seconds)).isFailure) &&
      assertTrue(scala.util.Try(HxTrigger.click.filter(js"   ")).isFailure)
    },
    test("explicit-value boolean helpers render true and false") {
      val result =
        div(hxBoost := true, hxValidate := false, hxHistory := false).render
      assertTrue(
        result == """<div hx-boost="true" hx-validate="false" hx-history="false"></div>"""
      )
    },
    test("hxDisable and hxPreserve are presence-only") {
      val present =
        div(hxDisable := true, hxPreserve := true).render
      val absent =
        div(hxDisable := false, hxPreserve := false).render
      assertTrue(present == """<div hx-disable="true" hx-preserve="true"></div>""") &&
      assertTrue(absent == """<div></div>""") &&
      assertTrue(div(hxDisable := true, hxDisable := false).render == """<div></div>""") &&
      assertTrue(div(hxDisable := false, hxDisable := true).render == """<div hx-disable="true"></div>""")
    }
  )
}
