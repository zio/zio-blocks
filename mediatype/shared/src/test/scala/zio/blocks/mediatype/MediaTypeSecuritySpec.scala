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

package zio.blocks.mediatype

import zio.blocks.maybe.Maybe
import zio.test._

object MediaTypeSecuritySpec extends MediaTypeBaseSpec {

  def spec = suite("MediaType security and parsing")(
    suite("control characters")(
      test("rejects CR, LF, NUL, control characters and DEL in the type") {
        assertTrue(
          MediaType.parse("text/plain\r\nX-Injected: 1").isLeft,
          MediaType.parse("text/plain\nX-Injected: 1").isLeft,
          MediaType.parse("text/plain\r").isLeft,
          MediaType.parse("text/plain\u0000").isLeft,
          MediaType.parse("text/plain\u001f").isLeft,
          MediaType.parse("text/plain\u007f").isLeft,
          MediaType.parse("text/plain\u0085").isLeft,
          MediaType.parse("text/plain\u009f").isLeft,
          MediaType.parse("text/plain\u2028X-Injected: 1").isLeft,
          MediaType.parse("text/plain\u2029X-Injected: 1").isLeft
        )
      },
      test("rejects control characters in parameter values and names") {
        assertTrue(
          MediaType.parse("text/plain; charset=utf-8\r\nSet-Cookie: a=b").isLeft,
          MediaType.parse("text/plain; charset=\"utf-8\nSet-Cookie: a=b\"").isLeft,
          MediaType.parse("text/plain; char\u0000set=utf-8").isLeft
        )
      }
    ),
    suite("malformed types and parameters")(
      test("rejects invalid type and subtype tokens") {
        assertTrue(
          MediaType.parse("audio(/basic").isLeft,
          MediaType.parse("audio/basic)").isLeft,
          MediaType.parse("text/plain/extra").isLeft,
          MediaType.parse("*/json").isLeft,
          MediaType.parse("audio/*;=value").isLeft,
          MediaType.parse("audio/*;attr=").isLeft,
          MediaType.parse("audio/*;attr<=value").isLeft,
          MediaType.parse("audio/*;attr=v>alue").isLeft
        )
      },
      test("rejects unterminated quotes and trailing junk after a quoted value") {
        assertTrue(
          MediaType.parse("text/html; charset=\"UTF-8").isLeft,
          MediaType.parse("text/html; charset=\"UTF-8\"junk").isLeft,
          MediaType.parse("text/html; charset=\"UTF-8\\").isLeft
        )
      },
      test("accepts quoted parameter values, semicolons inside quotes, and backslash escapes") {
        val quotedCharset   = MediaType.parse("text/html; charset=\"UTF-8\"")
        val quotedSemicolon = MediaType.parse("multipart/form-data; boundary=\"a;b\"")
        val escaped         = MediaType.parse("text/plain; x=\"a\\\"b\\\\c\"")
        assertTrue(
          quotedCharset == Right(MediaTypes.text.html.copy(parameters = Map("charset" -> "UTF-8"))),
          quotedSemicolon.toOption.exists(_.parameters == Map("boundary" -> "a;b")),
          escaped.toOption.exists(_.parameters == Map("x" -> "a\"b\\c"))
        )
      },
      test("duplicate parameter names keep the last value") {
        val parsed = MediaType.parse("text/plain; charset=utf-8; CHARSET=iso-8859-1")
        assertTrue(parsed.toOption.exists(_.parameters == Map("charset" -> "iso-8859-1")))
      },
      test("parses a bounded large number of parameters deterministically") {
        val count   = 1000
        val builder = new StringBuilder("text/plain")
        var i       = 0
        while (i < count) {
          builder.append("; k").append(i).append("=v").append(i)
          i += 1
        }
        val parsed = MediaType.parse(builder.toString)
        assertTrue(
          parsed.isRight,
          parsed.toOption.exists(_.parameters.size == count),
          parsed.toOption.exists(_.parameters.get("k999").contains("v999"))
        )
      }
    ),
    suite("extension lookup safety")(
      test("rejects path fragments, dotfiles, NUL bytes and non-ASCII lookalikes") {
        assertTrue(
          MediaType.forFileExtension("../json").isAbsent,
          MediaType.forFileExtension("./json").isAbsent,
          MediaType.forFileExtension("..json").isAbsent,
          MediaType.forFileExtension("/json").isAbsent,
          MediaType.forFileExtension("json/../../etc/passwd").isAbsent,
          MediaType.forFileExtension("json\u0000").isAbsent,
          MediaType.forFileExtension("\uff4a\uff53\uff4f\uff4e").isAbsent
        )
      },
      test("finds the generated extension for message/disposition-notification") {
        val mt = MediaTypes.message.`disposition-notification`
        assertTrue(
          mt.fileExtensions == List("disposition-notification"),
          MediaType.forFileExtension("disposition-notification") == Maybe.present(mt)
        )
      }
    ),
    suite("parameter matching")(
      test("matches parameter names and values ignoring case and allows extra parameters") {
        val expected = MediaType("text", "html", parameters = Map("charset" -> "UTF-8"))
        val actual   = MediaType("text", "html", parameters = Map("CHARSET" -> "utf-8", "boundary" -> "x"))
        assertTrue(expected.matches(actual), actual.matches(expected, ignoreParameters = true))
      }
    )
  )
}
