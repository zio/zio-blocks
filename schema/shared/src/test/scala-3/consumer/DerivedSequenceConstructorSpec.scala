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

package consumer

import scala.collection.immutable.ArraySeq
import scala.reflect.ClassTag
import zio.blocks.schema.Schema
import zio.blocks.schema.SchemaBaseSpec
import zio.blocks.schema.binding.{Binding, SeqConstructor}
import zio.blocks.schema.json.JsonTestUtils.roundTrip
import zio.test._

object DerivedSequenceConstructorSpec extends SchemaBaseSpec {
  private def seqConstructor[C[_], A](schema: Schema[C[A]]): SeqConstructor[C] =
    schema.reflect.asSequence.get.seqBinding.asInstanceOf[Binding.Seq[C, A]].constructor

  def spec: Spec[TestEnvironment, Any] = suite("DerivedSequenceConstructorSpec")(
    test("derived arrays keep primitive element types through erased builders") {
      val arrayC    = seqConstructor[Array, Int](Schema.derived[Array[Int]])
      val iArrayC   = seqConstructor[IArray, Long](Schema.derived[IArray[Long]])
      val arraySeqC = seqConstructor[ArraySeq, Long](Schema.derived[ArraySeq[Long]])
      val arrayB    = arrayC.newBuilder[Any](1)(using ClassTag.Any)
      arrayC.add(arrayB, 1)
      arrayC.add(arrayB, 2)
      arrayC.add(arrayB, 3)
      val arrayResult: Any = arrayC.result(arrayB)
      val iArrayB          = iArrayC.newBuilder[Any](0)(using ClassTag.Any)
      iArrayC.add(iArrayB, 1L)
      iArrayC.add(iArrayB, 2L)
      iArrayC.add(iArrayB, 3L)
      val iArrayResult: Any = iArrayC.result(iArrayB)
      val arraySeqB         = arraySeqC.newBuilder[Any](1)(using ClassTag.Any)
      arraySeqC.add(arraySeqB, 7L)
      arraySeqC.add(arraySeqB, 8L)
      val arraySeqResult = arraySeqC.result(arraySeqB)
      assertTrue(
        arrayC.isInstanceOf[SeqConstructor.PrimitiveArraySeqConstructor[Array]],
        iArrayC.isInstanceOf[SeqConstructor.PrimitiveArraySeqConstructor[IArray]],
        arraySeqC.isInstanceOf[SeqConstructor.PrimitiveArraySeqConstructor[ArraySeq]],
        arrayC.empty[Int].isEmpty && iArrayC.empty[Long].isEmpty && arraySeqC.empty[Long].isEmpty,
        arrayResult.isInstanceOf[Array[Int]] && arrayResult.asInstanceOf[Array[Int]].toList == List(1, 2, 3),
        iArrayResult.isInstanceOf[Array[Long]] && iArrayResult.asInstanceOf[Array[Long]].toList == List(1L, 2L, 3L),
        arraySeqResult.asInstanceOf[ArraySeq[Long]].unsafeArray.isInstanceOf[Array[Long]] &&
          arraySeqResult.toList == List(7L, 8L)
      )
    },
    test("round-trips derived List and Array JSON and rejects malformed input") {
      implicit val listInt: Schema[List[Int]]     = Schema.derived
      implicit val arrayInt: Schema[Array[Int]]   = Schema.derived
      implicit val arrayLong: Schema[Array[Long]] = Schema.derived
      roundTrip(List.empty[Int], "[]") &&
      roundTrip(List(1, 2, 3), "[1,2,3]") &&
      roundTrip(Array.empty[Int], "[]") &&
      roundTrip(Array(1, 2, 3), "[1,2,3]") &&
      roundTrip(Array(1L, 2L), "[1,2]") &&
      assertTrue(
        listInt.jsonCodec.decode("[1,2").isLeft,
        listInt.jsonCodec.decode("[1,2}").isLeft,
        arrayInt.jsonCodec.decode("true").isLeft
      )
    }
  )
}
