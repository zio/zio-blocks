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

package zio.http

import java.util.Locale

import zio.blocks.mediatype.{MediaType, MediaTypes}
import zio.blocks.maybe.Maybe

/**
 * The value of a `Content-Type` header: a media type with an optional boundary
 * and charset.
 *
 * Use [[ContentType.parse]] to read one from a header value and `render` to
 * write it back.
 */
final case class ContentType(
  mediaType: MediaType,
  boundary: Maybe[Boundary] = Maybe.absent,
  charset: Maybe[Charset] = Maybe.absent
) {

  /**
   * Renders the content type as a header value: the media type, then
   * `; charset=<name>` if a charset is set, then `; boundary=<value>` if a
   * boundary is set. A boundary that is not an HTTP token is written as a
   * quoted string. For example, a `multipart/form-data` type with both gives
   * `multipart/form-data; charset=UTF-8; boundary=zz`.
   */
  def render: String = {
    val sb = new StringBuilder(mediaType.fullType)
    charset.foreach(c => sb.append("; charset=").append(c.name))
    boundary.foreach { b =>
      sb.append("; boundary=")
      if (ContentType.isToken(b.value)) sb.append(b.value)
      else sb.append(HeaderParams.quote(b.value))
    }
    sb.toString
  }
}

/** Parsing for [[ContentType]], and common predefined values. */
object ContentType {

  /**
   * Parses a content type such as `text/html; charset=utf-8`.
   *
   * The text before the first `;` is parsed as a media type after trimming; a
   * failure there is returned as `Left`, as is the empty string. Parameter
   * values may be tokens or RFC 9110 quoted strings, with `\"` and `\\`
   * unescaped, so `charset="utf-8"` and `boundary="abc 123"` are equivalent to
   * their unquoted forms. Parameter names match in any letter case. A `charset`
   * that [[Charset.fromString]] does not know (such as `bogus`) and parameters
   * other than `charset` and `boundary` are dropped without an error. A
   * malformed quoted parameter value returns `Left`.
   */
  def parse(s: String): Either[String, ContentType] = {
    if (s.isEmpty) return Left("Invalid content type: cannot be empty")

    val parts         = HeaderParams.splitOutsideQuotes(s, ';')
    val mediaTypePart = parts.head.trim
    val params        = parts.tail

    MediaType.parse(mediaTypePart) match {
      case Left(err) => Left(err)
      case Right(mt) =>
        var charset: Maybe[Charset]   = Maybe.absent
        var boundary: Maybe[Boundary] = Maybe.absent

        if (params.nonEmpty) {
          HeaderParams.parsePairParts(params) match {
            case Left(err)    => return Left(s"Invalid content type: $err")
            case Right(pairs) =>
              pairs.foreach { case (key, value) =>
                key.toLowerCase(Locale.ROOT) match {
                  case "charset"  => charset = Charset.fromString(value)
                  case "boundary" => boundary = Maybe.present(Boundary(value))
                  case _          => ()
                }
              }
          }
        }

        Right(ContentType(mt, boundary = boundary, charset = charset))
    }
  }

  private def isToken(s: String): Boolean = {
    if (s.isEmpty) return false
    var i = 0
    while (i < s.length) {
      val c  = s.charAt(i)
      val ok =
        (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
          c == '!' || c == '#' || c == '$' || c == '%' || c == '&' || c == '\'' || c == '*' ||
          c == '+' || c == '-' || c == '.' || c == '^' || c == '_' || c == '`' || c == '|' || c == '~'
      if (!ok) return false
      i += 1
    }
    true
  }

  /** The `application/json` content type, without a charset. */
  val `application/json`: ContentType = ContentType(MediaTypes.application.`json`)

  /** The `text/plain` content type, without a charset. */
  val `text/plain`: ContentType = ContentType(MediaTypes.text.`plain`)

  /** The `text/html` content type, without a charset. */
  val `text/html`: ContentType = ContentType(MediaTypes.text.`html`)

  /** The `application/octet-stream` content type. */
  val `application/octet-stream`: ContentType = ContentType(MediaTypes.application.`octet-stream`)
}
