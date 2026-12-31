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

import zio.blocks.bytes.ByteSource
import zio.blocks.schema.SchemaError

/**
 * Decodes values of type `A` from bytes. The only abstract operation is
 * `decode(input)`, which reads a whole array. The range and
 * [[zio.blocks.bytes.ByteSource]] overloads default to copying and slicing the
 * input; codecs that can read a range in place or stream across regions
 * override `decodeSlice` or `decodeFrom`.
 */
trait Decoder[+A] {

  /** Decodes a value from `input`. */
  def decode(input: Array[Byte]): Either[SchemaError, A]

  /**
   * Decodes a value from the slice `[from, to)` of `input`. Validates the range
   * and reports an invalid range, or a null `input`, as a `Left`. A valid range
   * delegates to `decodeSlice`, which the default copies before calling
   * `decode(input)`.
   */
  final def decode(input: Array[Byte], from: Int, to: Int): Either[SchemaError, A] =
    if (input eq null) Left(SchemaError.expectationMismatch(Nil, "Input array must not be null"))
    else if (from < 0 || to > input.length || from > to)
      Left(
        SchemaError.expectationMismatch(
          Nil,
          "Invalid byte range [" + from + ", " + to + ") for array of length " + input.length
        )
      )
    else decodeSlice(input, from, to)

  /**
   * Decodes a value from the validated slice `[from, to)` of `input`. The
   * default copies the slice and delegates to `decode(input)`; codecs that can
   * read a range in place override this without copying.
   */
  protected def decodeSlice(input: Array[Byte], from: Int, to: Int): Either[SchemaError, A] =
    decode(java.util.Arrays.copyOfRange(input, from, to))

  /**
   * Decodes a value from `source`. When `source.isLast` is true, the default
   * delegates the current region `[position, limit)` to the range overload
   * without copying or advancing `source`; the backing array is borrowed from
   * `ByteSource.unsafeArray` and must not be modified or retained after the
   * call returns. Otherwise, the default copies all remaining bytes with
   * `ByteSource.readAll`, which consumes the source, and decodes that array.
   * Codecs that can read across regions without materializing them override
   * this method; they may consume the source and read ahead, so callers that
   * decode several values must not assume unread bytes remain at the source
   * position.
   */
  def decodeFrom(source: ByteSource): Either[SchemaError, A] =
    if (source.isLast) decode(source.unsafeArray, source.position, source.limit)
    else decode(source.readAll())
}
