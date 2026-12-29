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

package zio.blocks.schema.csv

import zio.blocks.schema.SchemaError
import zio.blocks.schema.codec.Codec

import java.nio.ByteBuffer

/**
 * A [[zio.blocks.schema.codec.Codec]] that writes a value as one CSV row and
 * reads it back, and names the row's columns in `headerNames`. Get one with
 * `Schema#derive(CsvFormat)`; see [[CsvFormat]] for the types it accepts.
 *
 * For a record, `encode(value)` writes one row, cells separated by commas,
 * quoted where needed and ending with `\r\n`. It never writes the header line:
 * write `headerNames` yourself, for example with [[CsvWriter.writeHeader]].
 *
 * For a record, `decode(input)` reads the first row of `input`, ignores
 * anything after it, and expects one cell per column in the order of
 * `headerNames`; a header line is read as data. It returns `Left` with a
 * [[zio.blocks.schema.SchemaError]] when the row does not parse, has a
 * different number of cells, or a cell does not convert to its field's type. A
 * missing cell is an error even when the field has a default value, and cells
 * are not trimmed, so ` 42` does not decode as an `Int` (a `Double` or `Float`
 * cell still does, because their parsers skip surrounding spaces). When a
 * field's schema comes from `Schema#transform` and its function throws,
 * `decode` throws that exception instead of returning `Left` (a known bug).
 *
 * The derived codecs always use [[CsvConfig.default]]. To write or read another
 * delimiter, pass a [[CsvConfig]] to [[CsvWriter]] and [[CsvReader]].
 *
 * {{{
 * import zio.blocks.schema._
 *
 * case class Reading(sensor: String, celsius: Double)
 * object Reading {
 *   implicit val schema: Schema[Reading] = Schema.derived
 * }
 *
 * val codec: CsvCodec[Reading] = Reading.schema.derive(CsvFormat)
 * val columns = codec.headerNames.mkString(",") // sensor,celsius
 * val good    = codec.decode("t-7,19.25".getBytes("UTF-8"))
 * // Right(Reading(t-7,19.25))
 * val bad = codec.decode("t-7,warm".getBytes("UTF-8")).left.map(_.getMessage)
 * // Left(Cannot parse 'warm' as Double: For input string: "warm" at: .)
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/schema/built-in-codecs/csv/ CSV Codec Module]]
 *
 * @tparam A
 *   The type of the values the codec encodes and decodes.
 */
abstract class CsvCodec[A] extends Codec[A] {

  /**
   * Returns the column names, in the order `encode` writes the cells and
   * `decode` expects them. For a record, they are its field names in
   * declaration order; `Modifier.rename` on a field does not change them (a
   * known bug). A nested record or `AnyVal` case class field is one column. For
   * a primitive type the only name is `value`, and a wrapper built with
   * `Schema#transform` has the names of the type it wraps.
   */
  def headerNames: IndexedSeq[String]

  /**
   * Encodes `value` into `output` at its position and moves the position past
   * it. Throws `java.nio.BufferOverflowException` when `output` has too little
   * room.
   */
  def encode(value: A, output: ByteBuffer): Unit = output.put(encode(value))

  /**
   * Decodes a value from the remaining bytes of `input`, read as UTF-8. A heap
   * buffer is read in place and keeps its position; any other buffer is copied
   * first, which moves its position to its limit.
   */
  def decode(input: ByteBuffer): Either[SchemaError, A] = {
    val pos = input.position()
    val len = input.limit - pos
    if (input.hasArray) decode(input.array(), input.arrayOffset() + pos, input.arrayOffset() + pos + len)
    else {
      val bytes = new Array[Byte](len)
      input.get(bytes)
      decode(bytes)
    }
  }
}
