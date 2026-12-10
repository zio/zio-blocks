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

package zio.http.datastar

import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, PathCodec}
import zio.http.Method

/**
 * Lets a `zio.blocks.endpoint.Endpoint` stand for the Datastar action that
 * calls it, so an endpoint is a handler in `dataOn` and the other `data*`
 * attributes without writing the URL by hand.
 *
 * The action is `@<method>('<path>')`: the method lowered to ASCII, and the
 * path template of the endpoint's route, written literally. Datastar has six
 * action verbs - `get`, `post`, `put`, `patch`, `query` and `delete` - and five
 * of them name a method of the same name. `query` has no `zio.http.Method` of
 * its own yet, so it comes only from an [[Method.ANY]] route, resolved as
 * described below. A method with no action, such as `HEAD` or `OPTIONS`, is
 * rejected. A single quote, backslash or control character in the path is
 * escaped as `\'`, `\\` and `\uXXXX`, because the action passes the path as a
 * JavaScript string literal. A path variable stays in its template form
 * (`{id}`), because a signal-driven path needs an expression the action text
 * cannot carry; write a `js"..."` expression for those.
 *
 * A route typed [[Method.ANY]] allows every method, so it is resolved to the
 * one verb its request shape allows: `query` when the endpoint declares a
 * request body, and `get` otherwise. `QUERY` is defined by
 * [[https://www.rfc-editor.org/rfc/rfc10008 RFC 10008]] as a safe method that
 * may carry a request body - Datastar documents `@query()` as working like
 * `@get()` - so it is the general-purpose verb here: it sends the body without
 * implying the mutation that `POST` would. `GET` is used only when no body is
 * sent, because a `GET` may not legally carry one. `zio.http.Method` has no
 * `QUERY` value today, so `@query` arises only from ANY; adding a `QUERY`
 * method would need one extra case in `actionMethod`. A Datastar action always
 * names exactly one verb, so a route that matches several methods as a set,
 * built with `#|`, has no single action and throws an
 * `IllegalArgumentException` instead. The same applies to a path with
 * alternatives built with `orElse`, which needs one concrete path. Give such an
 * endpoint one concrete method and one concrete path.
 *
 * An `Endpoint` is written as given, without further checks, so pass only
 * routes from your own code.
 *
 * {{{
 * // no-check: Scala 3.10 users can't summon ToDatastarExpr (a known bug)
 * import zio.blocks.html._
 * import zio.blocks.endpoint.RoutePattern._
 * import zio.http.Method
 *
 * val sendMessage = Endpoint(Method.POST / "chat" / "send")
 *
 * button(dataOn.click := sendMessage).render
 * // <button data-on:click="@post(&#x27;/chat/send&#x27;)"></button>
 * }}}
 */
private[datastar] trait DatastarEndpointInstances {

  /**
   * Renders the Datastar action that calls `endpoint`: `@post('/chat/send')`
   * for a `POST /chat/send` route.
   *
   * A [[Method.ANY]] route renders the verb its request shape allows: `query`
   * when `endpoint` declares a request body and `get` when it does not, because
   * `QUERY` is safe and may carry a body while `GET` may not legally carry one.
   * A set of methods built with `#|` is still rejected.
   *
   * @throws java.lang.IllegalArgumentException
   *   if the endpoint's route matches several methods as a set built with `#|`,
   *   uses a method other than `GET`, `POST`, `PUT`, `PATCH` or `DELETE`, or
   *   has an alternative path built with `orElse`
   */
  implicit def endpointToDatastarExpr[PathInput, Input, Err, Output, Auth <: AuthType]
    : ToDatastarExpr[Endpoint[PathInput, Input, Err, Output, Auth]] =
    new ToDatastarExpr[Endpoint[PathInput, Input, Err, Output, Auth]] {
      def toDatastarExpr(endpoint: Endpoint[PathInput, Input, Err, Output, Auth]): String = {
        val pathCodec = endpoint.route.pathCodec
        if (hasAlternative(pathCodec))
          throw new IllegalArgumentException(
            s"Invalid Datastar endpoint path '${pathCodec.render}'. A Datastar action needs one concrete path, but this route matches several."
          )
        "@" + actionMethod(endpoint.route.method, endpoint.input) + "('" + pathLiteral(pathCodec.render) + "')"
      }
    }

  /**
   * Returns the Datastar verb of a route, resolving [[Method.ANY]] from the
   * request body and rejecting the methods that have no action.
   */
  private def actionMethod[Input](method: Method, input: HttpCodec[CodecKind.Request, Input]): String =
    method match {
      case Method.GET    => "get"
      case Method.POST   => "post"
      case Method.PUT    => "put"
      case Method.PATCH  => "patch"
      case Method.DELETE => "delete"
      // `zio.http.Method` has no QUERY value yet, so `@query` is reachable only
      // through ANY. When a `Method.QUERY` is added, one line here makes it a
      // directly renderable verb: `case Method.QUERY => "query"`.
      case Method.ANY        => if (hasRequestBody(input)) "query" else "get"
      case _: Method.Methods =>
        throw new IllegalArgumentException(
          s"Invalid Datastar endpoint method '${Method.render(method)}'. A Datastar action needs one method, but this route matches several."
        )
      case other =>
        throw new IllegalArgumentException(
          s"Invalid Datastar endpoint method '${Method.render(other)}'. A Datastar action supports only GET, POST, PUT, PATCH and DELETE."
        )
    }

  /**
   * Whether `codec` declares a request body anywhere in its shape. `codec` is a
   * request codec, so any [[HttpCodec.Body]] node inside it is a request body
   * and needs no kind test.
   */
  private def hasRequestBody(codec: HttpCodec[CodecKind.Request, ?]): Boolean =
    codec match {
      case HttpCodec.Body(_, _, _, _, _, _)   => true
      case HttpCodec.Combine(left, right, _)  => hasRequestBody(left) || hasRequestBody(right)
      case HttpCodec.Fallback(left, right, _) => hasRequestBody(left) || hasRequestBody(right)
      case _                                  => false
    }

  /** Whether `path` has an `orElse` branch anywhere in its shape. */
  private def hasAlternative(path: PathCodec[?]): Boolean =
    path match {
      case PathCodec.Fallback(_, _)         => true
      case PathCodec.Concat(left, right, _) => hasAlternative(left) || hasAlternative(right)
      case PathCodec.Transform(codec, _, _) => hasAlternative(codec)
      case PathCodec.Ignored(codec)         => hasAlternative(codec)
      case _                                => false
    }

  /** Escapes `path` for the single-quoted JavaScript string of the action. */
  private def pathLiteral(path: String): String =
    path
      .replace("\\", "\\\\")
      .replace("'", "\\'")
      .flatMap(escapeControl)

  /** Writes a control character as the JavaScript `\uXXXX` escape. */
  private def escapeControl(c: Char): String =
    if (c < ' ' || c == 0x7f.toChar) "\\" + "u" + f"${c.toInt}%04x"
    else c.toString
}
