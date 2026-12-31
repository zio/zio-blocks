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

package zio.blocks.chunk

import zio.test._
import zio.test.Assertion._

object ChunkMapJvmRegressionSpec extends ChunkBaseSpec {

  private def capacity(builder: ChunkMap.ChunkMapBuilder[String, Int]): Int = {
    val field = builder.getClass.getDeclaredField("keysBuffer")
    field.setAccessible(true)
    java.lang.reflect.Array.getLength(field.get(builder))
  }

  def spec = suite("ChunkMapBuilder JVM regression")(
    test("sizeHint grows the backing buffer instead of shrinking it") {
      val builder = new ChunkMap.ChunkMapBuilder[String, Int]()
      builder.add("a", 1)
      builder.add("b", 2)
      val before = capacity(builder)
      builder.sizeHint(100)
      val afterHint = capacity(builder)
      builder.sizeHint(50)
      val afterSmallerHint = capacity(builder)
      builder.add("c", 3)
      val map = builder.result()
      assertTrue(
        before >= 4,
        afterHint >= 100,
        afterSmallerHint >= 100,
        map.size == 3,
        map("a") == 1,
        map("c") == 3
      )
    }
  )
}
