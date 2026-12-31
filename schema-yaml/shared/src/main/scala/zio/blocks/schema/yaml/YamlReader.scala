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

package zio.blocks.schema.yaml

import zio.blocks.chunk.ChunkBuilder
import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable.{ArrayBuffer, HashSet}

/**
 * Reads YAML text into a [[Yaml]] tree. A leading UTF-8 BOM is skipped.
 *
 * It supports the YAML 1.2 core block and flow forms: mappings and sequences
 * (including an indentless sequence as a mapping value), plain, single-quoted,
 * double-quoted and `|`/`>` block scalars with chomping and indentation
 * indicators, comments, double-quoted escape sequences, explicit standard
 * scalar tags and a leading `---`. Quoted and block scalars whose text looks
 * like a number, boolean or null get [[YamlTag.Str]], so `toJson` keeps them as
 * strings.
 *
 * Quotes and flow brackets are indicators only where a node starts, so inside a
 * plain scalar they are ordinary text: `don't` or `a[b` is a valid key or
 * value. Inside a flow collection, brackets, braces and commas always delimit.
 *
 * It rejects malformed input with a [[YamlCodecError]] instead of silently
 * returning a partial tree: unclosed flow collections or quotes, tabs used as
 * indentation, inconsistent indentation, `: ` inside a plain scalar, content
 * after a closing quote, duplicate mapping keys, multiple documents, anchors
 * and aliases, and unsupported tags. Nesting is bounded by a fixed depth limit.
 *
 * @see
 *   [[https://zioblocks.com/reference/schema/built-in-codecs/yaml/ YAML]]
 */
object YamlReader {

  private final val MaxDepth = 128

  /**
   * Reads a YAML document from text. Accepts `\n`, `\r\n` and `\r` line
   * endings, and returns `NullValue` for input that is empty or holds only
   * comments.
   *
   * {{{
   * YamlReader.read("name: api\nports:\n  - 80\n  - 443\n").toJson.print
   * // {"name":"api","ports":[80,443]}
   * }}}
   *
   * @throws zio.blocks.schema.yaml.YamlCodecError
   *   when the input is not valid YAML or exceeds the nesting limit
   */
  def read(input: String): Yaml = {
    val withoutBom = if (input.startsWith("\uFEFF")) input.substring(1) else input
    new YamlParser(withoutBom.replace("\r\n", "\n").replace("\r", "\n")).parse()
  }

  /** Reads a YAML document from UTF-8 bytes, as `read` does. */
  def readFromBytes(input: Array[Byte]): Yaml =
    read(new String(input, UTF_8))

  // Follows the structure of a flow collection far enough to tell whether a
  // quote starts a quoted scalar or is ordinary text inside a plain one.
  private final class FlowTracker {
    // '[' for a sequence, 'k' for a mapping before its ':', 'v' for one after it
    private var frames: List[Char] = Nil
    private var nodeStart          = true
    private var inTag              = false
    var depth: Int                 = 0

    def opensQuote(c: Char): Boolean = nodeStart && (c == '"' || c == '\'')

    def advance(c: Char): Unit = c match {
      case '[' | '{' =>
        frames = (if (c == '[') '[' else 'k') :: frames
        depth += 1
        startNode()
      case ']' | '}' =>
        frames = frames.drop(1)
        depth -= 1
        nodeStart = false
        inTag = false
      case ',' =>
        if (frames.headOption.contains('v')) frames = 'k' :: frames.tail
        startNode()
      case ':' if frames.headOption.contains('k') =>
        frames = 'v' :: frames.tail
        startNode()
      case ' ' | '\t' | '\n' => inTag = false
      case '!' if nodeStart  => inTag = true
      case _                 => if (!inTag) nodeStart = false
    }

    private def startNode(): Unit = {
      nodeStart = true
      inTag = false
    }
  }

  private class YamlParser(input: String) {
    private val endsWithNewline: Boolean = input.endsWith("\n")
    private val lines: Array[String]     =
      if (input.isEmpty) Array.empty[String]
      else {
        val raw = input.split("\n", -1)
        if (raw.length > 1 && raw(raw.length - 1).isEmpty) raw.slice(0, raw.length - 1)
        else raw
      }
    private var lineIdx: Int = 0
    private var depth: Int   = 0

    private def hasBreak(lineIndex: Int): Boolean =
      lineIndex < lines.length - 1 || endsWithNewline

    private def error(lineNumber: Int, msg: String): Nothing =
      throw new YamlCodecError(Nil, s"Invalid YAML at line ${lineNumber + 1}: $msg")

    private def errorHere(msg: String): Nothing =
      error(if (lineIdx < lines.length) lineIdx else lines.length - 1, msg)

    private def withDepth[A](lineNumber: Int)(f: => A): A = {
      depth += 1
      if (depth > MaxDepth) {
        depth -= 1
        error(lineNumber, s"Maximum nesting depth $MaxDepth exceeded")
      }
      try f
      finally depth -= 1
    }

    private def isBlankLine(raw: String): Boolean = raw.trim.isEmpty

    private def isCommentLine(raw: String): Boolean = raw.trim.startsWith("#")

    private def isBlankOrComment(lineIndex: Int): Boolean =
      isBlankLine(lines(lineIndex)) || isCommentLine(lines(lineIndex))

    private def countLeadingSpaces(raw: String): Int = {
      var p = 0
      while (p < raw.length && raw.charAt(p) == ' ') p += 1
      p
    }

    private def lineIndent(lineIndex: Int): Int = {
      val raw = lines(lineIndex)
      val p   = countLeadingSpaces(raw)
      if (p < raw.length && raw.charAt(p) == '\t' && !isBlankLine(raw))
        error(lineIndex, "Tab characters are not allowed in indentation")
      p
    }

    private def skipBlankAndComments(): Unit =
      while (lineIdx < lines.length && isBlankOrComment(lineIdx)) lineIdx += 1

