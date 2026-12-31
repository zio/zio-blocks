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

package zio.blocks.schema.toon

import java.nio.charset.StandardCharsets.UTF_8
import scala.annotation.switch

/**
 * A reader to parse TOON input iteratively.
 *
 * @param indentSize
 *   the expected number of spaces per indentation level
 * @param delimiter
 *   the initial delimiter for inline values; each array header sets the
 *   delimiter for that array
 * @param strict
 *   whether to enforce strict TOON parsing
 * @param expandPaths
 *   strategy for expanding dot-separated paths
 * @param discriminatorField
 *   optional field name to use as discriminator for DynamicValue variants
 */
final class ToonReader private[toon] (
  private var indentSize: Int,
  private var delimiter: Delimiter,
  private var strict: Boolean,
  private[toon] var expandPaths: PathExpansion,
  private[toon] var discriminatorField: Option[String]
) {
  private var lines: Array[String]       = null
  private var lineIndex: Int             = 0
  private var currentLine: String        = ""
  private var currentDepth: Int          = 0
  private var linePos: Int               = 0
  private var activeDelimiter: Delimiter = delimiter
  private var inUse: Boolean             = false
  private var inlineContext: Boolean     = false
  private var lastTokenLineIndex: Int    = 0
  private var lastTokenColumn: Int       = 0
  // Mark/rollback support for DiscriminatorKind.None
  private var markedLineIndex: Int      = -1
  private var markedLinePos: Int        = -1
  private var markedCurrentDepth: Int   = -1
  private var markedCurrentLine: String = null

  /**
   * Indicates whether the reader is currently in use.
   *
   * @return
   *   true if the reader is in use, false otherwise
   */
  private[toon] def isInUse: Boolean = inUse

  /**
   * Returns whether strict mode is enabled. Used for path expansion conflict
   * detection.
   */
  private[toon] def isStrict: Boolean = strict

  private[toon] def locationSuffix: String = s" (line: ${lineIndex + 1}, column: ${linePos + 1})"

  /**
   * Marks the reader as in use and configures it with the given settings.
   */
  private[toon] def startUse(config: ReaderConfig): Unit = {
    inUse = true
    indentSize = config.indent
    delimiter = config.delimiter
    strict = config.strict
    expandPaths = config.expandPaths
    discriminatorField = config.discriminatorField
    activeDelimiter = config.delimiter
    inlineContext = false
  }

  private[toon] def unescapeQuoted(s: String): String =
    if (strict) unescapeString(s) else ToonReader.unescapeQuoted(s)

  /**
   * Marks the reader as no longer in use.
   */
  private[toon] def endUse(): Unit = {
    inUse = false
    lines = null
  }

  /**
   * Decodes `length` bytes of `bytes` from `offset` as UTF-8 and loads the text
   * as the input to read, positioned at its first line.
   *
   * @param bytes
   *   the array holding the TOON text
   * @param offset
   *   the index of the first byte to read
   * @param length
   *   the number of bytes to read
   */
  def reset(bytes: Array[Byte], offset: Int, length: Int): Unit = reset(new String(bytes, offset, length, UTF_8))

  /**
   * Loads `content` as the input to read, split on `\n` into lines, and
   * positions the reader at the first line.
   */
  def reset(content: String): Unit = {
    lines = content.split('\n')
    lineIndex = 0
    inlineContext = false
    linePos = 0
    if (lines.length > 0) {
      currentLine = lines(0)
      currentDepth = computeDepth(currentLine)
      linePos = currentDepth * indentSize
    }
  }

  /**
   * Returns whether the reader is on the first line of the input.
   */
  def isFirstLine: Boolean = lineIndex == 0

  /**
   * Returns whether the reader has not yet moved past the last line of the
   * input.
   */
  def hasMoreLines: Boolean = lineIndex < lines.length

  /**
   * Returns whether unread characters remain on the current line.
   */
  def hasMoreContent: Boolean = linePos < currentLine.length

  /**
   * Returns the indentation depth of the current line, counted in indentation
   * levels.
   */
  def getDepth: Int = currentDepth

  /**
   * Sets the delimiter on which `readInlineArray` splits values.
   */
  def setActiveDelimiter(d: Delimiter): Unit = activeDelimiter = d

  /**
   * Returns the full text of the current line, including its indentation.
   */
  def getCurrentLine: String = currentLine

  /**
   * Returns the unread part of the current line with surrounding whitespace
   * removed, without consuming it.
   */
  def peekTrimmedContent: String = currentLine.substring(linePos).trim

  /**
   * Moves to the next line. After the last line the current line is empty and
   * at depth 0.
   */
  def advanceLine(): Unit = {
    lineIndex += 1
    linePos = 0
    if (lineIndex < lines.length) {
      currentLine = lines(lineIndex)
      currentDepth = computeDepth(currentLine)
      linePos = currentDepth * indentSize
    } else {
      currentLine = ""
      currentDepth = 0
      linePos = 0
    }
  }

  /**
   * Moves forward past lines that contain only whitespace.
   */
  def skipBlankLines(): Unit =
    while (lineIndex < lines.length && isWhitespaceOnly(lines(lineIndex))) {
      lineIndex += 1
      linePos = 0
      if (lineIndex < lines.length) {
        currentLine = lines(lineIndex)
        currentDepth = computeDepth(currentLine)
        linePos = currentDepth * indentSize
      }
    }

  /**
   * Moves forward past lines that contain only whitespace, like
   * `skipBlankLines`, but in strict mode a blank line that is not before the
   * first item fails with
   * `Blank lines are not allowed inside arrays/tabular blocks in strict mode`.
   *
   * @param isFirstItem
   *   whether the next item is the first item of the array
   */
  def skipBlankLinesInArray(isFirstItem: Boolean): Unit =
    while (lineIndex < lines.length && isWhitespaceOnly(lines(lineIndex))) {
      if (strict && !isFirstItem)
        decodeError("Blank lines are not allowed inside arrays/tabular blocks in strict mode")
      lineIndex += 1
      linePos = 0
      if (lineIndex < lines.length) {
        currentLine = lines(lineIndex)
        currentDepth = computeDepth(currentLine)
        linePos = currentDepth * indentSize
      }
    }

  private def isWhitespaceOnly(s: String): Boolean = {
    val len = s.length
    var i   = 0
    while (i < len) {
      if (!Character.isWhitespace(s.charAt(i))) return false
      i += 1
    }
    true
  }

  /**
   * Sets a mark at the current position. The reader can later be rolled back to
   * this position using `rollbackToMark()`.
   */
  def setMark(): Unit = {
    markedLineIndex = lineIndex
    markedLinePos = linePos
    markedCurrentDepth = currentDepth
    markedCurrentLine = currentLine
  }

  /**
   * Rolls back the reader to the position saved by `setMark()`. Without a mark
   * it does nothing.
   */
  def rollbackToMark(): Unit =
    if (markedLineIndex >= 0) {
      lineIndex = markedLineIndex
      linePos = markedLinePos
      currentDepth = markedCurrentDepth
      currentLine = markedCurrentLine
    }

  /**
   * Clears the mark without rolling back. Call this after successfully decoding
   * to allow the reader state to be garbage collected.
   */
  def resetMark(): Unit = {
    markedLineIndex = -1
    markedLinePos = -1
    markedCurrentDepth = -1
    markedCurrentLine = null
  }

  /**
   * Returns whether the unread part of the current line starts with the list
   * item marker `- ` or is exactly `-`.
   */
  def isListItem: Boolean = {
    val trimmed = peekTrimmedContent
    trimmed.startsWith("- ") || trimmed == "-"
  }

  /**
   * Consumes the list item marker at the start of the unread part of the
   * current line and returns `true`, or returns `false` and consumes nothing
   * when there is no marker.
   */
  def consumeListItemMarker(): Boolean = {
    val trimmed = peekTrimmedContent
    if (trimmed.startsWith("- ")) {
      linePos = currentLine.indexOf("- ") + 2
      true
    } else if (trimmed == "-") {
      linePos = currentLine.indexOf('-') + 1
      true
    } else false
  }

  /**
   * Reads one value and checks that it is `null`, quoted or not; any other
   * value fails with `Expected null, got: <value>`.
   */
  def readNull(): Unit = {
    val value = readPrimitiveToken()
    if (value != "null") primitiveError(s"Expected null, got: $value")
  }

  /**
   * Reads one value as a `Boolean`: `true` or `false`, quoted or not; anything
   * else fails with `Expected boolean, got: <value>`.
   */
  def readBoolean(): Boolean = {
    val value = readPrimitiveToken()
    if (value == "true") true
    else if (value == "false") false
    else primitiveError(s"Expected boolean, got: $value")
  }

  /**
   * Reads one value as a `Byte`; a value that does not parse fails with
   * `Expected byte, got: <value>`.
   */
  def readByte(): Byte = {
    val value = readPrimitiveToken()
    try value.toByte
    catch { case _: NumberFormatException => primitiveError(s"Expected byte, got: $value") }
  }

  /**
   * Reads one value as a `Short`; a value that does not parse fails with
   * `Expected short, got: <value>`.
   */
  def readShort(): Short = {
    val value = readPrimitiveToken()
    try value.toShort
    catch { case _: NumberFormatException => primitiveError(s"Expected short, got: $value") }
  }

  /**
   * Reads one value as an `Int`; a value that does not parse fails with
   * `Expected int, got: <value>`.
   */
  def readInt(): Int = {
    val value = readPrimitiveToken()
    try value.toInt
    catch { case _: NumberFormatException => primitiveError(s"Expected int, got: $value") }
  }

  /**
   * Reads one value as a `Long`; a value that does not parse fails with
   * `Expected long, got: <value>`.
   */
  def readLong(): Long = {
    val value = readPrimitiveToken()
    try value.toLong
    catch { case _: NumberFormatException => primitiveError(s"Expected long, got: $value") }
  }

  /**
   * Reads one value as a `Float`. The value `null` reads as `Float.NaN`; a
   * value that does not parse fails with `Expected float, got: <value>`.
   */
  def readFloat(): Float = {
    val value = readPrimitiveToken()
    if (value == "null") Float.NaN
    else {
      try value.toFloat
      catch { case _: NumberFormatException => primitiveError(s"Expected float, got: $value") }
    }
  }

  /**
   * Reads one value as a `Double`. The value `null` reads as `Double.NaN`; a
   * value that does not parse fails with `Expected double, got: <value>`.
   */
  def readDouble(): Double = {
    val value = readPrimitiveToken()
    if (value == "null") Double.NaN
    else {
      try value.toDouble
      catch { case _: NumberFormatException => primitiveError(s"Expected double, got: $value") }
    }
  }

  /**
   * Reads one value as a `BigDecimal`; a value that does not parse fails with
   * `Expected BigDecimal, got: <value>`.
   */
  def readBigDecimal(): BigDecimal = {
    val value = readPrimitiveToken()
    try BigDecimal(value)
    catch { case _: NumberFormatException => primitiveError(s"Expected BigDecimal, got: $value") }
  }

  /**
   * Reads one value as a `BigInt`; a value that does not parse fails with
   * `Expected BigInt, got: <value>`.
   */
  def readBigInt(): BigInt = {
    val value = readPrimitiveToken()
    try BigInt(value)
    catch { case _: NumberFormatException => primitiveError(s"Expected BigInt, got: $value") }
  }

  /**
   * Reads one value as a `String`. A quoted value is unescaped and returned
   * without its quotes; an unquoted value is returned as written.
   */
  def readString(): String = readPrimitiveToken()

  /**
   * Reads a key up to the first unquoted colon and consumes the colon. A quoted
   * key is unescaped; a line without an unquoted colon fails with
   * `Expected key:value, no colon found`.
   */
  def readKey(): String = {
    skipWhitespace()
    val colonIdx = findUnquotedColon(currentLine, linePos)
    if (colonIdx < 0) decodeError("Expected key:value, no colon found")
    val keyPart = currentLine.substring(linePos, colonIdx).trim
    val key     = if (keyPart.startsWith("\"")) unescapeString(keyPart) else keyPart
    linePos = colonIdx + 1
    skipWhitespace()
    key
  }

  /**
   * Reads a key like `readKey` and also returns whether it was written quoted.
   *
   * @return
   *   the key and `true` if it was quoted
   */
  def readKeyWithQuoteInfo(): (String, Boolean) = {
    skipWhitespace()
    val colonIdx = findUnquotedColon(currentLine, linePos)
    if (colonIdx < 0) decodeError("Expected key:value, no colon found")
    val keyPart   = currentLine.substring(linePos, colonIdx).trim
    val wasQuoted = keyPart.startsWith("\"")
    val key       = if (wasQuoted) unescapeString(keyPart) else keyPart
    linePos = colonIdx + 1
    skipWhitespace()
    (key, wasQuoted)
  }

  /**
   * Reads the text before the first unquoted colon, which can include array
   * notation such as `[2]`, and consumes the colon. A text that starts and ends
   * with `"` is unescaped; a quoted key followed by array notation, such as
   * `"my key"[2]`, is returned unchanged, quotes included. A line without an
   * unquoted colon fails with `Expected key:value, no colon found`.
   */
  def readKeyWithArrayNotation(): String = {
    skipWhitespace()
    val colonIdx = findUnquotedColon(currentLine, linePos)
    if (colonIdx < 0) decodeError("Expected key:value, no colon found")
    val keyPart = currentLine.substring(linePos, colonIdx).trim
    linePos = colonIdx + 1
    skipWhitespace()
    if (keyPart.startsWith("\"")) unescapeString(keyPart) else keyPart
  }

  private[toon] def readKeyWithArrayNotationSplit(): (String, Option[String]) = {
    skipWhitespace()
    val colonIdx = findUnquotedColon(currentLine, linePos)
    if (colonIdx < 0) decodeError("Expected key:value, no colon found")
    val keyPart = currentLine.substring(linePos, colonIdx).trim
    linePos = colonIdx + 1
    skipWhitespace()
    if (keyPart.startsWith("\"")) {
      var p       = 1
      var closed  = false
      var escaped = false
      while (p < keyPart.length && !closed) {
        val c = keyPart.charAt(p)
        if (escaped) {
          escaped = false
          p += 1
        } else if (c == '\\') {
          escaped = true
          p += 1
        } else if (c == '"') {
          closed = true
          p += 1
        } else p += 1
      }
      if (closed) {
        val rest = keyPart.substring(p)
        if (rest.startsWith("[")) (unescapeString(keyPart.substring(0, p)), Some(rest))
        else (unescapeString(keyPart), None)
      } else (unescapeString(keyPart), None)
    } else {
      val bracketStart = keyPart.indexOf('[')
      if (bracketStart >= 0) (keyPart.substring(0, bracketStart), Some(keyPart.substring(bracketStart)))
      else (keyPart, None)
    }
  }

  /**
   * Parses an array header such as `tags[2]:` or `rows[3]{id,name}:` on the
   * current line and makes its delimiter the active delimiter.
   *
   * A header without a `[`, `]`, `}` or the closing `:` fails with
   * `Expected array header with [`, `Expected closing ] in array header`,
   * `Expected closing } in field list` or `Expected : after array header`. An
   * empty or non-numeric length fails with `Empty array length` or
   * `Invalid array length: <text>`, including a negative length.
   *
   * @param isInline
   *   when `true`, stays on the line just after the colon so that inline values
   *   can be read; when `false`, moves to the next line
   * @return
   *   the key (`null` if absent), length, field names (`null` if absent) and
   *   delimiter
   */
  def parseArrayHeader(isInline: Boolean = false): ArrayHeader = {
    skipWhitespace()
    val keyStart     = linePos
    val bracketStart = findUnquotedChar(currentLine, '[', linePos)
    if (bracketStart < 0) decodeError("Expected array header with [")
    val key =
      if (bracketStart > keyStart) {
        val keyPart = currentLine.substring(keyStart, bracketStart).trim
        if (keyPart.startsWith("\"")) unescapeString(keyPart) else keyPart
      } else null
    linePos = bracketStart
    val bracketEnd = currentLine.indexOf(']', bracketStart)
    if (bracketEnd < 0) decodeError("Expected closing ] in array header")
    val bracketContent        = currentLine.substring(bracketStart + 1, bracketEnd)
    val (length, delim)       = parseBracketContent(bracketContent)
    var fields: Array[String] = null
    var afterBracket          = bracketEnd + 1
    val len                   = currentLine.length
    if (afterBracket < len && currentLine.charAt(afterBracket) == '{') {
      linePos = afterBracket
      val braceEnd = currentLine.indexOf('}', afterBracket)
      if (braceEnd < 0) decodeError("Expected closing } in field list")
      val fieldsContent = currentLine.substring(afterBracket + 1, braceEnd)
      fields = parseFieldList(fieldsContent, delim)
      afterBracket = braceEnd + 1
    }
    linePos = afterBracket
    if (afterBracket >= len || currentLine.charAt(afterBracket) != ':') decodeError("Expected : after array header")
    activeDelimiter = delim
    if (isInline) linePos = afterBracket + 1
    else advanceLine()
    ArrayHeader(key, length, fields, delim)
  }

  /**
   * Reads the rest of the current line as the values of an inline array, split
   * on the active delimiter, and moves to the next line. Returns an empty array
   * when nothing follows.
   *
   * @return
   *   the trimmed, still-quoted value texts
   */
  def readInlineArray(): Array[String] = {
    skipWhitespace()
    val remaining = currentLine.substring(linePos).trim
    advanceLine()
    if (remaining.isEmpty) Array.empty[String]
    else splitByDelimiter(remaining, activeDelimiter)
  }

  /**
   * Converts a value token to a Scala value: `null` to `null`, `true` and
   * `false` to `Boolean`, a token that starts and ends with a quote to its
   * unescaped `String`, a token that looks like a number to a number, and
   * anything else to the token itself.
   */
  def inferType(token: String): Any =
    if (token == "null") null
    else if (token == "true") true
    else if (token == "false") false
    else if (token.startsWith("\"")) unescapeString(token)
    else if (looksLikeNumber(token)) parseNumber(token)
    else token

  private def decodeError(msg: String): Nothing =
    throw new ToonCodecError(Nil, s"$msg (line: ${lineIndex + 1}, column: ${linePos + 1})")

  private def primitiveError(msg: String): Nothing =
    throw new ToonCodecError(Nil, s"$msg (line: ${lastTokenLineIndex + 1}, column: ${lastTokenColumn + 1})")

  private def readPrimitiveToken(): String = {
    skipWhitespace()
    lastTokenLineIndex = lineIndex
    lastTokenColumn = linePos
    val len = currentLine.length
    if (linePos >= len) {
      advanceLine()
      return if (lineIndex >= lines.length - 1) "" else readPrimitiveToken()
    }
    if (linePos + 1 < len && currentLine.charAt(linePos) == '"') {
      val endQuote = findEndQuote(currentLine, linePos + 1)
      if (endQuote < 0) decodeError("Unterminated string")
      val quoted = currentLine.substring(linePos, endQuote + 1)
      linePos = len
      unescapeString(quoted)
    } else {
      val token = if (inlineContext) {
        val delimIdx = findDelimiterIndex(currentLine, activeDelimiter, linePos)
        if (delimIdx >= 0) currentLine.substring(linePos, delimIdx)
        else currentLine.substring(linePos)
      } else currentLine.substring(linePos)
      linePos = len
      advanceLine()
      token
    }
  }

  private def skipWhitespace(): Unit =
    while (linePos < currentLine.length && currentLine.charAt(linePos) == ' ') linePos += 1

  private def computeDepth(line: String): Int = {
    var spaces = 0
    var i      = 0
    while (i < line.length) {
      val c = line.charAt(i)
      if (c == ' ') {
        spaces += 1
        i += 1
      } else if (c == '\t') {
        if (strict) decodeError("Tabs are not allowed in indentation")
        spaces += 1
        i += 1
      } else {
        i = line.length
      }
    }
    if (strict && indentSize > 0 && spaces % indentSize != 0 && !isWhitespaceOnly(line))
      decodeError(s"Indentation must be multiple of $indentSize spaces")
    val depth = if (indentSize > 0) spaces / indentSize else 0
    if (depth > ToonReader.MaxDepth)
      decodeError(s"Maximum nesting depth ${ToonReader.MaxDepth} exceeded")
    depth
  }

  private def parseBracketContent(content: String): (Int, Delimiter) = {
    val trimmed = ToonReader.trimSpaces(content)
    if (trimmed.isEmpty) decodeError("Empty array length")
    val lastChar = trimmed.charAt(trimmed.length - 1)
    val delim    =
      if (lastChar == '\t') Delimiter.Tab
      else if (lastChar == '|') Delimiter.Pipe
      else Delimiter.Comma
    val lengthStr = ToonReader.trimSpaces(if (delim != Delimiter.Comma) trimmed.dropRight(1) else trimmed)
    val length    =
      try lengthStr.toInt
      catch { case _: NumberFormatException => decodeError(s"Invalid array length: $lengthStr") }
    if (length < 0) decodeError(s"Invalid array length: $lengthStr")
    (length, delim)
  }

  private def parseFieldList(content: String, delim: Delimiter): Array[String] =
    splitByDelimiter(content, delim).map { f =>
      val trimmed = f.trim
      if (trimmed.startsWith("\"")) unescapeString(trimmed) else trimmed
    }

  private def splitByDelimiter(s: String, delim: Delimiter): Array[String] = {
    val result  = new scala.collection.mutable.ArrayBuffer[String]
    var start   = 0
    var inQuote = false
    var i       = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (c == '"' && !isEscaped(s, i)) inQuote = !inQuote
      else if (!inQuote && c == delim.char) {
        result.addOne(trimUnquoted(s.substring(start, i)))
        start = i + 1
      }
      i += 1
    }
    if (start <= s.length) result.addOne(trimUnquoted(s.substring(start)))
    result.toArray
  }

  private def trimUnquoted(s: String): String = s.trim

  private def findUnquotedColon(line: String, from: Int): Int = {
    var inQuote = false
    var i       = from
    while (i < line.length) {
      val c = line.charAt(i)
      if (c == '"' && !isEscaped(line, i)) inQuote = !inQuote
      else if (!inQuote && c == ':') return i
      i += 1
    }
    -1
  }

  private def findUnquotedChar(s: String, target: Char, from: Int): Int = {
    var inQuote = false
    var i       = from
    while (i < s.length) {
      val c = s.charAt(i)
      if (c == '"' && !isEscaped(s, i)) inQuote = !inQuote
      else if (!inQuote && c == target) return i
      i += 1
    }
    -1
  }

  private def findEndQuote(s: String, from: Int): Int = {
    var i = from
    while (i < s.length) {
      if (s.charAt(i) == '"' && !isEscaped(s, i)) return i
      i += 1
    }
    -1
  }

  private def findDelimiterIndex(s: String, delim: Delimiter, from: Int): Int = {
    var inQuote = false
    var i       = from
    while (i < s.length) {
      val c = s.charAt(i)
      if (c == '"' && !isEscaped(s, i)) inQuote = !inQuote
      else if (!inQuote && c == delim.char) return i
      i += 1
    }
    -1
  }

  private def isEscaped(s: String, pos: Int): Boolean = {
    if (pos == 0) return false
    var backslashCount = 0
    var j              = pos - 1
    while (j >= 0 && s.charAt(j) == '\\') {
      backslashCount += 1
      j -= 1
    }
    (backslashCount & 1) == 1
  }

  private def looksLikeNumber(s: String): Boolean = {
    if (s.isEmpty) return false
    val start = if (s.charAt(0) == '-') 1 else 0
    if (start >= s.length) return false
    val firstDigitIdx = start
    if (firstDigitIdx < s.length && s.charAt(firstDigitIdx) == '0') {
      if (firstDigitIdx + 1 < s.length) {
        val nextChar = s.charAt(firstDigitIdx + 1)
        if (nextChar >= '0' && nextChar <= '9') {
          return false
        }
      }
    }
    var hasDigit = false
    var hasDot   = false
    var i        = start
    while (i < s.length) {
      val c = s.charAt(i)
      if (c >= '0' && c <= '9') hasDigit = true
      else if (c == '.' && !hasDot) hasDot = true
      else if (c == 'e' || c == 'E') {
        i += 1
        if (i < s.length && (s.charAt(i) == '+' || s.charAt(i) == '-')) i += 1
        while (i < s.length && s.charAt(i) >= '0' && s.charAt(i) <= '9') i += 1
        return i == s.length && hasDigit
      } else return false
      i += 1
    }
    hasDigit
  }

  private def parseNumber(s: String): Any =
    if (s.indexOf('.') >= 0 || s.indexOf('e') >= 0 || s.indexOf('E') >= 0) {
      val d = s.toDouble
      if (d == d.toLong && d >= Long.MinValue && d <= Long.MaxValue) d.toLong
      else d
    } else {
      try s.toLong
      catch { case _: NumberFormatException => BigInt(s) }
    }

  private def unescapeString(s: String): String = {
    val lastIdx = s.length - 1
    if (lastIdx >= 1 && s.charAt(lastIdx) != '"') return s
    val sb = new java.lang.StringBuilder(lastIdx - 1)
    var i  = 1
    while (i < lastIdx) {
      var c = s.charAt(i)
      i += 1
      if (c == '\\') {
        if (i < lastIdx) {
          (s.charAt(i): @switch) match {
            case '"' =>
              c = '"'
              i += 1
            case '\\' =>
              c = '\\'
              i += 1
            case 'n' =>
              c = '\n'
              i += 1
            case 'r' =>
              c = '\r'
              i += 1
            case 't' =>
              c = '\t'
              i += 1
            case _ =>
              if (strict) decodeError(s"Invalid escape: \\${s.charAt(i)}")
          }
        } else if (strict) decodeError("Invalid escape: \\")
      }
      sb.append(c)
    }
    sb.toString
  }
}

