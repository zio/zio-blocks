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

package zio.http.datastar

import zio.blocks.html.{dataAttr => _, _}
import zio.blocks.schema.Schema
import zio.test._

object ClientOperationSpec extends ZIOSpecDefault {

  val count = Signal[Int]("count")
  val open  = Signal[Boolean]("open")
  val query = Signal[String]("query")

  case class Point(x: Int, y: Int)
  object Point {
    implicit val schema: Schema[Point] = Schema.derived
  }
  val pos = Signal[Point]("pos")

  object ToggleEditor extends Component[String]("toggle-editor") {
    val draft    = Signal.local[String]("draft", "")
    val expanded = Signal.local[Boolean]("expanded", false)

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = {
      val text = scope.bind(draft)
      val show = scope.bind(expanded)
      div(dataBind(text), dataOn.click := show.toggle, dataShow := show)
    }
  }

  object SaveForm extends Component[String]("save-form") {
    val draft = Signal.local[String]("draft", "")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = {
      val text = scope.bind(draft)
      div(dataOn.submit := scope.submit("/replies/save", text), dataBind(text))
    }
  }

  object SugarForm extends Component[String]("sugar-form") {
    val draft    = Signal.local[String]("draft", "")
    val expanded = Signal.local[Boolean]("expanded", false)

    def view(props: String)(implicit scope: Scope): Dom =
      form(
        dataOn.submit := scope.submit("/sugar/save", draft, expanded),
        textarea(dataBind(draft.bind)),
        button(typeAttr := "button", dataOn.click := expanded.toggle, "Toggle"),
        button(typeAttr := "button", dataOn.click := draft.set(""), "Clear")
      )
  }

  private val saveNs  = "_c_save_00002dform_s1"
  private val sugarNs = "_c_sugar_00002dform_s1"

