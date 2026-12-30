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
import Header._

object AuthHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("AuthHeaders")(
    suite("Authorization")(
      test("parse Basic") {
        val encoded = java.util.Base64.getEncoder.encodeToString("user:pass".getBytes("UTF-8"))
        val result  = Authorization.parse(s"Basic $encoded")
        assertTrue(
          result == (Authorization.Basic("user", "pass")),
          result.map(_.headerName) == ("authorization")
        )
      },
      test("parse Basic with colon in password") {
        val encoded = java.util.Base64.getEncoder.encodeToString("user:p:a:ss".getBytes("UTF-8"))
        val result  = Authorization.parse(s"Basic $encoded")
        assertTrue(result == (Authorization.Basic("user", "p:a:ss")))
      },
      test("parse Bearer") {
        val result = Authorization.parse("Bearer mytoken123")
        assertTrue(result == (Authorization.Bearer("mytoken123")))
      },
      test("parse Digest") {
        val result = Authorization.parse("""Digest username="alice", realm="example"""")
        assertTrue(
          result.isRight,
          result.map(_.asInstanceOf[Authorization.Digest].params("username")) == ("alice"),
          result.map(_.asInstanceOf[Authorization.Digest].params("realm")) == ("example")
        )
      },
      test("parse unknown scheme as Unparsed") {
        val result = Authorization.parse("CustomScheme params123")
        assertTrue(result == (Authorization.Unparsed("CustomScheme", "params123")))
      },
      test("parse empty returns Left") {
        assertTrue(Authorization.parse("").isLeft)
      },
      test("parse no space returns Left") {
        assertTrue(Authorization.parse("Bearer").isLeft)
      },
      test("parse invalid base64 returns Left") {
        assertTrue(Authorization.parse("Basic !!invalid!!").isLeft)
      },
      test("parse basic without colon returns Left") {
        val encoded = java.util.Base64.getEncoder.encodeToString("nocolon".getBytes("UTF-8"))
        assertTrue(Authorization.parse(s"Basic $encoded").isLeft)
      },
      test("render Basic") {
        val h        = Authorization.Basic("user", "pass")
        val rendered = Authorization.render(h)
        val encoded  = java.util.Base64.getEncoder.encodeToString("user:pass".getBytes("UTF-8"))
        assertTrue(rendered == s"Basic $encoded")
      },
      test("render Bearer") {
        assertTrue(Authorization.render(Authorization.Bearer("tok")) == "Bearer tok")
      },
      test("render Digest") {
        val h = Authorization.Digest(Map("username" -> "alice"))
        assertTrue(Authorization.render(h).startsWith("Digest "))
      },
      test("render Unparsed") {
        assertTrue(Authorization.render(Authorization.Unparsed("Custom", "data")) == "Custom data")
      },
      test("round-trip Basic") {
        val original = Authorization.Basic("admin", "secret")
        val rendered = Authorization.render(original)
        assertTrue(Authorization.parse(rendered) == (original))
      },
      test("round-trip Bearer") {
        val original = Authorization.Bearer("abc123")
        val rendered = Authorization.render(original)
        assertTrue(Authorization.parse(rendered) == (original))
      },
      test("toString masks credentials") {
        val basic    = Authorization.Basic("ada", "s3cret").toString
        val bearer   = Authorization.Bearer("live-token").toString
        val digest   = Authorization.Digest(Map("username" -> "ada", "response" -> "abcdef")).toString
        val unparsed = Authorization.Unparsed("Custom", "secret-params").toString
        assertTrue(
          basic == "Basic(ada,<redacted>)",
          !basic.contains("s3cret"),
          !bearer.contains("live-token"),
          bearer.contains("<redacted>"),
          !digest.contains("abcdef"),
          digest.contains("<redacted>"),
          !unparsed.contains("secret-params"),
          unparsed.contains("<redacted>")
        )
      }
    ),
    suite("ProxyAuthorization")(
      test("parse Basic") {
        val encoded = java.util.Base64.getEncoder.encodeToString("user:pass".getBytes("UTF-8"))
        val result  = ProxyAuthorization.parse(s"Basic $encoded")
        assertTrue(
          result == (ProxyAuthorization.Basic("user", "pass")),
          result.map(_.headerName) == ("proxy-authorization")
        )
      },
      test("parse Bearer") {
        val result = ProxyAuthorization.parse("Bearer proxytoken")
        assertTrue(result == (ProxyAuthorization.Bearer("proxytoken")))
      },
      test("parse empty returns Left") {
        assertTrue(ProxyAuthorization.parse("").isLeft)
      },
      test("render Basic") {
        val h        = ProxyAuthorization.Basic("user", "pass")
        val rendered = ProxyAuthorization.render(h)
        val encoded  = java.util.Base64.getEncoder.encodeToString("user:pass".getBytes("UTF-8"))
        assertTrue(rendered == s"Basic $encoded")
      },
      test("round-trip Bearer") {
        val original = ProxyAuthorization.Bearer("xyz")
        val rendered = ProxyAuthorization.render(original)
        assertTrue(ProxyAuthorization.parse(rendered) == (original))
      },
      test("toString masks credentials") {
        val basic    = ProxyAuthorization.Basic("ada", "s3cret").toString
        val bearer   = ProxyAuthorization.Bearer("live-token").toString
        val digest   = ProxyAuthorization.Digest(Map("username" -> "ada", "response" -> "abcdef")).toString
        val unparsed = ProxyAuthorization.Unparsed("Custom", "secret-params").toString
        assertTrue(
          basic == "Basic(ada,<redacted>)",
          !basic.contains("s3cret"),
          !bearer.contains("live-token"),
          bearer.contains("<redacted>"),
          !digest.contains("abcdef"),
          digest.contains("<redacted>"),
          !unparsed.contains("secret-params"),
          unparsed.contains("<redacted>")
        )
      },
      test("parse Digest") {
        val result = ProxyAuthorization.parse("""Digest username="bob", realm="proxy"""")
        assertTrue(
          result.isRight,
          result.map(_.asInstanceOf[ProxyAuthorization.Digest].params("username")) == ("bob")
        )
      },
      test("parse unknown scheme as Unparsed") {
        val result = ProxyAuthorization.parse("Custom data123")
        assertTrue(result == (ProxyAuthorization.Unparsed("Custom", "data123")))
      },
      test("parse no space returns Left") {
        assertTrue(ProxyAuthorization.parse("Bearer").isLeft)
      },
      test("parse invalid base64 returns Left") {
        assertTrue(ProxyAuthorization.parse("Basic !!invalid!!").isLeft)
      },
      test("parse basic without colon returns Left") {
        val encoded = java.util.Base64.getEncoder.encodeToString("nocolon".getBytes("UTF-8"))
        assertTrue(ProxyAuthorization.parse(s"Basic $encoded").isLeft)
      },
      test("render Bearer") {
        assertTrue(ProxyAuthorization.render(ProxyAuthorization.Bearer("tok")) == "Bearer tok")
      },
      test("render Digest") {
        val h = ProxyAuthorization.Digest(Map("username" -> "alice"))
        assertTrue(ProxyAuthorization.render(h).startsWith("Digest "))
      },
      test("render Unparsed") {
        assertTrue(ProxyAuthorization.render(ProxyAuthorization.Unparsed("Scheme", "val")) == "Scheme val")
      }
    ),
    suite("WWWAuthenticate")(
      test("parse scheme only") {
        val result = WWWAuthenticate.parse("Bearer")
        assertTrue(result == (WWWAuthenticate("Bearer", Map.empty)))
      },
      test("parse scheme with params") {
        val result = WWWAuthenticate.parse("""Bearer realm="example"""")
        assertTrue(
          result == (WWWAuthenticate("Bearer", Map("realm" -> "example"))),
          result.map(_.headerName) == ("www-authenticate")
        )
      },
      test("parse empty returns Left") {
        assertTrue(WWWAuthenticate.parse("").isLeft)
      },
      test("render scheme only") {
        assertTrue(WWWAuthenticate.render(WWWAuthenticate("Basic", Map.empty)) == "Basic")
      },
      test("render scheme with params") {
        val h = WWWAuthenticate("Bearer", Map("realm" -> "example"))
        assertTrue(WWWAuthenticate.render(h).startsWith("Bearer "))
      },
      test("round-trip scheme only") {
        val original = WWWAuthenticate("Negotiate", Map.empty)
        val rendered = WWWAuthenticate.render(original)
        assertTrue(WWWAuthenticate.parse(rendered) == (original))
      },
      test("round-trip scheme with params") {
        val original = WWWAuthenticate("Bearer", Map("realm" -> "test"))
        val rendered = WWWAuthenticate.render(original)
        assertTrue(WWWAuthenticate.parse(rendered) == (original))
      }
    ),
    suite("ProxyAuthenticate")(
      test("parse scheme only") {
        val result = ProxyAuthenticate.parse("Basic")
        assertTrue(
          result == (ProxyAuthenticate("Basic", Map.empty)),
          result.map(_.headerName) == ("proxy-authenticate")
        )
      },
      test("parse scheme with params") {
        val result = ProxyAuthenticate.parse("""Basic realm="proxy"""")
        assertTrue(result == (ProxyAuthenticate("Basic", Map("realm" -> "proxy"))))
      },
      test("parse empty returns Left") {
        assertTrue(ProxyAuthenticate.parse("").isLeft)
      },
      test("render scheme only") {
        assertTrue(ProxyAuthenticate.render(ProxyAuthenticate("Basic", Map.empty)) == "Basic")
      },
      test("render scheme with params") {
        val h = ProxyAuthenticate("Bearer", Map("realm" -> "proxy"))
        assertTrue(ProxyAuthenticate.render(h).startsWith("Bearer "))
      },
      test("round-trip with params") {
        val original = ProxyAuthenticate("Bearer", Map("realm" -> "proxy"))
        val rendered = ProxyAuthenticate.render(original)
        assertTrue(ProxyAuthenticate.parse(rendered) == (original))
      },
      test("round-trip") {
        val original = ProxyAuthenticate("Basic", Map.empty)
        val rendered = ProxyAuthenticate.render(original)
        assertTrue(ProxyAuthenticate.parse(rendered) == (original))
      }
    ),
    suite("quoted parameter strings")(
      test("parse a comma and escapes inside quoted WWW-Authenticate values") {
        val input    = "Bearer realm=\"bookstore\", error_description=\"token \\\"abc\\\", retry \\\\ later\""
        val expected = "token \"abc\", retry \\ later"
        val result   = WWWAuthenticate.parse(input)
        assertTrue(
          result == WWWAuthenticate("Bearer", Map("realm" -> "bookstore", "error_description" -> expected))
        )
      },
      test("render escapes quotes and backslashes and round-trips all four headers") {
        val params = Map("error_description" -> "token \"a\", path C:\\tmp")
        val auth   = Authorization.Digest(params)
        val proxy  = ProxyAuthorization.Digest(params)
        val www    = WWWAuthenticate("Bearer", params)
        val pa     = ProxyAuthenticate("Bearer", params)
        assertTrue(
          Authorization.parse(Authorization.render(auth)) == auth,
          ProxyAuthorization.parse(ProxyAuthorization.render(proxy)) == proxy,
          WWWAuthenticate.parse(WWWAuthenticate.render(www)) == www,
          ProxyAuthenticate.parse(ProxyAuthenticate.render(pa)) == pa,
          !WWWAuthenticate.render(www).contains("token \"a\"")
        )
      },
      test("a lone double quote returns ParseError instead of throwing") {
        val attempts = List(
          scala.util.Try(Authorization.parse("Digest nonce=\"")),
          scala.util.Try(ProxyAuthorization.parse("Digest nonce=\"")),
          scala.util.Try(WWWAuthenticate.parse("Bearer realm=\"")),
          scala.util.Try(ProxyAuthenticate.parse("Bearer realm=\""))
        )
        assertTrue(
          attempts.forall(t => t.isSuccess && t.get.isInstanceOf[ParseError])
        )
      }
    )
  )
}
