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

import zio.blocks.endpoint.{AuthType, Endpoint, PathCodec, RoutePattern}
import zio.blocks.endpoint.RoutePattern._
import zio.blocks.html._
import zio.http.Method
import zio.test._

object DatastarEndpointActionSpec extends ZIOSpecDefault {

  private def handlerAction[P, I, E, O, A <: AuthType](endpoint: Endpoint[P, I, E, O, A]): String =
    button(dataOn.click := endpoint).render

  def spec = suite("DatastarEndpointActionSpec")(
    suite("handler action")(
      test("a POST endpoint renders the lowercase method and the quoted path as the handler") {
        assertTrue(
          handlerAction(Endpoint(Method.POST / "chat" / "send")) ==
            "<button data-on:click=\"@post(&#x27;/chat/send&#x27;)\"></button>"
        )
      },
      test("every standard method renders its own lowercase name before the path") {
        val methods = List(
          Method.GET,
          Method.POST,
          Method.PUT,
          Method.DELETE,
          Method.PATCH,
          Method.HEAD,
          Method.OPTIONS,
          Method.TRACE
        )

        val rendered = methods.map { method =>
          val action = "@" + method.name.toLowerCase(java.util.Locale.ROOT) + "(&#x27;/chat&#x27;)"
          handlerAction(Endpoint(method / "chat")) == "<button data-on:click=\"" + action + "\"></button>"
        }

        assertTrue(rendered.forall(identity))
      },
      test("a route with a path variable renders the template literally instead of a value") {
        assertTrue(
          handlerAction(Endpoint(Method.GET / "notes" / PathCodec.int("id"))) ==
            "<button data-on:click=\"@get(&#x27;/notes/{id}&#x27;)\"></button>"
        )
      },
      test("an endpoint with an empty path renders the root path") {
        assertTrue(
          handlerAction(Endpoint(RoutePattern(Method.POST))) ==
            "<button data-on:click=\"@post(&#x27;/&#x27;)\"></button>"
        )
      }
    ),
    suite("existing expressions")(
      test("a js expression for the same route keeps rendering as written") {
        assertTrue(
          button(dataOn.click := js"@post('/chat/send')").render ==
            "<button data-on:click=\"@post(&#x27;/chat/send&#x27;)\"></button>"
        )
      }
    )
  )
}
