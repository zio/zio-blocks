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

import zio.blocks.chunk.Chunk.BitChunk.Endianness.BigEndian
import zio.test.Assertion._
import zio.test._

object ChunkRegressionSpec extends ChunkBaseSpec {

  def spec = suite("Chunk regression")(
    suite("index bounds")(
      test("out-of-range indexing on take, drop and slice throws IndexOutOfBoundsException") {
        val books = Chunk("Zionomicon", "Programming in Scala", "Scala with Cats")
        assert(books.take(1)(1))(throwsA[IndexOutOfBoundsException]) &&
        assert(books.drop(1)(-1))(throwsA[IndexOutOfBoundsException]) &&
        assert(books.slice(1, 2)(1))(throwsA[IndexOutOfBoundsException]) &&
        assert(books.slice(1, 2)(-1))(throwsA[IndexOutOfBoundsException])
      },
      test("empty slice is empty and head throws instead of reading the backing chunk") {
        val empty = Chunk(1, 2, 3).slice(1, 1)
        assertTrue(empty.isEmpty) &&
        assert(empty.head)(throwsA[IndexOutOfBoundsException])
      },
      test("bit chunks throw on out-of-range indices") {
        val flags   = Chunk(true, true, true) & Chunk(true, true, true)
        val bytes   = Chunk[Byte](-1, 0).asBitsByte
        val ints    = Chunk(-1).asBitsInt(BigEndian)
        val longs   = Chunk(-1L).asBitsLong(BigEndian)
        val builder = new ChunkBuilder.Boolean
        builder.addOne(true).addOne(true).addOne(true)
        assertTrue(flags.length == 3) &&
        assert(flags(5))(throwsA[IndexOutOfBoundsException]) &&
        assert(flags(-1))(throwsA[IndexOutOfBoundsException]) &&
        assert(builder.result()(4))(throwsA[IndexOutOfBoundsException]) &&
        assert(bytes.take(4)(5))(throwsA[IndexOutOfBoundsException]) &&
        assert(bytes.drop(1)(-1))(throwsA[IndexOutOfBoundsException]) &&
        assert(ints.take(4)(10))(throwsA[IndexOutOfBoundsException]) &&
        assert(longs.take(4)(10))(throwsA[IndexOutOfBoundsException])
      },
      test("removed ChunkMap positional reads throw for out-of-range indices") {
        val map     = ChunkMap("Zionomicon" -> 2021, "Programming in Scala" -> 2008)
        val removed = map.removed("Programming in Scala")
        assert(removed.keyAtIndex(1))(throwsA[IndexOutOfBoundsException]) &&
        assert(removed.valueAtIndex(1))(throwsA[IndexOutOfBoundsException]) &&
        assert(removed.atIndex(1))(throwsA[IndexOutOfBoundsException])
      }
    ),
    suite("ChunkMap contracts")(
      test("hashCode equals standard Map hashCode for equal entries") {
        val chunkMap = ChunkMap("Zionomicon" -> 2021, "Programming in Scala" -> 2008)
        val stdMap   = Map("Zionomicon" -> 2021, "Programming in Scala" -> 2008)
        assertTrue(
          chunkMap == stdMap,
          stdMap == chunkMap,
          chunkMap.hashCode == stdMap.hashCode,
          chunkMap.indexed.hashCode == stdMap.hashCode
        )
      }
    ),
    suite("collection transformations")(
      test("dedupe keeps a leading null value once") {
        assertTrue(
          Chunk[String](null, null, "Zionomicon", "Zionomicon").dedupe == Chunk[String](null, "Zionomicon"),
          Chunk[String]("Zionomicon", null, null).dedupe == Chunk[String]("Zionomicon", null)
        )
      },
      test("NonEmptyChunk reduceMapLeft and reduceMapRight continue after a null result") {
        val titles = NonEmptyChunk("Zionomicon", "Programming in Scala", "Scala with Cats")
        val left   = titles.reduceMapLeft(identity[String]) { (acc, title) =>
          if (title.startsWith("Programming")) null else acc + " / " + title
        }
        val right = titles.reduceMapRight(identity[String]) { (title, acc) =>
          if (title.startsWith("Programming")) null else title + " / " + acc
        }
        assertTrue(
          left == "null / Scala with Cats",
          right == "Zionomicon / null"
        )
      },
      test("flatMap and flatten support mixed primitive and reference result types") {
        val ids: Chunk[Any] = Chunk(1, 2)
        assertTrue(
          ids.map(v => if (v == 1) 1 else 2L) == Chunk[Any](1, 2L),
          ids.flatMap(v => if (v == 1) Chunk(1) else Chunk(2L)) == Chunk[Any](1, 2L),
          ids.flatMap(v => if (v == 1) List(1) else List(2L)) == Chunk[Any](1, 2L),
          ids.flatMap(v => if (v == 1) Chunk(1) else Chunk("Zionomicon")) == Chunk[Any](1, "Zionomicon"),
          ids.flatMap(v => if (v == 1) Chunk("Zionomicon") else Chunk(2)) == Chunk[Any]("Zionomicon", 2),
          Chunk[Chunk[Any]](Chunk(1), Chunk(2L)).flatten == Chunk[Any](1, 2L),
          NonEmptyChunk[Any](1, 2).flatMap(v => if (v == 1) NonEmptyChunk[Any](1) else NonEmptyChunk[Any](2L)) ==
            NonEmptyChunk[Any](1, 2L),
          NonEmptyChunk(NonEmptyChunk[Any](1), NonEmptyChunk[Any]("Zionomicon")).flatten ==
            NonEmptyChunk[Any](1, "Zionomicon")
        )
      },
      test("repeated addAll of small chunks preserves elements and order") {
        val builder = ChunkBuilder.make[Int]()
        val three   = Chunk(1, 2, 3)
        var i       = 0
        while (i < 1000) {
          builder.addAll(three)
          i += 1
        }
        val result = builder.result()
        assertTrue(
          result.length == 3000,
          result.take(3) == Chunk(1, 2, 3),
          result.takeRight(3) == Chunk(1, 2, 3),
          result(1501) == 2
        )
      }
    )
  )
}
