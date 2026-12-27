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
import JsonListOfRecordsDomain.Person

class JsonPrimitiveFieldsBenchmark extends BaseBenchmark {
  import JsonPrimitiveFieldsBenchmark._

  @Param(Array("1000"))
  var size: Int                         = 1000
  var nestedRecords: List[NestedRecord] = uninitialized

  @Setup
  def setup(): Unit = {
    nestedRecords = (0 until size).map { i =>
      NestedRecord(
        Person(i.toLong * 1498724053L, s"name-$i", 20 + (i % 50), s"St $i", List(i % 10, i % 7, i % 3)),
        i * 31,
        s"label-$i"
      )
    }.toList
    val encoded = zioBlocksCodec.encode(nestedRecords)
    zioBlocksCodec.decode(encoded) match {
      case Right(decoded) =>
        require(decoded == nestedRecords, "decoded nested records differ from setup value")
        require(zioBlocksCodec.encode(decoded).sameElements(encoded), "re-encoded bytes differ")
      case Left(error) => throw error
    }
  }

  @Benchmark
  def writingNested: Array[Byte] = zioBlocksCodec.encode(nestedRecords)
}

object JsonPrimitiveFieldsBenchmark {
  case class NestedRecord(person: Person, count: Int, label: String)

  val zioBlocksCodec: JsonCodec[List[NestedRecord]] = Schema.derived[List[NestedRecord]].jsonCodec
}
