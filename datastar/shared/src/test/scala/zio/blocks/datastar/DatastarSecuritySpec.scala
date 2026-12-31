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

import zio.blocks.chunk.Chunk
import zio.blocks.html.{dataAttr => _, _}
import zio.test._

object DatastarSecuritySpec extends ZIOSpecDefault {
  def spec = suite("DatastarSecurity")(
    suite("SSE event framing")(
      test("multi-line element content repeats the elements key on every line") {
        val wire = DatastarEvent.patchElements(div("line1\nline2")).renderSSE
        assertTrue(
          wire ==
            "event: datastar-patch-elements\n" +
            "data: elements <div>line1\n" +
            "data: elements line2</div>\n" +
            "\n"
        )
      },
      test("CRLF and lone CR line breaks are normalized and prefixed") {
        val dom  = Dom.Element.Generic("pre", Chunk.empty, Chunk(Dom.Text("a\r\nb\rc")))
        val wire = DatastarEvent.patchElements(dom).renderSSE
        assertTrue(
          wire ==
            "event: datastar-patch-elements\n" +
            "data: elements <pre>a\n" +
            "data: elements b\n" +
            "data: elements c</pre>\n" +
            "\n"
        )
      },
      test("multi-line script content repeats the elements key") {
        val wire = DatastarEvent
          .executeScript(js"""if (true) {
  console.log('hello');
}""").renderSSE
        assertTrue(
          wire ==
            "event: datastar-patch-elements\n" +
            "data: selector body\n" +
            "data: mode append\n" +
            "data: elements <script data-effect=\"el.remove()\">if (true) {\n" +
            "data: elements   console.log('hello');\n" +
            "data: elements }</script>\n" +
            "\n"
        )
      },
      test("multi-line raw JSON signals repeat the signals key") {
        val wire = DatastarEvent.patchSignalsRaw("{\n  \"one\": 1\n}").renderSSE
        assertTrue(
          wire ==
            "event: datastar-patch-signals\n" +
            "data: signals {\n" +
            "data: signals   \"one\": 1\n" +
            "data: signals }\n" +
            "\n"
        )
      },
      test("a newline in raw signals cannot inject another data field") {
        val wire = DatastarEvent.patchSignalsRaw("{\"a\":1}\nmode append").renderSSE
        assertTrue(
          wire ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"a\":1}\n" +
            "data: signals mode append\n" +
            "\n"
        )
      },
      test("a newline in a selector is rejected") {
        val selector = CssSelector.raw("body\nmode append\nelements <script>alert(1)</script>")
        val result   = scala.util.Try(DatastarEvent.patchElements(div("x")).selector(selector).renderSSE)
        assertTrue(
          result.isFailure,
          result.failed.get.isInstanceOf[IllegalArgumentException],
          result.failed.get.getMessage == "selector must not contain CR or LF"
        )
      },
      test("a newline in a namespace is rejected") {
        val result = scala.util.Try(
          DatastarEvent
            .patchElements(div("x"))
            .namespace("svg\nelements <script>alert(1)</script>")
            .renderSSE
        )
        assertTrue(
          result.isFailure,
          result.failed.get.isInstanceOf[IllegalArgumentException],
          result.failed.get.getMessage == "namespace must not contain CR or LF"
        )
      },
      test("a newline in a removeElements selector is rejected") {
        val result = scala.util.Try(DatastarEvent.removeElements(CssSelector.raw("#a\n#b")).renderSSE)
        assertTrue(
          result.isFailure,
          result.failed.get.isInstanceOf[IllegalArgumentException],
          result.failed.get.getMessage == "selector must not contain CR or LF"
        )
      },
      test("eventId CR/LF and negative retry are rejected") {
        val badId = scala.util.Try(
          DatastarEvent.patchSignalsRaw("{}").eventId("a\r\nb").renderSSE
        )
        val badRetry = scala.util.Try(
          DatastarEvent.patchSignalsRaw("{}").retry(-1L).renderSSE
        )
        assertTrue(
          badId.isFailure,
          badRetry.isFailure
        )
      }
    ),
    suite("attribute escaping and names")(
      test("Datastar attribute expressions escape HTML metacharacters") {
        val result = div(dataText := js"""alert('x"<>&')""").render
        assertTrue(
          result ==
            """<div data-text="alert(&#x27;x&quot;&lt;&gt;&amp;&#x27;)"></div>"""
        )
      },
      test("dataClass with a quote or space in the name is rejected at render") {
        val result = scala.util.Try(div(dataClass("x\" onclick=\"alert(1)") := js"true").render)
        assertTrue(
          result.isFailure,
          result.failed.get.isInstanceOf[IllegalArgumentException],
          result.failed.get.getMessage == "Invalid HTML attribute name: data-class:x\" onclick=\"alert(1)"
        )
      },
      test("dataAttr with a tag breakout in the name is rejected at render") {
        val result = scala.util.Try(div(dataAttr("x><script>alert(1)</script>") := js"true").render)
        assertTrue(
          result.isFailure,
          result.failed.get.isInstanceOf[IllegalArgumentException]
        )
      },
      test("dataOn with a quote in the custom event name is rejected at render") {
        val result = scala.util.Try(div(dataOn("x\" onclick=\"alert(1)") := js"true").render)
        assertTrue(
          result.isFailure,
          result.failed.get.isInstanceOf[IllegalArgumentException]
        )
      }
    )
  )
}
