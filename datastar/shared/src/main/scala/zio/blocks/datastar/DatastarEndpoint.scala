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

import zio.blocks.endpoint.{AuthType, Endpoint}
import zio.http.Method

/**
 * Lets a `zio.blocks.endpoint.Endpoint` stand for the Datastar action that
 * calls it, so an endpoint is a handler in `dataOn` and the other `data*`
 * attributes without writing the URL by hand.
 *
 * The action is `@<method>('<path>')`: the method lowered to ASCII, and the
 * path template of the endpoint's route, written literally. A single quote or
 * backslash in the path is escaped as `\'` and `\\`, because the action passes
 * the path as a JavaScript string literal. A path variable stays in its
 * template form (`{id}`), because a signal-driven path needs an expression the
 * action text cannot carry; write a `js"..."` expression for those.
 *
 * A route that matches more than one method, such as [[Method.ANY]] or a set
 * built with `#|`, has no single action: rendering it throws an
 * `IllegalArgumentException` instead of guessing a method. Give the endpoint
 * one concrete method.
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
   * @throws java.lang.IllegalArgumentException
   *   if the endpoint's route matches more than one method, such as
   *   `Method.ANY` or a set built with `#|`
   */
  implicit def endpointToDatastarExpr[PathInput, Input, Err, Output, Auth <: AuthType]
    : ToDatastarExpr[Endpoint[PathInput, Input, Err, Output, Auth]] =
    new ToDatastarExpr[Endpoint[PathInput, Input, Err, Output, Auth]] {
      def toDatastarExpr(endpoint: Endpoint[PathInput, Input, Err, Output, Auth]): String =
        "@" + actionMethod(endpoint.route.method) + "('" + pathLiteral(endpoint.route.pathCodec.render) + "')"
    }

  /** Returns the method name of a single-method route, rejecting the others. */
  private def actionMethod(method: Method): String =
    method match {
      case Method.ANY =>
        throw new IllegalArgumentException(
          "Invalid Datastar endpoint method 'ANY'. A Datastar action needs one method, but this route matches every method."
        )
      case _: Method.Methods =>
        throw new IllegalArgumentException(
          s"Invalid Datastar endpoint method '${Method.render(method)}'. A Datastar action needs one method, but this route matches several."
        )
      case _ => method.name.toLowerCase(java.util.Locale.ROOT)
    }

  /** Escapes `path` for the single-quoted JavaScript string of the action. */
  private def pathLiteral(path: String): String =
    path.replace("\\", "\\\\").replace("'", "\\'")
}