/**
 * The companion of `ToonReader`; creates readers from a `ReaderConfig`.
 */
object ToonReader {
  private[toon] final val MaxDepth: Int = 1000

  private[toon] def trimSpaces(s: String): String = {
    var start = 0
    var end   = s.length
    while (start < end && s.charAt(start) == ' ') start += 1
    while (end > start && s.charAt(end - 1) == ' ') end -= 1
    s.substring(start, end)
  }

  private val pool: ThreadLocal[ToonReader] = new ThreadLocal[ToonReader] {
    override def initialValue(): ToonReader =
      new ToonReader(2, Delimiter.Comma, strict = false, PathExpansion.Off, None)
  }

  /**
   * Gets a ToonReader from the pool, or creates a new one if the pooled reader
   * is in use.
   */
  def apply(config: ReaderConfig): ToonReader = {
    val reader = pool.get()
    if (reader.isInUse) {
      new ToonReader(
        config.indent,
        config.delimiter,
        config.strict,
        config.expandPaths,
        config.discriminatorField
      )
    } else {
      reader.startUse(config)
      reader
    }
  }

  private[toon] def createReaderForValue(value: String): ToonReader = {
    val reader = ToonReader(ReaderConfig.withDelimiter(Delimiter.None))
    reader.reset(value)
    reader
  }

