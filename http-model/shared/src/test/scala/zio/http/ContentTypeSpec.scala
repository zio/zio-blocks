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

package zio.http

import zio.test._
import zio.blocks.mediatype.MediaTypes
import zio.blocks.maybe.Maybe

object ContentTypeSpec extends HttpModelBaseSpec {
  def spec: Spec[TestEnvironment, Any] = suite("ContentType")(
    suite("construction")(
      test("with MediaType only") {
        val ct = ContentType(MediaTypes.application.`json`)
        assertTrue(
          ct.mediaType == MediaTypes.application.`json`,
          ct.charset.isEmpty,
          ct.boundary.isEmpty
        )
      },
      test("with charset") {
        val ct = ContentType(MediaTypes.text.`plain`, charset = Maybe.present(Charset.UTF8))
        assertTrue(
          ct.mediaType == MediaTypes.text.`plain`,
          ct.charset.contains(Charset.UTF8),
          ct.boundary.isEmpty
        )
      },
      test("with boundary") {
        val ct = ContentType(MediaTypes.multipart.`form-data`, boundary = Maybe.present(Boundary("abc123")))
        assertTrue(
          ct.mediaType == MediaTypes.multipart.`form-data`,
          ct.boundary.contains(Boundary("abc123")),
          ct.charset.isEmpty
        )
      }
    ),
    suite("render")(
      test("with just media type") {
        val ct = ContentType(MediaTypes.application.`json`)
        assertTrue(ct.render == "application/json")
      },
      test("with charset") {
        val ct = ContentType(MediaTypes.text.`plain`, charset = Maybe.present(Charset.UTF8))
        assertTrue(ct.render == "text/plain; charset=UTF-8")
      },
      test("with boundary") {
        val ct = ContentType(MediaTypes.multipart.`form-data`, boundary = Maybe.present(Boundary("abc123")))
        assertTrue(ct.render == "multipart/form-data; boundary=abc123")
      },
      test("with both charset and boundary") {
        val ct = ContentType(
          MediaTypes.text.`plain`,
          boundary = Maybe.present(Boundary("abc123")),
          charset = Maybe.present(Charset.UTF8)
        )
        assertTrue(ct.render == "text/plain; charset=UTF-8; boundary=abc123")
      }
    ),
    suite("parse")(
      test("application/json round-trip") {
        val result = ContentType.parse("application/json")
        assertTrue(result == Right(ContentType(MediaTypes.application.`json`)))
      },
      test("text/plain; charset=utf-8 extracts charset") {
        val result = ContentType.parse("text/plain; charset=utf-8")
        assertTrue(result == Right(ContentType(MediaTypes.text.`plain`, charset = Maybe.present(Charset.UTF8))))
      },
      test("multipart/form-data; boundary=abc123 extracts boundary") {
        val result = ContentType.parse("multipart/form-data; boundary=abc123")
        assertTrue(
          result == Right(ContentType(MediaTypes.multipart.`form-data`, boundary = Maybe.present(Boundary("abc123"))))
        )
      },
      test("invalid returns Left") {
        val result = ContentType.parse("invalid")
        assertTrue(result.isLeft)
      },
      test("empty string returns Left") {
        val result = ContentType.parse("")
        assertTrue(result.isLeft)
      },
      test("charset is case-insensitive") {
        val result = ContentType.parse("text/html; charset=UTF-8")
        assertTrue(result == Right(ContentType(MediaTypes.text.`html`, charset = Maybe.present(Charset.UTF8))))
      },
      test("parameters with spaces around equals") {
        val result = ContentType.parse("text/plain; charset = utf-8")
        assertTrue(result == Right(ContentType(MediaTypes.text.`plain`, charset = Maybe.present(Charset.UTF8))))
      },
      test("parses a quoted charset with escaped characters") {
        assertTrue(
          ContentType.parse("text/plain; CHARSET=\"utf-8\"") == Right(
            ContentType(MediaTypes.text.`plain`, charset = Maybe.present(Charset.UTF8))
          ),
          ContentType.parse("text/plain; charset=\"iso-8859-1\"") == Right(
            ContentType(MediaTypes.text.`plain`, charset = Maybe.present(Charset.ISO_8859_1))
          )
        )
      },
      test("parses a quoted boundary and unescapes quoted pairs") {
        val result = ContentType.parse("""multipart/form-data; boundary="abc 123"""")
        assertTrue(
          result == Right(
            ContentType(MediaTypes.multipart.`form-data`, boundary = Maybe.present(Boundary("abc 123")))
          )
        )
      },
      test("keeps a semicolon inside a quoted parameter value") {
        val result = ContentType.parse("""text/plain; note="a;b"; charset=utf-8""")
        assertTrue(
          result == Right(ContentType(MediaTypes.text.`plain`, charset = Maybe.present(Charset.UTF8)))
        )
      },
      test("rejects a malformed quoted parameter value") {
        assertTrue(
          ContentType.parse("text/plain; charset=\"utf-8").isLeft,
          ContentType.parse("text/plain; boundary=\"abc\" trailing").isLeft
        )
      },
      test("quotes a boundary that is not a token when rendering and round-trips it") {
        val ct = ContentType(MediaTypes.multipart.`form-data`, boundary = Maybe.present(Boundary("abc 123")))
        assertTrue(
          ct.render == """multipart/form-data; boundary="abc 123"""",
          ContentType.parse(ct.render) == Right(ct)
        )
      },
      test("ignores empty parameter values and parameter names") {
        assertTrue(
          ContentType.parse("text/plain; charset=") == Right(ContentType(MediaTypes.text.`plain`)),
          ContentType.parse("text/plain; =ignored; charset=utf-8") == Right(
            ContentType(MediaTypes.text.`plain`, charset = Maybe.present(Charset.UTF8))
          )
        )
      },
      test("quotes an empty boundary when rendering and round-trips it") {
        val ct = ContentType(MediaTypes.multipart.`form-data`, boundary = Maybe.present(Boundary("")))
        assertTrue(
          ct.render == """multipart/form-data; boundary=""""",
          ContentType.parse(ct.render) == Right(ct)
        )
      }
    ),
    suite("convenience constructors")(
      test("application/json") {
        assertTrue(ContentType.`application/json`.mediaType == MediaTypes.application.`json`)
      },
      test("text/plain") {
        assertTrue(ContentType.`text/plain`.mediaType == MediaTypes.text.`plain`)
      },
      test("text/html") {
        assertTrue(ContentType.`text/html`.mediaType == MediaTypes.text.`html`)
      },
      test("application/octet-stream") {
        assertTrue(ContentType.`application/octet-stream`.mediaType == MediaTypes.application.`octet-stream`)
      }
    )
  )
}
