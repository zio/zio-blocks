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

package zio.blocks.mediatype

import zio.blocks.maybe.Maybe

/**
 * A media type such as `text/plain`, with its main type, subtype and
 * parameters.
 *
 * `compressible` and `binary` describe the content, and `fileExtensions` lists
 * the registered file extensions, without dots. `extensions` holds extra
 * key/value pairs, and no predefined type sets them.
 */
final case class MediaType(
  mainType: String,
  subType: String,
  compressible: Boolean = false,
  binary: Boolean = false,
  fileExtensions: List[String] = Nil,
  extensions: Map[String, String] = Map.empty,
  parameters: Map[String, String] = Map.empty
) {

  /**
   * The main type and subtype joined by `/`, such as `text/plain`. Parameters
   * are left out, and the names keep the case they were given in.
   */
  val fullType: String = s"$mainType/$subType"

  /**
   * Returns `true` when this media type matches `other`. Either side may use
   * `*` for its main type or subtype, and the names compare ignoring case.
   * Every parameter of this media type must appear in `other` with the same
   * value (both name and value compare ignoring case), unless
   * `ignoreParameters` is `true`; `other` may have extra parameters.
   */
  def matches(other: MediaType, ignoreParameters: Boolean = false): Boolean = {
    val mainTypeMatches = mainType == "*" || other.mainType == "*" ||
      mainType.equalsIgnoreCase(other.mainType)
    val subTypeMatches = subType == "*" || other.subType == "*" ||
      subType.equalsIgnoreCase(other.subType)
    val parametersMatch = ignoreParameters ||
      parameters.forall { case (key, value) =>
        other.parameters.exists { case (otherKey, otherValue) =>
          key.equalsIgnoreCase(otherKey) && otherValue.equalsIgnoreCase(value)
        }
      }

    mainTypeMatches && subTypeMatches && parametersMatch
  }
}

/**
 * Parsing and lookup for `MediaType`. The predefined media types are listed in
 * `MediaTypes`.
 */
object MediaType {
  private def isTokenChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
      (c match {
        case '!' | '#' | '$' | '%' | '&' | '\'' | '*' | '+' | '-' | '.' | '^' | '_' | '`' | '|' | '~' => true
        case _                                                                                        => false
      })

  private def isToken(s: String): Boolean = {
    if (s.isEmpty) return false
    var i = 0
    while (i < s.length) {
      if (!isTokenChar(s.charAt(i))) return false
      i += 1
    }
    true
  }

  private def asciiLower(s: String): String = {
    var i = 0
    while (i < s.length && !(s.charAt(i) >= 'A' && s.charAt(i) <= 'Z')) i += 1
    if (i == s.length) s
    else {
      val chars = s.toCharArray
      while (i < chars.length) {
        val c = chars(i)
        if (c >= 'A' && c <= 'Z') chars(i) = (c + ('a' - 'A')).toChar
        i += 1
      }
      new String(chars)
    }
  }

