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

object ConnectionHeadersSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("ConnectionHeaders")(
    suite("Connection")(
      test("parse close") {
        assertTrue(Connection.parse("close") == (Connection.Close))
      },
      test("parse keep-alive") {
        assertTrue(Connection.parse("keep-alive") == (Connection.KeepAlive))
      },
      test("parse case-insensitive") {
        assertTrue(Connection.parse("Close") == (Connection.Close))
      },
      test("parse other") {
        assertTrue(Connection.parse("upgrade") == (Connection.Other("upgrade")))
      },
      test("render close") {
        assertTrue(Connection.render(Connection.Close) == "close")
      },
      test("render keep-alive") {
        assertTrue(Connection.render(Connection.KeepAlive) == "keep-alive")
      },
      test("header name") {
        assertTrue(Connection.Close.headerName == "connection")
      },
      test("render other") {
        assertTrue(Connection.render(Connection.Other("upgrade")) == "upgrade")
      }
    ),
    suite("Upgrade")(
      test("parse and render") {
        val result = Upgrade.parse("websocket")
        assertTrue(
          result == (Upgrade("websocket")),
          result.map(_.headerName) == ("upgrade")
        )
      },
      test("render") {
        assertTrue(Upgrade.render(Upgrade("websocket")) == "websocket")
      }
    ),
    suite("Te")(
      test("parse and render") {
        val result = Te.parse("trailers")
        assertTrue(
          result == (Te("trailers")),
          result.map(_.headerName) == ("te")
        )
      },
      test("render") {
        assertTrue(Te.render(Te("trailers")) == "trailers")
      }
    ),
    suite("Trailer")(
      test("parse single") {
        assertTrue(Trailer.parse("Expires") == (Trailer(Chunk("Expires"))))
      },
      test("parse comma-separated") {
        val result = Trailer.parse("Expires, Cache-Control")
        assertTrue(result == (Trailer(Chunk("Expires", "Cache-Control"))))
      },
      test("parse empty returns Left") {
        assertTrue(Trailer.parse("").isLeft)
      },
      test("render") {
        val h = Trailer(Chunk("Expires", "Cache-Control"))
        assertTrue(Trailer.render(h) == "Expires, Cache-Control")
      },
      test("header name") {
        assertTrue(Trailer(Chunk("X")).headerName == "trailer")
      },
      test("varargs apply builds trailer header entries") {
        assertTrue(Trailer("Expires", "Cache-Control") == Trailer(Chunk("Expires", "Cache-Control")))
      }
    ),
    suite("TransferEncoding")(
      test("parse chunked") {
        assertTrue(TransferEncoding.parse("chunked") == (TransferEncoding.Chunked))
      },
      test("parse gzip") {
        assertTrue(TransferEncoding.parse("gzip") == (TransferEncoding.GZip))
      },
      test("parse compress") {
        assertTrue(TransferEncoding.parse("compress") == (TransferEncoding.Compress))
      },
      test("parse deflate") {
        assertTrue(TransferEncoding.parse("deflate") == (TransferEncoding.Deflate))
      },
      test("parse identity") {
        assertTrue(TransferEncoding.parse("identity") == (TransferEncoding.Identity))
      },
      test("parse multiple") {
        val result = TransferEncoding.parse("chunked,gzip")
        assertTrue(
          result == (TransferEncoding.Multiple(Chunk(TransferEncoding.Chunked, TransferEncoding.GZip)))
        )
      },
      test("parse invalid returns Left") {
        assertTrue(TransferEncoding.parse("unknown").isLeft)
      },
      test("render chunked") {
        assertTrue(TransferEncoding.render(TransferEncoding.Chunked) == "chunked")
      },
      test("render multiple") {
        val m = TransferEncoding.Multiple(Chunk(TransferEncoding.Chunked, TransferEncoding.GZip))
        assertTrue(TransferEncoding.render(m) == "chunked, gzip")
      },
      test("round-trip") {
        val rendered = TransferEncoding.render(TransferEncoding.Deflate)
        assertTrue(TransferEncoding.parse(rendered) == (TransferEncoding.Deflate))
      },
      test("header name") {
        assertTrue(TransferEncoding.Chunked.headerName == "transfer-encoding")
      }
    )
  )
}