  def spec = suite("ClientOperation")(
    suite("toggle")(
      test("renders negation assignment for the single named slot") {
        assertTrue(ToJs[ClientOperation].toJs(open.toggle) == "$open = !$open")
      },
      test("is only available for boolean signals") {
        typeCheck("""
          import zio.http.datastar._
          val n = Signal[Int]("n")
          n.toggle
        """).map(result => assertTrue(result.isLeft))
      }
    ),
    suite("set")(
      test("renders assignment with schema JSON for primitives") {
        assertTrue(ToJs[ClientOperation].toJs(query.set("x")) == "$query = \"x\"") &&
        assertTrue(ToJs[ClientOperation].toJs(count.set(42)) == "$count = 42") &&
        assertTrue(ToJs[ClientOperation].toJs(open.set(true)) == "$open = true")
      },
      test("serializes any Schema type with the same codec as :=") {
        val op = pos.set(Point(1, 2))
        assertTrue(op.expression == "$pos = " + (pos := Point(1, 2)).serialized)
      },
      test("requires a Schema") {
        typeCheck("""
          import zio.http.datastar._
          final case class Opaque(value: String)
          val s = Signal[Opaque]("s")
          s.set(Opaque("x"))
        """).map(result => assertTrue(result.isLeft))
      }
    ),
    suite(":= meaning is unchanged")(
      test(":= still produces server patch data, not client expressions") {
        val update = count := 42
        assertTrue(update.name == "count") &&
        assertTrue(update.serialized == "42")
      }
    ),
    suite("expression positions")(
      test("toggle in dataOn") {
        val result = div(dataOn.click := open.toggle).render
        assertTrue(result == """<div data-on:click="$open = !$open"></div>""")
      },
      test("set in dataOn") {
        val result = div(dataOn.click := query.set("")).render
        assertTrue(result == """<div data-on:click="$query = &quot;&quot;"></div>""")
      },
      test("operation in dataShow") {
        val result = div(dataShow := open.toggle).render
        assertTrue(result == """<div data-show="$open = !$open"></div>""")
      },
      test("and sequences operations left to right") {
        val op     = open.toggle.and(query.set("x"))
        val result = div(dataOn.click := op).render
        assertTrue(op.expression == "$open = !$open; $query = \"x\"") &&
        assertTrue(result == """<div data-on:click="$open = !$open; $query = &quot;x&quot;"></div>""")
      },
      test("bound local signals toggle and set through their instance path") {
        val result = ToggleEditor.ref("edit-reply-17").element("x").render
        assertTrue(
          result ==
            """<toggle-editor data-signals__ifmissing="{&quot;_c_toggle_00002deditor_edit_00002dreply_00002d17.draft&quot;: &quot;&quot;, &quot;_c_toggle_00002deditor_edit_00002dreply_00002d17.expanded&quot;: false}"><div data-bind:_c_toggle_00002deditor_edit_00002dreply_00002d17.draft data-on:click="$_c_toggle_00002deditor_edit_00002dreply_00002d17.expanded = !$_c_toggle_00002deditor_edit_00002dreply_00002d17.expanded" data-show="$_c_toggle_00002deditor_edit_00002dreply_00002d17.expanded"></div></toggle-editor>"""
        )
      }
    ),
    suite("local sugar")(
      test("bind delegates to scope.bind with the same bound path") {
        val result = SugarForm.ref("s1").element("x").render
        assertTrue(
          result ==
            s"""<sugar-form data-signals__ifmissing="{&quot;${sugarNs}.draft&quot;: &quot;&quot;, &quot;${sugarNs}.expanded&quot;: false}"><form data-on:submit="@post(&#x27;/sugar/save&#x27;, {filterSignals: {include: &#x27;^(${sugarNs}\\\\.draft|${sugarNs}\\\\.expanded)$$&#x27;, exclude: &#x27;(?!)&#x27;}})"><textarea data-bind:${sugarNs}.draft></textarea><button type="button" data-on:click="$$${sugarNs}.expanded = !$$${sugarNs}.expanded">Toggle</button><button type="button" data-on:click="$$${sugarNs}.draft = &quot;&quot;">Clear</button></form></sugar-form>"""
        )
      },
      test("toggle is only available for boolean locals") {
        typeCheck("""
          import zio.http.datastar._
          import zio.blocks.html._
          object BadToggle extends Component[String]("bad-toggle") {
            val s = Signal.local[String]("s", "x")
            def view(props: String)(implicit scope: Scope): Dom = {
              val _ = s.toggle
              div("b")
            }
          }
        """).map(result => assertTrue(result.isLeft))
      },
      test("set requires a Schema") {
        typeCheck("""
          import zio.http.datastar._
          import zio.blocks.html._
          final case class Opaque(value: String)
          object OpaqueForm extends Component[String]("opaque-form") {
            val s = Signal.local[Opaque]("s")
            def view(props: String)(implicit scope: Scope): Dom = {
              val _ = s.set(Opaque("x"))
              div("o")
            }
          }
        """).map(result => assertTrue(result.isLeft))
      }
    ),
    suite("submit")(
      test("scope.submit renders a core @post expression usable in dataOn.submit") {
        val result = SaveForm.ref("s1").element("x").render
        assertTrue(
          result ==
            s"""<save-form data-signals__ifmissing="{&quot;${saveNs}.draft&quot;: &quot;&quot;}"><div data-on:submit="@post(&#x27;/replies/save&#x27;, {filterSignals: {include: &#x27;^(${saveNs}\\\\.draft)$$&#x27;, exclude: &#x27;(?!)&#x27;}})" data-bind:${saveNs}.draft></div></save-form>"""
        )
      },
      test("submit records the endpoint path and bound input names") {
        val scope = new ComponentScope[Any](new Object, "ns", "k", ComponentPage())
        val op    = scope.submit("/replies/save", Signal[String]("draft"), Signal[Long]("rev"))
        assertTrue(op.path == "/replies/save") &&
        assertTrue(op.inputs == List("draft", "rev")) &&
        assertTrue(
          op.expression == "@post('/replies/save', {filterSignals: {include: '^(draft|rev)$', exclude: '(?!)'}})"
        ) &&
        assertTrue(
          ToJs[SubmitOperation].toJs(
            op
          ) == "@post('/replies/save', {filterSignals: {include: '^(draft|rev)$', exclude: '(?!)'}})"
        )
      },
      test("bound input dots are regex-escaped so the filter matches only itself") {
        val scope = new ComponentScope[Any](new Object, "ns", "k", ComponentPage())
        val bound = Signal.checkedApply[String]("_c_save_00002dform_s1.draft")
        val op    = scope.submit("/replies/save", bound)
        assertTrue(
          op.expression ==
            "@post('/replies/save', {filterSignals: {include: '^(_c_save_00002dform_s1\\\\.draft)$', exclude: '(?!)'}})"
        )
      },
      test("submit input names outside the signal alphabet are rejected") {
        assertTrue(scala.util.Try(SubmitOperation("/ok", List("draft"))).isSuccess) &&
        assertTrue(scala.util.Try(SubmitOperation("/ok", List("a'b"))).isFailure) &&
        assertTrue(scala.util.Try(SubmitOperation("/ok", List("a\\b"))).isFailure) &&
        assertTrue(scala.util.Try(SubmitOperation("/ok", List(""))).isFailure) &&
        assertTrue(scala.util.Try(SubmitOperation("/ok", List("a-b"))).isFailure)
      },
      test("empty submit path is rejected") {
        val scope  = new ComponentScope[Any](new Object, "ns", "k", ComponentPage())
        val result = scala.util.Try(scope.submit("", Signal[String]("draft")))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException])
      },
      test("submit path with a quote, backslash, or line break is rejected") {
        val scope = new ComponentScope[Any](new Object, "ns", "k", ComponentPage())
        assertTrue(scala.util.Try(scope.submit("/a'b", Signal[String]("draft"))).isFailure) &&
        assertTrue(scala.util.Try(scope.submit("/a\\b", Signal[String]("draft"))).isFailure) &&
        assertTrue(scala.util.Try(scope.submit("/a\nb", Signal[String]("draft"))).isFailure) &&
        assertTrue(scala.util.Try(scope.submit("/a\rb", Signal[String]("draft"))).isFailure)
      }
    )
  )
}
