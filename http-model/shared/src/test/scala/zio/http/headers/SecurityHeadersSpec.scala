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
import Header._

object SecurityHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("SecurityHeaders")(
    suite("XFrameOptions")(
      test("parse deny") {
        assertTrue(XFrameOptions.parse("DENY") == (XFrameOptions.Deny))
      },
      test("parse sameorigin") {
        assertTrue(XFrameOptions.parse("SAMEORIGIN") == (XFrameOptions.SameOrigin))
      },
      test("parse case-insensitive") {
        assertTrue(XFrameOptions.parse("deny") == (XFrameOptions.Deny))
      },
      test("parse invalid returns Left") {
        assertTrue(XFrameOptions.parse("ALLOW-FROM").isLeft)
      },
      test("render deny") {
        assertTrue(XFrameOptions.render(XFrameOptions.Deny) == "DENY")
      },
      test("render sameorigin") {
        assertTrue(XFrameOptions.render(XFrameOptions.SameOrigin) == "SAMEORIGIN")
      },
      test("header name") {
        assertTrue(XFrameOptions.Deny.headerName == "x-frame-options")
      }
    ),
    suite("XRequestedWith")(
      test("parse and render") {
        val result = XRequestedWith.parse("XMLHttpRequest")
        assertTrue(
          result == (XRequestedWith("XMLHttpRequest")),
          result.map(_.headerName) == ("x-requested-with")
        )
      },
      test("render") {
        assertTrue(XRequestedWith.render(XRequestedWith("XMLHttpRequest")) == "XMLHttpRequest")
      }
    ),
    suite("DNT")(
      test("parse 0") {
        assertTrue(DNT.parse("0") == (DNT.TrackingAllowed))
      },
      test("parse 1") {
        assertTrue(DNT.parse("1") == (DNT.TrackingNotAllowed))
      },
      test("parse null") {
        assertTrue(DNT.parse("null") == (DNT.Unset))
      },
      test("parse invalid returns Left") {
        assertTrue(DNT.parse("2").isLeft)
      },
      test("render 0") {
        assertTrue(DNT.render(DNT.TrackingAllowed) == "0")
      },
      test("render 1") {
        assertTrue(DNT.render(DNT.TrackingNotAllowed) == "1")
      },
      test("render null") {
        assertTrue(DNT.render(DNT.Unset) == "null")
      },
      test("header name") {
        assertTrue(DNT.TrackingAllowed.headerName == "dnt")
      },
      test("NotSpecified convenience value aliases unset") {
        assertTrue(DNT.NotSpecified == DNT.Unset)
      }
    ),
    suite("UpgradeInsecureRequests")(
      test("parse 1") {
        assertTrue(UpgradeInsecureRequests.parse("1") == (UpgradeInsecureRequests(true)))
      },
      test("parse 0") {
        assertTrue(UpgradeInsecureRequests.parse("0") == (UpgradeInsecureRequests(false)))
      },
      test("parse invalid returns Left") {
        assertTrue(UpgradeInsecureRequests.parse("yes").isLeft)
      },
      test("render true") {
        assertTrue(UpgradeInsecureRequests.render(UpgradeInsecureRequests(true)) == "1")
      },
      test("render false") {
        assertTrue(UpgradeInsecureRequests.render(UpgradeInsecureRequests(false)) == "0")
      },
      test("header name") {
        assertTrue(UpgradeInsecureRequests(true).headerName == "upgrade-insecure-requests")
      }
    ),
    suite("ClearSiteData")(
      test("parse quoted directives") {
        val result = ClearSiteData.parse(""""cache", "cookies"""")
        assertTrue(result == (ClearSiteData(Chunk("cache", "cookies"))))
      },
      test("parse single directive") {
        val result = ClearSiteData.parse(""""*"""")
        assertTrue(result == (ClearSiteData(Chunk("*"))))
      },
      test("parse empty returns Left") {
        assertTrue(ClearSiteData.parse("").isLeft)
      },
      test("render") {
        val h = ClearSiteData(Chunk("cache", "cookies"))
        assertTrue(ClearSiteData.render(h) == """"cache", "cookies"""")
      },
      test("header name") {
        assertTrue(ClearSiteData(Chunk("cache")).headerName == "clear-site-data")
      },
      test("a lone double quote returns ParseError instead of throwing") {
        val attempt = scala.util.Try(ClearSiteData.parse("\""))
        assertTrue(attempt.isSuccess, attempt.get.isInstanceOf[ParseError])
      },
      test("unquotes quoted directives and escapes them on render") {
        val value = ClearSiteData(Chunk("""a"b\c"""))
        assertTrue(
          ClearSiteData.parse(value.renderedValue) == value,
          ClearSiteData.parse(""""cache", "cookies"""") == ClearSiteData(Chunk("cache", "cookies")),
          ClearSiteData.parse("""cache, "cookies"""") == ClearSiteData(Chunk("cache", "cookies")),
          ClearSiteData.parse("\"cache").isLeft
        )
      }
    )
  )
}
