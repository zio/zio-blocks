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

object VoidElementSelectionSpec extends ZIOSpecDefault {
  def spec = suite("VoidElementSelection")(
    test("Dom#select returns DSL void elements for tag, universal, class, id and attribute selectors") {
      val form = div(
        label("Email"),
        input(`type` := "email", name := "email", id := "contact", className := "field"),
        img(src      := "/logo.png"),
        br
      )
      assertTrue(form.select(CssSelector.Element("input")).length == 1) &&
      assertTrue(form.select(CssSelector.Element("img")).length == 1) &&
      assertTrue(form.select(CssSelector.Element("br")).length == 1) &&
      assertTrue(form.select(CssSelector.Universal).texts == Chunk("Email")) &&
      assertTrue(form.select(CssSelector.Universal).length == 4) &&
      assertTrue(form.select(CssSelector.Class("field")).length == 1) &&
      assertTrue(form.select(CssSelector.Id("contact")).length == 1) &&
      assertTrue(
        form
          .select(
            CssSelector.Attribute(CssSelector.Universal, "type", Some(CssSelector.AttributeMatch.Exact("email")))
          )
          .length == 1
      )
    },
    test("element filters and attrs include void elements") {
      val nodes = Chunk[Dom](
        Dom.Text("text"),
        input(`type` := "email", name    := "email", id := "contact", className := "field"),
        img(src      := "/logo.png", alt := "Logo"),
        Dom.Empty
      )
      val selection = DomSelection.fromChunk(nodes)
      assertTrue(selection.elements.length == 2) &&
      assertTrue(selection.withTag("img").length == 1) &&
      assertTrue(selection.withClass("field").length == 1) &&
      assertTrue(selection.withId("contact").length == 1) &&
      assertTrue(selection.withAttribute("alt").length == 1) &&
      assertTrue(selection.withAttribute("type", "email").length == 1) &&
      assertTrue(selection.attrs("src") == Chunk("/logo.png"))
    },
    test("families select void elements through child and descendant selectors") {
      val dom = form(fieldset(input(`type` := "email", name := "email")), img(src := "/logo.png"))
      assertTrue(dom.select(CssSelector.Element("form") > CssSelector.Element("fieldset")).length == 1) &&
      assertTrue(dom.select(CssSelector.Element("fieldset") > CssSelector.Element("input")).length == 1) &&
      assertTrue(dom.select(CssSelector.Element("form") >> CssSelector.Element("input")).length == 1) &&
      assertTrue(dom.select(CssSelector.Element("img")).attrs("src") == Chunk("/logo.png"))
    },
    test("text extraction skips void elements and modifyAll leaves them unchanged") {
      val dom   = div(p("hello"), img(src := "/x.png"))
      val image = dom.select(CssSelector.Element("img"))
      assertTrue(dom.select(CssSelector.Element("p")).texts == Chunk("hello")) &&
      assertTrue(image.texts.isEmpty) &&
      assertTrue(image.modifyAll(_.withChildren(Chunk(Dom.Text("changed")))).toChunk == image.toChunk)
    }
  )
}
