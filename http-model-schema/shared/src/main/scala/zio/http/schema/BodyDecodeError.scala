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

package zio.http.schema

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.blocks.mediatype.MediaType
import zio.http.ContentType

/**
 * Why [[BodyCodec]] failed to decode an HTTP body.
 *
 * `Malformed` reports bytes that the codec could not decode, or an empty body;
 * `cause` is present when an underlying codec or parser threw or returned an
 * error. `UnsupportedMediaType` reports a present content type that does not
 * match the codec's media type; the received content type is kept as a `Maybe`
 * because the decoder also accepts an absent content type.
 */
enum BodyDecodeError {

  /** The body is empty, malformed, or cannot be decoded by the codec. */
  case Malformed(message: String, cause: Maybe[Throwable] = Maybe.absent)

  /** The request content type does not match the codec's media type. */
  case UnsupportedMediaType(actual: Maybe[ContentType], expected: Chunk[MediaType])

}

/** Human-readable descriptions of [[BodyDecodeError]] failures. */
object BodyDecodeError {

  extension (error: BodyDecodeError) {

    /** A human-readable description of this failure. */
    def message: String = error match {
      case BodyDecodeError.Malformed(message, _)                  => message
      case BodyDecodeError.UnsupportedMediaType(actual, expected) =>
        val actualText = actual.fold("no content type")(ct => s"'${ct.render}'")
        s"Unsupported media type: received $actualText, expected ${expected.map(_.fullType).mkString(", ")}"
    }
  }
}
