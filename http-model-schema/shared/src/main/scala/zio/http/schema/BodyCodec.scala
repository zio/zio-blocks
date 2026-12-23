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
import zio.blocks.schema.{Schema, SchemaError}
import zio.blocks.schema.codec.{BinaryCodec, BinaryFormat, Format, TextCodec, TextFormat}
import zio.blocks.schema.json.JsonFormat
import zio.http.{Body, Charset, ContentType}

import java.nio.{BufferOverflowException, ByteBuffer, CharBuffer}
import scala.util.control.NonFatal

/**
 * Encodes and decodes HTTP request bodies of type `A` with a fixed media type.
 *
 * Derive the default JSON codec with `BodyCodec.json[A]`, with
 * `BodyCodec.fromFormat(format)` for another schema format, or with an implicit
 * `BodyCodec` given; `import zio.http.schema._` adds `Request#bodyAs[A]`, which
 * uses the `BodyCodec[A]` in scope.
 *
 * Decoding validates a present content type against the codec's media type,
 * ignoring parameters and letter case; a JSON codec also accepts an
 * `application` subtype ending in `+json`. An absent content type is accepted.
 * A mismatch returns [[BodyDecodeError.UnsupportedMediaType]], and malformed
 * bytes or an empty body return [[BodyDecodeError.Malformed]]. Encoding writes
 * a body with the codec's content type and, for text formats, its charset.
 *
 * {{{
 * import zio.blocks.schema.Schema
 * import zio.http.{Body, ContentType}
 * import zio.http.schema._
 *
 * final case class Person(name: String, age: Int)
 * object Person {
 *   implicit val schema: Schema[Person] = Schema.derived[Person]
 * }
 *
 * val codec = BodyCodec.json[Person]
 * val body  = codec.encode(Person("Ada", 36))
 * // Body(length=22, contentType=application/json)
 * codec.decode(body, zio.blocks.maybe.Maybe.present(body.contentType))
 * // Person(Ada,36)
 * }}}
 */
trait BodyCodec[A] {

  /** The media type this codec encodes and expects when decoding. */
  def mediaType: MediaType

  /**
   * Decodes `body` as an `A`. When `contentType` is present it must match
   * `mediaType` (ignoring parameters and letter case), otherwise this returns
   * [[BodyDecodeError.UnsupportedMediaType]]. An absent `contentType` is
   * accepted.
   */
  def decode(body: Body, contentType: Maybe[ContentType]): A | BodyDecodeError

  /** Encodes `value` as a [[Body]] with this codec's content type. */
  def encode(value: A): Body
}

/** Constructors and default givens for [[BodyCodec]]. */
object BodyCodec {

  private val InitialCapacity = 256

  /** Derives a JSON [[BodyCodec]] from the implicit `Schema[A]`. */
  def json[A](using Schema[A]): BodyCodec[A] =
    fromFormat[A, JsonFormat.type](JsonFormat)

  /**
   * Default JSON codec for any type with a `Schema[A]`. A more specific
   * implicit `BodyCodec[A]` in scope takes precedence.
   */
  given derived[A](using Schema[A]): BodyCodec[A] = json[A]

  /**
   * Derives a [[BodyCodec]] from `format`'s default deriver via
   * `Schema[A]#getInstance`. Binary formats work on UTF-8 bytes; text formats
   * use the content type's charset when decoding and UTF-8 when encoding. The
   * media type is parsed from `format.mimeType`.
   *
   * @throws IllegalArgumentException
   *   if `format.mimeType` is not a valid media type
   */
  def fromFormat[A, F <: Format](format: F)(using schema: Schema[A]): BodyCodec[A] = {
    val mediaType = MediaType.parse(format.mimeType) match {
      case Right(value) => value
      case Left(error)  => throw new IllegalArgumentException(s"Invalid media type '${format.mimeType}': $error")
    }
    val formatCodec = schema.getInstance(format)
    format match {
      case _: BinaryFormat[?] =>
        fromBinary(formatCodec.asInstanceOf[BinaryCodec[A]], mediaType)
      case _: TextFormat[?] =>
        fromText(formatCodec.asInstanceOf[TextCodec[A]], mediaType, Charset.UTF8)
    }
  }

  /**
   * Wraps a binary codec with `mediaType`; encoding retries on buffer overflow.
   */
  def fromCodec[A](codec: BinaryCodec[A], mediaType: MediaType): BodyCodec[A] =
    fromBinary(codec, mediaType)

  /**
   * Wraps a text codec with `mediaType` and the charset used for encoding and
   * as the decoding fallback when the content type names no charset.
   */
  def fromCodec[A](codec: TextCodec[A], mediaType: MediaType, charset: Charset = Charset.UTF8): BodyCodec[A] =
    fromText(codec, mediaType, charset)

