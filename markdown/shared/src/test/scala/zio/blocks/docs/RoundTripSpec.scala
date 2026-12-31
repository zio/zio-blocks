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

object RoundTripSpec extends MarkdownBaseSpec {
  def spec = suite("Round-trip")(
    test("heading round-trips") {
      val input    = "# Hello\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("heading H2 round-trips") {
      val input    = "## Title\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("paragraph round-trips") {
      val input    = "Hello world\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("code block round-trips") {
      val input    = "```scala\nval x = 1\n```\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("code block without info round-trips") {
      val input    = "```\nval x = 1\n```\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("thematic break round-trips") {
      val input    = "---\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("bullet list round-trips") {
      val input = """- item 1
                    |- item 2
                    |""".stripMargin
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("ordered list round-trips") {
      val input = """1. first
                    |2. second
                    |""".stripMargin
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("bold text round-trips") {
      val input    = "**bold**\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("italic text round-trips") {
      val input    = "*italic*\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("strikethrough text round-trips") {
      val input    = "~~strikethrough~~\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("inline code round-trips") {
      val input    = "`code`\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("link round-trips") {
      val input    = "[text](url)\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("link with title round-trips") {
      val input    = "[text](url \"title\")\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("link with escaped parentheses, quotes and backslashes round-trips") {
      val input    = "[text](a\\)b \"t\\\"q\")\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed, rendered == Right(input))
    },
    test("image round-trips") {
      val input    = "![alt](url)\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("image with title round-trips") {
      val input    = "![alt](url \"title\")\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("autolink round-trips") {
      val input    = "<http://example.com>\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("autolink email round-trips") {
      val input    = "<test@example.com>\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("hard break round-trips") {
      val input    = "line1  \nline2\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("complex document round-trips") {
      val input    = """# Title

Some **bold** and *italic* text.

```scala
val x = 1
```

- item 1
- item 2
"""
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("block quote round-trips") {
      val input = """> quote
                    |
                    |""".stripMargin
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("table round-trips") {
      val input = """| a | b | c |
                     ||:---|---:|:---:|
                     || 1 | 2 | 3 |
                     |""".stripMargin
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed)
    },
    test("code span with backticks round-trips") {
      val input    = "``a`b``\n\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed, rendered == Right("``a`b``\n\n"))
    },
    test("code span with surrounding spaces and a backtick round-trips") {
      val doc      = Doc(Chunk(Paragraph(Chunk(Code(" x`y ")))))
      val rendered = Renderer.render(doc)
      val reparsed = Parser.parse(rendered)
      assertTrue(reparsed == Right(doc), rendered == "``  x`y  ``\n\n")
    },
    test("code block containing backtick fences round-trips") {
      val input    = "````\n```\nnested\n```\n````\n"
      val parsed   = Parser.parse(input)
      val rendered = parsed.map(Renderer.render)
      val reparsed = rendered.flatMap(Parser.parse)
      assertTrue(parsed == reparsed, rendered == Right(input))
    }
  )
}
