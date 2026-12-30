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

object DomSelectionResolvedAttributesSpec extends ZIOSpecDefault {
  def spec = suite("DomSelectionResolvedAttributes")(
    test("class selector and attrs see := plus += the way rendering does") {
      val card = div(p(className := "card", className += "sale", "Tea"))
      assertTrue(card.render == """<div><p class="card sale">Tea</p></div>""") &&
      assertTrue(card.select(CssSelector.Class("card")).length == 1) &&
      assertTrue(card.select(CssSelector.Class("sale")).length == 1) &&
      assertTrue(card.select(CssSelector.Element("p")).attrs("class") == Chunk("card sale"))
    },
    test("repeated := attributes select and read the last rendered value") {
      val dup = div(p(id := "draft", id := "final", "Cake"))
      assertTrue(dup.render == """<div><p id="final">Cake</p></div>""") &&
      assertTrue(dup.select(CssSelector.Id("final")).length == 1) &&
      assertTrue(dup.select(CssSelector.Id("draft")).isEmpty) &&
      assertTrue(dup.select(CssSelector.Element("p")).attrs("id") == Chunk("final"))
    },
    test("attributes omitted by rendering do not count as present") {
      val page = div(p(attr("hidden") := false, "Tea"), p("Cake"))
      assertTrue(page.render == "<div><p>Tea</p><p>Cake</p></div>") &&
      assertTrue(page.select(CssSelector.Element("p")).withAttribute("hidden").isEmpty) &&
      assertTrue(page.select(CssSelector.Element("p").withAttribute("hidden")).isEmpty) &&
      assertTrue(page.select(CssSelector.Attribute(CssSelector.Element("p"), "hidden", None)).isEmpty)
    },
    test("empty multi-value and disabled boolean attributes do not count as present") {
      val emptyMulti  = div(p(className := Chunk.empty[String], "Tea"))
      val booleanAttr = div(p(disabled := false, "Cake"))
      val repeated    = div(p(disabled := false, disabled, "Pie"))
      assertTrue(emptyMulti.select(CssSelector.Class("card")).isEmpty) &&
      assertTrue(emptyMulti.select(CssSelector.Element("p")).withAttribute("class").isEmpty) &&
      assertTrue(booleanAttr.select(CssSelector.Element("p")).withAttribute("disabled").isEmpty) &&
      assertTrue(repeated.select(CssSelector.Element("p")).withAttribute("disabled").length == 1)
    }
  )
}
