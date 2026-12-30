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

package zio.blocks.docs

import zio.blocks.chunk.Chunk
import zio.test._

object MarkdownSecuritySpec extends MarkdownBaseSpec {
  def spec = suite("Markdown security and robustness")(
    suite("NUL replacement")(
      test("replaces U+0000 with U+FFFD in parsed text") {
        val result = Parser.parse("a\u0000b")
        assertTrue(
          result == Right(Doc(Chunk(Paragraph(Chunk(Text("a\uFFFDb"))))))
        )
      },
      test("replaces U+0000 in headings and code blocks") {
        val heading = Parser.parse("# a\u0000b")
        val code    = Parser.parse("```\na\u0000b\n```")
        assertTrue(
          heading == Right(Doc(Chunk(Heading(HeadingLevel.H1, Chunk(Text("a\uFFFDb")))))),
          code == Right(Doc(Chunk(CodeBlock(None, "a\uFFFDb"))))
        )
      },
      test("HTML output contains the replacement character, not NUL") {
        val result = Parser.parse("a\u0000b").map(HtmlRenderer.renderFragment)
        assertTrue(result == Right("<p>a\uFFFDb</p>"))
      }
    ),
    suite("ordered list marker bounds")(
      test("returns a typed Left for a marker above Int.MaxValue") {
        val result = Parser.parse("2147483648. item")
        val error  = result.swap.toOption.get
        assertTrue(
          result.isLeft,
          error.message == "Invalid ordered list start: 2147483648",
          error.line == 1
        )
      },
      test("returns a typed Left for a very long digit run") {
        val result = Parser.parse("999999999999999999999999. item")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Invalid ordered list start: 999999999999999999999999"
        )
      },
      test("accepts a marker at Int.MaxValue") {
        val result = Parser.parse("2147483647. item")
        assertTrue(
          result == Right(
            Doc(
              Chunk(
                OrderedList(
                  2147483647,
                  Chunk(ListItem(Chunk(Paragraph(Chunk(Text("item")))), None)),
                  tight = true
                )
              )
            )
          )
        )
      },
      test("keeps a list item with an out-of-range marker as paragraph text") {
        val result = Parser.parse("- 2147483648. x")
        assertTrue(
          result == Right(
            Doc(
              Chunk(
                BulletList(
                  Chunk(ListItem(Chunk(Paragraph(Chunk(Text("2147483648. x")))), None)),
                  tight = true
                )
              )
            )
          )
        )
      }
    ),
    suite("nesting depth limits")(
      test("returns Left instead of overflowing the stack on deeply nested block quotes") {
        val result = Parser.parse("> " * 150 + "x")
        val error  = result.swap.toOption.get
        assertTrue(
          result.isLeft,
          error.message == "Nesting too deep (max is 100)",
          error.line == 1,
          error.input.nonEmpty
        )
      },
      test("returns Left instead of overflowing the stack on compact nested block quotes") {
        val result = Parser.parse(">" * 150 + " x")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Nesting too deep (max is 100)"
        )
      },
      test("returns Left instead of overflowing the stack on densely nested bullet lists") {
        val result = Parser.parse("- " * 150 + "x")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Nesting too deep (max is 100)"
        )
      },
      test("returns Left instead of overflowing the stack on densely nested ordered lists") {
        val result = Parser.parse("1. " * 150 + "x")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Nesting too deep (max is 100)"
        )
      },
      test("still accepts nesting well below the limit") {
        val quote = Parser.parse("> " * 10 + "x")
        val list  = Parser.parse("- " * 10 + "x")
        assertTrue(quote.isRight, list.isRight)
      },
      test("accepts exactly 100 levels and rejects 101") {
        val quoteAtLimit   = Parser.parse("> " * 100 + "x")
        val quoteOverLimit = Parser.parse("> " * 101 + "x")
        val listAtLimit    = Parser.parse("- " * 100 + "x")
        val listOverLimit  = Parser.parse("- " * 101 + "x")
        assertTrue(
          quoteAtLimit.isRight,
          quoteOverLimit.isLeft,
          listAtLimit.isRight,
          listOverLimit.isLeft
        )
      }
    ),
    suite("HTML escaping")(
      test("escapes the code-block info string to prevent attribute breakout") {
        val rendered = HtmlRenderer.renderBlock(
          CodeBlock(Some("scala\"><script>alert(1)</script>"), "code")
        )
        assertTrue(
          rendered == "<pre><code class=\"language-scala&quot;&gt;&lt;script&gt;alert(1)&lt;/script&gt;\">code</code></pre>"
        )
      },
      test("escapes parser-read fence info strings in HTML") {
        val html = Parser
          .parse("```evil\" onload=alert(1)\ncode\n```")
          .map(HtmlRenderer.renderFragment)
        assertTrue(
          html == Right("<pre><code class=\"language-evil&quot; onload=alert(1)\">code</code></pre>")
        )
      },
      test("escapes quotes, angle brackets and ampersands in link attributes") {
        val inline = Link(
          Chunk(Text("click")),
          "https://example.com/?a=1&b=\" onmouseover=\"alert(1)",
          Some("t\" /> <script>alert(1)</script> & more")
        )
        val rendered = HtmlRenderer.renderInline(inline)
        assertTrue(
          rendered == "<a href=\"https://example.com/?a=1&amp;b=&quot; onmouseover=&quot;alert(1)\" title=\"t&quot; /&gt; &lt;script&gt;alert(1)&lt;/script&gt; &amp; more\">click</a>"
        )
      },
      test("escapes quotes and angle brackets in image attributes") {
        val inline   = Image("alt\" onerror=\"alert(1)", "javascript:alert(1)", None)
        val rendered = HtmlRenderer.renderInline(inline)
        assertTrue(
          rendered == "<img src=\"javascript:alert(1)\" alt=\"alt&quot; onerror=&quot;alert(1)\">"
        )
      },
      test("raw HTML blocks and inline HTML pass through unchanged, as documented") {
        val html = Parser
          .parse("<div onclick=\"x\">raw</div>\n\nhello <b>world</b>")
          .map(HtmlRenderer.renderFragment)
        assertTrue(
          html == Right("<div onclick=\"x\">raw</div><p>hello <b>world</b></p>")
        )
      },
      test("does not rewrite dangerous link protocols, as documented") {
        val rendered = HtmlRenderer.renderInline(Link(Chunk(Text("x")), "javascript:alert(1)", None))
        assertTrue(rendered == "<a href=\"javascript:alert(1)\">x</a>")
      }
    ),
    suite("large inputs")(
      test("merges many adjacent text nodes without losing content") {
        val text   = "!" * 30000 + " end"
        val result = Parser.parse(text)
        assertTrue(
          result == Right(Doc(Chunk(Paragraph(Chunk(Text(text))))))
        )
      },
      test("accepts a long repeated emphasis input") {
        val result = Parser.parse("*a " * 2000 + "b")
        assertTrue(result.isRight)
      }
    )
  )
}
