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

object WebSocketHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("WebSocketHeaders")(
    suite("SecWebSocketAccept")(
      test("parse and render") {
        val result = SecWebSocketAccept.parse("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
        assertTrue(
          result == (SecWebSocketAccept("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")),
          result.map(_.headerName) == ("sec-websocket-accept")
        )
      },
      test("render") {
        assertTrue(SecWebSocketAccept.render(SecWebSocketAccept("abc=")) == "abc=")
      }
    ),
    suite("SecWebSocketExtensions")(
      test("parse and render") {
        val result = SecWebSocketExtensions.parse("permessage-deflate")
        assertTrue(
          result == (SecWebSocketExtensions("permessage-deflate")),
          result.map(_.headerName) == ("sec-websocket-extensions")
        )
      },
      test("render") {
        assertTrue(SecWebSocketExtensions.render(SecWebSocketExtensions("permessage-deflate")) == "permessage-deflate")
      }
    ),
    suite("SecWebSocketKey")(
      test("parse and render") {
        val result = SecWebSocketKey.parse("dGhlIHNhbXBsZSBub25jZQ==")
        assertTrue(
          result == (SecWebSocketKey("dGhlIHNhbXBsZSBub25jZQ==")),
          result.map(_.headerName) == ("sec-websocket-key")
        )
      },
      test("render") {
        assertTrue(SecWebSocketKey.render(SecWebSocketKey("key123")) == "key123")
      }
    ),
    suite("SecWebSocketLocation")(
      test("parse and render") {
        val result = SecWebSocketLocation.parse("ws://example.com/chat")
        assertTrue(
          result == (SecWebSocketLocation("ws://example.com/chat")),
          result.map(_.headerName) == ("sec-websocket-location")
        )
      },
      test("render") {
        assertTrue(SecWebSocketLocation.render(SecWebSocketLocation("ws://test")) == "ws://test")
      }
    ),
    suite("SecWebSocketOrigin")(
      test("parse and render") {
        val result = SecWebSocketOrigin.parse("http://example.com")
        assertTrue(
          result == (SecWebSocketOrigin("http://example.com")),
          result.map(_.headerName) == ("sec-websocket-origin")
        )
      },
      test("render") {
        assertTrue(SecWebSocketOrigin.render(SecWebSocketOrigin("http://test")) == "http://test")
      }
    ),
    suite("SecWebSocketProtocol")(
      test("parse single") {
        assertTrue(SecWebSocketProtocol.parse("chat") == (SecWebSocketProtocol(Chunk("chat"))))
      },
      test("parse comma-separated") {
        val result = SecWebSocketProtocol.parse("chat, superchat")
        assertTrue(result == (SecWebSocketProtocol(Chunk("chat", "superchat"))))
      },
      test("parse empty returns Left") {
        assertTrue(SecWebSocketProtocol.parse("").isLeft)
      },
      test("render") {
        val h = SecWebSocketProtocol(Chunk("chat", "superchat"))
        assertTrue(SecWebSocketProtocol.render(h) == "chat, superchat")
      },
      test("header name") {
        assertTrue(SecWebSocketProtocol(Chunk("chat")).headerName == "sec-websocket-protocol")
      },
      test("varargs apply builds websocket protocol list") {
        assertTrue(
          SecWebSocketProtocol("chat", "superchat") == SecWebSocketProtocol(Chunk("chat", "superchat"))
        )
      }
    ),
    suite("SecWebSocketVersion")(
      test("parse and render") {
        val result = SecWebSocketVersion.parse("13")
        assertTrue(
          result == (SecWebSocketVersion("13")),
          result.map(_.headerName) == ("sec-websocket-version")
        )
      },
      test("render") {
        assertTrue(SecWebSocketVersion.render(SecWebSocketVersion("13")) == "13")
      }
    )
  )
}