    private def isSequenceItem(content: String): Boolean =
      content == "-" || content.startsWith("- ") || content.startsWith("-\t")

    private def isDocStart(raw: String): Boolean = {
      val t = raw.trim
      t == "---" || t.startsWith("--- ") || t.startsWith("---\t")
    }

    private def isDocEnd(raw: String): Boolean = {
      val t = raw.trim
      t == "..." || t.startsWith("... ") || t.startsWith("...\t")
    }

    private def isMarkerOnly(raw: String, marker: String): Boolean = {
      val t = raw.trim
      if (t == marker) true
      else if (t.startsWith(marker + " ") || t.startsWith(marker + "\t")) {
        val rest = t.drop(marker.length).trim
        rest.isEmpty || rest.startsWith("#")
      } else false
    }

    def parse(): Yaml = {
      skipBlankAndComments()
      if (lineIdx >= lines.length) return Yaml.NullValue
      if (lines(lineIdx).trim.startsWith("%")) errorHere("YAML directives are not supported")
      if (isDocStart(lines(lineIdx))) {
        if (!isMarkerOnly(lines(lineIdx), "---")) errorHere("Unsupported content after document start marker")
        lineIdx += 1
        skipBlankAndComments()
        if (lineIdx >= lines.length) return Yaml.NullValue
        if (isDocStart(lines(lineIdx))) errorHere("Multiple documents are not supported")
      } else if (isDocEnd(lines(lineIdx))) {
        if (!isMarkerOnly(lines(lineIdx), "...")) errorHere("Unsupported content after document end marker")
        lineIdx += 1
        skipBlankAndComments()
        if (lineIdx >= lines.length) return Yaml.NullValue
        errorHere("Unexpected content after document end marker")
      }
      val rootIndent = lineIndent(lineIdx)
      val result     = parseBlockNode(rootIndent)
      skipBlankAndComments()
      if (lineIdx < lines.length) {
        if (isDocEnd(lines(lineIdx))) {
          if (!isMarkerOnly(lines(lineIdx), "...")) errorHere("Unsupported content after document end marker")
          lineIdx += 1
          skipBlankAndComments()
          if (lineIdx < lines.length) errorHere("Unexpected content after document end marker")
        } else if (isDocStart(lines(lineIdx))) {
          errorHere("Multiple documents are not supported")
        } else {
          errorHere(s"Unexpected content '${truncate(lines(lineIdx).trim)}'")
        }
      }
      result
    }

    private def truncate(s: String): String =
      if (s.length <= 40) s else s.substring(0, 40) + "..."

    private def parseBlockNode(nodeIndent: Int): Yaml = {
      skipBlankAndComments()
      if (lineIdx >= lines.length) Yaml.NullValue
      else {
        val lineNumber      = lineIdx
        val raw             = lines(lineIdx)
        val content         = raw.substring(nodeIndent)
        val trimmed         = content.trim
        val (tag, untagged) = extractLeadingTag(trimmed, lineNumber)
        if (isSequenceItem(content)) parseBlockSequence(nodeIndent)
        else if (isBlockScalarHeader(untagged)) {
          lineIdx += 1
          parseBlockScalar(untagged, nodeIndent, lineNumber, tag)
        } else if (findBlockMappingColon(content) > 0) parseBlockMapping(nodeIndent)
        else {
          lineIdx += 1
          parseValueFromInline(content, nodeIndent, lineNumber)
        }
      }
    }

    private def extractLeadingTag(s: String, lineNumber: Int): (Option[YamlTag], String) =
      if (s.startsWith("!")) {
        var p = 0
        while (p < s.length && !Character.isWhitespace(s.charAt(p))) p += 1
        val token = s.substring(0, p)
        val rest  = if (p >= s.length) "" else s.substring(p).trim
        (Some(parseTag(token, lineNumber)), rest)
      } else (None, s)

    private def isBlockScalarHeader(s: String): Boolean = s.startsWith("|") || s.startsWith(">")

    // ------------------------------------------------------------------
    // Block mappings

    private def findBlockMappingColon(content: String): Int = {
      val len = content.length
      var idx = skipLeadingNode(content)
      while (idx < len) {
        content.charAt(idx) match {
          case ':' if idx + 1 >= len || content.charAt(idx + 1) == ' ' || content.charAt(idx + 1) == '\t' =>
            return idx
          case '#' if idx == 0 || content.charAt(idx - 1) == ' ' || content.charAt(idx - 1) == '\t' =>
            return -1
          case _ => idx += 1
        }
      }
      -1
    }

    // Quotes and flow brackets are indicators only where a node starts, so the
    // only text that can hide a mapping colon is a quoted scalar or a flow
    // collection at the start of the line, possibly after tags or anchors. The
    // result is the index where the search for the colon begins.
    private def skipLeadingNode(content: String): Int = {
      val len              = content.length
      def isSpace(c: Char) = c == ' ' || c == '\t'
      var idx              = 0
      while (idx < len && (content.charAt(idx) == '!' || content.charAt(idx) == '&')) {
        while (idx < len && !isSpace(content.charAt(idx))) idx += 1
        while (idx < len && isSpace(content.charAt(idx))) idx += 1
      }
      if (idx >= len) idx
      else
        content.charAt(idx) match {
          case '"' | '\'' => skipQuoted(content, idx)
          case '[' | '{'  => skipFlow(content, idx)
          case _          => idx
        }
    }

    private def skipQuoted(s: String, start: Int): Int = {
      val quote = s.charAt(start)
      var idx   = start + 1
      while (idx < s.length) {
        val c = s.charAt(idx)
        if (quote == '"' && c == '\\') idx += 2
        else if (c != quote) idx += 1
        else if (quote == '\'' && idx + 1 < s.length && s.charAt(idx + 1) == '\'') idx += 2
        else return idx + 1
      }
      s.length
    }

