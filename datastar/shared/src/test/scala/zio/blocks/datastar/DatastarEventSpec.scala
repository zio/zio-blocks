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
import zio.blocks.chunk.Chunk
import zio.blocks.html.{dataAttr => _, _}
import zio.blocks.maybe.Maybe
import zio.blocks.schema.Schema
import zio.test._

object DatastarEventSpec extends ZIOSpecDefault {
  object ScriptHost extends Component[String]("script-host") {
    val note = Signal.local[String]("note", "")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(note)))
  }

  def spec = suite("DatastarEvent")(
    suite("PatchElements")(
      test("basic: just Dom with default mode (outer)") {
        val dom = Dom.Element.Generic(
          "div",
          Chunk(Dom.Attribute.KeyValue("id", Dom.AttributeValue.StringValue("foo"))),
          Chunk(Dom.Text("Hello"))
        )
        val result = DatastarEvent.patchElements(dom).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "data: elements <div id=\"foo\">Hello</div>\n" +
            "\n"
        )
      },
      test("with selector and non-default mode") {
        val dom = Dom.Element.Generic(
          "div",
          Chunk(Dom.Attribute.KeyValue("id", Dom.AttributeValue.StringValue("foo"))),
          Chunk(Dom.Text("Hello"))
        )
        val result = DatastarEvent
          .patchElements(dom)
          .selector(CssSelector.id("foo"))
          .mode(ElementPatchMode.Inner)
          .renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "data: selector #foo\n" +
            "data: mode inner\n" +
            "data: elements <div id=\"foo\">Hello</div>\n" +
            "\n"
        )
      },
      test("with all options: viewTransition, namespace, eventId, retry") {
        val dom    = Dom.Element.Generic("span", Chunk.empty, Chunk(Dom.Text("Hi")))
        val result = DatastarEvent
          .patchElements(dom)
          .selector(CssSelector.`class`("container"))
          .mode(ElementPatchMode.Prepend)
          .viewTransition
          .namespace("custom")
          .eventId("evt-1")
          .retry(5000L)
          .renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "id: evt-1\n" +
            "retry: 5000\n" +
            "data: selector .container\n" +
            "data: mode prepend\n" +
            "data: useViewTransition true\n" +
            "data: namespace custom\n" +
            "data: elements <span>Hi</span>\n" +
            "\n"
        )
      },
      test("multi-line HTML gets separate data: elements lines") {
        val dom = Dom.Element.Generic(
          "div",
          Chunk.empty,
          Chunk(
            Dom.Element.Generic("p", Chunk.empty, Chunk(Dom.Text("line1"))),
            Dom.Element.Generic("p", Chunk.empty, Chunk(Dom.Text("line2")))
          )
        )
        val rendered = dom.renderMinified
        assertTrue(rendered == "<div><p>line1</p><p>line2</p></div>") &&
        assertTrue(
          DatastarEvent.patchElements(dom).renderSSE ==
            "event: datastar-patch-elements\n" +
            "data: elements <div><p>line1</p><p>line2</p></div>\n" +
            "\n"
        )
      },
      test("default mode (outer) is omitted from output") {
        val dom    = Dom.Element.Generic("div", Chunk.empty, Chunk.empty)
        val result = DatastarEvent.patchElements(dom).mode(ElementPatchMode.Outer).renderSSE
        assertTrue(!result.contains("data: mode"))
      },
      test("eventId only adds id field") {
        val dom    = Dom.Element.Generic("div", Chunk.empty, Chunk.empty)
        val result = DatastarEvent.patchElements(dom).eventId("abc").renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "id: abc\n" +
            "data: elements <div></div>\n" +
            "\n"
        )
      },
      test("retry only adds retry field") {
        val dom    = Dom.Element.Generic("div", Chunk.empty, Chunk.empty)
        val result = DatastarEvent.patchElements(dom).retry(1000L).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "retry: 1000\n" +
            "data: elements <div></div>\n" +
            "\n"
        )
      }
    ),
    suite("PatchSignals")(
      test("single SignalUpdate") {
        val count  = Signal[Int]("count")
        val update = count := 42
        val result = DatastarEvent.patchSignals(update).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"count\":42}\n" +
            "\n"
        )
      },
      test("multiple SignalUpdates merged into single JSON") {
        val count  = Signal[Int]("count")
        val query  = Signal[String]("query")
        val result = DatastarEvent.patchSignals(count := 42, query := "hello").renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"count\":42,\"query\":\"hello\"}\n" +
            "\n"
        )
      },
      test("dotted names render as nested objects sharing prefixes") {
        val name   = Signal[String]("user.profile.name")
        val email  = Signal[String]("user.profile.email")
        val count  = Signal[Int]("count")
        val result =
          DatastarEvent.patchSignals(name := "x", email := "y", count := 1).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"user\":{\"profile\":{\"name\":\"x\",\"email\":\"y\"}},\"count\":1}\n" +
            "\n"
        )
      },
      test("with onlyIfMissing") {
        val count  = Signal[Int]("count")
        val result = DatastarEvent.patchSignals(count := 0).onlyIfMissing.renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: onlyIfMissing true\n" +
            "data: signals {\"count\":0}\n" +
            "\n"
        )
      },
      test("with eventId and retry") {
        val count  = Signal[Int]("count")
        val result = DatastarEvent.patchSignals(count := 1).eventId("sig-1").retry(3000L).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "id: sig-1\n" +
            "retry: 3000\n" +
            "data: signals {\"count\":1}\n" +
            "\n"
        )
      },
      test("raw JSON signals") {
        val result = DatastarEvent.patchSignalsRaw("""{"count":42,"active":true}""").renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"count\":42,\"active\":true}\n" +
            "\n"
        )
      },
      test("raw JSON signals with onlyIfMissing") {
        val result = DatastarEvent.patchSignalsRaw("""{"x":1}""").onlyIfMissing.renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: onlyIfMissing true\n" +
            "data: signals {\"x\":1}\n" +
            "\n"
        )
      }
    ),
    suite("removeElements")(
      test("creates patchElements with Remove mode and selector") {
        val result = DatastarEvent.removeElements(CssSelector.id("old")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "data: selector #old\n" +
            "data: mode remove\n" +
            "data: elements \n" +
            "\n"
        )
      }
    ),
    suite("executeScript")(
      test("creates patchElements with script element, body selector, append mode, and data-effect") {
        val code   = js"console.log('hello')"
        val result = DatastarEvent.executeScript(code).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "data: selector body\n" +
            "data: mode append\n" +
            "data: elements <script data-effect=\"el.remove()\">console.log('hello')</script>\n" +
            "\n"
        )
      },
      test("escapes every closing tag opener in script content") {
        val code   = js"</sCrIpT><div></DIV>"
        val result = DatastarEvent.executeScript(code).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "data: selector body\n" +
            "data: mode append\n" +
            "data: elements <script data-effect=\"el.remove()\"><\\/sCrIpT><div><\\/DIV></script>\n" +
            "\n"
        )
      },
      test("neutralizes an embedded script close tag") {
        val code   = js"alert('</script><script>alert(1)')"
        val result = DatastarEvent.executeScript(code).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "data: selector body\n" +
            "data: mode append\n" +
            "data: elements <script data-effect=\"el.remove()\">alert('<\\/script><script>alert(1)')</script>\n" +
            "\n"
        )
      }
    ),
    suite("single-line field validation")(
      test("selector with a newline is rejected") {
        val result = Try(DatastarEvent.patchElements(Dom.Empty).selector(CssSelector.raw("a\nb")))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException]) &&
        assertTrue(result.failed.get.getMessage.contains("SSE selector must not contain CR or LF"))
      },
      test("namespace with a newline is rejected") {
        val result = Try(DatastarEvent.patchElements(Dom.Empty).namespace("a\nb"))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException]) &&
        assertTrue(result.failed.get.getMessage.contains("SSE namespace must not contain CR or LF"))
      },
      test("namespace with a carriage return is rejected") {
        val result = Try(DatastarEvent.patchElements(Dom.Empty).namespace("a\rb"))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException]) &&
        assertTrue(result.failed.get.getMessage.contains("SSE namespace must not contain CR or LF"))
      },
      test("removeElements with a carriage return selector is rejected") {
        val result = Try(DatastarEvent.removeElements(CssSelector.raw("a\rb")))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException])
      },
      test("removeComponent with a newline selector is rejected") {
        val result = Try(DatastarEvent.removeComponent(ScriptHost.ref("s1"), CssSelector.raw("a\nb")))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException])
      },
      test("removeComponent namespace with a newline is rejected") {
        val result = Try(
          DatastarEvent
            .removeComponent(ScriptHost.ref("s1"), CssSelector.id("s1"))
            .copy(namespace = Maybe.present("a\nb"))
        )
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException]) &&
        assertTrue(result.failed.get.getMessage.contains("SSE namespace must not contain CR or LF"))
      }
    ),
    suite("patchSignals special character escaping")(
      test("signal name with double-quote is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("has\"quote", "1")).renderSSE
        assertTrue(result.contains("has\\\"quote"))
      },
      test("signal name with backslash is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("back\\slash", "1")).renderSSE
        assertTrue(result.contains("back\\\\slash"))
      },
      test("signal name with newline is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("line\nnewline", "1")).renderSSE
        assertTrue(result.contains("line\\nnewline"))
      },
      test("signal name with carriage return is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("cr\rname", "1")).renderSSE
        assertTrue(result.contains("cr\\rname"))
      },
      test("signal name with tab is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("tab\tname", "1")).renderSSE
        assertTrue(result.contains("tab\\tname"))
      },
      test("signal name with backspace is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("has\bbackspace", "1")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"has\\bbackspace\":1}\n" +
            "\n"
        )
      },
      test("signal name with form feed is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("has\fformfeed", "1")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"has\\fformfeed\":1}\n" +
            "\n"
        )
      },
      test("signal name with control character is unicode-escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("has\u0001control", "1")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"has\\u0001control\":1}\n" +
            "\n"
        )
      },
      test("signal name with unicode line separator is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("has\u2028separator", "1")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"has\\u2028separator\":1}\n" +
            "\n"
        )
      },
      test("signal name with unicode paragraph separator is escaped") {
        val result = DatastarEvent.patchSignals(new SignalUpdate[Int]("has\u2029separator", "1")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"has\\u2029separator\":1}\n" +
            "\n"
        )
      }
    )
  )
}
