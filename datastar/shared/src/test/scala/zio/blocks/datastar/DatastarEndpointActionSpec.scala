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
import zio.blocks.schema.Schema
import zio.http.Method
import zio.test._

object DatastarEndpointActionSpec extends ZIOSpecDefault {

  private def handlerAction[P, I, E, O, A <: AuthType](endpoint: Endpoint[P, I, E, O, A]): String =
    button(dataOn.click := endpoint).render

  private def renderedErrorMessage(action: => String): Option[String] =
    try {
      action
      None
    } catch {
      case e: IllegalArgumentException => Some(e.getMessage)
    }

  def spec = suite("DatastarEndpointActionSpec")(
    suite("handler action")(
      test("a POST endpoint renders the lowercase method and the quoted path as the handler") {
        assertTrue(
          handlerAction(Endpoint(Method.POST / "chat" / "send")) ==
            "<button data-on:click=\"@post(&#x27;/chat/send&#x27;)\"></button>"
        )
      },
      test("every supported method renders its exact lowercase action") {
        val expected: List[(Method, String)] = List(
          Method.GET    -> "@get(&#x27;/chat&#x27;)",
          Method.POST   -> "@post(&#x27;/chat&#x27;)",
          Method.PUT    -> "@put(&#x27;/chat&#x27;)",
          Method.PATCH  -> "@patch(&#x27;/chat&#x27;)",
          Method.QUERY  -> "@query(&#x27;/chat&#x27;)",
          Method.DELETE -> "@delete(&#x27;/chat&#x27;)"
        )

        val rendered = expected.map { case (method, action) =>
          handlerAction(Endpoint(method / "chat")) == "<button data-on:click=\"" + action + "\"></button>"
        }

        assertTrue(rendered.forall(identity))
      },
      test("an explicitly declared QUERY endpoint renders a query action") {
        assertTrue(
          handlerAction(Endpoint(Method.QUERY / "search")) ==
            "<button data-on:click=\"@query(&#x27;/search&#x27;)\"></button>"
        )
      },
      test("a HEAD endpoint is rejected because Datastar has no head action") {
        assertTrue(
          renderedErrorMessage(handlerAction(Endpoint(Method.HEAD / "chat"))) == Some(
            "Invalid Datastar endpoint method 'HEAD'. A Datastar action supports only GET, POST, PUT, PATCH, QUERY and DELETE."
          )
        )
      },
      test("an OPTIONS endpoint is rejected because Datastar has no options action") {
        assertTrue(
          renderedErrorMessage(handlerAction(Endpoint(Method.OPTIONS / "chat"))) == Some(
            "Invalid Datastar endpoint method 'OPTIONS'. A Datastar action supports only GET, POST, PUT, PATCH, QUERY and DELETE."
          )
        )
      },
      test("a TRACE endpoint is rejected because Datastar has no trace action") {
        assertTrue(
          renderedErrorMessage(handlerAction(Endpoint(Method.TRACE / "chat"))) == Some(
            "Invalid Datastar endpoint method 'TRACE'. A Datastar action supports only GET, POST, PUT, PATCH, QUERY and DELETE."
          )
        )
      },
      test("a CONNECT endpoint is rejected because Datastar has no connect action") {
        assertTrue(
          renderedErrorMessage(handlerAction(Endpoint(Method.CONNECT / "chat"))) == Some(
            "Invalid Datastar endpoint method 'CONNECT'. A Datastar action supports only GET, POST, PUT, PATCH, QUERY and DELETE."
          )
        )
      },
      test("a route with alternative paths is rejected instead of choosing a branch") {
        assertTrue(
          renderedErrorMessage(
            handlerAction(Endpoint(Method.POST / PathCodec("users").orElse(PathCodec("members"))))
          ) == Some(
            "Invalid Datastar endpoint path '/users | /members'. A Datastar action needs one concrete path, but this route matches several."
          )
        )
      },
      test("an ANY route without a request body renders a get action") {
        assertTrue(
          handlerAction(Endpoint(Method.ANY / "chat")) ==
            "<button data-on:click=\"@get(&#x27;/chat&#x27;)\"></button>"
        )
      },
      test("an ANY route with a request body renders a query action") {
        assertTrue(
          handlerAction(Endpoint(Method.ANY / "chat").in(Schema[String])) ==
            "<button data-on:click=\"@query(&#x27;/chat&#x27;)\"></button>"
        )
      },
      test("a route that matches several methods is rejected instead of rendering an invalid action") {
        assertTrue(
          renderedErrorMessage(handlerAction(Endpoint((Method.GET #| Method.POST) / "chat"))) == Some(
            "Invalid Datastar endpoint method 'GET#|POST'. A Datastar action needs one method, but this route matches several."
          )
        )
      },
      test("a single quote in the path is escaped so the action stays a valid string literal") {
        assertTrue(
          handlerAction(Endpoint(Method.POST / "o'brien")) ==
            "<button data-on:click=\"@post(&#x27;/o\\&#x27;brien&#x27;)\"></button>"
        )
      },
      test("a backslash in the path is escaped so the action stays a valid string literal") {
        assertTrue(
          handlerAction(Endpoint(Method.POST / "notes\\draft")) ==
            "<button data-on:click=\"@post(&#x27;/notes\\\\draft&#x27;)\"></button>"
        )
      },
      test("a control character in the path is escaped as a unicode escape in the action") {
        val escapedNewline = "\\" + "u000a"

        assertTrue(
          handlerAction(Endpoint(Method.POST / "line\nbreak")) ==
            "<button data-on:click=\"@post(&#x27;/line" + escapedNewline + "break&#x27;)\"></button>"
        )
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
