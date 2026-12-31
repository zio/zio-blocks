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
import zio.blocks.maybe.Maybe
import Header._

object CachingHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("CachingHeaders")(
    suite("CacheControl")(
      test("parse no-cache") {
        assertTrue(CacheControl.parse("no-cache") == (CacheControl.NoCache))
      },
      test("parse no-store") {
        assertTrue(CacheControl.parse("no-store") == (CacheControl.NoStore))
      },
      test("parse public") {
        assertTrue(CacheControl.parse("public") == (CacheControl.Public))
      },
      test("parse private") {
        assertTrue(CacheControl.parse("private") == (CacheControl.Private))
      },
      test("parse must-revalidate") {
        assertTrue(CacheControl.parse("must-revalidate") == (CacheControl.MustRevalidate))
      },
      test("parse proxy-revalidate") {
        assertTrue(CacheControl.parse("proxy-revalidate") == (CacheControl.ProxyRevalidate))
      },
      test("parse immutable") {
        assertTrue(CacheControl.parse("immutable") == (CacheControl.Immutable))
      },
      test("parse only-if-cached") {
        assertTrue(CacheControl.parse("only-if-cached") == (CacheControl.OnlyIfCached))
      },
      test("parse must-understand") {
        assertTrue(CacheControl.parse("must-understand") == (CacheControl.MustUnderstand))
      },
      test("parse no-transform") {
        assertTrue(CacheControl.parse("no-transform") == (CacheControl.NoTransform))
      },
      test("parse max-age") {
        assertTrue(CacheControl.parse("max-age=3600") == (CacheControl.MaxAge(3600L)))
      },
      test("parse s-maxage") {
        assertTrue(CacheControl.parse("s-maxage=600") == (CacheControl.SMaxAge(600L)))
      },
      test("parse max-stale without value") {
        assertTrue(CacheControl.parse("max-stale") == (CacheControl.MaxStale(Maybe.absent)))
      },
      test("parse max-stale with value") {
        assertTrue(CacheControl.parse("max-stale=100") == (CacheControl.MaxStale(Maybe.present(100L))))
      },
      test("parse min-fresh") {
        assertTrue(CacheControl.parse("min-fresh=60") == (CacheControl.MinFresh(60L)))
      },
      test("parse stale-while-revalidate") {
        assertTrue(
          CacheControl.parse("stale-while-revalidate=30") == (CacheControl.StaleWhileRevalidate(30L))
        )
      },
      test("parse stale-if-error") {
        assertTrue(CacheControl.parse("stale-if-error=300") == (CacheControl.StaleIfError(300L)))
      },
      test("parse multiple directives") {
        val result = CacheControl.parse("no-cache, max-age=0")
        assertTrue(
          result == (
            CacheControl.Multiple(Chunk(CacheControl.NoCache, CacheControl.MaxAge(0L)))
          )
        )
      },
      test("parse empty returns Left") {
        assertTrue(CacheControl.parse("").isLeft)
      },
      test("parse unknown directive returns Left") {
        assertTrue(CacheControl.parse("unknown-directive").isLeft)
      },
      test("parse case-insensitive") {
        assertTrue(CacheControl.parse("No-Cache") == (CacheControl.NoCache))
      },
      test("render no-cache") {
        assertTrue(CacheControl.render(CacheControl.NoCache) == "no-cache")
      },
      test("render max-age") {
        assertTrue(CacheControl.render(CacheControl.MaxAge(3600L)) == "max-age=3600")
      },
      test("render max-stale without value") {
        assertTrue(CacheControl.render(CacheControl.MaxStale(Maybe.absent)) == "max-stale")
      },
      test("render max-stale with value") {
        assertTrue(CacheControl.render(CacheControl.MaxStale(Maybe.present(100L))) == "max-stale=100")
      },
      test("render multiple") {
        val m = CacheControl.Multiple(Chunk(CacheControl.NoStore, CacheControl.MaxAge(0L)))
        assertTrue(CacheControl.render(m) == "no-store, max-age=0")
      },
      test("header name") {
        assertTrue(CacheControl.NoCache.headerName == "cache-control")
      },
      test("round-trip max-age") {
        val original = CacheControl.MaxAge(7200L)
        val rendered = CacheControl.render(original)
        assertTrue(CacheControl.parse(rendered) == (original))
      },
      test("render all simple directives") {
        assertTrue(
          CacheControl.render(CacheControl.NoStore) == "no-store",
          CacheControl.render(CacheControl.NoTransform) == "no-transform",
          CacheControl.render(CacheControl.Public) == "public",
          CacheControl.render(CacheControl.Private) == "private",
          CacheControl.render(CacheControl.MustRevalidate) == "must-revalidate",
          CacheControl.render(CacheControl.ProxyRevalidate) == "proxy-revalidate",
          CacheControl.render(CacheControl.Immutable) == "immutable",
          CacheControl.render(CacheControl.OnlyIfCached) == "only-if-cached",
          CacheControl.render(CacheControl.MustUnderstand) == "must-understand"
        )
      },
      test("render s-maxage") {
        assertTrue(CacheControl.render(CacheControl.SMaxAge(600L)) == "s-maxage=600")
      },
      test("render min-fresh") {
        assertTrue(CacheControl.render(CacheControl.MinFresh(60L)) == "min-fresh=60")
      },
      test("render stale-while-revalidate") {
        assertTrue(CacheControl.render(CacheControl.StaleWhileRevalidate(30L)) == "stale-while-revalidate=30")
      },
      test("render stale-if-error") {
        assertTrue(CacheControl.render(CacheControl.StaleIfError(300L)) == "stale-if-error=300")
      },
      test("parse invalid number returns Left") {
        assertTrue(CacheControl.parse("max-age=abc").isLeft)
      },
      test("parse unknown with = returns Left") {
        assertTrue(CacheControl.parse("unknown-key=123").isLeft)
      }
    ),
    suite("ETag")(
      test("parse strong etag") {
        assertTrue(ETag.parse(""""abc123"""") == (ETag("abc123", weak = false)))
      },
      test("parse weak etag") {
        assertTrue(ETag.parse("""W/"abc123"""") == (ETag("abc123", weak = true)))
      },
      test("parse invalid returns Left") {
        assertTrue(ETag.parse("abc123").isLeft)
      },
      test("render strong etag") {
        assertTrue(ETag.render(ETag("abc", weak = false)) == """"abc"""")
      },
      test("render weak etag") {
        assertTrue(ETag.render(ETag("abc", weak = true)) == """W/"abc"""")
      },
      test("header name") {
        assertTrue(ETag("x", weak = false).headerName == "etag")
      },
      test("round-trip strong") {
        val original = ETag("v1", weak = false)
        val rendered = ETag.render(original)
        assertTrue(ETag.parse(rendered) == (original))
      },
      test("round-trip weak") {
        val original = ETag("v1", weak = true)
        val rendered = ETag.render(original)
        assertTrue(ETag.parse(rendered) == (original))
      },
      test("a lone quote returns ParseError instead of throwing") {
        val attempts = List(
          scala.util.Try(ETag.parse("\"")),
          scala.util.Try(ETag.parse("W/\"")),
          scala.util.Try(IfMatch.parse("\"")),
          scala.util.Try(IfNoneMatch.parse("\""))
        )
        assertTrue(
          attempts.forall(t => t.isSuccess && t.get.isLeft),
          scala.util.Try(Headers("etag" -> "\"").get(Header.ETag)).get == zio.blocks.maybe.Maybe.absent
        )
      }
    ),
    suite("IfMatch")(
      test("parse *") {
        assertTrue(IfMatch.parse("*") == (IfMatch.Any))
      },
      test("parse single etag") {
        val result = IfMatch.parse(""""abc"""")
        assertTrue(result == (IfMatch.ETags(Chunk(ETag("abc", weak = false)))))
      },
      test("parse multiple etags") {
        val result = IfMatch.parse(""""a", "b"""")
        assertTrue(
          result == (IfMatch.ETags(Chunk(ETag("a", weak = false), ETag("b", weak = false))))
        )
      },
      test("header name") {
        assertTrue(IfMatch.Any.headerName == "if-match")
      },
      test("render *") {
        assertTrue(IfMatch.render(IfMatch.Any) == "*")
      },
      test("render etags") {
        val h = IfMatch.ETags(Chunk(ETag("x", weak = false)))
        assertTrue(IfMatch.render(h) == """"x"""")
      },
      test("parse tags containing commas inside quotes") {
        val result = IfMatch.parse(""""v1,2", W/"x,y"""")
        assertTrue(
          result == IfMatch.ETags(Chunk(ETag("v1,2", weak = false), ETag("x,y", weak = true)))
        )
      },
      test("IfMatch quoted tag with comma round-trips through render") {
        val value = IfMatch.ETags(Chunk(ETag("v1,2", weak = false)))
        assertTrue(IfMatch.parse(IfMatch.render(value)) == value)
      }
    ),
    suite("IfNoneMatch")(
      test("parse *") {
        assertTrue(IfNoneMatch.parse("*") == (IfNoneMatch.Any))
      },
      test("parse single etag") {
        val result = IfNoneMatch.parse(""""abc"""")
        assertTrue(result == (IfNoneMatch.ETags(Chunk(ETag("abc", weak = false)))))
      },
      test("parse weak etag") {
        val result = IfNoneMatch.parse("""W/"abc"""")
        assertTrue(result == (IfNoneMatch.ETags(Chunk(ETag("abc", weak = true)))))
      },
      test("header name") {
        assertTrue(IfNoneMatch.Any.headerName == "if-none-match")
      },
      test("render *") {
        assertTrue(IfNoneMatch.render(IfNoneMatch.Any) == "*")
      },
      test("render etags") {
        val h = IfNoneMatch.ETags(Chunk(ETag("v1", weak = false), ETag("v2", weak = true)))
        assertTrue(IfNoneMatch.render(h) == "\"v1\", W/\"v2\"")
      },
      test("parse multiple etags") {
        val result = IfNoneMatch.parse("\"a\", \"b\"")
        assertTrue(
          result == (IfNoneMatch.ETags(Chunk(ETag("a", weak = false), ETag("b", weak = false))))
        )
      },
      test("parse empty returns Left") {
        assertTrue(IfNoneMatch.parse("").isLeft)
      },
      test("round-trip") {
        val original = IfNoneMatch.ETags(Chunk(ETag("test", weak = false)))
        val rendered = IfNoneMatch.render(original)
        assertTrue(IfNoneMatch.parse(rendered) == (original))
      },
      test("parse tags containing commas inside quotes") {
        val result = IfNoneMatch.parse(""""v1,2", W/"x,y"""")
        assertTrue(
          result == IfNoneMatch.ETags(Chunk(ETag("v1,2", weak = false), ETag("x,y", weak = true)))
        )
      }
    ),
    suite("IfModifiedSince")(
      test("parse and render") {
        val date   = "Sat, 29 Oct 1994 19:43:31 GMT"
        val result = IfModifiedSince.parse(date)
        assertTrue(
          result == (IfModifiedSince(date)),
          result.map(_.headerName) == ("if-modified-since"),
          result.map(_.renderedValue) == (date)
        )
      },
      test("render") {
        assertTrue(
          IfModifiedSince.render(IfModifiedSince("Sat, 29 Oct 1994 19:43:31 GMT")) == "Sat, 29 Oct 1994 19:43:31 GMT"
        )
      }
    ),
    suite("IfUnmodifiedSince")(
      test("parse and render") {
        val date   = "Sat, 29 Oct 1994 19:43:31 GMT"
        val result = IfUnmodifiedSince.parse(date)
        assertTrue(
          result == (IfUnmodifiedSince(date)),
          result.map(_.headerName) == ("if-unmodified-since")
        )
      },
      test("render") {
        assertTrue(IfUnmodifiedSince.render(IfUnmodifiedSince("Sat, 29 Oct 1994")) == "Sat, 29 Oct 1994")
      }
    ),
    suite("IfRange")(
      test("parse and render") {
        val value  = """"etag123""""
        val result = IfRange.parse(value)
        assertTrue(
          result == (IfRange(value)),
          result.map(_.headerName) == ("if-range")
        )
      },
      test("render") {
        assertTrue(IfRange.render(IfRange("\"etag123\"")) == "\"etag123\"")
      }
    ),
    suite("Expires")(
      test("parse and render") {
        val date   = "Thu, 01 Dec 1994 16:00:00 GMT"
        val result = Expires.parse(date)
        assertTrue(
          result == (Expires(date)),
          result.map(_.headerName) == ("expires")
        )
      },
      test("render") {
        assertTrue(Expires.render(Expires("Thu, 01 Dec 1994 16:00:00 GMT")) == "Thu, 01 Dec 1994 16:00:00 GMT")
      }
    ),
    suite("Age")(
      test("parse valid") {
        val result = Age.parse("3600")
        assertTrue(
          result == (Age(3600L)),
          result.map(_.headerName) == ("age"),
          result.map(_.renderedValue) == ("3600")
        )
      },
      test("parse zero") {
        assertTrue(Age.parse("0") == (Age(0L)))
      },
      test("parse negative returns Left") {
        assertTrue(Age.parse("-1").isLeft)
      },
      test("parse non-numeric returns Left") {
        assertTrue(Age.parse("abc").isLeft)
      },
      test("render") {
        assertTrue(Age.render(Age(42L)) == "42")
      },
      test("round-trip") {
        val original = Age(100L)
        val rendered = Age.render(original)
        assertTrue(Age.parse(rendered) == (original))
      }
    ),
    suite("LastModified")(
      test("parse and render") {
        val date   = "Tue, 15 Nov 1994 12:45:26 GMT"
        val result = LastModified.parse(date)
        assertTrue(
          result == (LastModified(date)),
          result.map(_.headerName) == ("last-modified")
        )
      },
      test("render") {
        assertTrue(
          LastModified.render(LastModified("Tue, 15 Nov 1994 12:45:26 GMT")) == "Tue, 15 Nov 1994 12:45:26 GMT"
        )
      }
    ),
    suite("Pragma")(
      test("parse and render") {
        val result = Pragma.parse("no-cache")
        assertTrue(
          result == (Pragma("no-cache")),
          result.map(_.headerName) == ("pragma")
        )
      },
      test("render") {
        assertTrue(Pragma.render(Pragma("no-cache")) == "no-cache")
      },
      test("NoCache convenience value renders standard pragma") {
        assertTrue(Pragma.NoCache == Pragma("no-cache"))
      }
    ),
    suite("Vary")(
      test("parse *") {
        assertTrue(Vary.parse("*") == (Vary.Any))
      },
      test("parse single header") {
        assertTrue(Vary.parse("Accept") == (Vary.Headers(Chunk("Accept"))))
      },
      test("parse multiple headers") {
        val result = Vary.parse("Accept, Accept-Encoding")
        assertTrue(result == (Vary.Headers(Chunk("Accept", "Accept-Encoding"))))
      },
      test("parse empty returns Left") {
        assertTrue(Vary.parse("").isLeft)
      },
      test("header name") {
        assertTrue(Vary.Any.headerName == "vary")
      },
      test("render *") {
        assertTrue(Vary.render(Vary.Any) == "*")
      },
      test("render headers") {
        val h = Vary.Headers(Chunk("Accept", "Origin"))
        assertTrue(Vary.render(h) == "Accept, Origin")
      },
      test("round-trip") {
        val original = Vary.Headers(Chunk("Accept"))
        val rendered = Vary.render(original)
        assertTrue(Vary.parse(rendered) == (original))
      },
      test("Star alias and varargs apply mirror wildcard and header lists") {
        assertTrue(
          Vary.Star == Vary.Any,
          Vary("Accept", "Origin") == Vary.Headers(Chunk("Accept", "Origin"))
        )
      }
    )
  )
}