    private def skipFlow(s: String, start: Int): Int = {
      val flow = new FlowTracker
      var idx  = start
      while (idx < s.length) {
        val c        = s.charAt(idx)
        val isQuoted = flow.opensQuote(c)
        flow.advance(c)
        idx = if (isQuoted) skipQuoted(s, idx) else idx + 1
        if (flow.depth == 0) return idx
      }
      s.length
    }

    private def parseBlockMapping(mapIndent: Int): Yaml.Mapping = {
      val startLine = lineIdx
      withDepth(startLine) {
        val entries = ChunkBuilder.make[(Yaml, Yaml)]()
        val seen    = new HashSet[String]()
        var done    = false
        while (!done) {
          skipBlankAndComments()
          if (lineIdx >= lines.length) done = true
          else {
            val ind = lineIndent(lineIdx)
            if (ind < mapIndent) done = true
            else if (ind > mapIndent) errorHere("Inconsistent indentation")
            else {
              val lineNumber = lineIdx
              val content    = lines(lineIdx).substring(mapIndent)
              val colonIdx   = findBlockMappingColon(content)
              if (colonIdx <= 0) done = true
              else {
                parseMappingEntry(mapIndent, content, colonIdx, lineNumber, entries, seen)
              }
            }
          }
        }
        new Yaml.Mapping(entries.result())
      }
    }

    private def parseMappingEntry(
      mapIndent: Int,
      content: String,
      colonIdx: Int,
      lineNumber: Int,
      entries: ChunkBuilder[(Yaml, Yaml)],
      seen: HashSet[String]
    ): Unit = {
      val keyPart = content.substring(0, colonIdx).trim
      val key     = parseKey(keyPart, lineNumber)
      val sig     = keySignature(key)
      if (!seen.add(sig)) error(lineNumber, s"Duplicate mapping key '${truncate(sig)}'")
      val afterRaw  = content.substring(colonIdx + 1)
      val afterTrim = afterRaw.trim
      lineIdx += 1
      val value: Yaml =
        if (afterTrim.isEmpty || afterTrim.startsWith("#")) {
          skipBlankAndComments()
          if (lineIdx >= lines.length) Yaml.NullValue
          else {
            val nextIndent = lineIndent(lineIdx)
            if (nextIndent > mapIndent) parseBlockNode(nextIndent)
            else if (nextIndent == mapIndent && isSequenceItem(lines(lineIdx).substring(nextIndent)))
              parseBlockSequence(mapIndent)
            else Yaml.NullValue
          }
        } else {
          val (tag, untagged) = extractLeadingTag(afterTrim, lineNumber)
          if (isBlockScalarHeader(untagged)) parseBlockScalar(untagged, mapIndent, lineNumber, tag)
          else parseValueFromInline(afterRaw, mapIndent, lineNumber)
        }
      entries.addOne((key, value))
    }

    private def parseKey(keyPart: String, lineNumber: Int): Yaml = {
      val s = keyPart.trim
      if (s.isEmpty) Yaml.NullValue
      else if (s.startsWith("&")) error(lineNumber, "Anchors are not supported")
      else if (s.startsWith("*")) error(lineNumber, "Aliases are not supported")
      else if (s.startsWith("!")) error(lineNumber, s"Unsupported YAML tag on mapping key: '${truncate(s)}'")
      else if (s.startsWith("'")) {
        val (text, tail) = parseQuotedSingleLine(s, '\'', lineNumber)
        checkQuotedTail(tail, lineNumber)
        new Yaml.Scalar(text)
      } else if (s.startsWith("\"")) {
        val (text, tail) = parseQuotedSingleLine(s, '"', lineNumber)
        checkQuotedTail(tail, lineNumber)
        new Yaml.Scalar(text)
      } else {
        validatePlain(s, lineNumber)
        new Yaml.Scalar(s)
      }
    }

    private def keySignature(key: Yaml): String = key match {
      case Yaml.Scalar(v, _) => v
      case Yaml.NullValue    => "null"
      case other             => other.print
    }

    // ------------------------------------------------------------------
    // Block sequences

    private def parseBlockSequence(seqIndent: Int): Yaml.Sequence = {
      val startLine = lineIdx
      withDepth(startLine) {
        val elements = ChunkBuilder.make[Yaml]()
        var done     = false
        while (!done) {
          skipBlankAndComments()
          if (lineIdx >= lines.length) done = true
          else {
            val ind = lineIndent(lineIdx)
            if (ind < seqIndent) done = true
            else if (ind > seqIndent) errorHere("Inconsistent indentation")
            else {
              val raw     = lines(lineIdx)
              val content = raw.substring(seqIndent)
              if (!isSequenceItem(content)) done = true
              else {
                val lineNumber = lineIdx
                var p          = 1
                while (p < content.length && (content.charAt(p) == ' ' || content.charAt(p) == '\t')) p += 1
                val afterDash = if (p >= content.length) "" else content.substring(p)
                val afterTrim = afterDash.trim
                if (afterTrim.isEmpty || afterTrim.startsWith("#")) {
                  lineIdx += 1
                  skipBlankAndComments()
                  if (lineIdx >= lines.length) elements.addOne(Yaml.NullValue)
                  else {
                    val nextIndent = lineIndent(lineIdx)
                    if (nextIndent > seqIndent) elements.addOne(parseBlockNode(nextIndent))
                    else elements.addOne(Yaml.NullValue)
                  }
                } else if (isBlockScalarHeader(extractLeadingTag(afterTrim, lineNumber)._2)) {
                  lineIdx += 1
                  val (tag, untagged) = extractLeadingTag(afterTrim, lineNumber)
                  elements.addOne(parseBlockScalar(untagged, seqIndent, lineNumber, tag))
                } else if (isSequenceItem(afterTrim)) {
                  val nestedIndent = seqIndent + p
                  val savedIdx     = lineIdx
                  val saved        = lines(savedIdx)
                  lines(savedIdx) = (" " * nestedIndent) + afterDash
                  try elements.addOne(parseBlockSequence(nestedIndent))
                  finally lines(savedIdx) = saved
                } else if (findBlockMappingColon(afterTrim) > 0) {
                  val keyIndent = seqIndent + p
                  val savedIdx  = lineIdx
                  val saved     = lines(savedIdx)
                  lines(savedIdx) = (" " * keyIndent) + afterDash.trim
                  try elements.addOne(parseBlockMapping(keyIndent))
                  finally lines(savedIdx) = saved
                } else {
                  lineIdx += 1
                  elements.addOne(parseValueFromInline(afterDash, seqIndent, lineNumber))
                }
              }
            }
          }
        }
        new Yaml.Sequence(elements.result())
      }
    }

