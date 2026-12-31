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

import zio.http.HeaderCodecResultOps.*

import _root_.zio.test._
import zio.blocks.chunk.Chunk
import zio.blocks.mediatype.MediaTypes
import zio.blocks.maybe.Maybe
import Header._

object NegotiationHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("NegotiationHeaders")(
    suite("Accept")(
      test("parse single media type") {
        val result = Accept.parse("application/json")
        assertTrue(
          result.isRight,
          result.map(_.headerName) == ("accept"),
          result.map(_.mediaRanges.length) == (1),
          result.map(_.mediaRanges(0).mediaType.fullType) == ("application/json"),
          result.map(_.mediaRanges(0).quality) == (1.0)
        )
      },
      test("parse multiple media types") {
        val result = Accept.parse("text/html, application/json")
        assertTrue(
          result.isRight,
          result.map(_.mediaRanges.length) == (2),
          result.map(_.mediaRanges(0).mediaType.fullType) == ("text/html"),
          result.map(_.mediaRanges(1).mediaType.fullType) == ("application/json")
        )
      },
      test("parse with quality factor") {
        val result = Accept.parse("text/html;q=0.9")
        assertTrue(
          result.isRight,
          result.map(_.mediaRanges(0).quality) == (0.9)
        )
      },
      test("parse empty returns Left") {
        assertTrue(Accept.parse("").isLeft)
      },
      test("render single") {
        val h = Accept(Chunk(Accept.MediaRange(MediaTypes.application.`json`)))
        assertTrue(Accept.render(h) == "application/json")
      },
      test("render with quality") {
        val h = Accept(Chunk(Accept.MediaRange(MediaTypes.text.`html`, 0.8)))
        assertTrue(Accept.render(h) == "text/html;q=0.8")
      },
      test("render multiple") {
        val h = Accept(
          Chunk(
            Accept.MediaRange(MediaTypes.text.`html`),
            Accept.MediaRange(MediaTypes.application.`json`)
          )
        )
        assertTrue(Accept.render(h) == "text/html, application/json")
      },
      test("round-trip") {
        val original = Accept(Chunk(Accept.MediaRange(MediaTypes.application.`json`)))
        val rendered = Accept.render(original)
        val parsed   = Accept.parse(rendered)
        assertTrue(
          parsed.isRight,
          parsed.map(_.mediaRanges(0).mediaType.fullType) == ("application/json")
        )
      }
    ),
    suite("AcceptEncoding")(
      test("parse gzip") {
        assertTrue(AcceptEncoding.parse("gzip") == (AcceptEncoding.GZip(Maybe.absent)))
      },
      test("parse deflate") {
        assertTrue(AcceptEncoding.parse("deflate") == (AcceptEncoding.Deflate(Maybe.absent)))
      },
      test("parse br") {
        assertTrue(AcceptEncoding.parse("br") == (AcceptEncoding.Br(Maybe.absent)))
      },
      test("parse compress") {
        assertTrue(AcceptEncoding.parse("compress") == (AcceptEncoding.Compress(Maybe.absent)))
      },
      test("parse identity") {
        assertTrue(AcceptEncoding.parse("identity") == (AcceptEncoding.Identity(Maybe.absent)))
      },
      test("parse * (any)") {
        assertTrue(AcceptEncoding.parse("*") == (AcceptEncoding.Any(Maybe.absent)))
      },
      test("parse with weight") {
        assertTrue(AcceptEncoding.parse("gzip;q=0.8") == (AcceptEncoding.GZip(Maybe.present(0.8))))
      },
      test("parse multiple") {
        val result = AcceptEncoding.parse("gzip, br;q=0.5")
        assertTrue(
          result == (
            AcceptEncoding.Multiple(
              Chunk(
                AcceptEncoding.GZip(Maybe.absent),
                AcceptEncoding.Br(Maybe.present(0.5))
              )
            )
          )
        )
      },
      test("render gzip") {
        assertTrue(AcceptEncoding.render(AcceptEncoding.GZip(Maybe.absent)) == "gzip")
      },
      test("render with weight") {
        assertTrue(AcceptEncoding.render(AcceptEncoding.Br(Maybe.present(0.7))) == "br;q=0.7")
      },
      test("render multiple") {
        val m = AcceptEncoding.Multiple(
          Chunk(
            AcceptEncoding.GZip(Maybe.absent),
            AcceptEncoding.Deflate(Maybe.present(0.5))
          )
        )
        assertTrue(AcceptEncoding.render(m) == "gzip, deflate;q=0.5")
      },
      test("round-trip") {
        val rendered = AcceptEncoding.render(AcceptEncoding.Deflate(Maybe.absent))
        assertTrue(AcceptEncoding.parse(rendered) == (AcceptEncoding.Deflate(Maybe.absent)))
      },
      test("render all variants") {
        assertTrue(
          AcceptEncoding.render(AcceptEncoding.Deflate(Maybe.absent)) == "deflate",
          AcceptEncoding.render(AcceptEncoding.Br(Maybe.absent)) == "br",
          AcceptEncoding.render(AcceptEncoding.Compress(Maybe.absent)) == "compress",
          AcceptEncoding.render(AcceptEncoding.Identity(Maybe.absent)) == "identity",
          AcceptEncoding.render(AcceptEncoding.Any(Maybe.absent)) == "*"
        )
      },
      test("parse empty returns Left") {
        assertTrue(AcceptEncoding.parse("").isLeft)
      },
      test("header name") {
        assertTrue(AcceptEncoding.GZip(Maybe.absent).headerName == "accept-encoding")
      },
      test("NoPreference convenience value matches wildcard encoding") {
        assertTrue(AcceptEncoding.NoPreference == AcceptEncoding.Any(Maybe.absent))
      },
      test("parses weights with optional whitespace and preserves q=0") {
        assertTrue(
          AcceptEncoding.parse("gzip; q=0") == AcceptEncoding.GZip(Maybe.present(0.0)),
          AcceptEncoding.parse("deflate; q=0.5") == AcceptEncoding.Deflate(Maybe.present(0.5)),
          AcceptEncoding.parse("br; q=1") == AcceptEncoding.Br(Maybe.present(1.0)),
          AcceptEncoding.parse("br, gzip; q=0") ==
            AcceptEncoding.Multiple(Chunk(AcceptEncoding.Br(Maybe.absent), AcceptEncoding.GZip(Maybe.present(0.0))))
        )
      },
      test("never turns an unknown coding into GZip") {
        assertTrue(
          AcceptEncoding.parse("zstd").isLeft,
          AcceptEncoding.parse("bogus").isLeft,
          AcceptEncoding.parse("gzip, zstd") == AcceptEncoding.GZip(Maybe.absent),
          AcceptEncoding.parse("zstd, br;q=0.5") == AcceptEncoding.Br(Maybe.present(0.5))
        )
      },
      test("drops out-of-range or malformed weights") {
        assertTrue(
          AcceptEncoding.parse("gzip;q=7") == AcceptEncoding.GZip(Maybe.absent),
          AcceptEncoding.parse("gzip;q=abc") == AcceptEncoding.GZip(Maybe.absent),
          AcceptEncoding.parse("gzip;q=NaN") == AcceptEncoding.GZip(Maybe.absent),
          AcceptEncoding.parse("gzip;q=Infinity") == AcceptEncoding.GZip(Maybe.absent),
          AcceptEncoding.parse("gzip; level=1") == AcceptEncoding.GZip(Maybe.absent),
          AcceptEncoding.parse("gzip; q") == AcceptEncoding.GZip(Maybe.absent),
          AcceptEncoding.parse("gzip; q=0.5; level=2") == AcceptEncoding.GZip(Maybe.present(0.5))
        )
      }
    ),
    suite("AcceptLanguage")(
      test("parse single") {
        val result = AcceptLanguage.parse("en-US")
        assertTrue(
          result.isRight,
          result.map(_.headerName) == ("accept-language"),
          result.map(_.languages.length) == (1),
          result.map(_.languages(0).tag) == ("en-US"),
          result.map(_.languages(0).quality) == (1.0)
        )
      },
      test("parse multiple with quality") {
        val result = AcceptLanguage.parse("en-US, fr;q=0.9, de;q=0.8")
        assertTrue(
          result.isRight,
          result.map(_.languages.length) == (3),
          result.map(_.languages(0).tag) == ("en-US"),
          result.map(_.languages(1).tag) == ("fr"),
          result.map(_.languages(1).quality) == (0.9),
          result.map(_.languages(2).tag) == ("de"),
          result.map(_.languages(2).quality) == (0.8)
        )
      },
      test("parse empty returns Left") {
        assertTrue(AcceptLanguage.parse("").isLeft)
      },
      test("render single") {
        val h = AcceptLanguage(Chunk(AcceptLanguage.LanguageRange("en")))
        assertTrue(AcceptLanguage.render(h) == "en")
      },
      test("render with quality") {
        val h = AcceptLanguage(Chunk(AcceptLanguage.LanguageRange("fr", 0.5)))
        assertTrue(AcceptLanguage.render(h) == "fr;q=0.5")
      },
      test("round-trip") {
        val original = AcceptLanguage(
          Chunk(
            AcceptLanguage.LanguageRange("en-US"),
            AcceptLanguage.LanguageRange("fr", 0.9)
          )
        )
        val rendered = AcceptLanguage.render(original)
        val parsed   = AcceptLanguage.parse(rendered)
        assertTrue(
          parsed.isRight,
          parsed.map(_.languages(0).tag) == ("en-US"),
          parsed.map(_.languages(1).tag) == ("fr")
        )
      },
      test("Any convenience language range uses wildcard tag") {
        assertTrue(AcceptLanguage.Any == AcceptLanguage.LanguageRange("*"))
      },
      test("parses quality with optional whitespace") {
        val result = AcceptLanguage.parse("en; q=0.5, fr;q=0.8")
        assertTrue(
          result == AcceptLanguage(
            Chunk(AcceptLanguage.LanguageRange("en", 0.5), AcceptLanguage.LanguageRange("fr", 0.8))
          )
        )
      },
      test("keeps the default quality for malformed or non-q parameters") {
        assertTrue(
          AcceptLanguage.parse("en; q=abc") == AcceptLanguage(Chunk(AcceptLanguage.LanguageRange("en", 1.0))),
          AcceptLanguage.parse("en; level=2") == AcceptLanguage(Chunk(AcceptLanguage.LanguageRange("en", 1.0))),
          AcceptLanguage.parse("en; q") == AcceptLanguage(Chunk(AcceptLanguage.LanguageRange("en", 1.0)))
        )
      }
    ),
    suite("AcceptRanges")(
      test("parse bytes") {
        assertTrue(AcceptRanges.parse("bytes") == (AcceptRanges.Bytes))
      },
      test("parse none") {
        assertTrue(AcceptRanges.parse("none") == (AcceptRanges.None_))
      },
      test("parse invalid returns Left") {
        assertTrue(AcceptRanges.parse("invalid").isLeft)
      },
      test("render bytes") {
        assertTrue(AcceptRanges.render(AcceptRanges.Bytes) == "bytes")
      },
      test("render none") {
        assertTrue(AcceptRanges.render(AcceptRanges.None_) == "none")
      },
      test("headerName") {
        assertTrue(AcceptRanges.name == "accept-ranges")
      },
      test("round-trip") {
        val rendered = AcceptRanges.render(AcceptRanges.Bytes)
        assertTrue(AcceptRanges.parse(rendered) == (AcceptRanges.Bytes))
      }
    ),
    suite("AcceptPatch")(
      test("parse single media type") {
        val result = AcceptPatch.parse("application/json")
        assertTrue(
          result.isRight,
          result.map(_.headerName) == ("accept-patch"),
          result.map(_.mediaTypes.length) == (1),
          result.map(_.mediaTypes(0).fullType) == ("application/json")
        )
      },
      test("parse multiple media types") {
        val result = AcceptPatch.parse("application/json, text/plain")
        assertTrue(
          result.isRight,
          result.map(_.mediaTypes.length) == (2)
        )
      },
      test("parse empty returns Left") {
        assertTrue(AcceptPatch.parse("").isLeft)
      },
      test("render") {
        val h = AcceptPatch(Chunk(MediaTypes.application.`json`, MediaTypes.text.`plain`))
        assertTrue(AcceptPatch.render(h) == "application/json, text/plain")
      },
      test("round-trip") {
        val original = AcceptPatch(Chunk(MediaTypes.application.`json`))
        val rendered = AcceptPatch.render(original)
        val parsed   = AcceptPatch.parse(rendered)
        assertTrue(
          parsed.isRight,
          parsed.map(_.mediaTypes(0).fullType) == ("application/json")
        )
      },
      test("varargs apply builds multi-media-type patch header") {
        assertTrue(
          AcceptPatch(MediaTypes.application.`json`, MediaTypes.text.`plain`) ==
            AcceptPatch(Chunk(MediaTypes.application.`json`, MediaTypes.text.`plain`))
        )
      }
    )
  )
}
