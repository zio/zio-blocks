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

package zio.blocks.schema.codec

import zio.blocks.schema.derive.{Derivable, Deriver}

/**
 * A serialization format, such as JSON or Avro: its codec type `TC`, its MIME
 * type and the default deriver that builds its codecs from a schema. Pass a
 * format to `Schema#derive` to get a codec, or to `Schema#getInstance`,
 * `Schema#encode` and `Schema#decode`, which derive the codec once per schema
 * value and reuse it.
 *
 * {{{
 * import zio.blocks.schema._
 * import zio.blocks.schema.json.{JsonCodec, JsonFormat}
 *
 * case class Book(title: String, year: Int)
 * object Book {
 *   implicit val schema: Schema[Book] = Schema.derived
 * }
 *
 * val codec: JsonCodec[Book] = Book.schema.derive(JsonFormat)
 * val bytes                  = Book.schema.encode(JsonFormat)(Book("Zionomicon", 2021))
 * val book                   = Book.schema.decode(JsonFormat)(bytes)
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/schema/format/ Format]]
 */
abstract class Format[TC[A] <: Codec[A]](val mimeType: String, val deriver: Deriver[TC]) {

  /** The codec type of this format, `TC`. */
  type TypeClass[A] = TC[A]

  /**
   * Lets `Schema#derive` take this format and use its `deriver`, as in
   * `schema.derive(JsonFormat)`.
   */
  implicit final def derivable: Derivable[this.type, TC] =
    new Derivable[this.type, TC] {
      def deriver(d: Format.this.type): Deriver[TC] = Format.this.deriver
    }
}