    // ------------------------------------------------------------------
    // Block scalars

    private def parseBlockScalar(
      header: String,
      parentIndent: Int,
      lineNumber: Int,
      forcedTag: Option[YamlTag]
    ): Yaml = {
      val style          = header.charAt(0)
      var i              = 1
      var chomp          = ' '
      var explicitIndent = 0
      while (
        i < header.length && {
          val c = header.charAt(i)
          c != ' ' && c != '\t' && c != '#'
        }
      ) {
        val c = header.charAt(i)
        if (c == '-' || c == '+') {
          if (chomp != ' ') error(lineNumber, "Duplicate chomping indicator in block scalar header")
          chomp = c
        } else if (c >= '1' && c <= '9') {
          if (explicitIndent != 0) error(lineNumber, "Duplicate indentation indicator in block scalar header")
          explicitIndent = c - '0'
        } else {
          error(lineNumber, s"Invalid block scalar header '${truncate(header)}'")
        }
        i += 1
      }
      var j = i
      while (j < header.length && (header.charAt(j) == ' ' || header.charAt(j) == '\t')) j += 1
      if (j < header.length && header.charAt(j) != '#')
        error(lineNumber, s"Invalid block scalar header '${truncate(header)}'")

      val content       = new ArrayBuffer[(String, Boolean)]()
      var contentIndent = if (explicitIndent > 0) parentIndent + explicitIndent else -1
      var done          = false
      while (!done && lineIdx < lines.length) {
        val raw     = lines(lineIdx)
        val isBlank = isBlankLine(raw)
        if (contentIndent < 0) {
          if (isBlank) {
            content += (("", hasBreak(lineIdx)))
            lineIdx += 1
          } else {
            val rawIndent = countLeadingSpaces(raw)
            if (rawIndent <= parentIndent) done = true
            else {
              contentIndent = rawIndent
              content += ((raw.substring(contentIndent), hasBreak(lineIdx)))
              lineIdx += 1
            }
          }
        } else if (isBlank) {
          content += (("", hasBreak(lineIdx)))
          lineIdx += 1
        } else {
          val rawIndent = countLeadingSpaces(raw)
          if (rawIndent < contentIndent) done = true
          else {
            content += ((raw.substring(contentIndent), hasBreak(lineIdx)))
            lineIdx += 1
          }
        }
      }

      val value =
        if (style == '|') buildLiteral(content.toIndexedSeq, chomp)
        else buildFolded(content.toIndexedSeq, chomp)
      forcedTag match {
        case Some(YamlTag.Null) => Yaml.NullValue
        case Some(tag)          => new Yaml.Scalar(value, Some(tag))
        case None               => new Yaml.Scalar(value, YamlJsonInterop.stringTagIfAmbiguous(value))
      }
    }

    private def stripTrailingNewlines(s: String): String = {
      var end = s.length
      while (end > 0 && s.charAt(end - 1) == '\n') end -= 1
      s.substring(0, end)
    }

    private def buildLiteral(content: IndexedSeq[(String, Boolean)], chomp: Char): String = {
      val sb = new java.lang.StringBuilder
      var i  = 0
      while (i < content.length) {
        val (text, hb) = content(i)
        sb.append(text)
        if (hb) sb.append('\n')
        i += 1
      }
      val body = sb.toString
      chomp match {
        case '-' => stripTrailingNewlines(body)
        case '+' => body
        case _   =>
          val stripped = stripTrailingNewlines(body)
          if (body.endsWith("\n") && stripped.nonEmpty) stripped + "\n"
          else stripped
      }
    }

    private def buildFolded(content: IndexedSeq[(String, Boolean)], chomp: Char): String = {
      var lastNonBlank = -1
      var i            = 0
      while (i < content.length) {
        if (content(i)._1.nonEmpty) lastNonBlank = i
        i += 1
      }
      if (lastNonBlank < 0) return ""
      val sb      = new java.lang.StringBuilder
      var prevIdx = -1
      i = 0
      while (i <= lastNonBlank) {
        val text = content(i)._1
        if (text.nonEmpty) {
          if (prevIdx >= 0) {
            val blanks = i - prevIdx - 1
            if (blanks > 0) {
              var k = 0
              while (k < blanks) { sb.append('\n'); k += 1 }
            } else {
              val prevText = content(prevIdx)._1
              if (
                prevText.startsWith(" ") || prevText.startsWith("\t") ||
                text.startsWith(" ") || text.startsWith("\t")
              ) sb.append('\n')
              else sb.append(' ')
            }
          } else {
            var k = 0
            while (k < i) { sb.append('\n'); k += 1 }
          }
          sb.append(text)
          prevIdx = i
        }
        i += 1
      }
      val foldedCore    = sb.toString
      val lastHasBreak  = content(lastNonBlank)._2
      var trailingCount = if (lastHasBreak) 1 else 0
      i = lastNonBlank + 1
      while (i < content.length) {
        if (content(i)._2) trailingCount += 1
        i += 1
      }
      chomp match {
        case '-' => foldedCore
        case '+' =>
          if (trailingCount <= 0) foldedCore
          else {
            val out = new java.lang.StringBuilder(foldedCore)
            var k   = 0
            while (k < trailingCount) { out.append('\n'); k += 1 }
            out.toString
          }
        case _ =>
          if (trailingCount > 0) foldedCore + "\n" else foldedCore
      }
    }

