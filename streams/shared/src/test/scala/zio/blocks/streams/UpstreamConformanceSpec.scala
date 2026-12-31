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

package zio.blocks.streams

import zio.blocks.chunk.Chunk
import zio.blocks.streams.io.Reader
import zio.test._

/**
 * Cross-library conformance edges: bounded `take` termination (FS2 `limit` and
 * `raiseError` suites) and close-before-work suppression (WHATWG ReadableStream
 * cancel suite / tokio-stream fused stream suite).
 */
object UpstreamConformanceSpec extends StreamsBaseSpec {

  def spec: Spec[TestEnvironment, Any] = suite("Upstream stream conformance")(
    suite("take termination")(
      test("take(n) emits exactly n elements and never observes a later upstream error") {
        val stream = (Stream(1, 2) ++ Stream.fail("boom")).take(2)
        runAsync(stream.runCollectAsync).map(result => assertTrue(result == Right(Chunk(1, 2))))
      },
      test("take(0) on a failing source returns empty without pulling it") {
        var pulls  = 0
        val reader = new Reader.SyncReader[Int] {
          def isClosed: Boolean                 = false
          def read[A1 >: Int](sentinel: A1): A1 = {
            pulls += 1
            throw new RuntimeException("take(0) must not pull")
          }
          def close(): Unit = ()
        }
        val stream = Stream.fromReader[Nothing, Int](reader).take(0)
        runAsync(stream.runCollectAsync).map { result =>
          assertTrue(result == Right(Chunk.empty[Int]), pulls == 0)
        }
      }
    ),
    suite("close suppresses pending work")(
      test("closing an unfold reader before the first pull returns EOF without invoking the callback") {
        var calls  = 0
        val reader = Reader.unfold(0) { n =>
          calls += 1
          Some((n, n + 1))
        }
        reader.close()
        val first  = reader.read[Any]("eof")
        val second = reader.read[Any]("eof")
        assertTrue(calls == 0, first == "eof", second == "eof", reader.isClosed)
      },
      test("closing an iterable reader before the first pull never advances the iterator") {
        var consumed = 0
        val iterable = new Iterable[Int] {
          def iterator: Iterator[Int] = new Iterator[Int] {
            private var i        = 0
            def hasNext: Boolean = i < 3
            def next(): Int      = { consumed += 1; val v = i; i += 1; v }
          }
        }
        val reader = Reader.fromIterable[Int](iterable)
        reader.close()
        val first  = reader.read[Any]("eof")
        val second = reader.read[Any]("eof")
        assertTrue(consumed == 0, first == "eof", second == "eof", reader.isClosed)
      }
    )
  )
}
