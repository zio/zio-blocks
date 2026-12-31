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

/**
 * Small scanner shared by header and content-type parameter lists. It splits
 * only on separators outside quoted strings and unescapes RFC 9110 quoted-pair
 * sequences (`\"` and `\\`), so a comma or semicolon inside a quoted value
 * never splits a parameter and a malformed quoted value is reported instead of
 * throwing.
 */
private[http] object HeaderParams {

  /** Splits `value` at `separator` outside double-quoted strings. */
  def splitOutsideQuotes(value: String, separator: Char, honorBackslashEscapes: Boolean = true): List[String] = {
    val out      = List.newBuilder[String]
    val len      = value.length
    var start    = 0
    var i        = 0
    var inQuotes = false
    while (i < len) {
      val c = value.charAt(i)
      if (inQuotes) {
        if (honorBackslashEscapes && c == '\\' && i + 1 < len) i += 1
        else if (c == '"') inQuotes = false
      } else if (c == '"') inQuotes = true
      else if (c == separator) {
        out += value.substring(start, i)
        start = i + 1
      }
      i += 1
    }
    out += value.substring(start)
    out.result()
  }

  /**
   * Parses one parameter value: trims it, unquotes and unescapes a
   * double-quoted string, and rejects an unterminated quote or trailing text
   * after the closing quote.
   */
  def parseValue(raw: String): Either[String, String] = {
    val trimmed = raw.trim
    if (trimmed.isEmpty) Right("")
    else if (trimmed.charAt(0) == '"') {
      val len    = trimmed.length
      val sb     = new StringBuilder(len)
      var i      = 1
      var closed = false
      while (i < len && !closed) {
        val c = trimmed.charAt(i)
        if (c == '\\' && i + 1 < len) {
          sb.append(trimmed.charAt(i + 1))
          i += 2
        } else if (c == '"') {
          closed = true
          i += 1
        } else {
          sb.append(c)
          i += 1
        }
      }
      if (!closed) Left("unterminated quoted string")
      else if (i < len && trimmed.substring(i).trim.nonEmpty) Left("unexpected text after quoted string")
      else Right(sb.toString)
    } else Right(trimmed)
  }

  /** Parses `key=value` parts, skipping parts without `=` or without a key. */
  def parsePairParts(parts: List[String]): Either[String, List[(String, String)]] = {
    val out = List.newBuilder[(String, String)]
    val it  = parts.iterator
    while (it.hasNext) {
      val part  = it.next().trim
      val eqIdx = part.indexOf('=')
      if (eqIdx > 0) {
        val key = part.substring(0, eqIdx).trim
        if (key.nonEmpty) {
          parseValue(part.substring(eqIdx + 1)) match {
            case Left(err) => return Left(err)
            case Right(v)  => out += (key -> v)
          }
        }
      }
    }
    Right(out.result())
  }

  /** Parses a `separator`-delimited list of `key=value` parameters. */
  def parsePairs(
    value: String,
    separator: Char,
    honorBackslashEscapes: Boolean = true
  ): Either[String, List[(String, String)]] =
    parsePairParts(splitOutsideQuotes(value, separator, honorBackslashEscapes))

  /** Renders `value` as an RFC 9110 quoted-string, escaping `\` and `"`. */
  def quote(value: String): String = {
    val sb = new StringBuilder(value.length + 2)
    sb.append('"')
    var i = 0
    while (i < value.length) {
      val c = value.charAt(i)
      if (c == '"' || c == '\\') sb.append('\\')
      sb.append(c)
      i += 1
    }
    sb.append('"')
    sb.toString
  }
}
