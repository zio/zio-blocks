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

object RequestSpec extends HttpModelBaseSpec {
  private object TraceIdHeader extends Header.Codec[String] {
    def name: String                              = "x-trace-id"
    def parse(value: String): String | ParseError =
      if (value.startsWith("trace-")) value else ParseError("trace id must start with trace-")
    def render(value: String): String = value
  }

  def spec: Spec[TestEnvironment, Any] = suite("Request")(
    suite("construction")(
      test("can be constructed with all fields") {
        val url =
          URL(
            Maybe.present(Scheme.HTTPS),
            Maybe.present("example.com"),
            Maybe.present(443),
            Path("/api/users"),
            QueryParams("page" -> "1"),
            Maybe.absent
          )
        val headers = Headers("content-type" -> "application/json")
        val body    = Body.fromString("hello")
        val request = Request(Method.POST, url, headers, body, Version.`HTTP/1.1`)
        assertTrue(
          request.method == Method.POST,
          request.url == url,
          request.headers == headers,
          request.body == body,
          request.version == Version.`HTTP/1.1`
        )
      },
      test("is immutable via copy") {
        val request  = Request.get(URL.fromPath(Path("/a")))
        val modified = request.copy(method = Method.DELETE)
        assertTrue(
          request.method == Method.GET,
          modified.method == Method.DELETE
        )
      }
    ),
    suite("Request.get")(
      test("creates GET request with correct defaults") {
        val url     = URL.fromPath(Path("/test"))
        val request = Request.get(url)
        assertTrue(
          request.method == Method.GET,
          request.url == url,
          request.headers == Headers.empty,
          request.body == Body.empty,
          request.version == Version.`HTTP/1.1`
        )
      }
    ),
    suite("Request.post")(
      test("creates POST request with correct defaults") {
        val url     = URL.fromPath(Path("/submit"))
        val body    = Body.fromString("data")
        val request = Request.post(url, body)
        assertTrue(
          request.method == Method.POST,
          request.url == url,
          request.headers == Headers.empty,
          request.body == body,
          request.version == Version.`HTTP/1.1`
        )
      }
    ),
    suite("header")(
      test("returns typed header from headers") {
        val headers = Headers("host" -> "example.com:8080")
        val request = Request(Method.GET, URL.fromPath(Path.root), headers, Body.empty, Version.`HTTP/1.1`)
        val host    = request.header(Header.Host)
        assertTrue(host == Maybe.present(Header.Host("example.com", Maybe.present(8080))))
      },
      test("returns None for missing header") {
        val request = Request.get(URL.fromPath(Path.root))
        assertTrue(request.header(Header.Host).isEmpty)
      },
      test("returns custom typed header without Header subtype") {
        val request = Request(
          Method.GET,
          URL.fromPath(Path.root),
          Headers("X-Trace-Id" -> "trace-123"),
          Body.empty,
          Version.`HTTP/1.1`
        )
        assertTrue(request.header(TraceIdHeader) == Maybe.present("trace-123"))
      }
    ),
    suite("contentType")(
      test("returns ContentType from headers") {
        val headers = Headers("content-type" -> "application/json")
        val request = Request(Method.POST, URL.fromPath(Path.root), headers, Body.empty, Version.`HTTP/1.1`)
        val ct      = request.contentType
        assertTrue(ct == ContentType.`application/json`)
      },
      test("falls back to body content type when no content-type header is present") {
        val request = Request.get(URL.fromPath(Path.root))
        assertTrue(request.contentType == ContentType.`application/octet-stream`)
      }
    ),
    suite("path")(
      test("delegates to url.path") {
        val path    = Path("/api/v1/users")
        val url     = URL.fromPath(path)
        val request = Request.get(url)
        assertTrue(request.path == path)
      }
    ),
    suite("queryParams")(
      test("delegates to url.queryParams") {
        val url = URL(
          Maybe.absent,
          Maybe.absent,
          Maybe.absent,
          Path.root,
          QueryParams("key" -> "value", "foo" -> "bar"),
          Maybe.absent
        )
        val request = Request.get(url)
        assertTrue(
          request.queryParams == url.queryParams,
          request.queryParams.getFirst("key").contains("value"),
          request.queryParams.getFirst("foo").contains("bar")
        )
      }
    ),
    suite("Request.delete")(
      test("creates DELETE request") {
        val url     = URL.fromPath(Path("/resource/1"))
        val request = Request.delete(url)
        assertTrue(
          request.method == Method.DELETE,
          request.url == url,
          request.body == Body.empty
        )
      }
    ),
    suite("Request.put")(
      test("creates PUT request with body") {
        val url     = URL.fromPath(Path("/resource/1"))
        val body    = Body.fromString("updated")
        val request = Request.put(url, body)
        assertTrue(
          request.method == Method.PUT,
          request.body == body
        )
      }
    ),
    suite("Request.patch")(
      test("creates PATCH request with body") {
        val url     = URL.fromPath(Path("/resource/1"))
        val body    = Body.fromString("{\"name\": \"updated\"}")
        val request = Request.patch(url, body)
        assertTrue(
          request.method == Method.PATCH,
          request.body == body
        )
      }
    ),
    suite("Request.head")(
      test("creates HEAD request") {
        val url     = URL.fromPath(Path("/resource"))
        val request = Request.head(url)
        assertTrue(
          request.method == Method.HEAD,
          request.body == Body.empty
        )
      }
    ),
    suite("Request.options")(
      test("creates OPTIONS request") {
        val url     = URL.fromPath(Path("/resource"))
        val request = Request.options(url)
        assertTrue(
          request.method == Method.OPTIONS,
          request.body == Body.empty
        )
      }
    ),
    suite("addHeader")(
      test("adds a header to request") {
        val request = Request.get(URL.fromPath(Path.root)).addHeader("Accept", "text/html")
        assertTrue(request.headers.rawGet("accept") == Maybe.present("text/html"))
      },
      test("adds a typed header to request") {
        val request = Request.get(URL.fromPath(Path.root)).addHeader(Header.Host("example.com", Maybe.present(8080)))
        assertTrue(request.header(Header.Host) == Maybe.present(Header.Host("example.com", Maybe.present(8080))))
      }
    ),
    suite("addHeaders")(
      test("adds multiple headers") {
        val extra   = Headers("Accept" -> "text/html", "X-Custom" -> "value")
        val request = Request.get(URL.fromPath(Path.root)).addHeaders(extra)
        assertTrue(
          request.headers.rawGet("accept") == Maybe.present("text/html"),
          request.headers.rawGet("x-custom") == Maybe.present("value")
        )
      }
    ),
    suite("removeHeader")(
      test("removes a header from request") {
        val request = Request
          .get(URL.fromPath(Path.root))
          .addHeader("Accept", "text/html")
          .removeHeader("Accept")
        assertTrue(!request.headers.has("accept"))
      }
    ),
    suite("setHeader")(
      test("sets a header on request") {
        val request = Request
          .get(URL.fromPath(Path.root))
          .addHeader("Accept", "text/html")
          .setHeader("Accept", "application/json")
        assertTrue(request.headers.rawGet("accept") == Maybe.present("application/json"))
      },
      test("sets a typed header on request") {
        val request = Request
          .get(URL.fromPath(Path.root))
          .setHeader(Header.Host("example.com", Maybe.present(8080)))
        assertTrue(request.header(Header.Host) == Maybe.present(Header.Host("example.com", Maybe.present(8080))))
      }
    ),
    suite("cookies")(
      test("parses cookies from Cookie header") {
        val request = Request.get(URL.fromPath(Path.root)).setHeader("Cookie", "session=abc123; theme=dark")
        assertTrue(
          request.cookies == Chunk(RequestCookie("session", "abc123"), RequestCookie("theme", "dark"))
        )
      },
      test("returns empty cookies when Cookie header is absent") {
        assertTrue(Request.get(URL.fromPath(Path.root)).cookies == Chunk.empty)
      },
      test("parses cookies from every Cookie header in order") {
        val request = Request
          .get(URL.fromPath(Path.root))
          .addHeader("cookie", "theme=dark")
          .addHeader("Cookie", "session=abc123")
          .addHeader("cookie", "lang=en")
        assertTrue(
          request.cookies == Chunk(
            RequestCookie("theme", "dark"),
            RequestCookie("session", "abc123"),
            RequestCookie("lang", "en")
          )
        )
      },
      test("addCookie appends to existing Cookie header") {
        val request = Request
          .get(URL.fromPath(Path.root))
          .addCookie(RequestCookie("session", "abc123"))
          .addCookie(RequestCookie("theme", "dark"))
        assertTrue(
          request.headers.rawGet("cookie") == Maybe.present("session=abc123; theme=dark"),
          request.cookies == Chunk(RequestCookie("session", "abc123"), RequestCookie("theme", "dark"))
        )
      },
      test("addCookie rejects a cookie that would inject another cookie or header") {
        val request = Request.get(URL.fromPath(Path.root))
        assertTrue(
          scala.util.Try(request.addCookie(RequestCookie("theme", "dark; session=forged"))).isFailure,
          scala.util.Try(request.addCookie(RequestCookie("theme", "dark\r\nx-admin: true"))).isFailure
        )
      },
      test("addCookie preserves cookies from every Cookie header") {
        val request = Request
          .get(URL.fromPath(Path.root))
          .addHeader("cookie", "theme=dark")
          .addHeader("cookie", "session=abc123")
          .addCookie(RequestCookie("lang", "en"))
        assertTrue(
          request.headers.rawGetAll("cookie").length == 1,
          request.headers.rawGet("cookie") == Maybe.present("theme=dark; session=abc123; lang=en"),
          request.cookies == Chunk(
            RequestCookie("theme", "dark"),
            RequestCookie("session", "abc123"),
            RequestCookie("lang", "en")
          )
        )
      }
    ),
    suite("toString")(
      test("redacts sensitive header values") {
        val request = Request
          .get(URL.fromPath(Path("/secret")))
          .addHeader("Authorization", "Bearer live-token-123")
          .addHeader("cookie", "session=abc123")
        val rendered = request.toString
        assertTrue(
          !rendered.contains("live-token-123"),
          !rendered.contains("abc123"),
          rendered.contains("authorization: <redacted>"),
          rendered.contains("cookie: <redacted>"),
          rendered.contains("/secret")
        )
      }
    ),
    suite("body (setter)")(
      test("replaces body") {
        val newBody = Body.fromString("new body")
        val request = Request.get(URL.fromPath(Path.root)).body(newBody)
        assertTrue(
          request.body == newBody,
          request.headers.rawGet("content-type") == Maybe.present(newBody.contentType.render)
        )
      }
    ),
    suite("url (setter)")(
      test("replaces url") {
        val newUrl  = URL.fromPath(Path("/new"))
        val request = Request.get(URL.fromPath(Path("/old"))).url(newUrl)
        assertTrue(request.url == newUrl)
      }
    ),
    suite("path (setter)")(
      test("replaces only the path") {
        val request = Request
          .get(
            URL(
              Maybe.present(Scheme.HTTPS),
              Maybe.present("example.com"),
              Maybe.present(443),
              Path("/old"),
              QueryParams("page" -> "1"),
              Maybe.present("section")
            )
          )
          .path(Path("/new"))
        assertTrue(
          request.path == Path("/new"),
          request.url.path == Path("/new"),
          request.url.scheme.contains(Scheme.HTTPS),
          request.url.host.contains("example.com"),
          request.url.port.contains(443),
          request.url.queryParams == QueryParams("page" -> "1"),
          request.url.fragment.contains("section")
        )
      }
    ),
    suite("method (setter)")(
      test("replaces method") {
        val request = Request.get(URL.fromPath(Path.root)).method(Method.POST)
        assertTrue(request.method == Method.POST)
      }
    ),
    suite("version (setter)")(
      test("replaces version") {
        val request = Request.get(URL.fromPath(Path.root)).version(Version.`HTTP/1.0`)
        assertTrue(request.version == Version.`HTTP/1.0`)
      }
    ),
    suite("updateHeaders")(
      test("transforms headers via function") {
        val request = Request
          .get(URL.fromPath(Path.root))
          .addHeader("Accept", "text/html")
          .updateHeaders(_.add("X-Custom", "value"))
        assertTrue(
          request.headers.rawGet("accept") == Maybe.present("text/html"),
          request.headers.rawGet("x-custom") == Maybe.present("value")
        )
      }
    ),
    suite("updateUrl")(
      test("transforms url via function") {
        val request = Request
          .get(URL.fromPath(Path("/api")))
          .updateUrl(_ / "users")
        assertTrue(request.url.path.segments.length == 2)
      }
    )
  )
}
