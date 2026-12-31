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

object CookieSpec extends HttpModelBaseSpec {
  def spec: Spec[TestEnvironment, Any] = suite("Cookie")(
    suite("RequestCookie")(
      suite("parseRequest")(
        test("parses single cookie") {
          val cookies = Cookie.parseRequest("name=value")
          assertTrue(cookies == Chunk(RequestCookie("name", "value")))
        },
        test("parses multiple cookies") {
          val cookies = Cookie.parseRequest("name1=val1; name2=val2; name3=val3")
          assertTrue(
            cookies == Chunk(
              RequestCookie("name1", "val1"),
              RequestCookie("name2", "val2"),
              RequestCookie("name3", "val3")
            )
          )
        },
        test("parses cookie with = in value") {
          val cookies = Cookie.parseRequest("token=abc=def=ghi")
          assertTrue(cookies == Chunk(RequestCookie("token", "abc=def=ghi")))
        },
        test("parses empty cookie header") {
          val cookies = Cookie.parseRequest("")
          assertTrue(cookies == Chunk.empty[RequestCookie])
        },
        test("parses cookie with special characters in value") {
          val cookies = Cookie.parseRequest("data=hello%20world+foo")
          assertTrue(cookies == Chunk(RequestCookie("data", "hello%20world+foo")))
        },
        test("trims whitespace from name and value") {
          val cookies = Cookie.parseRequest("name = value")
          assertTrue(cookies == Chunk(RequestCookie("name", "value")))
        },
        test("parses cookies without space after semicolon") {
          val cookies = Cookie.parseRequest("a=1;b=2")
          assertTrue(
            cookies == Chunk(
              RequestCookie("a", "1"),
              RequestCookie("b", "2")
            )
          )
        }
      ),
      suite("renderRequest")(
        test("renders single cookie") {
          val rendered = Cookie.renderRequest(Chunk(RequestCookie("name", "value")))
          assertTrue(rendered == "name=value")
        },
        test("renders multiple cookies") {
          val rendered = Cookie.renderRequest(
            Chunk(
              RequestCookie("name1", "val1"),
              RequestCookie("name2", "val2")
            )
          )
          assertTrue(rendered == "name1=val1; name2=val2")
        },
        test("renders empty chunk as empty string") {
          val rendered = Cookie.renderRequest(Chunk.empty[RequestCookie])
          assertTrue(rendered == "")
        },
        test("rejects a ';' in a value or a name, which would add a cookie") {
          assertTrue(
            scala.util.Try(Cookie.renderRequest(Chunk(RequestCookie("theme", "dark; session=forged")))).isFailure,
            scala.util.Try(Cookie.renderRequest(Chunk(RequestCookie("session=forged; theme", "dark")))).isFailure
          )
        },
        test("rejects CR, LF and other control characters") {
          val bad = List("\r", "\n", "\r\n", "\u0000", "\u001f", "\u007f")
          assertTrue(
            bad.forall(c => scala.util.Try(Cookie.renderRequest(Chunk(RequestCookie("a", s"b${c}c")))).isFailure),
            bad.forall(c => scala.util.Try(Cookie.renderRequest(Chunk(RequestCookie(s"a${c}b", "c")))).isFailure)
          )
        },
        test("rejects an empty name and a name containing '='") {
          assertTrue(
            scala.util.Try(Cookie.renderRequest(Chunk(RequestCookie("", "b")))).isFailure,
            scala.util.Try(Cookie.renderRequest(Chunk(RequestCookie("a=b", "c")))).isFailure
          )
        },
        test("renderRequestEither returns the error instead of throwing") {
          assertTrue(
            Cookie.renderRequestEither(Chunk(RequestCookie("a", "b"))) == Right("a=b"),
            Cookie.renderRequestEither(Chunk.empty[RequestCookie]) == Right(""),
            Cookie.renderRequestEither(Chunk(RequestCookie("a", "b"), RequestCookie("c", "d;e"))) ==
              Left("Invalid cookie value"),
            Cookie.renderRequestEither(Chunk(RequestCookie("a;b", "c"))) == Left("Invalid cookie name"),
            Cookie.renderRequestEither(Chunk(RequestCookie("", "c"))) == Left("Cookie name cannot be empty")
          )
        },
        test("keeps a secret passed as the name out of the error") {
          val cookies = Chunk(RequestCookie("session=s3cr3t\r\n", "x"))
          assertTrue(
            Cookie.renderRequestEither(cookies) == Left("Invalid cookie name"),
            scala.util.Try(Cookie.renderRequest(cookies)).failed.map(_.getMessage) ==
              scala.util.Success("Invalid cookie name")
          )
        },
        test("echoes back values that servers set: quoted, '=', base64, JSON, spaces and non-ASCII") {
          val header =
            "q=\"abc 123\"; b64=YWJjZA+/==; t=a=b=c; e=; json={\"a\":1,\"b\":\"x\\y\"}; u=caf\u00e9; tab=x\ty; ai[0]=1"
          assertTrue(Cookie.renderRequest(Cookie.parseRequest(header)) == header)
        },
        test("echoes back the value of a parsed set-cookie header") {
          val echoed = Cookie
            .parseResponse("token=\"YWJj ZA==\"; Path=/")
            .map(c => Cookie.renderRequest(Chunk(RequestCookie(c.name, c.value))))
          assertTrue(echoed == Right("token=YWJj ZA=="))
        }
      ),
      suite("toString")(
        test("masks the cookie value") {
          val rendered = RequestCookie("session", "abc123").toString
          assertTrue(
            rendered == "RequestCookie(session,<redacted>)",
            !rendered.contains("abc123")
          )
        }
      )
    ),
    suite("ResponseCookie")(
      suite("toString")(
        test("masks the cookie value and keeps the attributes") {
          val cookie = ResponseCookie(
            name = "session",
            value = "abc123",
            path = Maybe.present(Path("/")),
            isSecure = true,
            isHttpOnly = true
          )
          val rendered = cookie.toString
          assertTrue(
            !rendered.contains("abc123"),
            rendered.contains("session"),
            rendered.contains("<redacted>"),
            rendered.contains("true")
          )
        }
      ),
      suite("parseResponse")(
        test("parses minimal cookie (name=value only)") {
          val result = Cookie.parseResponse("session=abc123")
          assertTrue(result == Right(ResponseCookie("session", "abc123")))
        },
        test("parses cookie with all attributes") {
          val result = Cookie.parseResponse(
            "id=abc; Domain=example.com; Path=/foo; Max-Age=3600; Secure; HttpOnly; SameSite=Strict"
          )
          assertTrue(
            result == Right(
              ResponseCookie(
                name = "id",
                value = "abc",
                domain = Maybe.present("example.com"),
                path = Maybe.present(Path("/foo")),
                maxAge = Maybe.present(3600L),
                isSecure = true,
                isHttpOnly = true,
                sameSite = Maybe.present(SameSite.Strict)
              )
            )
          )
        },
        test("parses cookie with subset of attributes") {
          val result = Cookie.parseResponse("token=xyz; Secure; Path=/api")
          assertTrue(
            result == Right(
              ResponseCookie(
                name = "token",
                value = "xyz",
                path = Maybe.present(Path("/api")),
                isSecure = true
              )
            )
          )
        },
        test("parses SameSite=Lax") {
          val result = Cookie.parseResponse("a=b; SameSite=Lax")
          assertTrue(result == Right(ResponseCookie("a", "b", sameSite = Maybe.present(SameSite.Lax))))
        },
        test("parses SameSite=None") {
          val result = Cookie.parseResponse("a=b; Secure; SameSite=None")
          assertTrue(
            result == Right(ResponseCookie("a", "b", isSecure = true, sameSite = Maybe.present(SameSite.None_)))
          )
        },
        test("parses Expires, Partitioned, and Priority") {
          val result =
            Cookie.parseResponse("a=b; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Secure; Partitioned; Priority=High")
          assertTrue(
            result == Right(
              ResponseCookie(
                "a",
                "b",
                expires = Maybe.present("Wed, 21 Oct 2026 07:28:00 GMT"),
                isSecure = true,
                isPartitioned = true,
                priority = Maybe.present(CookiePriority.High)
              )
            )
          )
        },
        test("parses attributes case-insensitively") {
          val result = Cookie.parseResponse("a=b; secure; httponly; samesite=strict; domain=x.com; path=/; max-age=10")
          assertTrue(
            result == Right(
              ResponseCookie(
                name = "a",
                value = "b",
                domain = Maybe.present("x.com"),
                path = Maybe.present(Path("/")),
                maxAge = Maybe.present(10L),
                isSecure = true,
                isHttpOnly = true,
                sameSite = Maybe.present(SameSite.Strict)
              )
            )
          )
        },
        test("returns Left for empty string") {
          val result = Cookie.parseResponse("")
          assertTrue(result.isLeft)
        },
        test("returns Left for missing name") {
          val result = Cookie.parseResponse("=value")
          assertTrue(result.isLeft)
        },
        test("parses cookie with = in value") {
          val result = Cookie.parseResponse("token=abc=def")
          assertTrue(result == Right(ResponseCookie("token", "abc=def")))
        },
        test("parses cookie with empty value") {
          val result = Cookie.parseResponse("deleted=")
          assertTrue(result == Right(ResponseCookie("deleted", "")))
        },
        test("parses Priority=Low and Priority=Medium") {
          assertTrue(
            Cookie.parseResponse("a=b; Priority=Low") == Right(
              ResponseCookie("a", "b", priority = Maybe.present(CookiePriority.Low))
            ),
            Cookie.parseResponse("a=b; Priority=Medium") == Right(
              ResponseCookie("a", "b", priority = Maybe.present(CookiePriority.Medium))
            )
          )
        }
      ),
      suite("renderResponse")(
        test("renderResponseEither renders minimal cookie") {
          val rendered = Cookie.renderResponseEither(ResponseCookie("session", "abc123"))
          assertTrue(rendered == Right("session=abc123"))
        },
        test("renders minimal cookie") {
          val rendered = Cookie.renderResponse(ResponseCookie("session", "abc123"))
          assertTrue(rendered == "session=abc123")
        },
        test("renders cookie with all attributes") {
          val rendered = Cookie.renderResponse(
            ResponseCookie(
              name = "id",
              value = "abc",
              domain = Maybe.present("example.com"),
              path = Maybe.present(Path("/foo")),
              maxAge = Maybe.present(3600L),
              isSecure = true,
              isHttpOnly = true,
              sameSite = Maybe.present(SameSite.Strict)
            )
          )
          assertTrue(
            rendered == "id=abc; Domain=example.com; Path=/foo; Max-Age=3600; Secure; HttpOnly; SameSite=Strict"
          )
        },
        test("renders cookie with root path") {
          val rendered = Cookie.renderResponse(ResponseCookie("a", "b", path = Maybe.present(Path.root)))
          assertTrue(rendered == "a=b; Path=/")
        },
        test("renders SameSite=Lax") {
          val rendered = Cookie.renderResponse(ResponseCookie("a", "b", sameSite = Maybe.present(SameSite.Lax)))
          assertTrue(rendered == "a=b; SameSite=Lax")
        },
        test("renders SameSite=None with Secure") {
          val rendered =
            Cookie.renderResponse(ResponseCookie("a", "b", isSecure = true, sameSite = Maybe.present(SameSite.None_)))
          assertTrue(rendered == "a=b; Secure; SameSite=None")
        },
        test("rejects SameSite=None without Secure") {
          assertTrue(
            scala.util
              .Try(Cookie.renderResponse(ResponseCookie("a", "b", sameSite = Maybe.present(SameSite.None_))))
              .isFailure
          )
        },
        test("renderResponseEither rejects SameSite=None without Secure") {
          assertTrue(
            Cookie.renderResponseEither(ResponseCookie("a", "b", sameSite = Maybe.present(SameSite.None_))) ==
              Left("SameSite=None cookies must also be Secure")
          )
        },
        test("renderResponseEither rejects invalid cookie names without throwing") {
          assertTrue(Cookie.renderResponseEither(ResponseCookie("bad name", "b")).isLeft)
        },
        test("renders Expires, Partitioned, and Priority") {
          val rendered = Cookie.renderResponse(
            ResponseCookie(
              "a",
              "b",
              expires = Maybe.present("Wed, 21 Oct 2026 07:28:00 GMT"),
              isSecure = true,
              isPartitioned = true,
              priority = Maybe.present(CookiePriority.High)
            )
          )
          assertTrue(rendered == "a=b; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Secure; Partitioned; Priority=High")
        },
        test("renders Priority=Low and Priority=Medium") {
          assertTrue(
            Cookie.renderResponse(
              ResponseCookie("a", "b", priority = Maybe.present(CookiePriority.Low))
            ) == "a=b; Priority=Low",
            Cookie.renderResponse(ResponseCookie("a", "b", priority = Maybe.present(CookiePriority.Medium))) ==
              "a=b; Priority=Medium"
          )
        }
      ),
      suite("round-trip")(
        test("parse/render round-trip for response cookie with all attributes") {
          val cookie = ResponseCookie(
            name = "sess",
            value = "abc",
            domain = Maybe.present("example.com"),
            path = Maybe.present(Path("/app")),
            maxAge = Maybe.present(7200L),
            isSecure = true,
            isHttpOnly = true,
            sameSite = Maybe.present(SameSite.Strict)
          )
          val rendered = Cookie.renderResponse(cookie)
          val reparsed = Cookie.parseResponse(rendered)
          assertTrue(reparsed == Right(cookie))
        },
        test("parse/render round-trip for minimal response cookie") {
          val cookie   = ResponseCookie("key", "val")
          val rendered = Cookie.renderResponse(cookie)
          val reparsed = Cookie.parseResponse(rendered)
          assertTrue(reparsed == Right(cookie))
        }
      )
    ),
    suite("SameSite")(
      test("Strict variant") {
        val s: SameSite = SameSite.Strict
        assertTrue(s == SameSite.Strict)
      },
      test("Lax variant") {
        val s: SameSite = SameSite.Lax
        assertTrue(s == SameSite.Lax)
      },
      test("None_ variant") {
        val s: SameSite = SameSite.None_
        assertTrue(s == SameSite.None_)
      }
    ),
    suite("parseRequest edge cases")(
      test("skips parts without equals sign") {
        val cookies = Cookie.parseRequest("name=value; invalid; other=ok")
        assertTrue(
          cookies == Chunk(RequestCookie("name", "value"), RequestCookie("other", "ok"))
        )
      },
      test("skips empty parts from trailing semicolons") {
        val cookies = Cookie.parseRequest("a=1; ; b=2")
        assertTrue(
          cookies == Chunk(RequestCookie("a", "1"), RequestCookie("b", "2"))
        )
      }
    ),
    suite("parseResponse edge cases")(
      test("invalid max-age is ignored") {
        val result = Cookie.parseResponse("a=b; Max-Age=notanumber")
        assertTrue(
          result == Right(ResponseCookie("a", "b", maxAge = Maybe.absent))
        )
      },
      test("unknown Priority value is ignored") {
        val result = Cookie.parseResponse("a=b; Priority=Urgent")
        assertTrue(
          result == Right(ResponseCookie("a", "b", priority = Maybe.absent))
        )
      },
      test("unknown SameSite value is ignored") {
        val result = Cookie.parseResponse("a=b; SameSite=Invalid")
        assertTrue(
          result == Right(ResponseCookie("a", "b", sameSite = Maybe.absent))
        )
      },
      test("unknown attribute is ignored") {
        val result = Cookie.parseResponse("a=b; Unknown=xyz")
        assertTrue(result == Right(ResponseCookie("a", "b")))
      },
      test("quoted cookie value is unquoted") {
        val result = Cookie.parseResponse("a=\"b c\"")
        assertTrue(result == Right(ResponseCookie("a", "b c")))
      },
      test("invalid cookie name returns Left") {
        assertTrue(Cookie.parseResponse("bad name=value").isLeft)
      },
      test("empty cookie name after trimming returns Left") {
        assertTrue(Cookie.parseResponse("   =value").isLeft)
      },
      test("cookie with only name-value no attributes") {
        val result = Cookie.parseResponse("simple=cookie")
        assertTrue(result == Right(ResponseCookie("simple", "cookie")))
      },
      test("returns Left for no equals in name-value pair") {
        val result = Cookie.parseResponse("noequalssign")
        assertTrue(result.isLeft)
      },
      test("attribute without value (like Secure) parsed via key") {
        val result = Cookie.parseResponse("a=b; Secure; HttpOnly")
        assertTrue(
          result == Right(ResponseCookie("a", "b", isSecure = true, isHttpOnly = true))
        )
      }
    ),
    suite("renderResponse edge cases")(
      test("renders cookie with domain only") {
        val rendered = Cookie.renderResponse(
          ResponseCookie("a", "b", domain = Maybe.present("example.com"))
        )
        assertTrue(rendered == "a=b; Domain=example.com")
      },
      test("renders cookie with max-age only") {
        val rendered = Cookie.renderResponse(
          ResponseCookie("a", "b", maxAge = Maybe.present(0L))
        )
        assertTrue(rendered == "a=b; Max-Age=0")
      },
      test("rejects invalid cookie values") {
        assertTrue(
          scala.util.Try(Cookie.renderResponse(ResponseCookie("a", "b; c"))).isFailure,
          scala.util.Try(Cookie.renderResponse(ResponseCookie("a", "b c"))).isFailure,
          scala.util.Try(Cookie.renderResponse(ResponseCookie("a", "b,c"))).isFailure,
          scala.util.Try(Cookie.renderResponse(ResponseCookie("a", "\"b\""))).isFailure
        )
      },
      test("rejects invalid cookie names") {
        assertTrue(
          scala.util.Try(Cookie.renderResponse(ResponseCookie("", "b"))).isFailure,
          scala.util.Try(Cookie.renderResponse(ResponseCookie("bad name", "b"))).isFailure
        )
      },
      test("rejects CRLF in cookie values") {
        assertTrue(
          scala.util.Try(Cookie.renderResponse(ResponseCookie("a", "b\r"))).isFailure,
          scala.util.Try(Cookie.renderResponse(ResponseCookie("a", "b\n"))).isFailure
        )
      },
      test("rejects attribute injection through domain, expires and path") {
        val domainInjection = Cookie.renderResponseEither(
          ResponseCookie("session", "abc123", domain = Maybe.present("shop.example.com; HttpOnly"))
        )
        val expiresInjection = Cookie.renderResponseEither(
          ResponseCookie(
            "session",
            "abc123",
            expires = Maybe.present("Wed, 21 Oct 2026 07:28:00 GMT; Max-Age=999999999")
          )
        )
        val pathInjection = Cookie.renderResponseEither(
          ResponseCookie("session", "abc123", path = Maybe.present(Path("/notes; SameSite=None")))
        )
        val controlInDomain = Cookie.renderResponseEither(
          ResponseCookie("session", "abc123", domain = Maybe.present("shop.example.com\u0000"))
        )
        assertTrue(
          domainInjection == Left("Invalid cookie domain"),
          expiresInjection == Left("Invalid cookie expires"),
          pathInjection == Left("Invalid cookie path"),
          controlInDomain == Left("Invalid cookie domain")
        )
      },
      test("renders safe spaces in a cookie path") {
        assertTrue(
          Cookie.renderResponseEither(
            ResponseCookie("a", "b", path = Maybe.present(Path("/notes and things")))
          ) == Right("a=b; Path=/notes and things")
        )
      }
    )
  )
}