    // ------------------------------------------------------------------
    // Inline / value parsing

    private def parseValueFromInline(
      afterRaw: String,
      parentIndent: Int,
      lineNumber: Int
    ): Yaml = {
      var s0              = afterRaw.trim
      val (forcedTag, s1) = extractLeadingTag(s0, lineNumber)
      s0 = s1
      if (s0.startsWith("&")) error(lineNumber, "Anchors are not supported")
      if (s0.startsWith("*")) error(lineNumber, "Aliases are not supported")
      if (s0.isEmpty) {
        forcedTag match {
          case Some(YamlTag.Null) => Yaml.NullValue
          case Some(tag)          => new Yaml.Scalar("", Some(tag))
          case None               => Yaml.NullValue
        }
      } else if (s0.startsWith("'")) {
        val text = parseQuotedFromLines(s0, '\'', lineNumber)
        taggedQuotedScalar(text, forcedTag)
      } else if (s0.startsWith("\"")) {
        val text = parseQuotedFromLines(s0, '"', lineNumber)
        taggedQuotedScalar(text, forcedTag)
      } else if (s0.startsWith("[") || s0.startsWith("{")) {
        val flow = parseFlowFromInline(s0, lineNumber)
        forcedTag match {
          case None    => flow
          case Some(_) => error(lineNumber, "A scalar tag cannot be applied to a flow collection")
        }
      } else {
        if (s0.startsWith("- ") || s0.startsWith("? ") || s0.startsWith(": "))
          error(lineNumber, s"Invalid plain scalar '${truncate(s0)}'")
        val c0 = s0.charAt(0)
        if (c0 == '@' || c0 == '`' || c0 == '%')
          error(lineNumber, s"Reserved indicator '$c0' cannot start a plain scalar")
        val first = stripPlainComment(s0).trim
        if (first.isEmpty) {
          forcedTag match {
            case Some(YamlTag.Null) => Yaml.NullValue
            case Some(tag)          => new Yaml.Scalar("", Some(tag))
            case None               => Yaml.NullValue
          }
        } else {
          val text = parsePlainMultiline(first, parentIndent, lineNumber)
          forcedTag match {
            case Some(YamlTag.Null) => Yaml.NullValue
            case Some(tag)          => new Yaml.Scalar(text, Some(tag))
            case None               =>
              if (text == "null" || text == "~") Yaml.NullValue
              else new Yaml.Scalar(text)
          }
        }
      }
    }

    private def taggedQuotedScalar(text: String, forcedTag: Option[YamlTag]): Yaml = forcedTag match {
      case Some(YamlTag.Null) => Yaml.NullValue
      case Some(tag)          => new Yaml.Scalar(text, Some(tag))
      case None               => new Yaml.Scalar(text, YamlJsonInterop.stringTagIfAmbiguous(text))
    }

    private def parseTag(token: String, lineNumber: Int): YamlTag = token match {
      case "!!str"   => YamlTag.Str
      case "!!int"   => YamlTag.Int
      case "!!float" => YamlTag.Float
      case "!!bool"  => YamlTag.Bool
      case "!!null"  => YamlTag.Null
      case other     => error(lineNumber, s"Unsupported YAML tag '$other'")
    }

    private def parsePlainMultiline(first: String, parentIndent: Int, lineNumber: Int): String = {
      validatePlain(first, lineNumber)
      val sb            = new java.lang.StringBuilder(first)
      var pendingBlanks = 0
      var stopped       = false
      while (!stopped && lineIdx < lines.length) {
        val raw = lines(lineIdx)
        if (isBlankLine(raw)) {
          var j = lineIdx
          while (j < lines.length && isBlankLine(lines(j))) j += 1
          if (j < lines.length && !isCommentLine(lines(j)) && lineIndent(j) > parentIndent) {
            pendingBlanks += (j - lineIdx)
            lineIdx = j
          } else {
            stopped = true
          }
        } else {
          val ind     = lineIndent(lineIdx)
          val trimmed = raw.trim
          if (ind <= parentIndent || trimmed.startsWith("#")) stopped = true
          else {
            val cont = stripPlainComment(raw.substring(ind)).trim
            if (cont.isEmpty) stopped = true
            else {
              val contLine = lineIdx
              validatePlain(cont, contLine)
              if (pendingBlanks > 0) {
                var k = 0
                while (k < pendingBlanks) { sb.append('\n'); k += 1 }
                pendingBlanks = 0
              } else sb.append(' ')
              sb.append(cont)
              lineIdx += 1
            }
          }
        }
      }
      sb.toString
    }

    private def stripPlainComment(s: String): String = {
      var i = 0
      while (i < s.length) {
        if (s.charAt(i) == '#' && (i == 0 || s.charAt(i - 1) == ' ' || s.charAt(i - 1) == '\t'))
          return s.substring(0, i)
        i += 1
      }
      s
    }

    private def validatePlain(s: String, lineNumber: Int): Unit = {
      var i = 0
      while (i < s.length) {
        val c = s.charAt(i)
        if (c < 0x20 && c != '\t') error(lineNumber, "Control character is not allowed in a plain scalar")
        if (c == ':' && (i + 1 >= s.length || s.charAt(i + 1) == ' ' || s.charAt(i + 1) == '\t'))
          error(lineNumber, "Plain scalar cannot contain ': ' or end with ':'")
        i += 1
      }
    }

    // ------------------------------------------------------------------
    // Quoted scalars

