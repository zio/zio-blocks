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

package zio.blocks.schema.binding

import scala.collection.immutable.ArraySeq
import scala.collection.mutable.ListBuffer
import scala.reflect.ClassTag
import zio.blocks.chunk.{Chunk, ChunkBuilder}

/**
 * Builds a collection of type `C[A]` element by element through a mutable
 * builder: the construction half of a [[Binding.Seq]]. A codec decodes a
 * sequence by calling `newBuilder`, one of the `add` methods for each element,
 * and then `result`.
 *
 * The companion object has an instance for each standard collection. The
 * array-backed ones (`arraySeqConstructor`, `arrayConstructor` and, on Scala 3
 * only, `iArrayConstructor`) store the elements in an array of the element
 * type, so `addInt` and the other primitive adders write a primitive element
 * without boxing it.
 *
 * @tparam C
 *   the collection type constructor
 */
trait SeqConstructor[C[_]] {

  /** The mutable builder that collects the elements. */
  type Builder[_]

  /**
   * Creates an empty builder. `sizeHint` is the expected number of elements:
   * the array-backed constructors use it as the initial capacity (at least 1),
   * `chunkConstructor` passes it to its builder, and the others ignore it. Only
   * the array-backed constructors use `ct`, to create arrays of the element
   * type.
   */
  def newBuilder[A](sizeHint: Int = 4)(implicit ct: ClassTag[A]): Builder[A]

  /**
   * Adds `a` to `builder`. For `setConstructor`, an element equal to one added
   * before is dropped.
   */
  def add[A](builder: Builder[A], a: A): Unit

  /**
   * Adds the `Boolean` `a` to `builder`. This and the other primitive adders
   * (`addByte`, `addShort`, `addInt`, `addLong`, `addFloat`, `addDouble` and
   * `addChar`) call `add` by default, which boxes the value. The array-backed
   * constructors override them to write into a primitive array without boxing,
   * and `chunkConstructor` overrides all eight to forward the value to
   * `ChunkBuilder.addOne`.
   */
  def addBoolean(builder: Builder[Boolean], a: Boolean): Unit = add(builder, a)

  /** Adds the `Byte` `a` to `builder`, as `addBoolean` describes. */
  def addByte(builder: Builder[Byte], a: Byte): Unit = add(builder, a)

  /** Adds the `Short` `a` to `builder`, as `addBoolean` describes. */
  def addShort(builder: Builder[Short], a: Short): Unit = add(builder, a)

  /** Adds the `Int` `a` to `builder`, as `addBoolean` describes. */
  def addInt(builder: Builder[Int], a: Int): Unit = add(builder, a)

  /** Adds the `Long` `a` to `builder`, as `addBoolean` describes. */
  def addLong(builder: Builder[Long], a: Long): Unit = add(builder, a)

  /** Adds the `Float` `a` to `builder`, as `addBoolean` describes. */
  def addFloat(builder: Builder[Float], a: Float): Unit = add(builder, a)

  /** Adds the `Double` `a` to `builder`, as `addBoolean` describes. */
  def addDouble(builder: Builder[Double], a: Double): Unit = add(builder, a)

  /** Adds the `Char` `a` to `builder`, as `addBoolean` describes. */
  def addChar(builder: Builder[Char], a: Char): Unit = add(builder, a)

  /**
   * Returns the collection of the elements added to `builder`. The array-backed
   * constructors trim the array to the number of elements.
   */
  def result[A](builder: Builder[A]): C[A]

  /** Returns an empty collection. */
  def empty[A](implicit ct: ClassTag[A]): C[A]
}

/** The sequence constructors for the standard collections. */
object SeqConstructor {

  /**
   * The builder of the array-backed constructors: the first `size` elements of
   * `buffer` are the ones added so far. When `buffer` is full, adding an
   * element replaces it with a copy of twice the length. `ct` creates arrays of
   * the element type.
   */
  class ArrayBuilder[A](var buffer: Array[A], var size: Int, val ct: ClassTag[A])

  /** Builds an immutable `Set`. */
  given setConstructor: SeqConstructor[Set] with {
    type Builder[A] = scala.collection.mutable.Builder[A, Set[A]]

    def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] = Set.newBuilder[A]

