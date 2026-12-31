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

package zio.http.schema

import zio.blocks.chunk.Chunk
import zio.http.Headers
import zio.test._

object HeadersSchemaSpec extends ZIOSpecDefault {
  private object TraceIdHeader extends zio.http.Header.Codec[String] {
    def name: String                                       = "x-trace-id"
    def parse(value: String): String | zio.http.ParseError =
      if (value.startsWith("trace-")) value else zio.http.ParseError("trace id must start with trace-")
    def render(value: String): String = value
  }

  /**
   * Echoes the raw value in its parse message, like the built-in header codecs.
   */
  private object EchoingHeader extends zio.http.Header.Codec[String] {
    def name: String                                       = "x-echo"
    def parse(value: String): String | zio.http.ParseError =
      if (value.startsWith("ok-")) value else zio.http.ParseError(s"bad value: $value")
    def render(value: String): String = value
  }

  def spec: Spec[TestEnvironment, Any] = suite("HeadersSchemaOps")(
    suite("header[T]")(
      test("decodes Int from valid header value") {
        val headers = Headers("x-page" -> "5")
        assertTrue(headers.header[Int]("x-page") == Right(5))
      },
      test("decodes String from header value") {
        val headers = Headers("x-request-id" -> "abc-123")
        assertTrue(headers.header[String]("x-request-id") == Right("abc-123"))
      },
      test("decodes Boolean from header value") {
        val headers = Headers("x-debug" -> "true")
        assertTrue(headers.header[Boolean]("x-debug") == Right(true))
      },
      test("returns Missing for absent header") {
        assertTrue(Headers.empty.header[Int]("x-page") == Left(HeaderError.Missing("x-page")))
      },
      test("returns Malformed for unparseable header value") {
        val headers = Headers("x-page" -> "abc")
        val result  = headers.header[Int]("x-page")
        assertTrue(result.isLeft && result.left.exists(_.isInstanceOf[HeaderError.Malformed]))
      },
      test("matches header names case-insensitively") {
        val headers = Headers("X-Page" -> "5")
        assertTrue(headers.header[Int]("x-page") == Right(5))
      },
      test("decodes custom header codec by typeclass") {
        val headers = Headers("X-Trace-Id" -> "trace-123")
        assertTrue(headers.header(TraceIdHeader) == Right("trace-123"))
      },
      test("returns Missing for absent custom header codec") {
        assertTrue(Headers.empty.header(TraceIdHeader) == Left(HeaderError.Missing("x-trace-id")))
      },
      test("returns Malformed for invalid custom header codec value") {
        val headers = Headers("X-Trace-Id" -> "invalid")
        assertTrue(
          headers.header(TraceIdHeader) == Left(
            HeaderError.Malformed("x-trace-id", "invalid", "trace id must start with trace-")
          )
        )
      },
      test("bounds an echoing codec parse message") {
        val longRaw = "9" * 1000
        val error   = Headers("x-echo" -> longRaw).header(EchoingHeader).left.toOption.collect {
          case e: HeaderError.Malformed => e
        }
        assertTrue(
          error.exists(e =>
            !e.message.contains(longRaw) && !e.cause.contains(longRaw) && e.value.endsWith("(1000 chars)")
          )
        )
      }
    ),
    suite("headerAll[T]")(
      test("returns all values for multi-valued header") {
        val headers = Headers("x-tag" -> "a", "x-tag" -> "b")
        assertTrue(headers.headerAll[String]("x-tag") == Right(Chunk("a", "b")))
      },
      test("returns Missing for absent header") {
        assertTrue(Headers.empty.headerAll[String]("x-missing") == Left(HeaderError.Missing("x-missing")))
      },
      test("returns Malformed if any value is invalid") {
        val headers = Headers("x-count" -> "1", "x-count" -> "bad")
        val result  = headers.headerAll[Int]("x-count")
        assertTrue(result.isLeft && result.left.exists(_.isInstanceOf[HeaderError.Malformed]))
      },
      test("decodes all values for custom header codec") {
        val headers = Headers("X-Trace-Id" -> "trace-1", "X-Trace-Id" -> "trace-2")
        assertTrue(headers.headerAll(TraceIdHeader) == Right(Chunk("trace-1", "trace-2")))
      },
      test("returns Missing for absent custom header codec values") {
        assertTrue(Headers.empty.headerAll(TraceIdHeader) == Left(HeaderError.Missing("x-trace-id")))
      },
      test("returns Malformed for invalid custom header codec value in headerAll") {
        val headers = Headers("X-Trace-Id" -> "trace-1", "X-Trace-Id" -> "invalid")
        assertTrue(
          headers.headerAll(TraceIdHeader) == Left(
            HeaderError.Malformed("x-trace-id", "invalid", "trace id must start with trace-")
          )
        )
      },
      test("bounds an echoing codec parse message in headerAll") {
        val longRaw = "9" * 1000
        val error   = Headers("x-echo" -> "ok-1", "x-echo" -> longRaw).headerAll(EchoingHeader).left.toOption.collect {
          case e: HeaderError.Malformed => e
        }
        assertTrue(error.exists(e => !e.message.contains(longRaw) && !e.cause.contains(longRaw)))
      }
    ),
    suite("headerOrElse[T]")(
      test("returns default when header is missing") {
        assertTrue(Headers.empty.headerOrElse[Int]("x-page", 1) == 1)
      },
      test("returns parsed value when header is present") {
        val headers = Headers("x-page" -> "10")
        assertTrue(headers.headerOrElse[Int]("x-page", 1) == 10)
      },
      test("throws IllegalArgumentException when header value is malformed") {
        var defaultEvaluated = false
        val result           = scala.util.Try(
          Headers("x-page" -> "abc").headerOrElse[Int]("x-page", { defaultEvaluated = true; 1 })
        )
        assertTrue(
          result.isFailure,
          result.failed.toOption.exists(_.isInstanceOf[IllegalArgumentException]),
          result.failed.toOption
            .exists(_.getMessage == "Malformed header 'x-page' value 'abc': Cannot parse 'abc' as Int"),
          !defaultEvaluated
        )
      }
    )
  ) @@ TestAspect.timeout(zio.Duration.fromSeconds(60))
}