    private def parseQuotedSingleLine(s: String, quote: Char, lineNumber: Int): (String, String) = {
      var i      = 1
      var closed = false
      var tail   = ""
      val raw    = new java.lang.StringBuilder
      while (i < s.length && !closed) {
        val c = s.charAt(i)
        if (quote == '\'') {
          if (c == '\'') {
            if (i + 1 < s.length && s.charAt(i + 1) == '\'') {
              raw.append('\'')
              i += 2
            } else {
              closed = true
              tail = s.substring(i + 1)
            }
          } else {
            raw.append(c)
            i += 1
          }
        } else {
          if (c == '\\') {
            if (i + 1 < s.length) {
              raw.append(c).append(s.charAt(i + 1))
              i += 2
            } else error(lineNumber, "Unterminated quoted scalar")
          } else if (c == '"') {
            closed = true
            tail = s.substring(i + 1)
          } else {
            raw.append(c)
            i += 1
          }
        }
      }
      if (!closed) error(lineNumber, "Unterminated quoted scalar")
      val value = if (quote == '\'') raw.toString else unescapeDouble(raw.toString, lineNumber)
      (value, tail)
    }

    private def parseQuotedFromLines(initial: String, quote: Char, lineNumber: Int): String = {
      val raw         = new java.lang.StringBuilder
      var current     = initial
      var isFirst     = true
      var currentLine = lineNumber
      var closed      = false
      var skipLeading = false
      while (!closed) {
        var i = if (isFirst) 1 else 0
        if (!isFirst && skipLeading) {
          while (i < current.length && (current.charAt(i) == ' ' || current.charAt(i) == '\t')) i += 1
          skipLeading = false
        }
        while (i < current.length && !closed) {
          val c = current.charAt(i)
          if (quote == '\'') {
            if (c == '\'') {
              if (i + 1 < current.length && current.charAt(i + 1) == '\'') {
                raw.append('\'')
                i += 2
              } else {
                val tail = current.substring(i + 1)
                checkQuotedTail(tail, currentLine)
                closed = true
              }
            } else {
              raw.append(c)
              i += 1
            }
          } else {
            if (c == '\\') {
              if (i + 1 < current.length) {
                raw.append(c).append(current.charAt(i + 1))
                i += 2
              } else {
                skipLeading = true
                i += 1
              }
            } else if (c == '"') {
              val tail = current.substring(i + 1)
              checkQuotedTail(tail, currentLine)
              closed = true
            } else {
              raw.append(c)
              i += 1
            }
          }
        }
        if (!closed) {
          if (lineIdx >= lines.length) error(lineNumber, "Unterminated quoted scalar")
          if (!skipLeading) raw.append('\n')
          current = lines(lineIdx)
          currentLine = lineIdx
          lineIdx += 1
          isFirst = false
        }
      }
      val folded = foldQuotedText(raw.toString)
      if (quote == '\'') folded else unescapeDouble(folded, lineNumber)
    }

    private def checkQuotedTail(tail: String, lineNumber: Int): Unit = {
      val trimmed = tail.trim
      if (trimmed.nonEmpty) {
        if (!(tail.startsWith(" ") || tail.startsWith("\t")) || !trimmed.startsWith("#"))
          error(lineNumber, "Unexpected content after closing quote")
      }
    }

    private def foldQuotedText(text: String): String = {
      if (text.indexOf('\n') < 0) return text
      val rawLines = text.split("\n", -1)
      val parts    = new Array[String](rawLines.length)
      var i        = 0
      while (i < rawLines.length) {
        val l        = rawLines(i)
        val stripped =
          if (i == 0) rstrip(l)
          else if (i == rawLines.length - 1) lstrip(l)
          else l.trim
        parts(i) = stripped
        i += 1
      }
      val sb            = new java.lang.StringBuilder
      var pendingBlanks = 0
      var any           = false
      i = 0
      while (i < parts.length) {
        val p = parts(i)
        if (p.isEmpty) pendingBlanks += 1
        else {
          if (any) {
            if (pendingBlanks > 0) {
              var k = 0
              while (k < pendingBlanks) { sb.append('\n'); k += 1 }
            } else sb.append(' ')
          } else if (pendingBlanks > 0) {
            var k = 0
            while (k < pendingBlanks) { sb.append('\n'); k += 1 }
          }
          sb.append(p)
          pendingBlanks = 0
          any = true
        }
        i += 1
      }
      if (pendingBlanks > 0) {
        var k = 0
        while (k < pendingBlanks) { sb.append('\n'); k += 1 }
      }
      sb.toString
    }

    private def rstrip(s: String): String = {
      var end = s.length
      while (end > 0 && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) end -= 1
      s.substring(0, end)
    }

