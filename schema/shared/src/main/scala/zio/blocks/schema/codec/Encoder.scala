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

import zio.blocks.bytes.ByteSink
import zio.blocks.chunk.Chunk

/**
 * Encodes values of type `A` to bytes. The only abstract operation is `encode`,
 * which returns a new array; `encodeTo` writes into a caller-provided
 * [[zio.blocks.bytes.ByteSink]] and `encodeToChunk` returns a `Chunk` of the
 * encoded bytes. Concrete codecs can override them to avoid the intermediate
 * array.
 */
trait Encoder[-A] {

  /** Encodes `value` into a new byte array. */
  def encode(value: A): Array[Byte]

  /**
   * Writes the encoding of `value` into `sink` starting at its current
   * position. The default encodes into a temporary array and copies it into
   * `sink`; codecs that can write directly into `sink.array` override this.
   */
  def encodeTo(value: A, sink: ByteSink): Unit = {
    val bytes = encode(value)
    sink.write(bytes, 0, bytes.length)
  }

  /**
   * Encodes `value` as a `Chunk` of bytes. The default wraps the array returned
   * by `encode`.
   */
  def encodeToChunk(value: A): Chunk[Byte] = Chunk.fromArray(encode(value))
}
