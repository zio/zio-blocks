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

package zio.blocks.endpoint

import scala.language.implicitConversions
import scala.util.Try

import zio.blocks.chunk.Chunk
import zio.blocks.endpoint.RoutePattern._
import zio.blocks.schema.Schema
import zio.http.{Method, Path}
import zio.test._

object EndpointSecurityAndRoutingSpec extends ZIOSpecDefault {

  private def headerSchemaOf[K <: CodecKind, A](codec: HttpCodec[K, A]): Schema[A] =
    codec.asInstanceOf[HttpCodec.Header[K, A]].schema

  def spec: Spec[Any, Nothing] = suite("EndpointSecurityAndRoutingSpec")(
    suite("root routes")(
      test("an empty path codec has one empty alternative") {
        val codec = PathCodec.empty
        assertTrue(
          codec.alternatives.length == 1,
          codec.alternatives.head.render == "/"
        )
      },
      test("a route pattern for the root is stored and matches / through the route tree") {
        val route = RoutePattern(Method.GET)
        val tree  = RouteTree.empty[String].add(route, "root")
        assertTrue(
          route.alternatives.map(_.render) == List("GET /"),
          tree.get(Method.GET, Path("/")).contains("root"),
          tree.get(Method.GET, Path("")).contains("root"),
          tree.get(Method.HEAD, Path("/")).contains("root"),
          tree.get(Method.POST, Path("/")).isEmpty,
          tree.get(Method.GET, Path("/anything")).isEmpty
        )
      },
      test("an empty branch in orElse matches and is stored beside a literal branch") {
        val codec = PathCodec.empty.orElse(PathCodec.literal("health"))
        val tree  = RouteTree.empty[String].add(RoutePattern(Method.GET, codec), "ok")
        assertTrue(
          codec.alternatives.map(_.render).sorted == List("/", "/health"),
          codec.decode(Path("/")) == Right(()),
          codec.matches(Path("/")),
          tree.get(Method.GET, Path("/")).contains("ok"),
          tree.get(Method.GET, Path("/health")).contains("ok")
        )
      }
    ),
    suite("route matching priority and backtracking")(
      test("a literal branch that dead-ends deeper backtracks to a dynamic branch") {
        val tree = RouteTree
          .empty[String]
          .add(Method.GET / "users" / "me" / "settings", "literal-settings")
          .add(Method.GET / "users" / PathCodec.string("name") / "profile", "profile")
        assertTrue(
          tree.get(Method.GET, Path("/users/me/settings")).contains("literal-settings"),
          tree.get(Method.GET, Path("/users/me/profile")).contains("profile"),
          tree.get(Method.GET, Path("/users/other/profile")).contains("profile"),
          tree.get(Method.GET, Path("/users/other/settings")).isEmpty
        )
      },
      test("a string capture wins over a trailing catch-all, which catches deeper paths") {
        val tree = RouteTree
          .empty[String]
          .add(Method.GET / "assets" / PathCodec.string("name"), "asset")
          .add(Method.GET / "assets" / PathCodec.trailing, "assets-tail")
        assertTrue(
          tree.get(Method.GET, Path("/assets/logo.png")).contains("asset"),
          tree.get(Method.GET, Path("/assets/css/site.css")).contains("assets-tail"),
          tree.get(Method.GET, Path("/assets")).contains("assets-tail")
        )
      },
      test("an explicit HEAD route wins over GET, and HEAD falls back to GET when its own path misses") {
        val tree = RouteTree
          .empty[String]
          .add(Method.GET / "health", "get-health")
          .add(Method.HEAD / "health", "head-health")
          .add(Method.GET / "only-get", "get-only")
          .add(Method.HEAD / "head-other", "head-other")
        assertTrue(
          tree.get(Method.HEAD, Path("/health")).contains("head-health"),
          tree.get(Method.HEAD, Path("/only-get")).contains("get-only"),
          tree.get(Method.HEAD, Path("/head-other")).contains("head-other")
        )
      }
    ),
    suite("captured string formatting")(
      test("slash and traversal text stays one encoded segment") {
        val codec   = PathCodec.literal("files") / PathCodec.string("name")
        val path    = codec.format("../../etc/passwd").toOption.get
        val encoded = path.encode
        assertTrue(
          path.segments == Chunk("files", "../../etc/passwd"),
          encoded == "/files/..%2F..%2Fetc%2Fpasswd",
          codec.decode(Path.fromEncoded(encoded)) == Right("../../etc/passwd")
        )
      },
      test("spaces, percent, NUL, unicode, query delimiters and backslash round-trip in one segment") {
        val codec  = PathCodec.string("value")
        val values = List("a b", "a%2Fb", "a\u0000b", "caf\u00e9", "a?b#c", "a\\b")
        val checks = values.map { value =>
          val path = codec.format(value).toOption.get
          path.segments == Chunk(value) && codec.decode(Path.fromEncoded(path.encode)) == Right(value)
        }
        assertTrue(checks.forall(identity))
      }
    ),
    suite("path encoding and adversarial input")(
      test("an encoded slash stays inside one segment and is not split") {
        val path  = Path.fromEncoded("/files/a%2Fb")
        val codec = PathCodec.literal("files") / PathCodec.string("name")
        assertTrue(path.segments == Chunk("files", "a/b"), codec.decode(path) == Right("a/b"))
      },
      test("percent-encoded dot segments stay segments and are not normalized") {
        val path     = Path.fromEncoded("/files/%2e%2e/%2e%2e/secret")
        val trailing = PathCodec.literal("files") / PathCodec.trailing
        assertTrue(
          path.segments == Chunk("files", "..", "..", "secret"),
          (PathCodec.literal("files") / PathCodec.string("name")).decode(path).isLeft,
          trailing.decode(path).map(_.render) == Right("/../../secret")
        )
      },
      test("encoded trailing controls and delimiters do not match a literal route") {
        val route    = RoutePattern(Method.GET, PathCodec.literal("admin"))
        val attempts = List("/admin%0A", "/admin%0D", "/admin%00", "/admin%2F", "/admin%5C", "/admin%20", "/admin%2e")
        assertTrue(attempts.forall(s => route.decode(Method.GET, Path.fromEncoded(s)).isLeft))
      },
      test("huge numeric segments fail cleanly and huge string segments decode without overflow") {
        val hugeDigits  = "9" * 8000
        val intCodec    = PathCodec.int("id")
        val longCodec   = PathCodec.long("id")
        val stringCodec = PathCodec.string("s")
        val hugeString  = "a" * 8000
        assertTrue(
          intCodec.decode(Path("/" + hugeDigits)).isLeft,
          longCodec.decode(Path("/" + hugeDigits)).isLeft,
          stringCodec.decode(Path("/" + hugeString)) == Right(hugeString)
        )
      },
      test("a long flat path routes to a trailing catch-all without recursion") {
        val segments = Chunk.fromIterable(List.fill(2000)("x"))
        val path     = Path(segments, hasLeadingSlash = true, trailingSlash = false)
        val tree     = RouteTree.empty[String].add(RoutePattern(Method.GET, PathCodec.trailing), "tail")
        assertTrue(tree.get(Method.GET, path).contains("tail"))
      }
    ),
    suite("authorization header error handling")(
      test("a malformed bearer header does not echo the candidate secret in the error") {
        val secret = "Bearer-super-secret-token"
        val result = headerSchemaOf(HttpCodec.bearerAuth).fromDynamicValue(Schema.string.toDynamicValue(secret))
        assertTrue(
          result.isLeft,
          result.swap.exists(_.message.contains("Invalid Bearer authorization header")),
          !result.swap.exists(_.message.contains(secret))
        )
      },
      test("a malformed digest header returns a typed SchemaError instead of throwing") {
        val malformed = "Digest nonce=\""
        val result    = Try(headerSchemaOf(HttpCodec.digestAuth).fromDynamicValue(Schema.string.toDynamicValue(malformed)))
        assertTrue(
          result.isSuccess,
          result.toOption.exists(_.isLeft),
          result.toOption.flatMap(_.swap.toOption).exists(_.message.contains("Invalid Digest authorization header"))
        )
      },
      test("generic authorization and proxy-authorization headers redact malformed values") {
        val secret     = "Token-no-space-secret"
        val authResult = headerSchemaOf(HttpCodec.authorization)
          .fromDynamicValue(Schema.string.toDynamicValue(secret))
        val proxyResult = headerSchemaOf(HttpCodec.proxyAuthorization)
          .fromDynamicValue(Schema.string.toDynamicValue(secret))
        assertTrue(
          authResult.isLeft,
          !authResult.swap.exists(_.message.contains(secret)),
          proxyResult.isLeft,
          !proxyResult.swap.exists(_.message.contains(secret))
        )
      },
      test("a malformed basic header reports an error without echoing the header value") {
        val secret    = "Basic-no-space-secret"
        val encoded   = "@@@not-base64@@@"
        val malformed =
          headerSchemaOf(HttpCodec.basicAuth).fromDynamicValue(Schema.string.toDynamicValue(secret))
        val invalidBase64 =
          headerSchemaOf(HttpCodec.basicAuth).fromDynamicValue(Schema.string.toDynamicValue(s"Basic $encoded"))
        assertTrue(
          malformed.isLeft,
          malformed.swap.exists(_.message.contains("Invalid Basic authorization header")),
          !malformed.swap.exists(_.message.contains(secret)),
          invalidBase64.isLeft,
          !invalidBase64.swap.exists(_.message.contains(encoded))
        )
      },
      test("a valid quoted digest header still decodes") {
        val result = headerSchemaOf(HttpCodec.digestAuth).fromDynamicValue(
          Schema.string.toDynamicValue("Digest username=\"bob\", realm=\"api\", nonce=\"abc\"")
        )
        assertTrue(result.exists(_.params.get("username").contains("bob")))
      }
    )
  )
}
