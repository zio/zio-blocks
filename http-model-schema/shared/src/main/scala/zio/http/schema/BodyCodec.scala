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

import zio.blocks.bytes.ByteSource
import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.{Schema, SchemaError}
import zio.blocks.schema.codec.{Codec, Format}
import zio.blocks.schema.json.JsonFormat
import zio.http.{Body, Charset, ContentType}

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
 * a body with the codec's content type and, for a text media type, its charset.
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
  private val sinkPool        = new ByteSinkPool(InitialCapacity)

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
   * `Schema[A]#getInstance`. Codecs encode and decode UTF-8 bytes; a media type
   * whose main type is `text` is treated as text, so its charset is honored
   * when decoding (falling back to UTF-8) and UTF-8 is written in the encoded
   * content type. The media type is parsed from `format.mimeType`.
   *
   * @throws IllegalArgumentException
   *   if `format.mimeType` is not a valid media type
   */
  def fromFormat[A, F <: Format[?]](format: F)(using schema: Schema[A]): BodyCodec[A] = {
    val mediaType = MediaType.parse(format.mimeType) match {
      case Right(value) => value
      case Left(error)  => throw new IllegalArgumentException(s"Invalid media type '${format.mimeType}': $error")
    }
    val codec = schema.getInstance(format.asInstanceOf[Format[Codec]])
    fromCodec(codec, mediaType)
  }

  /**
   * Wraps a [[zio.blocks.schema.codec.Codec]] with `mediaType`. A media type
   * whose main type is `text` is treated as text: this uses UTF-8 as the
   * charset for encoding and as the decoding fallback; use the overload with an
   * explicit `charset` to pick another.
   */
  def fromCodec[A](codec: Codec[A], mediaType: MediaType): BodyCodec[A] =
    if (isTextMediaType(mediaType)) fromText(codec, mediaType, Charset.UTF8)
    else fromBytes(codec, mediaType)

  /**
   * Wraps a [[zio.blocks.schema.codec.Codec]] with `mediaType` and `charset`;
   * the charset is used for encoding and as the decoding fallback when the
   * content type names no charset.
   */
  def fromCodec[A](codec: Codec[A], mediaType: MediaType, charset: Charset): BodyCodec[A] =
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

  private def fromBytes[A](codec: Codec[A], mediaType: MediaType): BodyCodec[A] = {
    val encodedContentType = ContentType(mediaType)
    makeCodec[A](mediaType) { (body, _) =>
      decodeBody(codec, body, mediaType, Maybe.absent)
    } { value =>
      encodeBody(codec, value, encodedContentType, Maybe.absent)
    }
  }

  private def fromText[A](codec: Codec[A], mediaType: MediaType, defaultCharset: Charset): BodyCodec[A] = {
    val encodedContentType = ContentType(mediaType, charset = Maybe.present(defaultCharset))
    makeCodec[A](mediaType) { (body, contentType) =>
      val charset = contentType.flatMap(_.charset).getOrElse(defaultCharset)
      decodeBody(codec, body, mediaType, Maybe.present(charset))
    } { value =>
      encodeBody(codec, value, encodedContentType, Maybe.present(defaultCharset))
    }
  }

  private def decodeBody[A](
    codec: Codec[A],
    body: Body,
    mediaType: MediaType,
    charset: Maybe[Charset]
  ): A | BodyDecodeError = {
    val chunk = body.toChunk
    if (chunk.isEmpty) BodyDecodeError.Malformed(s"Empty body: cannot decode ${mediaType.fullType}")
    else {
      val source = charset.fold(ByteSource.fromChunk(chunk)) { c =>
        if (c == Charset.UTF8) ByteSource.fromChunk(chunk)
        else ByteSource(toUtf8(chunk.toArray, c))
      }
      decodeResult(codec.decodeFrom(source))
    }
  }

  private def encodeBody[A](
    codec: Codec[A],
    value: A,
    contentType: ContentType,
    charset: Maybe[Charset]
  ): Body = {
    val sink = sinkPool.borrow()
    try {
      codec.encodeTo(value, sink)
      val bytes        = sink.toArray
      val encodedBytes = charset.fold(bytes)(c => fromUtf8(bytes, c))
      Body.fromArray(encodedBytes, contentType)
    } finally sinkPool.release(sink)
  }

  private def toUtf8(bytes: Array[Byte], charset: Charset): Array[Byte] =
    if (charset == Charset.UTF8) bytes
    else new String(bytes, charset.name).getBytes(Charset.UTF8.name)

  private def fromUtf8(bytes: Array[Byte], charset: Charset): Array[Byte] =
    if (charset == Charset.UTF8) bytes
    else new String(bytes, Charset.UTF8.name).getBytes(charset.name)

  private def isTextMediaType(mediaType: MediaType): Boolean =
    mediaType.mainType.equalsIgnoreCase("text")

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
        actual.subType.toLowerCase(java.util.Locale.ROOT).endsWith("+json"))
}
