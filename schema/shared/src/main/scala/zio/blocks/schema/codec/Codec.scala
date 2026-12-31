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

/**
 * A codec that both encodes values of type `A` to bytes and decodes them back.
 * It is the type class of every format, such as `JsonCodec` and `AvroCodec`.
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
 * val bytes                  = codec.encode(Book("Zionomicon", 2021))
 * val decoded                = codec.decode(bytes) // Right(Book(Zionomicon,2021))
 * }}}
 */
trait Codec[A] extends Encoder[A] with Decoder[A]
