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

package zio.blocks.schema.binding.internal

/**
 * Optional fast-path compiler hook mixed into a generated `Deconstructor` by
 * `Schema.derived` only for eligible plain case classes: one constructor
 * parameter list, 1-32 public fields, no defaults or modifiers, and supported
 * field types (exact primitives, `String`, exact immutable `List`, or nested
 * case classes). `Option`, wrappers/newtypes, opaque types, `Unit`, and
 * unresolved or ambiguous types opt out; Scala 2 never mixes it in.
 *
 * Consumers must verify this trait is implemented and that [[matches]] accepts
 * the shape, falling back to `Deconstructor.deconstruct` otherwise. No JSON or
 * format dependency lives here.
 *
 * Tags: `0` nested case class; `1`-`8` Int, Long, Float, Double, Boolean, Byte,
 * Char, Short; `9` String; `10` exact `scala.collection.immutable.List`. Tags
 * `0` and `10` write through `Sink.writeObject`.
 */
trait DirectFields[-A] {

  /**
   * True when `count` matches and `check` accepts each `(index, name, tag)`.
   */
  def matches(count: Int, check: (Int, String, Int) => Boolean): Boolean

  /**
   * Writes fields in declaration order through `sink`, without per-value
   * allocation.
   */
  def writeFields[Out](in: A, out: Out, sink: DirectFields.Sink[Out]): Unit
}

object DirectFields {

  /**
   * Consumer receiver; `writeObject` passes `List`/nested values for runtime
   * resolution.
   */
  trait Sink[Out] {
    def writeInt(out: Out, name: String, value: Int): Unit
    def writeLong(out: Out, name: String, value: Long): Unit
    def writeFloat(out: Out, name: String, value: Float): Unit
    def writeDouble(out: Out, name: String, value: Double): Unit
    def writeBoolean(out: Out, name: String, value: Boolean): Unit
    def writeByte(out: Out, name: String, value: Byte): Unit
    def writeChar(out: Out, name: String, value: Char): Unit
    def writeShort(out: Out, name: String, value: Short): Unit
    def writeString(out: Out, name: String, value: String): Unit
    def writeObject(out: Out, index: Int, name: String, value: AnyRef): Unit
  }
}