    private def lstrip(s: String): String = {
      var i = 0
      while (i < s.length && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i += 1
      s.substring(i)
    }

    private def unescapeDouble(s: String, lineNumber: Int): String = {
      val len = s.length
      val sb  = new java.lang.StringBuilder(len)
      var i   = 0
      while (i < len) {
        val c = s.charAt(i)
        if (c == '\\') {
          if (i + 1 >= len) error(lineNumber, "Invalid trailing backslash in double-quoted scalar")
          val e = s.charAt(i + 1)
          e match {
            case 'n'  => sb.append('\n'); i += 2
            case 't'  => sb.append('\t'); i += 2
            case 'r'  => sb.append('\r'); i += 2
            case '\\' => sb.append('\\'); i += 2
            case '"'  => sb.append('"'); i += 2
            case '/'  => sb.append('/'); i += 2
            case 'b'  => sb.append('\b'); i += 2
            case 'f'  => sb.append('\f'); i += 2
            case 'a'  => sb.append('\u0007'); i += 2
            case 'v'  => sb.append('\u000b'); i += 2
            case 'e'  => sb.append('\u001b'); i += 2
            case '0'  => sb.append('\u0000'); i += 2
            case ' '  => sb.append(' '); i += 2
            case 'N'  => sb.append('\u0085'); i += 2
            case '_'  => sb.append('\u00a0'); i += 2
            case 'L'  => sb.append('\u2028'); i += 2
            case 'P'  => sb.append('\u2029'); i += 2
            case 'x'  =>
              if (i + 3 >= len) error(lineNumber, "Invalid \\x escape in double-quoted scalar")
              sb.append(parseHex(s.substring(i + 2, i + 4), lineNumber).toChar)
              i += 4
            case 'u' =>
              if (i + 5 >= len) error(lineNumber, "Invalid \\u escape in double-quoted scalar")
              val code = parseHex(s.substring(i + 2, i + 6), lineNumber)
              if (code >= 0xd800 && code <= 0xdbff) {
                if (i + 11 < len && s.charAt(i + 6) == '\\' && s.charAt(i + 7) == 'u') {
                  val low = parseHex(s.substring(i + 8, i + 12), lineNumber)
                  if (low < 0xdc00 || low > 0xdfff) error(lineNumber, "Invalid surrogate pair in double-quoted scalar")
                  sb.append(code.toChar).append(low.toChar)
                  i += 12
                } else error(lineNumber, "Unpaired high surrogate in double-quoted scalar")
              } else if (code >= 0xdc00 && code <= 0xdfff) {
                error(lineNumber, "Unpaired low surrogate in double-quoted scalar")
              } else {
                sb.append(code.toChar)
                i += 6
              }
            case 'U' =>
              if (i + 9 >= len) error(lineNumber, "Invalid \\U escape in double-quoted scalar")
              val code = parseHex(s.substring(i + 2, i + 10), lineNumber)
              if (code < 0 || code > 0x10ffff || (code >= 0xd800 && code <= 0xdfff))
                error(lineNumber, "Invalid Unicode code point in \\U escape")
              sb.appendCodePoint(code)
              i += 10
            case other => error(lineNumber, s"Invalid escape sequence '\\$other' in double-quoted scalar")
          }
        } else {
          sb.append(c)
          i += 1
        }
      }
      sb.toString
    }

    private def parseHex(hex: String, lineNumber: Int): Int = {
      var value = 0
      var i     = 0
      while (i < hex.length) {
        val c = hex.charAt(i)
        val d =
          if (c >= '0' && c <= '9') c - '0'
          else if (c >= 'a' && c <= 'f') c - 'a' + 10
          else if (c >= 'A' && c <= 'F') c - 'A' + 10
          else error(lineNumber, s"Invalid hexadecimal escape '$hex'")
        value = (value << 4) | d
        i += 1
      }
      value
    }

    // ------------------------------------------------------------------
    // Flow collections

    private def parseFlowFromInline(first: String, lineNumber: Int): Yaml = {
      val opening     = first.charAt(0)
      val combined    = new java.lang.StringBuilder
      val flow        = new FlowTracker
      var inSingle    = false
      var inDouble    = false
      var escaped     = false
      var closed      = false
      var tail        = ""
      var cursor      = lineIdx
      var current     = first
      var currentLine = lineNumber
      while (!closed) {
        var i    = 0
        var skip = false
        while (i < current.length && !closed && !skip) {
          val c = current.charAt(i)
          if (inDouble) {
            combined.append(c)
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == '"') inDouble = false
            i += 1
          } else if (inSingle) {
            if (c == '\'') {
              if (i + 1 < current.length && current.charAt(i + 1) == '\'') {
                combined.append(c).append(c)
                i += 2
              } else {
                combined.append(c)
                inSingle = false
                i += 1
              }
            } else {
              combined.append(c)
              i += 1
            }
          } else {
            if (c == '#' && (i == 0 || current.charAt(i - 1) == ' ' || current.charAt(i - 1) == '\t')) skip = true
            else {
              if (flow.opensQuote(c)) {
                if (c == '"') inDouble = true else inSingle = true
              }
              flow.advance(c)
              if (flow.depth > MaxDepth) error(currentLine, s"Maximum nesting depth $MaxDepth exceeded")
              combined.append(c)
              if (flow.depth == 0) {
                tail = current.substring(i + 1)
                closed = true
              }
              i += 1
            }
          }
        }
        if (!closed) {
          escaped = false
          flow.advance('\n')
          combined.append('\n')
          if (cursor >= lines.length)
            error(lineNumber, s"Unclosed flow ${if (opening == '[') "sequence" else "mapping"}")
          current = lines(cursor)
          currentLine = cursor
          cursor += 1
        }
      }
      lineIdx = cursor
      val trimmedTail = tail.trim
      if (trimmedTail.nonEmpty) {
        if (!(tail.startsWith(" ") || tail.startsWith("\t")) || !trimmedTail.startsWith("#"))
          error(currentLine, "Unexpected content after flow collection")
      }
      new FlowCharParser(combined.toString, lineNumber).parse()
    }

    private class FlowCharParser(s: String, startLine: Int) {
      private var i = 0

      private def fail(msg: String): Nothing = error(startLine, msg)

