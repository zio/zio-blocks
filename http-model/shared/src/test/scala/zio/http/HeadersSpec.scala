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

import _root_.zio.test._
import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe

object HeadersSpec extends HttpModelBaseSpec {
  private object TraceIdHeader extends Header.Codec[String] {
    def name: String                              = "x-trace-id"
    def parse(value: String): String | ParseError =
      if (value.startsWith("trace-")) value else ParseError("trace id must start with trace-")
    def render(value: String): String = value
  }

  private object TraceIdLengthHeader extends Header.Codec[Int] {
    def name: String                           = "x-trace-id"
    def parse(value: String): Int | ParseError =
      if (value.startsWith("trace-")) value.length else ParseError("trace id must start with trace-")
    def render(value: Int): String = "trace-" + value.toString
  }

  def spec: Spec[TestEnvironment, Any] = suite("Headers")(
    suite("empty")(
      test("is empty") {
        assertTrue(Headers.empty.isEmpty)
      },
      test("has size 0") {
        assertTrue(Headers.empty.size == 0)
      },
      test("is not nonEmpty") {
        assertTrue(!Headers.empty.nonEmpty)
      },
      test("toList returns empty list") {
        assertTrue(Headers.empty.toList == List.empty[(String, String)])
      }
    ),
    suite("apply")(
      test("creates from pairs") {
        val h = Headers("Content-Type" -> "text/html", "Accept" -> "application/json")
        assertTrue(
          h.size == 2,
          h.nonEmpty
        )
      },
      test("stores names lowercased") {
        val h = Headers("Content-Type" -> "text/html")
        assertTrue(h.rawGet("content-type") == Maybe.present("text/html"))
      },
      test("multiple entries with same name") {
        val h = Headers("Set-Cookie" -> "a=1", "Set-Cookie" -> "b=2")
        assertTrue(h.size == 2)
      }
    ),
    suite("rawGet")(
      test("returns Some for existing header") {
        val h = Headers("content-type" -> "text/html")
        assertTrue(h.rawGet("content-type") == Maybe.present("text/html"))
      },
      test("returns None for missing header") {
        val h = Headers("content-type" -> "text/html")
        assertTrue(h.rawGet("accept") == Maybe.absent)
      },
      test("returns first matching value") {
        val h = Headers("set-cookie" -> "a=1", "set-cookie" -> "b=2")
        assertTrue(h.rawGet("set-cookie") == Maybe.present("a=1"))
      },
      test("case-insensitive matching via lowercased storage") {
        val h = Headers("Content-Type" -> "text/html")
        assertTrue(h.rawGet("content-type") == Maybe.present("text/html"))
      }
    ),
    suite("rawGetAll")(
      test("returns empty Chunk when header not present") {
        val h = Headers("content-type" -> "text/html")
        assertTrue(h.rawGetAll("accept").isEmpty)
      },
      test("returns single value when one header present") {
        val h      = Headers("content-type" -> "text/html")
        val result = h.rawGetAll("content-type")
        assertTrue(
          result.length == 1,
          result(0) == "text/html"
        )
      },
      test("returns all values when multiple headers with same name exist") {
        val h      = Headers("Set-Cookie" -> "a=1", "Host" -> "example.com", "Set-Cookie" -> "b=2")
        val result = h.rawGetAll("set-cookie")
        assertTrue(
          result.length == 2,
          result(0) == "a=1",
          result(1) == "b=2"
        )
      },
      test("is case-insensitive") {
        val h = Headers("Content-Type" -> "text/html")
        assertTrue(
          h.rawGetAll("CONTENT-TYPE").length == 1,
          h.rawGetAll("content-type").length == 1,
          h.rawGetAll("Content-Type").length == 1
        )
      }
    ),
    suite("get (typed)")(
      test("parses ContentType header") {
        val h      = Headers("Content-Type" -> "text/html")
        val result = h.get(Header.ContentType)
        assertTrue(result.isDefined)
      },
      test("parses ContentLength header") {
        val h      = Headers("Content-Length" -> "42")
        val result = h.get(Header.ContentLength)
        assertTrue(result == Maybe.present(Header.ContentLength(42L)))
      },
      test("parses Host header") {
        val h      = Headers("Host" -> "example.com:8080")
        val result = h.get(Header.Host)
        assertTrue(result == Maybe.present(Header.Host("example.com", Maybe.present(8080))))
      },
      test("returns None for missing header type") {
        val h = Headers("accept" -> "text/html")
        assertTrue(h.get(Header.ContentLength) == Maybe.absent)
      },
      test("returns None when parse fails") {
        val h = Headers("content-length" -> "not-a-number")
        assertTrue(h.get(Header.ContentLength) == Maybe.absent)
      },
      test("caches parsed result on second call") {
        val h      = Headers("Content-Length" -> "42")
        val first  = h.get(Header.ContentLength)
        val second = h.get(Header.ContentLength)
        assertTrue(
          first == Maybe.present(Header.ContentLength(42L)),
          second == Maybe.present(Header.ContentLength(42L))
        )
      },
      test("parses custom header codec without Header subtype") {
        val h      = Headers("X-Trace-Id" -> "trace-123")
        val result = h.get(TraceIdHeader)
        assertTrue(result == Maybe.present("trace-123"))
      },
      test("keeps built-in convenience header values working through Header.Codec") {
        val h = Headers(
          "Access-Control-Allow-Headers"     -> "*",
          "Access-Control-Allow-Credentials" -> "true"
        )
        assertTrue(
          h.get(Header.AccessControlAllowHeaders) == Maybe.present(Header.AccessControlAllowHeaders.All),
          h.get(Header.AccessControlAllowCredentials) == Maybe.present(Header.AccessControlAllowCredentials.Allow)
        )
      },
      test("does not reuse cached value across codecs with the same header name") {
        val h      = Headers("X-Trace-Id" -> "trace-123")
        val first  = h.get(TraceIdHeader)
        val second = h.get(TraceIdLengthHeader)
        val third  = h.get(TraceIdHeader)
        assertTrue(
          first == Maybe.present("trace-123"),
          second == Maybe.present(9),
          third == Maybe.present("trace-123")
        )
      }
    ),
    suite("getStrict")(
      test("returns Right(absent) when the header is missing") {
        val h = Headers("accept" -> "application/json")
        assertTrue(h.getStrict(Header.ContentLength) == Right(Maybe.absent: Maybe[Header.ContentLength]))
      },
      test("returns Right(present) for a well-formed header on a cold cache") {
        val h = Headers("content-length" -> "42")
        assertTrue(h.getStrict(Header.ContentLength) == Right(Maybe.present(Header.ContentLength(42L))))
      },
      test("returns Left with the parse message for an unparseable header") {
        val h = Headers("content-length" -> "huge")
        assertTrue(h.getStrict(Header.ContentLength) == Left("Invalid content-length: huge"))
      },
      test("skips a malformed entry and returns the next parseable one") {
        val h = Headers("content-length" -> "huge", "content-length" -> "512")
        assertTrue(h.getStrict(Header.ContentLength) == Right(Maybe.present(Header.ContentLength(512L))))
      },
      test("returns Left with the first parse error when no entry parses") {
        val h = Headers("content-length" -> "huge", "content-length" -> "nope")
        assertTrue(h.getStrict(Header.ContentLength) == Left("Invalid content-length: huge"))
      },
      test("reuses the cached parse on a repeated read") {
        val counter                     = new java.util.concurrent.atomic.AtomicInteger(0)
        val codec: Header.Codec[String] = new Header.Codec[String] {
          def name: String                              = "x-trace-id"
          def parse(value: String): String | ParseError = {
            counter.incrementAndGet()
            if (value.startsWith("trace-")) value else ParseError("trace id must start with trace-")
          }
          def render(value: String): String = value
        }
        val h      = Headers("x-trace-id" -> "trace-1")
        val first  = h.getStrict(codec)
        val second = h.getStrict(codec)
        assertTrue(
          first == Right(Maybe.present("trace-1")),
          second == Right(Maybe.present("trace-1")),
          counter.get() == 1
        )
      }
    ),
    suite("getAll")(
      test("returns all matching entries") {
        val h       = Headers("Set-Cookie" -> "a=1", "Host" -> "example.com", "Set-Cookie" -> "b=2")
        val cookies = h.getAll(Header.SetCookieHeader)
        assertTrue(
          cookies.length == 2,
          cookies(0) == Header.SetCookieHeader("a=1"),
          cookies(1) == Header.SetCookieHeader("b=2")
        )
      },
      test("returns empty Chunk when no matches") {
        val h       = Headers("content-type" -> "text/html")
        val cookies = h.getAll(Header.SetCookieHeader)
        assertTrue(cookies.isEmpty)
      },
      test("returns single-element Chunk for one match") {
        val h     = Headers("Host" -> "example.com")
        val hosts = h.getAll(Header.Host)
        assertTrue(
          hosts.length == 1,
          hosts(0) == Header.Host("example.com", Maybe.absent)
        )
      },
      test("returns all matching custom header codec values") {
        val h      = Headers("X-Trace-Id" -> "trace-1", "X-Trace-Id" -> "trace-2")
        val traces = h.getAll(TraceIdHeader)
        assertTrue(traces == Chunk("trace-1", "trace-2"))
      },
      test("does not reuse cached values across getAll codecs with the same header name") {
        val h       = Headers("X-Trace-Id" -> "trace-1", "X-Trace-Id" -> "trace-22")
        val strings = h.getAll(TraceIdHeader)
        val lengths = h.getAll(TraceIdLengthHeader)
        val again   = h.getAll(TraceIdHeader)
        assertTrue(
          strings == Chunk("trace-1", "trace-22"),
          lengths == Chunk(7, 8),
          again == Chunk("trace-1", "trace-22")
        )
      }
    ),
    suite("getAllStrict")(
      test("collects every parseable entry in order") {
        val h = Headers("content-length" -> "100", "content-length" -> "300")
        assertTrue(
          h.getAllStrict(Header.ContentLength) == Right(
            Chunk(Header.ContentLength(100L), Header.ContentLength(300L))
          )
        )
      },
      test("returns Right(empty) when no entry has the name") {
        val h = Headers("accept" -> "application/json")
        assertTrue(h.getAllStrict(Header.ContentLength) == Right(Chunk.empty[Header.ContentLength]))
      },
      test("fails fast on the first unparseable entry where getAll skips it") {
        val h = Headers("content-length" -> "100", "content-length" -> "oops", "content-length" -> "300")
        assertTrue(
          h.getAll(Header.ContentLength) == Chunk(Header.ContentLength(100L), Header.ContentLength(300L)),
          h.getAllStrict(Header.ContentLength) == Left("Invalid content-length: oops")
        )
      },
      test("ignores entries with a different name") {
        val h = Headers("x-other" -> "oops", "content-length" -> "100")
        assertTrue(h.getAllStrict(Header.ContentLength) == Right(Chunk(Header.ContentLength(100L))))
      },
      test("reuses cached parses on a repeated read") {
        val counter                     = new java.util.concurrent.atomic.AtomicInteger(0)
        val codec: Header.Codec[String] = new Header.Codec[String] {
          def name: String                              = "x-trace-id"
          def parse(value: String): String | ParseError = {
            counter.incrementAndGet()
            if (value.startsWith("trace-")) value else ParseError("trace id must start with trace-")
          }
          def render(value: String): String = value
        }
        val h      = Headers("x-trace-id" -> "trace-1", "x-trace-id" -> "trace-2")
        val first  = h.getAllStrict(codec)
        val second = h.getAllStrict(codec)
        assertTrue(
          first == Right(Chunk("trace-1", "trace-2")),
          second == Right(Chunk("trace-1", "trace-2")),
          counter.get() == 2
        )
      }
    ),
    suite("getLast")(
      test("returns the last matching typed header") {
        val h      = Headers("Set-Cookie" -> "a=1", "Set-Cookie" -> "b=2")
        val cookie = h.getLast(Header.SetCookieHeader)
        assertTrue(cookie == Maybe.present(Header.SetCookieHeader("b=2")))
      },
      test("returns None when no matching typed header exists") {
        val h = Headers("content-type" -> "text/html")
        assertTrue(h.getLast(Header.SetCookieHeader).isEmpty)
      },
      test("skips an unparseable final entry and returns the previous parseable one") {
        val h = Headers("content-length" -> "100", "content-length" -> "200", "content-length" -> "oops")
        assertTrue(h.getLast(Header.ContentLength) == Maybe.present(Header.ContentLength(200L)))
      },
      test("reuses the cached parse on a repeated read") {
        final case class Counted(value: String) extends Header {
          def headerName: String    = "x-counted"
          def renderedValue: String = value
        }
        val counter                      = new java.util.concurrent.atomic.AtomicInteger(0)
        val codec: Header.Typed[Counted] = new Header.Typed[Counted] {
          val name: String                               = "x-counted"
          def parse(value: String): Counted | ParseError = {
            counter.incrementAndGet()
            Counted(value)
          }
          def render(value: Counted): String = value.value
        }
        val h      = Headers("x-counted" -> "a", "x-counted" -> "b")
        val first  = h.getLast(codec)
        val second = h.getLast(codec)
        assertTrue(
          first == Maybe.present(Counted("b")),
          second == Maybe.present(Counted("b")),
          counter.get() == 1
        )
      }
    ),
    suite("rawGetLast")(
      test("returns the last raw header value") {
        val h = Headers("Set-Cookie" -> "a=1", "Set-Cookie" -> "b=2")
        assertTrue(h.rawGetLast("set-cookie") == Maybe.present("b=2"))
      },
      test("returns None when header is missing") {
        val h = Headers("content-type" -> "text/html")
        assertTrue(h.rawGetLast("set-cookie").isEmpty)
      }
    ),
    suite("add")(
      test("appends new entry") {
        val h = Headers("content-type" -> "text/html").add("accept", "application/json")
        assertTrue(
          h.size == 2,
          h.rawGet("accept") == Maybe.present("application/json")
        )
      },
      test("appends duplicate name") {
        val h = Headers("set-cookie" -> "a=1").add("set-cookie", "b=2")
        assertTrue(
          h.size == 2,
          h.rawGet("set-cookie") == Maybe.present("a=1")
        )
      },
      test("stores name lowercased") {
        val h = Headers.empty.add("Content-Type", "text/html")
        assertTrue(h.rawGet("content-type") == Maybe.present("text/html"))
      },
      test("does not carry parsed cache") {
        val h  = Headers("Content-Length" -> "42")
        val _  = h.get(Header.ContentLength) // trigger parse
        val h2 = h.add("accept", "text/html")
        // h2 is a fresh Headers, its parsed cache is all-null
        // but get should still work after re-parsing
        assertTrue(h2.get(Header.ContentLength) == Maybe.present(Header.ContentLength(42L)))
      }
    ),
    suite("typed add/set")(
      test("add accepts a typed header") {
        val h = Headers.empty.add(Header.Host("example.com", Maybe.present(8080)))
        assertTrue(h.get(Header.Host) == Maybe.present(Header.Host("example.com", Maybe.present(8080))))
      },
      test("set accepts a typed header") {
        val h = Headers("host" -> "old.example.com").set(Header.Host("example.com", Maybe.present(8080)))
        assertTrue(
          h.get(Header.Host) == Maybe.present(Header.Host("example.com", Maybe.present(8080))),
          h.size == 1
        )
      }
    ),
    suite("set")(
      test("replaces all entries with same name") {
        val h = Headers("set-cookie" -> "a=1", "host" -> "example.com", "set-cookie" -> "b=2")
          .set("set-cookie", "c=3")
        assertTrue(
          h.rawGet("set-cookie") == Maybe.present("c=3"),
          h.rawGet("host") == Maybe.present("example.com")
        )
      },
      test("adds entry if name not present") {
        val h = Headers("content-type" -> "text/html").set("accept", "application/json")
        assertTrue(
          h.size == 2,
          h.rawGet("accept") == Maybe.present("application/json")
        )
      },
      test("resulting Headers has exactly one entry for the set name") {
        val h        = Headers("a" -> "1", "a" -> "2", "a" -> "3").set("a", "4")
        val aEntries = h.toList.filter(_._1 == "a")
        assertTrue(aEntries == List(("a", "4")))
      },
      test("case-insensitive replacement") {
        val h = Headers("Content-Type" -> "text/html").set("CONTENT-TYPE", "application/json")
        assertTrue(
          h.rawGet("content-type") == Maybe.present("application/json"),
          h.size == 1
        )
      }
    ),
    suite("remove")(
      test("removes all entries with matching name") {
        val h = Headers("set-cookie" -> "a=1", "host" -> "example.com", "set-cookie" -> "b=2")
          .remove("set-cookie")
        assertTrue(
          !h.has("set-cookie"),
          h.has("host"),
          h.size == 1
        )
      },
      test("no-op for missing name") {
        val h = Headers("content-type" -> "text/html").remove("accept")
        assertTrue(h.size == 1)
      },
      test("case-insensitive removal") {
        val h = Headers("Content-Type" -> "text/html").remove("CONTENT-TYPE")
        assertTrue(h.isEmpty)
      }
    ),
    suite("has")(
      test("returns true for existing header") {
        val h = Headers("content-type" -> "text/html")
        assertTrue(h.has("content-type"))
      },
      test("returns false for missing header") {
        val h = Headers("content-type" -> "text/html")
        assertTrue(!h.has("accept"))
      },
      test("case-insensitive") {
        val h = Headers("Content-Type" -> "text/html")
        assertTrue(h.has("content-type"))
      }
    ),
    suite("isEmpty / nonEmpty")(
      test("empty Headers is empty") {
        assertTrue(Headers.empty.isEmpty, !Headers.empty.nonEmpty)
      },
      test("non-empty Headers is nonEmpty") {
        val h = Headers("a" -> "b")
        assertTrue(!h.isEmpty, h.nonEmpty)
      }
    ),
    suite("toList")(
      test("returns all pairs in order") {
        val h = Headers("content-type" -> "text/html", "accept" -> "application/json", "host" -> "example.com")
        assertTrue(
          h.toList == List(
            ("content-type", "text/html"),
            ("accept", "application/json"),
            ("host", "example.com")
          )
        )
      },
      test("includes duplicate names") {
        val h = Headers("set-cookie" -> "a=1", "set-cookie" -> "b=2")
        assertTrue(
          h.toList == List(("set-cookie", "a=1"), ("set-cookie", "b=2"))
        )
      }
    ),
    suite("equality")(
      test("equal headers are equal") {
        val h1 = Headers("a" -> "1", "b" -> "2")
        val h2 = Headers("a" -> "1", "b" -> "2")
        assertTrue(h1 == h2)
      },
      test("different headers are not equal") {
        val h1 = Headers("a" -> "1")
        val h2 = Headers("a" -> "2")
        assertTrue(h1 != h2)
      },
      test("order matters") {
        val h1 = Headers("a" -> "1", "b" -> "2")
        val h2 = Headers("b" -> "2", "a" -> "1")
        assertTrue(h1 != h2)
      },
      test("hashCode is consistent with equals") {
        val h1 = Headers("a" -> "1", "b" -> "2")
        val h2 = Headers("a" -> "1", "b" -> "2")
        assertTrue(h1.hashCode == h2.hashCode)
      },
      test("different sizes are not equal") {
        val shorter = Headers("a" -> "1")
        val longer  = Headers("a" -> "1", "b" -> "2")
        assertTrue(shorter != longer, longer != shorter)
      },
      test("is not equal to a non-Headers value") {
        val h = Headers("a" -> "1")
        assertTrue(!h.equals("a=1"), !h.equals(42), !h.equals(List(("a", "1"))))
      }
    ),
    suite("validateName")(
      test("accepts a valid token") {
        assertTrue(
          Headers.validateName("x-trace") == Right(()),
          Headers.validateName("Content-Type") == Right(())
        )
      },
      test("rejects an empty name") {
        assertTrue(Headers.validateName("") == Left("Header name cannot be empty"))
      },
      test("rejects characters that are not token characters") {
        assertTrue(
          Headers.validateName("x trace") == Left("Invalid header name: x trace"),
          Headers.validateName("bad@name") == Left("Invalid header name: bad@name"),
          Headers.validateName("a\r\nb") == Left("Invalid header name: a\r\nb")
        )
      }
    ),
    suite("validateValue")(
      test("accepts a value without CR or LF") {
        assertTrue(
          Headers.validateValue("no-cache") == Right(()),
          Headers.validateValue("") == Right(())
        )
      },
      test("accepts horizontal tab, leading whitespace and non-ASCII text") {
        assertTrue(
          Headers.validateValue("a\tb") == Right(()),
          Headers.validateValue("  padded  ") == Right(()),
          Headers.validateValue("café") == Right(())
        )
      },
      test("rejects a value containing CR or LF") {
        assertTrue(
          Headers.validateValue("ok\r\nSet-Cookie: admin=true") == Left("Header value cannot contain CR or LF"),
          Headers.validateValue("a\rb") == Left("Header value cannot contain CR or LF"),
          Headers.validateValue("a\nb") == Left("Header value cannot contain CR or LF")
        )
      },
      test("rejects NUL, other C0 controls and DEL") {
        assertTrue(
          Headers.validateValue("a\u0000b") == Left("Header value cannot contain control characters"),
          Headers.validateValue("a\u0001b") == Left("Header value cannot contain control characters"),
          Headers.validateValue("a\u001fb") == Left("Header value cannot contain control characters"),
          Headers.validateValue("a\u007fb") == Left("Header value cannot contain control characters")
        )
      },
      test("mutators reject control characters in values") {
        assertTrue(
          scala.util.Try(Headers("x-test" -> "a\u0000b")).isFailure,
          scala.util.Try(Headers.empty.add("x-test", "a\u0001b")).isFailure,
          scala.util.Try(Headers.empty.set("x-test", "a\u007fb")).isFailure,
          scala.util.Try {
            val builder = HeadersBuilder.make()
            builder.add("x-test", "a\u0000b")
          }.isFailure
        )
      }
    ),
    suite("toString")(
      test("has readable format") {
        val h = Headers("content-type" -> "text/html", "host" -> "example.com")
        val s = h.toString
        assertTrue(
          s.contains("Headers"),
          s.contains("content-type"),
          s.contains("text/html")
        )
      },
      test("masks typed cookie header values") {
        val cookie  = Header.CookieHeader("session=abc123").toString
        val setCook = Header.SetCookieHeader("session=abc123; HttpOnly").toString
        assertTrue(
          !cookie.contains("abc123"),
          !setCook.contains("abc123"),
          cookie.contains("<redacted>"),
          setCook.contains("<redacted>")
        )
      },
      test("masks sensitive header values") {
        val h = Headers(
          "authorization"       -> "Basic YWRhOnMzY3JldA==",
          "proxy-authorization" -> "Bearer proxy-token",
          "cookie"              -> "session=secret-value",
          "set-cookie"          -> "session=secret-value; HttpOnly",
          "x-visible"           -> "kept"
        )
        val s = h.toString
        assertTrue(
          !s.contains("YWRhOnMzY3JldA=="),
          !s.contains("proxy-token"),
          !s.contains("session=secret-value"),
          s.contains("authorization: <redacted>"),
          s.contains("proxy-authorization: <redacted>"),
          s.contains("cookie: <redacted>"),
          s.contains("set-cookie: <redacted>"),
          s.contains("x-visible: kept")
        )
      }
    ),
    suite("HeadersBuilder")(
      test("builds from scratch") {
        val builder = HeadersBuilder.make()
        builder.add("content-type", "text/html")
        builder.add("accept", "application/json")
        val h = builder.build()
        assertTrue(
          h.size == 2,
          h.rawGet("content-type") == Maybe.present("text/html"),
          h.rawGet("accept") == Maybe.present("application/json")
        )
      },
      test("allows duplicate names") {
        val builder = HeadersBuilder.make()
        builder.add("set-cookie", "a=1")
        builder.add("set-cookie", "b=2")
        val h = builder.build()
        assertTrue(
          h.size == 2,
          h.toList == List(("set-cookie", "a=1"), ("set-cookie", "b=2"))
        )
      },
      test("grows capacity automatically") {
        val builder = HeadersBuilder.make(2)
        builder.add("a", "1")
        builder.add("b", "2")
        builder.add("c", "3")
        builder.add("d", "4")
        val h = builder.build()
        assertTrue(h.size == 4)
      },
      test("lowercases names") {
        val builder = HeadersBuilder.make()
        builder.add("Content-Type", "text/html")
        val h = builder.build()
        assertTrue(h.rawGet("content-type") == Maybe.present("text/html"))
      },
      test("rejects invalid header names") {
        assertTrue(
          scala.util.Try(Headers("" -> "value")).isFailure,
          scala.util.Try(Headers("bad@name" -> "value")).isFailure,
          scala.util.Try(Headers("bad header" -> "value")).isFailure,
          scala.util.Try(Headers.empty.add("bad\r\nname", "value")).isFailure,
          scala.util.Try(Headers("ok" -> "value").rawGet("bad name")).isFailure,
          scala.util.Try(Headers("ok" -> "value").rawGetAll("bad name")).isFailure,
          scala.util.Try(Headers("ok" -> "value").remove("bad name")).isFailure,
          scala.util.Try(Headers("ok" -> "value").has("bad name")).isFailure
        )
      },
      test("rejects CRLF in header values") {
        assertTrue(
          scala.util.Try(Headers("x-test" -> "ok\r\nInjected: yes")).isFailure,
          scala.util.Try(Headers.empty.add("x-test", "ok\rInjected: yes")).isFailure,
          scala.util.Try(Headers.empty.set("x-test", "ok\nInjected: yes")).isFailure,
          scala.util.Try(Headers.empty.set("x-test", "ok\rInjected: yes")).isFailure
        )
      }
    ),
    suite("HeadersBuilder trusted names")(
      test("addTrustedName appends valid entries and still rejects control characters") {
        val builder = HeadersBuilder.make()
        builder.addTrustedName("x-trusted", "value")
        val h = builder.build()
        assertTrue(
          h.rawGet("x-trusted") == Maybe.present("value"),
          scala.util.Try(builder.addTrustedName("x-trusted", "a\u0000b")).isFailure
        )
      }
    ),
    suite("HeadersBuilder capacity growth")(
      test("grows past initial capacity of 4 (minimum)") {
        val builder = HeadersBuilder.make(1)
        builder.add("a", "1")
        builder.add("b", "2")
        builder.add("c", "3")
        builder.add("d", "4")
        builder.add("e", "5")
        builder.add("f", "6")
        builder.add("g", "7")
        builder.add("h", "8")
        builder.add("i", "9")
        val h = builder.build()
        assertTrue(
          h.size == 9,
          h.rawGet("a") == Maybe.present("1"),
          h.rawGet("i") == Maybe.present("9")
        )
      },
      test("builds empty headers from builder") {
        val builder = HeadersBuilder.make()
        val h       = builder.build()
        assertTrue(h.isEmpty, h.size == 0)
      },
      test("default initial capacity is at least 4") {
        val builder = HeadersBuilder.make(0)
        builder.add("a", "1")
        builder.add("b", "2")
        builder.add("c", "3")
        builder.add("d", "4")
        builder.add("e", "5")
        val h = builder.build()
        assertTrue(h.size == 5)
      }
    ),
    suite("Headers equality edge cases")(
      test("Headers does not equal non-Headers") {
        val h = Headers("a" -> "1")
        assertTrue(!h.equals("not headers"))
      },
      test("empty headers toString") {
        assertTrue(Headers.empty.toString == "Headers()")
      }
    ),
    suite("++ operator")(
      test("combines two headers") {
        val h1       = Headers("a" -> "1")
        val h2       = Headers("b" -> "2")
        val combined = h1 ++ h2
        assertTrue(
          combined.size == 2,
          combined.rawGet("a") == Maybe.present("1"),
          combined.rawGet("b") == Maybe.present("2")
        )
      },
      test("combining with empty returns same entries") {
        val h        = Headers("a" -> "1")
        val combined = h ++ Headers.empty
        assertTrue(combined.size == 1, combined.rawGet("a") == Maybe.present("1"))
      },
      test("preserves order") {
        val h1       = Headers("a" -> "1")
        val h2       = Headers("b" -> "2")
        val combined = h1 ++ h2
        assertTrue(combined.toList == List(("a", "1"), ("b", "2")))
      }
    ),
    suite("contains")(
      test("returns true for existing header") {
        val h = Headers("Content-Type" -> "text/html")
        assertTrue(h.contains("content-type"))
      },
      test("returns false for missing header") {
        val h = Headers("Content-Type" -> "text/html")
        assertTrue(!h.contains("accept"))
      },
      test("is case-insensitive") {
        val h = Headers("Content-Type" -> "text/html")
        assertTrue(h.contains("CONTENT-TYPE"))
      }
    ),
    suite("toChunk")(
      test("returns correct pairs") {
        val h     = Headers("a" -> "1", "b" -> "2")
        val chunk = h.toChunk
        assertTrue(
          chunk.length == 2,
          chunk == Chunk(("a", "1"), ("b", "2"))
        )
      }
    )
  )
}