  private[toon] def unescapeQuoted(s: String): String = {
    if (!s.startsWith("\"") || !s.endsWith("\"")) return s
    val inner = s.substring(1, s.length - 1)
    if (inner.indexOf('\\') < 0) return inner
    val sb = new java.lang.StringBuilder(inner.length)
    var i  = 0
    while (i < inner.length) {
      val c = inner.charAt(i)
      if (c == '\\' && i + 1 < inner.length) {
        inner.charAt(i + 1) match {
          case '"'   => sb.append('"')
          case '\\'  => sb.append('\\')
          case 'n'   => sb.append('\n')
          case 'r'   => sb.append('\r')
          case 't'   => sb.append('\t')
          case other => sb.append('\\').append(other)
        }
        i += 2
      } else {
        sb.append(c)
        i += 1
      }
    }
    sb.toString
  }
}

/**
 * A parsed TOON array header.
 *
 * @param key
 *   the key before the bracket, or `null` for a header without a key
 * @param length
 *   the declared number of items
 * @param fields
 *   the field names of a tabular header, or `null` when there are none
 * @param delimiter
 *   the delimiter the header declares
 */
final case class ArrayHeader(
  key: String,
  length: Int,
  fields: Array[String],
  delimiter: Delimiter
)

private class ToonCodecError(var spans: List[zio.blocks.schema.DynamicOptic.Node], message: String)
    extends Throwable(message, null, false, false)
