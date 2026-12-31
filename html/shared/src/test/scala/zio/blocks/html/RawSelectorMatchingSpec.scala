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

package zio.blocks.html

import zio.blocks.chunk.Chunk
import zio.test._

object RawSelectorMatchingSpec extends ZIOSpecDefault {
  def spec = suite("RawSelectorMatching")(
    suite("simple selectors")(
      test("Raw matches type, universal, class and id selectors") {
        val dom = div(p(className := "active", id := "first", "a"), span("b"))
        assertTrue(dom.select(CssSelector.Raw("p")).texts == Chunk("a")) &&
        assertTrue(dom.select(CssSelector.Raw("*")).length == 2) &&
        assertTrue(dom.select(CssSelector.Raw(".active")).texts == Chunk("a")) &&
        assertTrue(dom.select(CssSelector.Raw("#first")).texts == Chunk("a")) &&
        assertTrue(dom.select(CssSelector.Raw("  p  ")).texts == Chunk("a"))
      },
      test("Raw matches compound selectors and escaped identifiers") {
        val dom = div(
          p(className := "attribute card active ab", id := "a:b", "match"),
          p(className := "card", "plain")
        )
        assertTrue(dom.select(CssSelector.Raw("p.card.active")).texts == Chunk("match")) &&
        assertTrue(dom.select(CssSelector.Raw("#a\\:b")).texts == Chunk("match")) &&
        assertTrue(dom.select(CssSelector.Raw(".a\\62")).length == 1) &&
        assertTrue(dom.select(CssSelector.Raw("*.card")).length == 2)
      },
      test("Raw matches every attribute matcher") {
        val dom = div(
          input(`type` := "email", name := "email", attr("data-tags")   := "foo bar", attr("lang") := "en-US"),
          input(`type` := "text", name  := "subject", attr("data-tags") := "baz", attr("lang")     := "fr")
        )
        assertTrue(dom.select(CssSelector.Raw("input[type]")).length == 2) &&
        assertTrue(dom.select(CssSelector.Raw("input[type=email]")).length == 1) &&
        assertTrue(dom.select(CssSelector.Raw("input[type=\"email\"]")).length == 1) &&
        assertTrue(dom.select(CssSelector.Raw("input[type='text']")).length == 1) &&
        assertTrue(dom.select(CssSelector.Raw("[data-tags*=oo]")).length == 1) &&
        assertTrue(dom.select(CssSelector.Raw("[data-tags^=foo]")).length == 1) &&
        assertTrue(dom.select(CssSelector.Raw("[data-tags$=baz]")).length == 1) &&
        assertTrue(dom.select(CssSelector.Raw("[lang|=en]")).length == 1) &&
        assertTrue(dom.select(CssSelector.Raw("[data-tags~=bar]")).length == 1)
      },
      test("Raw matches quoted attribute values with escapes") {
        val dom = div(span(attr("title") := "a\"b", "x"))
        assertTrue(dom.select(CssSelector.Raw("[title=\"a\\\"b\"]")).length == 1)
      },
      test("Raw attribute matchers with an empty expected value match nothing") {
        val dom = div(span(attr("data-tags") := "foo bar", attr("data-empty") := ""))
        assertTrue(dom.select(CssSelector.Raw("[data-tags*='']")).isEmpty) &&
        assertTrue(dom.select(CssSelector.Raw("[data-tags^='']")).isEmpty) &&
        assertTrue(dom.select(CssSelector.Raw("[data-tags$='']")).isEmpty) &&
        assertTrue(dom.select(CssSelector.Raw("[data-tags~='']")).isEmpty) &&
        assertTrue(dom.select(CssSelector.Raw("[data-tags|='']")).isEmpty) &&
        assertTrue(dom.select(CssSelector.Raw("[data-empty='']")).length == 1)
      }
    ),
    suite("combinators and lists")(
      test("Raw matches descendant, child, adjacent and general sibling combinators") {
        val dom = div(
          h1("Title"),
          p("First"),
          span("Other"),
          p("Second")
        )
        assertTrue(dom.select(CssSelector.Raw("div p")).texts == Chunk("First", "Second")) &&
        assertTrue(dom.select(CssSelector.Raw("div > p")).texts == Chunk("First", "Second")) &&
        assertTrue(dom.select(CssSelector.Raw("h1 + p")).texts == Chunk("First")) &&
        assertTrue(dom.select(CssSelector.Raw("h1 ~ p")).texts == Chunk("First", "Second"))
      },
      test("Raw sibling combinators ignore text nodes between elements") {
        val dom = div(h1("Title"), Dom.Text(" gap "), p("After"))
        assertTrue(dom.select(CssSelector.Raw("h1 + p")).texts == Chunk("After")) &&
        assertTrue(dom.select(CssSelector.Raw("h1 ~ p")).texts == Chunk("After"))
      },
      test("Raw matches nested combinators and selector lists once per element") {
        val dom = div(
          div(
            ul(li(a("Home")), li(a("Cart"))),
            p("Direct")
          ),
          p("Top")
        )
        val nested     = dom.select(CssSelector.Raw("div > ul > li > a"))
        val descendant = dom.select(CssSelector.Raw("div ul li a"))
        val list       = dom.select(CssSelector.Raw("ul > li, div > p"))
        assertTrue(nested.texts == Chunk("Home", "Cart")) &&
        assertTrue(descendant.texts == Chunk("Home", "Cart")) &&
        assertTrue(list.texts == Chunk("Home", "Cart", "Direct", "Top"))
      },
      test("Raw matches :not with simple and comma-separated selectors") {
        val dom = div(
          p(className := "keep", "keep"),
          p(className := "hidden", "hidden"),
          p(className := "other hidden", "both")
        )
        assertTrue(dom.select(CssSelector.Raw("p:not(.hidden)")).texts == Chunk("keep")) &&
        assertTrue(dom.select(CssSelector.Raw("p:not(.hidden, .other)")).texts == Chunk("keep"))
      },
      test("Raw ignores pseudo-classes and pseudo-elements like the ADT") {
        val dom = div(li("one"), li("two"))
        assertTrue(dom.select(CssSelector.Raw("li:hover")).length == 2) &&
        assertTrue(dom.select(CssSelector.Raw("li:nth-child(2)")).length == 2) &&
        assertTrue(dom.select(CssSelector.Raw("li::before")).length == 2) &&
        assertTrue(dom.select(CssSelector.Raw("li:nth-child(2n+1)")).length == 2)
      },
      test("Raw nested in ADT combinators is prepared recursively") {
        val dom = div(p(className := "a", "one"), span("two"))
        assertTrue(dom.select(CssSelector.And(CssSelector.Raw("p"), CssSelector.Raw(".a"))).length == 1) &&
        assertTrue(dom.select(CssSelector.Or(CssSelector.Raw("p"), CssSelector.Raw("span"))).length == 2) &&
        assertTrue(dom.select(CssSelector.Child(CssSelector.Raw("div"), CssSelector.Raw("p"))).length == 1) &&
        assertTrue(dom.select(CssSelector.Descendant(CssSelector.Raw("div"), CssSelector.Raw("p"))).length == 1) &&
        assertTrue(dom.select(CssSelector.Attribute(CssSelector.Raw("p"), "class", None)).length == 1) &&
        assertTrue(dom.select(CssSelector.PseudoClass(CssSelector.Raw("p"), "hover")).length == 1) &&
        assertTrue(dom.select(CssSelector.PseudoElement(CssSelector.Raw("p"), "before")).length == 1) &&
        assertTrue(dom.select(CssSelector.Not(CssSelector.Raw("p"), CssSelector.Raw("p"))).isEmpty)
      },
      test("Raw in sibling ADT combinators is prepared recursively") {
        val dom = div(p("one"), span("two"))
        assertTrue(
          dom.select(CssSelector.AdjacentSibling(CssSelector.Raw("p"), CssSelector.Raw("span"))).texts == Chunk("two")
        ) &&
        assertTrue(
          dom.select(CssSelector.GeneralSibling(CssSelector.Raw("p"), CssSelector.Raw("span"))).texts == Chunk("two")
        )
      },
      test("selector interpolation builds a Raw that matches") {
        val cls = "sale"
        val dom = div(p(className := "sale", "Tea"), p("Cake"))
        assertTrue(dom.select(selector".${cls} > p").length == 0) &&
        assertTrue(dom.select(selector"p.${cls}").texts == Chunk("Tea"))
      }
    ),
    suite("invalid selectors")(
      test("empty Raw selectors match nothing") {
        val dom = div(p("a"))
        assertTrue(dom.select(CssSelector.Raw("")).isEmpty) &&
        assertTrue(dom.select(CssSelector.Raw("   ")).isEmpty)
      },
      test("malformed Raw selectors match nothing") {
        val dom      = div(p(attr("data-x") := "y", className := "c", "a"))
        val invalids = List(
          "div >",
          ".",
          "#",
          "[]",
          "[data-x",
          "[data-x=]",
          "[data-x^=y",
          "[data-x~y]",
          "div,",
          "div!",
          ":not(",
          ":not()",
          ":not(.c",
          "::",
          ":",
          "p:nth-child(",
          "p[data-x=\"unterminated]",
          "p\\",
          "p)",
          "p >> q",
          "p[data-x=y i]"
        )
        assertTrue(invalids.forall(s => dom.select(CssSelector.Raw(s)).isEmpty))
      },
      test("invalid Raw inside compound ADT selector matches nothing") {
        val dom = div(p("a"), span("b"))
        assertTrue(
          dom.select(CssSelector.And(CssSelector.Raw("p"), CssSelector.Raw("div >"))).isEmpty
        ) &&
        assertTrue(
          dom.select(CssSelector.Or(CssSelector.Raw("p"), CssSelector.Raw("div >"))).isEmpty
        ) &&
        assertTrue(
          dom.select(CssSelector.Child(CssSelector.Raw("div >"), CssSelector.Raw("p"))).isEmpty
        ) &&
        assertTrue(
          dom.select(CssSelector.Attribute(CssSelector.Raw("div >"), "x", None)).isEmpty
        ) &&
        assertTrue(
          dom.select(CssSelector.PseudoClass(CssSelector.Raw("div >"), "hover")).isEmpty
        )
      }
    )
  )
}