    def add[A](builder: Builder[A], a: A): Unit = builder.addOne(a)

    def result[A](builder: Builder[A]): Set[A] = builder.result()

    def empty[A](implicit ct: ClassTag[A]): Set[A] = Set.empty
  }

  /** Builds a `List`. */
  given listConstructor: SeqConstructor[List] with {
    type Builder[A] = scala.collection.mutable.ListBuffer[A]

    def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] = new ListBuffer[A]

    def add[A](builder: Builder[A], a: A): Unit = builder.addOne(a)

    def result[A](builder: Builder[A]): List[A] = builder.toList

    def empty[A](implicit ct: ClassTag[A]): List[A] = Nil
  }

  /** Builds a `Vector`. */
  given vectorConstructor: SeqConstructor[Vector] with {
    type Builder[A] = scala.collection.mutable.Builder[A, Vector[A]]

    def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] = Vector.newBuilder[A]

    def add[A](builder: Builder[A], a: A): Unit = builder.addOne(a)

    def result[A](builder: Builder[A]): Vector[A] = builder.result()

    def empty[A](implicit ct: ClassTag[A]): Vector[A] = Vector.empty
  }

  /**
   * Base for sequence constructors that store elements in an array of the
   * element type, so the primitive `add` methods write without boxing. Public
   * because the Scala 3 deriver expands to subclasses of it in user packages.
   */
  abstract class PrimitiveArraySeqConstructor[C[_]] extends SeqConstructor[C] {
    type Builder[A] = ArrayBuilder[A]

    def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] =
      new ArrayBuilder(ct.newArray(Math.max(sizeHint, 1)), 0, ct)

    def add[A](builder: Builder[A], a: A): Unit = {
      val buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        val newBuf = builder.ct.newArray(idx << 1)
        System.arraycopy(buf, 0, newBuf, 0, idx)
        builder.buffer = newBuf
        newBuf(idx) = a
      } else {
        buf(idx) = a
      }
      builder.size = idx + 1
    }

    override def addBoolean(builder: Builder[Boolean], a: Boolean): Unit = {
      var buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        buf = java.util.Arrays.copyOf(buf, idx << 1)
        builder.buffer = buf
      }
      buf(idx) = a
      builder.size = idx + 1
    }

    override def addByte(builder: Builder[Byte], a: Byte): Unit = {
      var buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        buf = java.util.Arrays.copyOf(buf, idx << 1)
        builder.buffer = buf
      }
      buf(idx) = a
      builder.size = idx + 1
    }

    override def addShort(builder: Builder[Short], a: Short): Unit = {
      var buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        buf = java.util.Arrays.copyOf(buf, idx << 1)
        builder.buffer = buf
      }
      buf(idx) = a
      builder.size = idx + 1
    }

    override def addInt(builder: Builder[Int], a: Int): Unit = {
      var buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        buf = java.util.Arrays.copyOf(buf, idx << 1)
        builder.buffer = buf
      }
      buf(idx) = a
      builder.size = idx + 1
    }

    override def addLong(builder: Builder[Long], a: Long): Unit = {
      var buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        buf = java.util.Arrays.copyOf(buf, idx << 1)
        builder.buffer = buf
      }
      buf(idx) = a
      builder.size = idx + 1
    }

    override def addFloat(builder: Builder[Float], a: Float): Unit = {
      var buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        buf = java.util.Arrays.copyOf(buf, idx << 1)
        builder.buffer = buf
      }
      buf(idx) = a
      builder.size = idx + 1
    }

    override def addDouble(builder: Builder[Double], a: Double): Unit = {
      var buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        buf = java.util.Arrays.copyOf(buf, idx << 1)
        builder.buffer = buf
      }
      buf(idx) = a
      builder.size = idx + 1
    }

    override def addChar(builder: Builder[Char], a: Char): Unit = {
      var buf = builder.buffer
      val idx = builder.size
      if (buf.length == idx) {
        buf = java.util.Arrays.copyOf(buf, idx << 1)
        builder.buffer = buf
      }
      buf(idx) = a
      builder.size = idx + 1
    }

    protected def trimArray[A](builder: Builder[A]): Array[A] = {
      val buf  = builder.buffer
      val size = builder.size
      if (buf.length == size) buf
      else {
        val newBuf = builder.ct.newArray(size)
        System.arraycopy(buf, 0, newBuf, 0, size)
        newBuf
      }
    }
  }

  /**
   * Builds an immutable `ArraySeq` that wraps the builder's array, trimmed to
   * size, without copying it again.
   */
  given arraySeqConstructor: SeqConstructor[ArraySeq] = new PrimitiveArraySeqConstructor[ArraySeq] {
    def result[A](builder: Builder[A]): ArraySeq[A] = ArraySeq.unsafeWrapArray(trimArray(builder))

    def empty[A](implicit ct: ClassTag[A]): ArraySeq[A] = ArraySeq.empty[A]
  }

  /** Builds an immutable `IndexedSeq`, which is a `Vector`. */
  given indexedSeqConstructor: SeqConstructor[IndexedSeq] with {
    type Builder[A] = scala.collection.mutable.Builder[A, IndexedSeq[A]]

    def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] = IndexedSeq.newBuilder[A]

    def add[A](builder: Builder[A], a: A): Unit = builder.addOne(a)

    def result[A](builder: Builder[A]): IndexedSeq[A] = builder.result()

    def empty[A](implicit ct: ClassTag[A]): IndexedSeq[A] = Vector.empty
  }

  /** Builds an immutable `Seq`, which is a `List`. */
  given seqConstructor: SeqConstructor[collection.immutable.Seq] with {
    type Builder[A] = scala.collection.mutable.Builder[A, collection.immutable.Seq[A]]

    def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] =
      collection.immutable.Seq.newBuilder[A]

    def add[A](builder: Builder[A], a: A): Unit = builder.addOne(a)

    def result[A](builder: Builder[A]): collection.immutable.Seq[A] = builder.result()

    def empty[A](implicit ct: ClassTag[A]): Seq[A] = Nil
  }

  /** Builds a `Chunk`. */
  given chunkConstructor: SeqConstructor[Chunk] with {
    type Builder[A] = ChunkBuilder[A]

    def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] = ChunkBuilder.make[A](sizeHint)

    def add[A](builder: Builder[A], a: A): Unit = builder.addOne(a)

    override def addBoolean(builder: Builder[Boolean], a: Boolean): Unit = builder.addOne(a)
    override def addByte(builder: Builder[Byte], a: Byte): Unit          = builder.addOne(a)
    override def addShort(builder: Builder[Short], a: Short): Unit       = builder.addOne(a)
    override def addInt(builder: Builder[Int], a: Int): Unit             = builder.addOne(a)
    override def addLong(builder: Builder[Long], a: Long): Unit          = builder.addOne(a)
    override def addFloat(builder: Builder[Float], a: Float): Unit       = builder.addOne(a)
    override def addDouble(builder: Builder[Double], a: Double): Unit    = builder.addOne(a)
    override def addChar(builder: Builder[Char], a: Char): Unit          = builder.addOne(a)

    def result[A](builder: Builder[A]): Chunk[A] = builder.result()

    def empty[A](implicit ct: ClassTag[A]): Chunk[A] = Chunk.empty
  }

  /**
   * Builds an `Array` of the element type, trimmed to the number of elements.
   */
  given arrayConstructor: SeqConstructor[Array] = new PrimitiveArraySeqConstructor[Array] {
    def result[A](builder: Builder[A]): Array[A] = trimArray(builder)

    def empty[A](implicit ct: ClassTag[A]): Array[A] = Array.empty[A]
  }

  /**
   * Builds an `IArray` of the element type, trimmed to the number of elements.
   * Scala 3 only.
   */
  given iArrayConstructor: SeqConstructor[IArray] = new PrimitiveArraySeqConstructor[IArray] {
    def result[A](builder: Builder[A]): IArray[A] = IArray.unsafeFromArray(trimArray(builder))

    def empty[A](implicit ct: ClassTag[A]): IArray[A] = IArray.empty[A]
  }
}
