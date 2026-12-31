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

object ContentHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("ContentHeaders")(
    suite("ContentType")(
      test("parse application/json") {
        val result = ContentType.parse("application/json")
        assertTrue(
          result.isRight,
          result.map(_.headerName) == ("content-type"),
          result.map(_.renderedValue) == ("application/json")
        )
      },
      test("parse with charset") {
        val result = ContentType.parse("text/plain; charset=UTF-8")
        assertTrue(
          result.isRight,
          result.map(_.renderedValue) == ("text/plain; charset=UTF-8")
        )
      },
      test("parse empty returns Left") {
        assertTrue(ContentType.parse("").isLeft)
      },
      test("render round-trip") {
        val ct = ContentType(zio.http.ContentType(MediaTypes.application.`json`))
        assertTrue(ContentType.render(ct) == "application/json")
      }
    ),
    suite("ContentLength")(
      test("parse valid") {
        val result = ContentLength.parse("1024")
        assertTrue(
          result == (ContentLength(1024L)),
          result.map(_.headerName) == ("content-length"),
          result.map(_.renderedValue) == ("1024")
        )
      },
      test("parse zero") {
        assertTrue(ContentLength.parse("0") == (ContentLength(0L)))
      },
      test("parse negative returns Left") {
        assertTrue(ContentLength.parse("-1").isLeft)
      },
      test("parse non-numeric returns Left") {
        assertTrue(ContentLength.parse("abc").isLeft)
      },
      test("render") {
        assertTrue(ContentLength.render(ContentLength(42L)) == "42")
      }
    ),
    suite("ContentEncoding")(
      test("parse gzip") {
        assertTrue(ContentEncoding.parse("gzip") == (ContentEncoding.GZip))
      },
      test("parse deflate") {
        assertTrue(ContentEncoding.parse("deflate") == (ContentEncoding.Deflate))
      },
      test("parse br") {
        assertTrue(ContentEncoding.parse("br") == (ContentEncoding.Br))
      },
      test("parse compress") {
        assertTrue(ContentEncoding.parse("compress") == (ContentEncoding.Compress))
      },
      test("parse identity") {
        assertTrue(ContentEncoding.parse("identity") == (ContentEncoding.Identity))
      },
      test("parse multiple comma-separated") {
        val result = ContentEncoding.parse("gzip,br")
        assertTrue(
          result == (ContentEncoding.Multiple(Chunk(ContentEncoding.GZip, ContentEncoding.Br)))
        )
      },
      test("parse invalid returns Left") {
        assertTrue(ContentEncoding.parse("unknown-encoding").isLeft)
      },
      test("render gzip") {
        assertTrue(ContentEncoding.render(ContentEncoding.GZip) == "gzip")
      },
      test("render multiple") {
        val m = ContentEncoding.Multiple(Chunk(ContentEncoding.GZip, ContentEncoding.Br))
        assertTrue(ContentEncoding.render(m) == "gzip, br")
      },
      test("round-trip") {
        val rendered = ContentEncoding.render(ContentEncoding.Deflate)
        assertTrue(ContentEncoding.parse(rendered) == (ContentEncoding.Deflate))
      }
    ),
    suite("ContentDisposition")(
      test("parse attachment without filename") {
        assertTrue(
          ContentDisposition.parse("attachment") == (ContentDisposition.Attachment(Maybe.absent))
        )
      },
      test("parse attachment with filename") {
        assertTrue(
          ContentDisposition.parse("""attachment; filename="report.pdf"""") ==
            (ContentDisposition.Attachment(Maybe.present("report.pdf")))
        )
      },
      test("parse inline without filename") {
        assertTrue(
          ContentDisposition.parse("inline") == (ContentDisposition.Inline(Maybe.absent))
        )
      },
      test("parse inline with filename") {
        assertTrue(
          ContentDisposition.parse("""inline; filename="image.png"""") ==
            (ContentDisposition.Inline(Maybe.present("image.png")))
        )
      },
      test("parse form-data with name only") {
        assertTrue(
          ContentDisposition.parse("""form-data; name="field1"""") ==
            (ContentDisposition.FormData("field1", Maybe.absent))
        )
      },
      test("parse form-data with name and filename") {
        assertTrue(
          ContentDisposition.parse("""form-data; name="file"; filename="upload.txt"""") ==
            (ContentDisposition.FormData("file", Maybe.present("upload.txt")))
        )
      },
      test("parse invalid returns Left") {
        assertTrue(ContentDisposition.parse("invalid-value").isLeft)
      },
      test("render attachment") {
        val h = ContentDisposition.Attachment(Maybe.present("file.txt"))
        assertTrue(ContentDisposition.render(h) == """attachment; filename="file.txt"""")
      },
      test("render inline no filename") {
        assertTrue(ContentDisposition.render(ContentDisposition.Inline(Maybe.absent)) == "inline")
      },
      test("render form-data") {
        val h = ContentDisposition.FormData("field", Maybe.present("doc.pdf"))
        assertTrue(ContentDisposition.render(h) == """form-data; name="field"; filename="doc.pdf"""")
      },
      test("round-trip attachment") {
        val original = ContentDisposition.Attachment(Maybe.present("test.csv"))
        val rendered = ContentDisposition.render(original)
        assertTrue(ContentDisposition.parse(rendered) == (original))
      },
      test("render attachment no filename") {
        assertTrue(ContentDisposition.render(ContentDisposition.Attachment(Maybe.absent)) == "attachment")
      },
      test("render inline with filename") {
        val h = ContentDisposition.Inline(Maybe.present("image.png"))
        assertTrue(ContentDisposition.render(h) == "inline; filename=\"image.png\"")
      },
      test("render form-data no filename") {
        val h = ContentDisposition.FormData("field", Maybe.absent)
        assertTrue(ContentDisposition.render(h) == "form-data; name=\"field\"")
      },
      test("parse invalid form-data returns Left") {
        assertTrue(ContentDisposition.parse("form-data; invalid").isLeft)
      },
      test("smart constructors mirror explicit variants") {
        assertTrue(
          ContentDisposition.inline == ContentDisposition.Inline(Maybe.absent),
          ContentDisposition.attachment == ContentDisposition.Attachment(Maybe.absent),
          ContentDisposition.inline("image.png") == ContentDisposition.Inline(Maybe.present("image.png")),
          ContentDisposition.attachment("file.txt") == ContentDisposition.Attachment(Maybe.present("file.txt")),
          ContentDisposition.formData("field") == ContentDisposition.FormData("field", Maybe.absent),
          ContentDisposition.formData("field", "doc.pdf") == ContentDisposition.FormData(
            "field",
            Maybe.present("doc.pdf")
          )
        )
      },
      test("does not capture trailing attributes in a quoted filename") {
        val result = ContentDisposition.parse("""attachment; filename="a.pdf"; size="3"""")
        assertTrue(result == ContentDisposition.Attachment(Maybe.present("a.pdf")))
      },
      test("parses an unquoted filename and an RFC 5987 filename*") {
        assertTrue(
          ContentDisposition.parse("attachment; filename=report.pdf") ==
            ContentDisposition.Attachment(Maybe.present("report.pdf")),
          ContentDisposition.parse("""form-data; name="file"; filename*=utf-8''n%C3%A4me.txt""") ==
            ContentDisposition.FormData("file", Maybe.present("näme.txt"))
        )
      },
      test("round-trips quoted values containing quotes and backslashes") {
        val h        = ContentDisposition.Attachment(Maybe.present("a\"b\\c.txt"))
        val rendered = ContentDisposition.render(h)
        assertTrue(
          rendered == "attachment; filename=\"a\\\"b\\\\c.txt\"",
          ContentDisposition.parse(rendered) == h
        )
      },
      test("rejects a type that only starts with attachment") {
        assertTrue(ContentDisposition.parse("attachmentevil; filename=\"x\"").isLeft)
      },
      test("does not treat an escaped quote as ending the filename") {
        val result = ContentDisposition.parse("attachment; filename=\"a\\\"b;c.txt\"")
        assertTrue(result == ContentDisposition.Attachment(Maybe.present("a\"b;c.txt")))
      },
      test("rejects empty and malformed quoted values") {
        assertTrue(
          ContentDisposition.parse("").isLeft,
          ContentDisposition.parse("attachment; filename=\"").isLeft,
          ContentDisposition.parse("inline; filename*=bad") == ContentDisposition.Inline(Maybe.absent),
          ContentDisposition.parse("inline; filename*=UTF-8") == ContentDisposition.Inline(Maybe.absent),
          ContentDisposition.parse("inline; filename*=iso-8859-1''x") == ContentDisposition.Inline(Maybe.absent),
          ContentDisposition.parse("inline; filename::=x") == ContentDisposition.Inline(Maybe.absent)
        )
      }
    ),
    suite("ContentLanguage")(
      test("parse and render") {
        val result = ContentLanguage.parse("en-US")
        assertTrue(
          result == (ContentLanguage("en-US")),
          result.map(_.headerName) == ("content-language"),
          result.map(_.renderedValue) == ("en-US")
        )
      },
      test("render") {
        assertTrue(ContentLanguage.render(ContentLanguage("en-US")) == "en-US")
      }
    ),
    suite("ContentLocation")(
      test("parse and render") {
        val result = ContentLocation.parse("/documents/foo")
        assertTrue(
          result == (ContentLocation("/documents/foo")),
          result.map(_.headerName) == ("content-location"),
          result.map(_.renderedValue) == ("/documents/foo")
        )
      },
      test("render") {
        assertTrue(ContentLocation.render(ContentLocation("/documents/foo")) == "/documents/foo")
      }
    ),
    suite("ContentRange")(
      test("parse bytes start-end/total") {
        val result = ContentRange.parse("bytes 0-499/1234")
        assertTrue(result == (ContentRange("bytes", Maybe.present((0L, 499L)), Maybe.present(1234L))))
      },
      test("parse bytes start-end/*") {
        val result = ContentRange.parse("bytes 0-499/*")
        assertTrue(result == (ContentRange("bytes", Maybe.present((0L, 499L)), Maybe.absent)))
      },
      test("parse bytes */total") {
        val result = ContentRange.parse("bytes */1234")
        assertTrue(result == (ContentRange("bytes", Maybe.absent, Maybe.present(1234L))))
      },
      test("parse invalid returns Left") {
        assertTrue(ContentRange.parse("invalid").isLeft)
      },
      test("render start-end/total") {
        val h = ContentRange("bytes", Maybe.present((0L, 499L)), Maybe.present(1234L))
        assertTrue(ContentRange.render(h) == "bytes 0-499/1234")
      },
      test("render start-end/*") {
        val h = ContentRange("bytes", Maybe.present((0L, 499L)), Maybe.absent)
        assertTrue(ContentRange.render(h) == "bytes 0-499/*")
      },
      test("render */total") {
        val h = ContentRange("bytes", Maybe.absent, Maybe.present(1234L))
        assertTrue(ContentRange.render(h) == "bytes */1234")
      },
      test("round-trip") {
        val original = ContentRange("bytes", Maybe.present((100L, 200L)), Maybe.present(500L))
        val rendered = ContentRange.render(original)
        assertTrue(ContentRange.parse(rendered) == (original))
      },
      test("render */*") {
        val h = ContentRange("bytes", Maybe.absent, Maybe.absent)
        assertTrue(ContentRange.render(h) == "bytes */*")
      }
    ),
    suite("ContentSecurityPolicy")(
      test("parse and render") {
        val csp    = "default-src 'self'; script-src 'unsafe-inline'"
        val result = ContentSecurityPolicy.parse(csp)
        assertTrue(
          result == (ContentSecurityPolicy(csp)),
          result.map(_.headerName) == ("content-security-policy")
        )
      },
      test("render") {
        assertTrue(ContentSecurityPolicy.render(ContentSecurityPolicy("default-src 'self'")) == "default-src 'self'")
      }
    ),
    suite("ContentTransferEncoding")(
      test("parse 7bit") {
        assertTrue(ContentTransferEncoding.parse("7bit") == (ContentTransferEncoding.SevenBit))
      },
      test("parse 8bit") {
        assertTrue(ContentTransferEncoding.parse("8bit") == (ContentTransferEncoding.EightBit))
      },
      test("parse binary") {
        assertTrue(ContentTransferEncoding.parse("binary") == (ContentTransferEncoding.Binary))
      },
      test("parse quoted-printable") {
        assertTrue(
          ContentTransferEncoding.parse("quoted-printable") == (ContentTransferEncoding.QuotedPrintable)
        )
      },
      test("parse base64") {
        assertTrue(ContentTransferEncoding.parse("base64") == (ContentTransferEncoding.Base64))
      },
      test("parse case-insensitive") {
        assertTrue(ContentTransferEncoding.parse("Base64") == (ContentTransferEncoding.Base64))
      },
      test("parse invalid returns Left") {
        assertTrue(ContentTransferEncoding.parse("unknown").isLeft)
      },
      test("render all variants") {
        assertTrue(
          ContentTransferEncoding.render(ContentTransferEncoding.SevenBit) == "7bit",
          ContentTransferEncoding.render(ContentTransferEncoding.EightBit) == "8bit",
          ContentTransferEncoding.render(ContentTransferEncoding.Binary) == "binary",
          ContentTransferEncoding.render(ContentTransferEncoding.QuotedPrintable) == "quoted-printable",
          ContentTransferEncoding.render(ContentTransferEncoding.Base64) == "base64"
        )
      },
      test("header name") {
        assertTrue(ContentTransferEncoding.SevenBit.headerName == "content-transfer-encoding")
      }
    ),
    suite("ContentMd5")(
      test("parse and render") {
        val md5    = "Q2hlY2sgSW50ZWdyaXR5IQ=="
        val result = ContentMd5.parse(md5)
        assertTrue(
          result == (ContentMd5(md5)),
          result.map(_.headerName) == ("content-md5")
        )
      },
      test("render") {
        assertTrue(ContentMd5.render(ContentMd5("abc123")) == "abc123")
      }
    ),
    suite("ContentBase")(
      test("parse and render") {
        val uri    = "http://www.example.com/"
        val result = ContentBase.parse(uri)
        assertTrue(
          result == (ContentBase(uri)),
          result.map(_.headerName) == ("content-base")
        )
      },
      test("render") {
        assertTrue(ContentBase.render(ContentBase("http://www.example.com/")) == "http://www.example.com/")
      }
    )
  )
}