      private def isWs(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'

      private def skipWs(): Unit = while (i < s.length && isWs(s.charAt(i))) i += 1

      private def peek: Char = if (i < s.length) s.charAt(i) else '\u0000'

      def parse(): Yaml = {
        skipWs()
        if (i >= s.length) fail("Unexpected end of flow collection")
        val result = parseNode(stopAtColon = false)
        skipWs()
        if (i < s.length) fail(s"Unexpected character '${s.charAt(i)}' in flow collection")
        result
      }

      private def parseNode(stopAtColon: Boolean): Yaml = {
        skipWs()
        if (i >= s.length) fail("Unexpected end of flow collection")
        val c = s.charAt(i)
        if (c == '[') parseSeq()
        else if (c == '{') parseMap()
        else if (c == '"') parseDoubleQuoted()
        else if (c == '\'') parseSingleQuoted()
        else if (c == '!') parseTagged(stopAtColon)
        else if (c == '&') fail("Anchors are not supported")
        else if (c == '*') fail("Aliases are not supported")
        else parsePlainFlow(stopAtColon, tagged = false)
      }

      private def parseTagged(stopAtColon: Boolean): Yaml = {
        var p = i
        while (
          p < s.length && !isWs(s.charAt(p)) && s.charAt(p) != '[' && s.charAt(p) != ']' && s.charAt(p) != '{' && s
            .charAt(p) != '}' && s.charAt(p) != ','
        )
          p += 1
        val token = s.substring(i, p)
        val tag   = parseTag(token, startLine)
        i = p
        skipWs()
        if (i >= s.length || s.charAt(i) == ',' || s.charAt(i) == ']' || s.charAt(i) == '}')
          fail(s"Expected a scalar after tag '$token'")
        val c           = s.charAt(i)
        val value: Yaml =
          if (c == '"') parseDoubleQuoted()
          else if (c == '\'') parseSingleQuoted()
          else if (c == '!' || c == '&' || c == '*') fail(s"Unexpected token after tag '$token'")
          else if (c == '[' || c == '{') fail(s"A scalar tag '$token' cannot be applied to a collection")
          else parsePlainFlow(stopAtColon, tagged = true)
        tag match {
          case YamlTag.Null =>
            value match {
              case _: Yaml.Scalar => Yaml.NullValue
              case _              => fail(s"A scalar tag '$token' cannot be applied to a collection")
            }
          case _ =>
            value match {
              case Yaml.Scalar(v, _) => new Yaml.Scalar(v, Some(tag))
              case _                 => fail(s"A scalar tag '$token' cannot be applied to a collection")
            }
        }
      }

      private def parseSeq(): Yaml = {
        i += 1
        skipWs()
        if (peek == ']') {
          i += 1
          return Yaml.Sequence.empty
        }
        val elements = ChunkBuilder.make[Yaml]()
        var done     = false
        while (!done) {
          skipWs()
          if (i >= s.length) fail("Unclosed flow sequence")
          if (peek == ']') {
            i += 1
            done = true
          } else {
            elements.addOne(parseNode(stopAtColon = false))
            skipWs()
            if (peek == ',') {
              i += 1
              skipWs()
              if (peek == ']') {
                i += 1
                done = true
              }
            } else if (peek == ']') {
              i += 1
              done = true
            } else fail("Expected ',' or ']' in flow sequence")
          }
        }
        new Yaml.Sequence(elements.result())
      }

      private def parseMap(): Yaml = {
        i += 1
        skipWs()
        if (peek == '}') {
          i += 1
          return Yaml.Mapping.empty
        }
        val entries = ChunkBuilder.make[(Yaml, Yaml)]()
        val seen    = new HashSet[String]()
        var done    = false
        while (!done) {
          skipWs()
          if (i >= s.length) fail("Unclosed flow mapping")
          if (peek == '}') {
            i += 1
            done = true
          } else {
            val key = parseNode(stopAtColon = true)
            val sig = keySignature(key)
            if (!seen.add(sig)) fail(s"Duplicate mapping key '${truncate(sig)}'")
            skipWs()
            if (peek != ':') fail("Expected ':' in flow mapping")
            i += 1
            skipWs()
            val value =
              if (i >= s.length) fail("Unclosed flow mapping")
              else if (peek == ',' || peek == '}') Yaml.NullValue
              else parseNode(stopAtColon = false)
            entries.addOne((key, value))
            skipWs()
            if (peek == ',') {
              i += 1
              skipWs()
              if (peek == '}') {
                i += 1
                done = true
              }
            } else if (peek == '}') {
              i += 1
              done = true
            } else fail("Expected ',' or '}' in flow mapping")
          }
        }
        new Yaml.Mapping(entries.result())
      }

      private def parseDoubleQuoted(): Yaml = {
        i += 1
        var escaped = false
        var closed  = false
        val raw     = new java.lang.StringBuilder
        while (i < s.length && !closed) {
          val c = s.charAt(i)
          if (escaped) {
            if (c == '\n') {
              i += 1
              while (i < s.length && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i += 1
            } else {
              raw.append('\\').append(c)
              i += 1
            }
            escaped = false
          } else if (c == '\\') {
            escaped = true
            i += 1
          } else if (c == '"') {
            closed = true
            i += 1
          } else {
            raw.append(c)
            i += 1
          }
        }
        if (!closed) fail("Unterminated double-quoted scalar")
        val folded = foldQuotedText(raw.toString)
        val value  = unescapeDouble(folded, startLine)
        new Yaml.Scalar(value, YamlJsonInterop.stringTagIfAmbiguous(value))
      }

      private def parseSingleQuoted(): Yaml = {
        i += 1
        val raw    = new java.lang.StringBuilder
        var closed = false
        while (i < s.length && !closed) {
          val c = s.charAt(i)
          if (c == '\'') {
            if (i + 1 < s.length && s.charAt(i + 1) == '\'') {
              raw.append('\'')
              i += 2
            } else {
              closed = true
              i += 1
            }
          } else {
            raw.append(c)
            i += 1
          }
        }
        if (!closed) fail("Unterminated single-quoted scalar")
        val value = foldQuotedText(raw.toString)
        new Yaml.Scalar(value, YamlJsonInterop.stringTagIfAmbiguous(value))
      }

      private def parsePlainFlow(stopAtColon: Boolean, tagged: Boolean): Yaml = {
        val start = i
        var done  = false
        while (i < s.length && !done) {
          val c = s.charAt(i)
          if (c == ',' || c == ']' || c == '}') done = true
          else if (stopAtColon && c == ':') done = true
          else i += 1
        }
        val raw = s.substring(start, i).trim
        if (raw.isEmpty) fail("Empty value in flow collection")
        val text =
          if (raw.indexOf('\n') < 0) raw
          else foldQuotedText(raw)
        if (!tagged && (text == "null" || text == "~")) Yaml.NullValue
        else {
          validatePlain(text, startLine)
          new Yaml.Scalar(text)
        }
      }
    }
  }
}
