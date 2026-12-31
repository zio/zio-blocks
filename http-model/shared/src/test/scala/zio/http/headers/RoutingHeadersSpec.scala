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

object RoutingHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("RoutingHeaders")(
    suite("Host")(
      test("parse host only") {
        assertTrue(Host.parse("example.com") == (Host("example.com", Maybe.absent)))
      },
      test("parse host with port") {
        assertTrue(Host.parse("example.com:8080") == (Host("example.com", Maybe.present(8080))))
      },
      test("parse empty returns Left") {
        assertTrue(Host.parse("").isLeft)
      },
      test("parse invalid port returns Left") {
        assertTrue(Host.parse("example.com:abc").isLeft)
      },
      test("parse port out of range returns Left") {
        assertTrue(Host.parse("example.com:99999").isLeft)
      },
      test("render host only") {
        assertTrue(Host.render(Host("example.com", Maybe.absent)) == "example.com")
      },
      test("render host with port") {
        assertTrue(Host.render(Host("example.com", Maybe.present(443))) == "example.com:443")
      },
      test("header name") {
        assertTrue(Host("example.com", Maybe.absent).headerName == "host")
      },
      test("parses IPv6 literals with and without a port") {
        assertTrue(
          Host.parse("[::1]") == Host("[::1]", Maybe.absent),
          Host.parse("[::1]:8080") == Host("[::1]", Maybe.present(8080)),
          Host.parse("[::1]:+80").isLeft,
          Host.parse("example.com:+80").isLeft,
          Host.parse("a:b:c").isLeft
        )
      },
      test("rejects malformed bracketed and port values") {
        assertTrue(
          Host.parse("[::1").isLeft,
          Host.parse("[::1]junk").isLeft,
          Host.parse(":80").isLeft,
          Host.parse("example.com:").isLeft,
          Host.parse("example.com:99999999999999999999").isLeft
        )
      }
    ),
    suite("Location")(
      test("parse and render") {
        val result = Location.parse("/redirect")
        assertTrue(
          result == (Location("/redirect")),
          result.map(_.headerName) == ("location")
        )
      },
      test("render") {
        assertTrue(Location.render(Location("/redirect")) == "/redirect")
      }
    ),
    suite("Origin")(
      test("parse null") {
        assertTrue(Origin.parse("null") == (Origin.Null_))
      },
      test("parse scheme://host") {
        assertTrue(Origin.parse("https://example.com") == (Origin.Value("https", "example.com", Maybe.absent)))
      },
      test("parse scheme://host:port") {
        assertTrue(
          Origin.parse("https://example.com:443") == (Origin.Value("https", "example.com", Maybe.present(443)))
        )
      },
      test("parse invalid returns Left") {
        assertTrue(Origin.parse("not-a-valid-origin").isLeft)
      },
      test("render null") {
        assertTrue(Origin.render(Origin.Null_) == "null")
      },
      test("render with port") {
        assertTrue(Origin.render(Origin.Value("https", "example.com", Maybe.present(443))) == "https://example.com:443")
      },
      test("render without port") {
        assertTrue(Origin.render(Origin.Value("https", "example.com", Maybe.absent)) == "https://example.com")
      },
      test("round-trip") {
        val original = Origin.Value("http", "localhost", Maybe.present(8080))
        val rendered = Origin.render(original)
        assertTrue(Origin.parse(rendered) == (original))
      },
      test("header name") {
        assertTrue(Origin.Null_.headerName == "origin")
      },
      test("parses IPv6 literals with and without a port") {
        assertTrue(
          Origin.parse("http://[::1]") == Origin.Value("http", "[::1]", Maybe.absent),
          Origin.parse("http://[::1]:8080") == Origin.Value("http", "[::1]", Maybe.present(8080)),
          Origin.parse("http://[::1]:+80").isLeft,
          Origin.parse("http://example.com:+80").isLeft
        )
      },
      test("rejects malformed bracketed and port values") {
        assertTrue(
          Origin.parse("http://").isLeft,
          Origin.parse("http://[::1").isLeft,
          Origin.parse("http://[::1]junk").isLeft,
          Origin.parse("http://[::1]:").isLeft,
          Origin.parse("http://:80").isLeft,
          Origin.parse("http://a:b:c").isLeft,
          Origin.parse("http://example.com:99999999999999999999").isLeft
        )
      }
    ),
    suite("Referer")(
      test("parse and render") {
        val result = Referer.parse("https://example.com/page")
        assertTrue(
          result == (Referer("https://example.com/page")),
          result.map(_.headerName) == ("referer")
        )
      },
      test("render") {
        assertTrue(Referer.render(Referer("https://example.com/page")) == "https://example.com/page")
      }
    ),
    suite("Via")(
      test("parse single") {
        assertTrue(Via.parse("1.1 proxy") == (Via(Chunk("1.1 proxy"))))
      },
      test("parse comma-separated") {
        val result = Via.parse("1.0 fred, 1.1 example.com")
        assertTrue(result == (Via(Chunk("1.0 fred", "1.1 example.com"))))
      },
      test("parse empty returns Left") {
        assertTrue(Via.parse("").isLeft)
      },
      test("render") {
        val h = Via(Chunk("1.0 fred", "1.1 example.com"))
        assertTrue(Via.render(h) == "1.0 fred, 1.1 example.com")
      },
      test("header name") {
        assertTrue(Via(Chunk("1.1 proxy")).headerName == "via")
      },
      test("varargs apply builds via entries") {
        assertTrue(Via("1.0 fred", "1.1 example.com") == Via(Chunk("1.0 fred", "1.1 example.com")))
      }
    ),
    suite("Forwarded")(
      test("parse and render") {
        val result = Forwarded.parse("for=192.0.2.43")
        assertTrue(
          result == (Forwarded("for=192.0.2.43")),
          result.map(_.headerName) == ("forwarded")
        )
      },
      test("render") {
        assertTrue(Forwarded.render(Forwarded("for=192.0.2.43")) == "for=192.0.2.43")
      }
    ),
    suite("MaxForwards")(
      test("parse valid") {
        assertTrue(MaxForwards.parse("10") == (MaxForwards(10)))
      },
      test("parse zero") {
        assertTrue(MaxForwards.parse("0") == (MaxForwards(0)))
      },
      test("parse negative returns Left") {
        assertTrue(MaxForwards.parse("-1").isLeft)
      },
      test("parse non-numeric returns Left") {
        assertTrue(MaxForwards.parse("abc").isLeft)
      },
      test("render") {
        assertTrue(MaxForwards.render(MaxForwards(5)) == "5")
      },
      test("header name") {
        assertTrue(MaxForwards(0).headerName == "max-forwards")
      }
    ),
    suite("From")(
      test("parse and render") {
        val result = From.parse("user@example.com")
        assertTrue(
          result == (From("user@example.com")),
          result.map(_.headerName) == ("from")
        )
      },
      test("render") {
        assertTrue(From.render(From("user@example.com")) == "user@example.com")
      }
    )
  )
}