  private def hasControlChar(s: String): Boolean = {
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (c < 0x20 || c == 0x7f || (c >= 0x80 && c <= 0x9f) || c == '\u2028' || c == '\u2029') return true
      i += 1
    }
    false
  }

  private lazy val contentTypeMap: Map[String, MediaType] =
    MediaTypes.allMediaTypes.map(m => asciiLower(m.fullType) -> m).toMap

  private lazy val extensionMap: Map[String, MediaType] = {
    val allExtensionMappings = MediaTypes.allMediaTypes
      .flatMap(m => m.fileExtensions.map(ext => asciiLower(ext) -> m))
      .toMap

    val textTypeExtensionMappings = MediaTypes.text.all
      .flatMap(m => m.fileExtensions.map(ext => asciiLower(ext) -> m))
      .toMap

    allExtensionMappings ++ textTypeExtensionMappings
  }

  /**
   * Returns the predefined media type that lists the file extension `ext`, or
   * `Maybe.absent` when none does. When several predefined types list `ext`, a
   * `text` type wins, and otherwise the last one in `MediaTypes.allMediaTypes`
   * wins, so `xml` gives `text/xml` and `mp4` gives `video/mp4`. A leading `.`
   * and letter case are ignored (`.PNG` and `png` both give `image/png`),
   * surrounding spaces are not trimmed, and an empty string or a lone `.` gives
   * `Maybe.absent`.
   */
  def forFileExtension(ext: String): Maybe[MediaType] = {
    if (ext.isEmpty) return Maybe.absent
    val normalized = asciiLower(ext.stripPrefix("."))
    if (normalized.isEmpty) Maybe.absent else Maybe.fromOption(extensionMap.get(normalized))
  }

  /**
   * Parses a string such as `text/plain; charset=utf-8` into a `MediaType`, or
   * returns `Left` with a message when the string is empty, contains control
   * characters, has no `/`, has an empty main type or subtype, has an invalid
   * type or subtype token, or has malformed parameters. When the type matches a
   * predefined one, ignoring case, the result is that predefined media type,
   * with its own lowercase names, plus the parsed parameters. Any other type
   * gives a new `MediaType` with the names as written and `compressible` and
   * `binary` set to `false`. Parameter names are lowercased, values keep their
   * case, double-quoted values are unquoted with backslash escapes resolved,
   * duplicate names keep the last value, and entries without `=` are dropped.
   */
  def parse(s: String): Either[String, MediaType] = {
    if (s.isEmpty) return Left("Invalid media type: cannot be empty")
    if (hasControlChar(s)) return Left("Invalid media type: contains control characters")

    val (typePart, paramsPart) = s.indexOf(';') match {
      case -1 => (s, "")
      case i  => (s.substring(0, i).trim, s.substring(i + 1))
    }

    val slashIdx = typePart.indexOf('/')
    if (slashIdx < 0) return Left("Invalid media type: must contain '/' separator")

    val mainType = typePart.substring(0, slashIdx).trim
    val subType  = typePart.substring(slashIdx + 1).trim

    if (mainType.isEmpty) return Left("Invalid media type: main type cannot be empty")
    if (subType.isEmpty) return Left("Invalid media type: subtype cannot be empty")
    if (!isToken(mainType)) return Left("Invalid media type: main type contains invalid characters")
    if (!isToken(subType)) return Left("Invalid media type: subtype contains invalid characters")
    if (mainType == "*" && subType != "*")
      return Left("Invalid media type: wildcard main type requires wildcard subtype")

    parseParameters(paramsPart) match {
      case Left(err)         => Left(err)
      case Right(parameters) =>
        val fullTypeLower = asciiLower(s"$mainType/$subType")

        contentTypeMap.get(fullTypeLower) match {
          case Some(predefined) if parameters.isEmpty => Right(predefined)
          case Some(predefined)                       => Right(predefined.copy(parameters = parameters))
          case None                                   => Right(MediaType(mainType, subType, parameters = parameters))
        }
    }
  }

  private def skipOws(s: String, start: Int): Int = {
    var i = start
    while (i < s.length && s.charAt(i) == ' ') i += 1
    i
  }

  private def parseParameters(s: String): Either[String, Map[String, String]] = {
    if (s.isEmpty) return Right(Map.empty)
    var result = Map.empty[String, String]
    val len    = s.length
    var i      = 0
    while (i < len) {
      while (i < len && (s.charAt(i) == ';' || s.charAt(i) == ' ')) i += 1
      if (i < len) {
        val keyStart = i
        while (i < len && s.charAt(i) != '=' && s.charAt(i) != ';') i += 1
        if (i < len && s.charAt(i) == '=') {
          val key = s.substring(keyStart, i).trim
          i += 1
          i = skipOws(s, i)
          val value =
            if (i < len && s.charAt(i) == '"') {
              i += 1
              val sb     = new scala.collection.mutable.StringBuilder
              var closed = false
              while (i < len && !closed) {
                val c = s.charAt(i)
                if (c == '\\') {
                  if (i + 1 >= len) return Left("Invalid media type: unterminated quoted parameter value")
                  sb.append(s.charAt(i + 1))
                  i += 2
                } else if (c == '"') {
                  closed = true
                  i += 1
                } else {
                  sb.append(c)
                  i += 1
                }
              }
              if (!closed) return Left("Invalid media type: unterminated quoted parameter value")
              i = skipOws(s, i)
              if (i < len && s.charAt(i) != ';')
                return Left("Invalid media type: unexpected character after quoted parameter value")
              sb.toString
            } else {
              val valueStart = i
              while (i < len && s.charAt(i) != ';') i += 1
              val raw = s.substring(valueStart, i).trim
              if (!isToken(raw)) return Left("Invalid media type: parameter value contains invalid characters")
              raw
            }
          if (key.isEmpty || !isToken(key))
            return Left("Invalid media type: parameter name contains invalid characters")
          result = result.updated(asciiLower(key), value)
        } else {
          // Entries without '=' are ignored.
          while (i < len && s.charAt(i) != ';') i += 1
        }
      }
    }
    Right(result)
  }

  /**
   * Parses `s` as `parse` does and returns the media type. Throws
   * `java.lang.IllegalArgumentException`, with the message from the `Left` that
   * `parse` would return, when `s` is invalid.
   */
  def unsafeFromString(s: String): MediaType =
    parse(s) match {
      case Right(mt) => mt
      case Left(err) => throw new IllegalArgumentException(err)
    }
}
