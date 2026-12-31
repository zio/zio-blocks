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

import _root_.zio.blocks.html._
import _root_.zio.blocks.schema.json.Json
import _root_.zio.http.Response
import _root_.zio.http.htmx.headers.{HxEventPayload, HxLocation, HxTriggerHeader}
import _root_.zio.test._

object HtmxSecuritySpec extends ZIOSpecDefault {
  def spec = suite("HtmxSecurity")(
    suite("attribute escaping")(
      test("attribute values escape HTML metacharacters") {
        val result = button(
          hxPost     := "javascript:alert(1)",
          hxConfirm  := "\"><script>alert(1)</script>",
          hxOn.click := js"""alert('x"<>&')"""
        ).render
        assertTrue(
          result ==
            """<button hx-post="unsafe:javascript:alert(1)" hx-confirm="&quot;&gt;&lt;script&gt;alert(1)&lt;/script&gt;" hx-on:click="alert(&#x27;x&quot;&lt;&gt;&amp;&#x27;)"></button>"""
        )
      },
      test("obfuscated javascript schemes in htmx URL attributes are blocked") {
        val result = div(
          hxGet     := "java\tscript:alert(1)",
          hxPushUrl := HxUrlUpdate("java\nscript:alert(1)")
        ).render
        assertTrue(
          result ==
            """<div hx-get="unsafe:java	script:alert(1)" hx-push-url="unsafe:java
script:alert(1)"></div>"""
        )
      },
      test("JSON attribute values are HTML-escaped") {
        val values = HxVals.json(Json.Object("x" -> Json.String("</script>")))
        val result = div(hxVals := values).render
        assertTrue(
          result == """<div hx-vals="{&quot;x&quot;:&quot;&lt;/script&gt;&quot;}"></div>"""
        )
      }
    ),
    suite("response headers")(
      test("JSON trigger header escapes non-ASCII characters to ASCII") {
        val json   = Json.Object("message" -> Json.String("caf\u00e9 \u2713"))
        val header = HxTriggerHeader(HxEventPayload.JsonValue(json))
        val wire   = header.renderedValue
        assertTrue(wire == "{\"message\":\"caf\\u00e9 \\u2713\"}") &&
        assertTrue(HxTriggerHeader.parse(wire) == header)
      },
      test("HX-Location JSON escapes non-ASCII characters to ASCII") {
        val header = HxLocation("/caf\u00e9/\u2713")
        assertTrue(header.renderedValue == "{\"path\":\"/caf\\u00e9/\\u2713\"}") &&
        assertTrue(HxLocation.parse(header.renderedValue) == header)
      },
      test("CR or LF in an event name is rejected when adding the header") {
        val header = HxTriggerHeader(HxEventPayload.Event("ok\r\nX-Injected: 1"))
        val result = scala.util.Try(Response.ok.addHeader(header))
        assertTrue(
          result.isFailure,
          result.failed.get.isInstanceOf[IllegalArgumentException]
        )
      }
    )
  )
}
