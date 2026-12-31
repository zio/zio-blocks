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

import zio.test._

object HtmlInterpolatorSecuritySpec extends ZIOSpecDefault {
  def spec = suite("HtmlInterpolatorSecurity")(
    suite("attribute context detection")(
      test("string in a quoted attribute is escaped exactly once") {
        val value  = "a&b<\"'"
        val result = html"""<a title="$value">x</a>"""
        assertTrue(result.render == """<a title="a&amp;b&lt;&quot;&#x27;">x</a>""")
      },
      test("value in a partially quoted attribute is substituted") {
        val n      = 2
        val result = html"""<div id="user-$n">x</div>"""
        assertTrue(result == div(id := "user-2")("x"))
      },
      test("value in a partially quoted attribute cannot break out") {
        val name   = "a\" onmouseover=\"alert(1)"
        val result = html"""<input value="hello-$name"/>"""
        assertTrue(
          result.render ==
            """<input value="hello-a&quot; onmouseover=&quot;alert(1)"/>"""
        )
      },
      test("value in a single-quoted partial attribute is escaped once") {
        val value  = "<'\"&"
        val result = html"""<div title='x-$value'>y</div>"""
        assertTrue(result.render == """<div title="x-&lt;&#x27;&quot;&amp;">y</div>""")
      },
      test("string in an unquoted attribute is auto-quoted and cannot add attributes") {
        val value  = "x onclick=alert(1)"
        val result = html"""<div class=$value>x</div>"""
        assertTrue(result.render == """<div class="x onclick=alert(1)">x</div>""")
      },
      test("quotes in an unquoted attribute value are escaped") {
        val value  = "\" onmouseover=\"alert(1)"
        val result = html"""<div title=$value>x</div>"""
        assertTrue(
          result.render == """<div title="&quot; onmouseover=&quot;alert(1)">x</div>"""
        )
      },
      test("whitespace between equals and value does not allow injection") {
        val value  = "x onclick=alert(1)"
        val result = html"""<div class=
$value>x</div>"""
        assertTrue(result.render == """<div class="x onclick=alert(1)">x</div>""")
      },
      test("adjacent unquoted interpolations join in one attribute value") {
        val first  = "x"
        val second = " y"
        val result = html"""<div class=$first$second>t</div>"""
        assertTrue(result.render == """<div class="x y">t</div>""")
      },
      test("equals in content does not turn the value into an attribute") {
        val n      = 2
        val result = html"<p>Total = $n</p>"
        assertTrue(result.render == "<p>Total = 2</p>")
      }
    ),
    suite("entity handling")(
      test("template text entity is decoded and escaped once") {
        val result = html"<p>Tea &amp; cake</p>"
        assertTrue(result.render == "<p>Tea &amp; cake</p>")
      },
      test("template attribute entity is decoded and escaped once") {
        val result = html"""<a title="a&amp;b">x</a>"""
        assertTrue(result.render == """<a title="a&amp;b">x</a>""")
      },
      test("escaped entities are not decoded twice") {
        val result = html"<p>&amp;lt;script&amp;gt;</p>"
        assertTrue(result.render == "<p>&amp;lt;script&amp;gt;</p>")
      },
      test("entity-like text in an interpolated attribute stays literal") {
        val value  = "&lt;script&gt;"
        val result = html"""<a title="$value">x</a>"""
        assertTrue(result.render == """<a title="&amp;lt;script&amp;gt;">x</a>""")
      },
      test("script and style body entities are not decoded") {
        val scriptResult = html"<script>a &amp;&amp; b</script>"
        val styleResult  = html"<style>a &amp; b</style>"
        assertTrue(
          scriptResult.render == "<script>a &amp;&amp; b</script>",
          styleResult.render == "<style>a &amp; b</style>"
        )
      },
      test("all supported named entities decode once") {
        val result = html"<p>&amp;&lt;&gt;&quot;&apos;</p>"
        assertTrue(result.render == "<p>&amp;&lt;&gt;&quot;&#x27;</p>")
      },
      test("unknown named entities stay literal") {
        val result = html"<p>&unknown;</p>"
        assertTrue(result.render == "<p>&amp;unknown;</p>")
      },
      test("decimal numeric entities decode once") {
        val result = html"<p>&#39;&#60;&#62;</p>"
        assertTrue(result.render == "<p>&#x27;&lt;&gt;</p>")
      },
      test("hex numeric entities accept either x case") {
        val result = html"<p>&#x27;&#X3c;</p>"
        assertTrue(result.render == "<p>&#x27;&lt;</p>")
      },
      test("malformed numeric entities stay literal") {
        val result = html"<p>&#;&#39&#x;&#0;&#xD800;&#x110000;</p>"
        assertTrue(
          result.render == "<p>&amp;#;&amp;#39&amp;#x;&amp;#0;&amp;#xD800;&amp;#x110000;</p>"
        )
      },
      test("lonely ampersands stay literal") {
        val result = html"<p>&&#</p>"
        assertTrue(result.render == "<p>&amp;&amp;#</p>")
      }
    ),
    suite("URL attributes")(
      test("obfuscated javascript scheme in an interpolated href is blocked") {
        val url    = "java\tscript:alert(1)"
        val result = html"""<a href="$url">x</a>"""
        assertTrue(result.render == "<a href=\"unsafe:java\tscript:alert(1)\">x</a>")
      },
      test("srcset with a dangerous candidate is blocked") {
        val result = html"""<img srcset="/a 1x, javascript:alert(1) 2x"/>"""
        assertTrue(
          result.render == """<img srcset="/a 1x, unsafe:javascript:alert(1) 2x"/>"""
        )
      }
    )
  )
}
