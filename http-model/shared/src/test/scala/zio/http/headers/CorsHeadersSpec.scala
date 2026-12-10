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
import zio.http.Method
import Header._

object CorsHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("CorsHeaders")(
    suite("AccessControlAllowOrigin")(
      test("parse *") {
        val result = AccessControlAllowOrigin.parse("*")
        assertTrue(
          result == (AccessControlAllowOrigin.All),
          result.map(_.headerName) == ("access-control-allow-origin")
        )
      },
      test("parse specific origin") {
        val result = AccessControlAllowOrigin.parse("https://example.com")
        assertTrue(result == (AccessControlAllowOrigin.Specific("https://example.com")))
      },
      test("parse empty returns Left") {
        assertTrue(AccessControlAllowOrigin.parse("").isLeft)
      },
      test("render *") {
        assertTrue(AccessControlAllowOrigin.render(AccessControlAllowOrigin.All) == "*")
      },
      test("render specific") {
        assertTrue(
          AccessControlAllowOrigin.render(AccessControlAllowOrigin.Specific("https://example.com")) ==
            "https://example.com"
        )
      },
      test("round-trip") {
        val original = AccessControlAllowOrigin.Specific("https://test.com")
        val rendered = AccessControlAllowOrigin.render(original)
        assertTrue(AccessControlAllowOrigin.parse(rendered) == (original))
      }
    ),
    suite("AccessControlAllowMethods")(
      test("parse single method") {
        val result = AccessControlAllowMethods.parse("GET")
        assertTrue(
          result == (AccessControlAllowMethods(Chunk(Method.GET))),
          result.map(_.headerName) == ("access-control-allow-methods")
        )
      },
      test("parse multiple methods") {
        val result = AccessControlAllowMethods.parse("GET, POST, PUT")
        assertTrue(result == (AccessControlAllowMethods(Chunk(Method.GET, Method.POST, Method.PUT))))
      },
      test("parse empty returns Left") {
        assertTrue(AccessControlAllowMethods.parse("").isLeft)
      },
      test("parse unknown method returns Left") {
        assertTrue(AccessControlAllowMethods.parse("UNKNOWN").isLeft)
      },
      test("render") {
        val h = AccessControlAllowMethods(Chunk(Method.GET, Method.POST))
        assertTrue(AccessControlAllowMethods.render(h) == "GET, POST")
      },
      test("round-trip") {
        val original = AccessControlAllowMethods(Chunk(Method.DELETE, Method.PATCH))
        val rendered = AccessControlAllowMethods.render(original)
        assertTrue(AccessControlAllowMethods.parse(rendered) == (original))
      },
      test("All convenience value covers all standard methods") {
        assertTrue(AccessControlAllowMethods.All == AccessControlAllowMethods(Method.values))
      },
      test("varargs apply builds allow-methods header") {
        assertTrue(
          AccessControlAllowMethods(Method.GET, Method.POST) ==
            AccessControlAllowMethods(Chunk(Method.GET, Method.POST))
        )
      }
    ),
    suite("AccessControlAllowHeaders")(
      test("parse single header") {
        val result = AccessControlAllowHeaders.parse("Content-Type")
        assertTrue(
          result == (AccessControlAllowHeaders(Chunk("Content-Type"))),
          result.map(_.headerName) == ("access-control-allow-headers")
        )
      },
      test("parse multiple headers") {
        val result = AccessControlAllowHeaders.parse("Content-Type, Authorization")
        assertTrue(result == (AccessControlAllowHeaders(Chunk("Content-Type", "Authorization"))))
      },
      test("parse empty returns Left") {
        assertTrue(AccessControlAllowHeaders.parse("").isLeft)
      },
      test("render") {
        val h = AccessControlAllowHeaders(Chunk("Accept", "Origin"))
        assertTrue(AccessControlAllowHeaders.render(h) == "Accept, Origin")
      },
      test("round-trip") {
        val original = AccessControlAllowHeaders(Chunk("X-Custom"))
        val rendered = AccessControlAllowHeaders.render(original)
        assertTrue(AccessControlAllowHeaders.parse(rendered) == (original))
      },
      test("All convenience value renders wildcard") {
        assertTrue(
          AccessControlAllowHeaders.All == AccessControlAllowHeaders(Chunk("*")),
          AccessControlAllowHeaders.render(AccessControlAllowHeaders.All) == "*"
        )
      },
      test("varargs apply builds allow-headers list") {
        assertTrue(
          AccessControlAllowHeaders("Accept", "Origin") ==
            AccessControlAllowHeaders(Chunk("Accept", "Origin"))
        )
      }
    ),
    suite("AccessControlAllowCredentials")(
      test("parse true") {
        val result = AccessControlAllowCredentials.parse("true")
        assertTrue(
          result == (AccessControlAllowCredentials(true)),
          result.map(_.headerName) == ("access-control-allow-credentials")
        )
      },
      test("parse false") {
        assertTrue(AccessControlAllowCredentials.parse("false") == (AccessControlAllowCredentials(false)))
      },
      test("parse invalid returns Left") {
        assertTrue(AccessControlAllowCredentials.parse("yes").isLeft)
      },
      test("render true") {
        assertTrue(AccessControlAllowCredentials.render(AccessControlAllowCredentials(true)) == "true")
      },
      test("render false") {
        assertTrue(AccessControlAllowCredentials.render(AccessControlAllowCredentials(false)) == "false")
      },
      test("round-trip") {
        val original = AccessControlAllowCredentials(true)
        val rendered = AccessControlAllowCredentials.render(original)
        assertTrue(AccessControlAllowCredentials.parse(rendered) == (original))
      },
      test("Allow and Deny convenience values map to booleans") {
        assertTrue(
          AccessControlAllowCredentials.Allow == AccessControlAllowCredentials(true),
          AccessControlAllowCredentials.Deny == AccessControlAllowCredentials(false),
          AccessControlAllowCredentials.DoNotAllow == AccessControlAllowCredentials.Deny
        )
      }
    ),
    suite("AccessControlExposeHeaders")(
      test("parse single") {
        val result = AccessControlExposeHeaders.parse("X-Custom")
        assertTrue(
          result == (AccessControlExposeHeaders(Chunk("X-Custom"))),
          result.map(_.headerName) == ("access-control-expose-headers")
        )
      },
      test("parse multiple") {
        val result = AccessControlExposeHeaders.parse("X-A, X-B")
        assertTrue(result == (AccessControlExposeHeaders(Chunk("X-A", "X-B"))))
      },
      test("parse empty returns Left") {
        assertTrue(AccessControlExposeHeaders.parse("").isLeft)
      },
      test("render") {
        val h = AccessControlExposeHeaders(Chunk("X-A", "X-B"))
        assertTrue(AccessControlExposeHeaders.render(h) == "X-A, X-B")
      },
      test("round-trip") {
        val original = AccessControlExposeHeaders(Chunk("Content-Length"))
        val rendered = AccessControlExposeHeaders.render(original)
        assertTrue(AccessControlExposeHeaders.parse(rendered) == (original))
      },
      test("All convenience value renders wildcard") {
        assertTrue(
          AccessControlExposeHeaders.All == AccessControlExposeHeaders(Chunk("*")),
          AccessControlExposeHeaders.render(AccessControlExposeHeaders.All) == "*"
        )
      },
      test("varargs apply builds expose-headers list") {
        assertTrue(
          AccessControlExposeHeaders("X-A", "X-B") == AccessControlExposeHeaders(Chunk("X-A", "X-B"))
        )
      }
    ),
    suite("AccessControlMaxAge")(
      test("parse valid") {
        val result = AccessControlMaxAge.parse("3600")
        assertTrue(
          result == (AccessControlMaxAge(3600L)),
          result.map(_.headerName) == ("access-control-max-age")
        )
      },
      test("parse zero") {
        assertTrue(AccessControlMaxAge.parse("0") == (AccessControlMaxAge(0L)))
      },
      test("parse negative returns Left") {
        assertTrue(AccessControlMaxAge.parse("-1").isLeft)
      },
      test("parse non-numeric returns Left") {
        assertTrue(AccessControlMaxAge.parse("abc").isLeft)
      },
      test("render") {
        assertTrue(AccessControlMaxAge.render(AccessControlMaxAge(7200L)) == "7200")
      },
      test("round-trip") {
        val original = AccessControlMaxAge(600L)
        val rendered = AccessControlMaxAge.render(original)
        assertTrue(AccessControlMaxAge.parse(rendered) == (original))
      }
    ),
    suite("AccessControlRequestHeaders")(
      test("parse single") {
        val result = AccessControlRequestHeaders.parse("Content-Type")
        assertTrue(
          result == (AccessControlRequestHeaders(Chunk("Content-Type"))),
          result.map(_.headerName) == ("access-control-request-headers")
        )
      },
      test("parse multiple") {
        val result = AccessControlRequestHeaders.parse("Content-Type, Authorization")
        assertTrue(result == (AccessControlRequestHeaders(Chunk("Content-Type", "Authorization"))))
      },
      test("parse empty returns Left") {
        assertTrue(AccessControlRequestHeaders.parse("").isLeft)
      },
      test("render") {
        val h = AccessControlRequestHeaders(Chunk("Accept"))
        assertTrue(AccessControlRequestHeaders.render(h) == "Accept")
      },
      test("round-trip") {
        val original = AccessControlRequestHeaders(Chunk("X-Request-Id"))
        val rendered = AccessControlRequestHeaders.render(original)
        assertTrue(AccessControlRequestHeaders.parse(rendered) == (original))
      },
      test("varargs apply builds request-headers list") {
        assertTrue(
          AccessControlRequestHeaders("Accept", "Authorization") ==
            AccessControlRequestHeaders(Chunk("Accept", "Authorization"))
        )
      }
    ),
    suite("AccessControlRequestMethod")(
      test("parse GET") {
        val result = AccessControlRequestMethod.parse("GET")
        assertTrue(
          result == (AccessControlRequestMethod(Method.GET)),
          result.map(_.headerName) == ("access-control-request-method")
        )
      },
      test("parse POST") {
        assertTrue(AccessControlRequestMethod.parse("POST") == (AccessControlRequestMethod(Method.POST)))
      },
      test("parse QUERY") {
        assertTrue(AccessControlRequestMethod.parse("QUERY") == (AccessControlRequestMethod(Method.QUERY)))
      },
      test("parse unknown returns Left") {
        assertTrue(AccessControlRequestMethod.parse("UNKNOWN").isLeft)
      },
      test("render") {
        assertTrue(AccessControlRequestMethod.render(AccessControlRequestMethod(Method.DELETE)) == "DELETE")
      },
      test("round-trip") {
        val original = AccessControlRequestMethod(Method.PUT)
        val rendered = AccessControlRequestMethod.render(original)
        assertTrue(AccessControlRequestMethod.parse(rendered) == (original))
      }
    )
  )
}