  /**
   * Builds a codec from a media type and caller-supplied encode and decode
   * functions. Content-type validation still happens before `decodeBytes` is
   * called.
   */
  def make[A](mediaType: MediaType)(
    decodeBytes: Body => A | BodyDecodeError,
    encodeValue: A => Body
  ): BodyCodec[A] =
    makeCodec[A](mediaType)((body, _) => decodeBytes(body))(encodeValue)

  private def makeCodec[A](codecMediaType: MediaType)(
    decodeFn: (Body, Maybe[ContentType]) => A | BodyDecodeError
  )(encodeFn: A => Body): BodyCodec[A] =
    new BodyCodec[A] {
      override val mediaType: MediaType = codecMediaType

      def decode(body: Body, contentType: Maybe[ContentType]): A | BodyDecodeError =
        contentTypeError(codecMediaType, contentType) match {
          case Some(error) => error
          case None        => decodeFn(body, contentType)
        }

      def encode(value: A): Body = encodeFn(value)
    }

  private def fromBinary[A](codec: BinaryCodec[A], mediaType: MediaType): BodyCodec[A] =
    makeCodec[A](mediaType) { (body, _) =>
      val bytes = body.toArray
      if (bytes.isEmpty) BodyDecodeError.Malformed(s"Empty body: cannot decode ${mediaType.fullType}")
      else decodeResult(codec.decode(ByteBuffer.wrap(bytes)))
    } { value =>
      Body.fromArray(encodeBytes(codec, value), ContentType(mediaType))
    }

  private def fromText[A](codec: TextCodec[A], mediaType: MediaType, defaultCharset: Charset): BodyCodec[A] =
    makeCodec[A](mediaType) { (body, contentType) =>
      val bytes = body.toArray
      if (bytes.isEmpty) BodyDecodeError.Malformed(s"Empty body: cannot decode ${mediaType.fullType}")
      else {
        val charset = contentType.flatMap(_.charset).getOrElse(defaultCharset)
        val text    = new String(bytes, charset.name)
        decodeResult(codec.decode(CharBuffer.wrap(text)))
      }
    } { value =>
      val bytes = new String(encodeChars(codec, value)).getBytes(defaultCharset.name)
      Body.fromArray(bytes, ContentType(mediaType, charset = Maybe.present(defaultCharset)))
    }

  private def encodeBytes[A](codec: BinaryCodec[A], value: A): Array[Byte] = {
    var capacity            = InitialCapacity
    var result: Array[Byte] = null
    while (result eq null) {
      val buffer = ByteBuffer.allocate(capacity)
      try {
        codec.encode(value, buffer)
        buffer.flip()
        val bytes = new Array[Byte](buffer.remaining())
        buffer.get(bytes)
        result = bytes
      } catch {
        case _: BufferOverflowException => capacity = doubled(capacity)
      }
    }
    result
  }

  private def encodeChars[A](codec: TextCodec[A], value: A): Array[Char] = {
    var capacity            = InitialCapacity
    var result: Array[Char] = null
    while (result eq null) {
      val buffer = CharBuffer.allocate(capacity)
      try {
        codec.encode(value, buffer)
        buffer.flip()
        val chars = new Array[Char](buffer.remaining())
        buffer.get(chars)
        result = chars
      } catch {
        case _: BufferOverflowException => capacity = doubled(capacity)
      }
    }
    result
  }

  private def doubled(capacity: Int): Int = {
    if (capacity > (Int.MaxValue - 8) / 2) throw new BufferOverflowException
    capacity * 2
  }

  private def decodeResult[A](result: => Either[SchemaError, A]): A | BodyDecodeError =
    try
      result match {
        case Right(value) => value
        case Left(error)  => BodyDecodeError.Malformed(error.message, Maybe.present(error))
      }
    catch {
      case NonFatal(error) => BodyDecodeError.Malformed(errorMessage(error), Maybe.present(error))
    }

  private def errorMessage(error: Throwable): String = {
    val message = error.getMessage
    if (message == null || message.isEmpty) error.getClass.getName else message
  }

  private def contentTypeError(codecMediaType: MediaType, contentType: Maybe[ContentType]): Option[BodyDecodeError] =
    contentType.fold(Option.empty[BodyDecodeError]) { actual =>
      if (mediaTypeMatches(actual.mediaType, codecMediaType)) None
      else Some(BodyDecodeError.UnsupportedMediaType(Maybe.present(actual), Chunk(codecMediaType)))
    }

  private def mediaTypeMatches(actual: MediaType, expected: MediaType): Boolean =
    expected.matches(actual, ignoreParameters = true) ||
      (expected.mainType.equalsIgnoreCase("application") &&
        expected.subType.equalsIgnoreCase("json") &&
        actual.mainType.equalsIgnoreCase("application") &&
        actual.subType.toLowerCase.endsWith("+json"))
}
