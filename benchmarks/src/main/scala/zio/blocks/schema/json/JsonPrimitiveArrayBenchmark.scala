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

package zio.blocks.schema.json

import org.openjdk.jmh.annotations._
import zio.blocks.BaseBenchmark
import zio.blocks.schema.Schema
import scala.compiletime.uninitialized

class JsonPrimitiveArrayBenchmark extends BaseBenchmark {
  import JsonPrimitiveArrayBenchmark._

  @Param(Array("512", "4096"))
  var size: Int                = 512
  var ints: Array[Int]         = uninitialized
  var encodedInts: Array[Byte] = uninitialized

  @Setup
  def setup(): Unit = {
    ints = Array.tabulate(size)(i => i * 1498724053)
    encodedInts = codec.encode(ints)
    codec.decode(encodedInts) match {
      case Right(decoded) =>
        require(decoded.sameElements(ints), "decoded Array[Int] differs from setup value")
        require(codec.encode(decoded).sameElements(encodedInts), "re-encoded Array[Int] differs")
      case Left(error) => throw error
    }
  }

  @Benchmark
  def readingInts: Array[Int] = codec.decode(encodedInts) match {
    case Right(value) => value
    case Left(error)  => throw error
  }
}

object JsonPrimitiveArrayBenchmark {
  val codec: JsonCodec[Array[Int]] = Schema.derived[Array[Int]].jsonCodec
}
