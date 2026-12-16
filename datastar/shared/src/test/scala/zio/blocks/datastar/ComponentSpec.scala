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

import scala.util.Try
import zio.blocks.html.{dataAttr => _, _}
import zio.test._

object ComponentSpec extends ZIOSpecDefault {

  case class EditorProps(replyId: String, initialText: String, version: Long)

  object ReplyEditor extends Component[EditorProps]("reply-editor") {
    val draft    = Signal.local[String]("draft", "")
    val expanded = Signal.local[Boolean]("expanded", false)

    def view(props: EditorProps)(implicit scope: ComponentScope[Owner]): Dom = {
      val text = scope.bind(draft)
      val open = scope.bind(expanded)
      div(dataBind(text), dataShow := open)
    }
  }

  object Toolbar extends Component[String]("toolbar") {
    val label = Signal.local[String]("label", "tools")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(label)))
  }

  object ParentPanel extends Component[String]("parent-panel") {
    val title = Signal.local[String]("title", "parent")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = {
      val t = scope.bind(title)
      div(dataBind(t), scope.nest(Toolbar.ref("toolbar"), props))
    }
  }

  object Bare extends Component[String]("bare") {
    val flag = Signal.local[Boolean]("flag")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(flag)))
  }

  object ListEditor extends Component[String]("list-editor") {
    val tags   = Signal.local[List[String]]("tags", List("a", "b"))
    val counts = Signal.local[Map[String, Int]]("counts", Map("x" -> 1))

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(tags)), dataBind(scope.bind(counts)))
  }

  object OwnerA extends Component[String]("owner-a") {
    val mine = Signal.local[String]("mine", "a")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = {
      val stolen = ReplyEditor.draft.asInstanceOf[LocalSignal[String, Owner]]
      scope.bind(stolen)
      div("x")
    }
  }

  object DoubleParent extends Component[String]("double-parent") {
    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(scope.nest(Toolbar.ref("t"), props), scope.nest(Toolbar.ref("t"), props))
  }

  object ConflictComp extends Component[String]("conflict-comp") {
    val first  = Signal.local[String]("shared", "one")
    val second = Signal.local[String]("shared", "two")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = {
      scope.bind(first)
      scope.bind(second)
      div(props)
    }
  }

  object SameComp extends Component[String]("same-comp") {
    val first  = Signal.local[String]("shared", "one")
    val second = Signal.local[String]("shared", "one")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = {
      val a = scope.bind(first)
      scope.bind(second)
      div(dataBind(a))
    }
  }

  object Aliased extends Component[String]("aliased") {
    val label = Signal.local[String]("label", "tools")

    def view(props: String)(implicit scope: Scope): Dom =
      div(dataBind(label.bind))
  }

  object AutoForm extends Component[String]("auto-form") {
    val draft = Signal.local[String]("draft", "")
    val busy  = Signal.local[Boolean]("busy", false)

    def view(props: String)(implicit scope: Scope): Dom =
      div(
        dataBind(draft),
        dataText := draft,
        dataIndicator(busy),
        dataComputed(draft) := js"draft()"
      )
  }

  private val composeNs = "_c_reply_00002deditor_compose_00002dthread_00002d8"
  private val edit17Ns  = "_c_reply_00002deditor_edit_00002dreply_00002d17"
  private val edit42Ns  = "_c_reply_00002deditor_edit_00002dreply_00002d42"

  private def editorRender(ns: String): String =
    s"""<reply-editor data-signals__ifmissing="{&quot;${ns}.draft&quot;: &quot;&quot;, &quot;${ns}.expanded&quot;: false}"><div data-bind:${ns}.draft data-show="$$${ns}.expanded"></div></reply-editor>"""

  def spec = suite("Component")(
    suite("ComponentKey")(
      test("encode leaves letters and digits unchanged") {
        assertTrue(ComponentKey.encode("abcXYZ019") == "abcXYZ019")
      },
      test("encode escapes punctuation injectively") {
        assertTrue(ComponentKey.encode("a-b") == "a_00002db") &&
        assertTrue(ComponentKey.encode("edit-reply-17") == "edit_00002dreply_00002d17") &&
        assertTrue(ComponentKey.encode("a$b") == "a_000024b") &&
        assertTrue(ComponentKey.encode("a/b.c:d") == "a_00002fb_00002ec_00003ad")
      },
      test("encode never emits double underscores") {
        val encoded = ComponentKey.encode("a--b__c d/e.f:g")
        assertTrue(!encoded.contains("__")) &&
        assertTrue(ComponentKey.decode(encoded) == "a--b__c d/e.f:g")
      },
      test("encode output is valid Datastar signal-name syntax") {
        val encoded = ComponentKey.encode("edit-reply-17 $pecial/chars!")
        assertTrue(encoded == "edit_00002dreply_00002d17_000020_000024pecial_00002fchars_000021") &&
        assertTrue(!encoded.exists(c => c == '$' || c == '-' || c == '.')) &&
        assertTrue(Signal.isValidName(ComponentKey.namespaceFor("reply-editor", "edit-reply-17") + ".draft"))
      },
      test("distinct raw keys encode distinctly") {
        assertTrue(ComponentKey.encode("a_b") == "a_ub") &&
        assertTrue(ComponentKey.encode("a$ub") == "a_000024ub") &&
        assertTrue(ComponentKey.encode("a-b") != ComponentKey.encode("a$b")) &&
        assertTrue(ComponentKey.encode("a_b") != ComponentKey.encode("a$ub"))
      },
      test("decode reverses encode") {
        val raw = "compose-thread-8 $pecial_chars!"
        assertTrue(ComponentKey.decode(ComponentKey.encode(raw)) == raw)
      },
      test("empty key is rejected") {
        assertTrue(Try(ComponentKey("")).isFailure)
      },
      test("encode(null) throws IllegalArgumentException, not NullPointerException") {
        val result = Try(ComponentKey.encode(null))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException])
      },
      test("decode(null) throws IllegalArgumentException, not NullPointerException") {
        val result = Try(ComponentKey.decode(null))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException])
      },
      test("invalid encoding is rejected") {
        assertTrue(Try(ComponentKey.decode("a_")).isFailure) &&
        assertTrue(Try(ComponentKey.decode("a_zzzzzz")).isFailure) &&
        assertTrue(Try(ComponentKey.decode("a_123")).isFailure)
      }
    ),
    suite("declaration ownership")(
      test("Signal.local outside a component does not compile") {
        typeCheck("""
          import zio.http.datastar._
          val bad = Signal.local[String]("bad", "x")
        """).map(result => assertTrue(result.isLeft))
      },
      test("binding a foreign declaration does not compile") {
        typeCheck("""
          import zio.http.datastar._
          import zio.blocks.html._
          object A extends Component[String]("a-comp") {
            val s = Signal.local[String]("s", "x")
            def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = div("a")
          }
          object B extends Component[String]("b-comp") {
            def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = {
              val other = scope.bind(A.s)
              div("b")
            }
          }
        """).map(result => assertTrue(result.isLeft))
      },
      test("binding a foreign declaration at an erased boundary throws") {
        val result = Try(OwnerA.ref("k1").element("x"))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("does not belong"))
      },
      test("LocalSignal := serializes with the value schema") {
        val update = ReplyEditor.draft := "hi"
        assertTrue(update.serialized == "\"hi\"") &&
        assertTrue(update.local.name == "draft")
      }
    ),
    suite("deterministic binding names")(
      test("three editors render distinct bound signal names") {
        val composer = ReplyEditor.ref("compose-thread-8").element(EditorProps("", "", 0L)).render
        val edit17   = ReplyEditor.ref("edit-reply-17").element(EditorProps("17", "Original reply", 4L)).render
        val edit42   = ReplyEditor.ref("edit-reply-42").element(EditorProps("42", "Other reply", 2L)).render
        assertTrue(composer == editorRender(composeNs)) &&
        assertTrue(edit17 == editorRender(edit17Ns)) &&
        assertTrue(edit42 == editorRender(edit42Ns))
      },
      test("ref exposes tag and key") {
        val ref = ReplyEditor.ref("edit-reply-17")
        assertTrue(ref.tag == "reply-editor") &&
        assertTrue(ref.key == "edit-reply-17")
      },
      test("declaration without initial renders no init attribute") {
        val result = Bare.ref("k1").element("x").render
        assertTrue(result == """<bare><div data-bind:_c_bare_k1.flag></div></bare>""")
      }
    ),
    suite("duplicate local bindings")(
      test("same local name with differing defaults throws") {
        val result = Try(ConflictComp.ref("k").element("x"))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException]) &&
        assertTrue(result.failed.get.getMessage.contains("differing default"))
      },
      test("same local name with identical defaults binds idempotently once") {
        val result = SameComp.ref("k").element("x").render
        assertTrue(
          result ==
            """<same-comp data-signals__ifmissing="{&quot;_c_same_00002dcomp_k.shared&quot;: &quot;one&quot;}"><div data-bind:_c_same_00002dcomp_k.shared></div></same-comp>"""
        )
      }
    ),
    suite("page uniqueness")(
      test("rendering the same instance twice on one page throws") {
        val page = ComponentPage()
        ReplyEditor.ref("dup").element(EditorProps("1", "a", 1L), page)
        val second = Try(ReplyEditor.ref("dup").element(EditorProps("1", "a", 1L), page))
        assertTrue(second.isFailure) &&
        assertTrue(second.failed.get.getMessage.contains("Duplicate component instance"))
      },
      test("two components sharing one key on one page throw") {
        val page = ComponentPage()
        ReplyEditor.ref("same").element(EditorProps("1", "a", 1L), page)
        val clash = Try(Bare.ref("same").element("x", page))
        assertTrue(clash.isFailure) &&
        assertTrue(clash.failed.get.getMessage.contains("Duplicate component key"))
      },
      test("same instance renders fine on fresh pages") {
        val ref    = ReplyEditor.ref("dup")
        val first  = ref.element(EditorProps("1", "a", 1L), ComponentPage()).render
        val second = ref.element(EditorProps("1", "a", 1L), ComponentPage()).render
        assertTrue(first == second) &&
        assertTrue(first == editorRender("_c_reply_00002deditor_dup"))
      }
    ),
    suite("nested scopes")(
      test("nested child renders with derived key and isolated signals") {
        val result = ParentPanel.ref("shell").element("props").render
        assertTrue(
          result ==
            """<parent-panel data-signals__ifmissing="{&quot;_c_parent_00002dpanel_shell.title&quot;: &quot;parent&quot;}"><div data-bind:_c_parent_00002dpanel_shell.title><toolbar data-signals__ifmissing="{&quot;_c_toolbar_shell_00002ftoolbar.label&quot;: &quot;tools&quot;}"><div data-bind:_c_toolbar_shell_00002ftoolbar.label></div></toolbar></div></parent-panel>"""
        )
      },
      test("childKey derives from the parent key") {
        val scope = new ComponentScope[Any](new Object, "ns", "edit-reply-17", ComponentPage())
        assertTrue(scope.childKey("toolbar") == "edit-reply-17/toolbar")
      },
      test("duplicate nested segments on one page throw") {
        val result = Try(DoubleParent.ref("shell").element("props", ComponentPage()))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("Duplicate component instance"))
      }
    ),
    suite("definition validation")(
      test("empty component tag is rejected") {
        val result = Try(new Component[String]("") {
          def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = div(props)
        })
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException])
      },
      test("Scope alias renders the same bound instance as ComponentScope[Owner]") {
        val result = Aliased.ref("k1").element("x").render
        assertTrue(
          result ==
            """<aliased data-signals__ifmissing="{&quot;_c_aliased_k1.label&quot;: &quot;tools&quot;}"><div data-bind:_c_aliased_k1.label></div></aliased>"""
        )
      },
      test("locals resolve bind-free with bound names and ifmissing registration") {
        val result = AutoForm.ref("s1").element("x").render
        assertTrue(
          result ==
            """<auto-form data-signals__ifmissing="{&quot;_c_auto_00002dform_s1.draft&quot;: &quot;&quot;, &quot;_c_auto_00002dform_s1.busy&quot;: false}"><div data-bind:_c_auto_00002dform_s1.draft data-text="$_c_auto_00002dform_s1.draft" data-indicator:_c_auto_00002dform_s1.busy data-computed:_c_auto_00002dform_s1.draft="draft()"></div></auto-form>"""
        )
      },
      test("null and empty keys report the actual value") {
        val nullKey  = Try(ComponentKey(null))
        val emptyKey = Try(ComponentKey(""))
        assertTrue(nullKey.failed.get.getMessage == "Invalid component key 'null'. Keys must be non-empty.") &&
        assertTrue(emptyKey.failed.get.getMessage == "Invalid component key ''. Keys must be non-empty.")
      },
      test("null and empty tags report the actual value") {
        def define(tag: String) = Try(new Component[String](tag) {
          def view(props: String)(implicit scope: ComponentScope[Owner]): Dom = div(props)
        })
        assertTrue(
          define(null).failed.get.getMessage == "Invalid component tag 'null'. Tags must be non-empty."
        ) &&
        assertTrue(define("").failed.get.getMessage == "Invalid component tag ''. Tags must be non-empty.")
      },
      test("missing ComponentOwner reports the Component-subclass remedy") {
        typeCheck("""
          import zio.http.datastar._
          val bad = Signal.local[String]("bad", "x")
        """).map(result => assertTrue(result.isLeft) && assertTrue(result.swap.toOption.get.contains("Component")))
      },
      test("a local used with no scope in sight does not compile") {
        typeCheck("""
          import zio.http.datastar._
          import zio.blocks.html._
          object Lonely extends Component[String]("lonely") {
            val s = Signal.local[String]("s", "x")
            def view(props: String)(implicit scope: Scope): Dom = div("ok")
          }
          div(dataBind(Lonely.s))
        """).map(result => assertTrue(result.isLeft))
      },
      test("a foreign local does not resolve in another scope") {
        typeCheck("""
          import zio.http.datastar._
          import zio.blocks.html._
          object A2 extends Component[String]("a2") {
            val s = Signal.local[String]("s", "x")
            def view(props: String)(implicit scope: Scope): Dom = div("a")
          }
          object B2 extends Component[String]("b2") {
            def view(props: String)(implicit scope: Scope): Dom =
              div(dataBind(A2.s), dataText := A2.s)
          }
        """).map(result => assertTrue(result.isLeft))
      },
      test("empty child key segment is rejected") {
        val scope  = new ComponentScope[Any](new Object, "ns", "edit-reply-17", ComponentPage())
        val result = Try(scope.childKey(""))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException])
      }
    ),
    suite("init-ifmissing rendering")(
      test("init preserves declaration order and existing input semantics") {
        val result = ReplyEditor.ref("compose-thread-8").element(EditorProps("", "", 0L)).render
        assertTrue(result == editorRender(composeNs))
      },
      test("array and object defaults serialize per instance") {
        val first  = ListEditor.ref("l1").element("x").render
        val second = ListEditor.ref("l2").element("x").render
        assertTrue(
          first ==
            """<list-editor data-signals__ifmissing="{&quot;_c_list_00002deditor_l1.tags&quot;: [&quot;a&quot;,&quot;b&quot;], &quot;_c_list_00002deditor_l1.counts&quot;: {&quot;x&quot;:1}}"><div data-bind:_c_list_00002deditor_l1.tags data-bind:_c_list_00002deditor_l1.counts></div></list-editor>"""
        ) &&
        assertTrue(
          second ==
            """<list-editor data-signals__ifmissing="{&quot;_c_list_00002deditor_l2.tags&quot;: [&quot;a&quot;,&quot;b&quot;], &quot;_c_list_00002deditor_l2.counts&quot;: {&quot;x&quot;:1}}"><div data-bind:_c_list_00002deditor_l2.tags data-bind:_c_list_00002deditor_l2.counts></div></list-editor>"""
        )
      }
    )
  )
}
