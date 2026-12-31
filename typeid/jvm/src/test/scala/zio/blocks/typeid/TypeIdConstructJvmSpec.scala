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

package zio.blocks.typeid

import zio.blocks.chunk.Chunk
import zio.test._

object TypeIdConstructJvmSpec extends ZIOSpecDefault {

  def spec = suite("TypeId.construct on JVM")(
    test("constructs an Array of primitives from boxed arguments") {
      val result = TypeId.of[Array[Int]].construct(Chunk[AnyRef](Int.box(1), Int.box(2), Int.box(3)))
      assertTrue(result match {
        case Right(array: Array[Int]) => array.toList == List(1, 2, 3)
        case _                        => false
      })
    },
    test("constructs an Array of references from arguments") {
      val result = TypeId.of[Array[String]].construct(Chunk[AnyRef]("a", "b"))
      assertTrue(result match {
        case Right(array: Array[String]) => array.toList == List("a", "b")
        case _                           => false
      })
    },
    test("rejects mismatched Array element arguments and nested raw arrays") {
      val badElement = TypeId.of[Array[Int]].construct(Chunk[AnyRef]("not-an-int"))
      val nested     = TypeId.of[Array[Array[Int]]].construct(Chunk[AnyRef]())
      assertTrue(badElement.isLeft, nested.isLeft)
    }
  )
}
