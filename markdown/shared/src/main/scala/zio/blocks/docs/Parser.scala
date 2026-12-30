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

package zio.blocks.docs

import zio.blocks.chunk.Chunk

/**
 * Reads GitHub Flavored Markdown text into a [[Doc]].
 *
 * [[Parser.parse]] is a small line-based parser, not a full CommonMark
 * implementation. It returns a [[ParseError]] for the cases listed on
 * [[ParseError]]; every other input gives a `Doc`, with anything it does not
 * understand kept as plain text.
 *
 * ==What it reads==
 *   - ATX headings, `#` to `######`. A closing run of `#` is dropped, even
 *     without a space before it (`# C#` reads as `C`), but not when spaces
 *     follow it (`## x ### ` keeps `x ###`). A line that starts with one to six
 *     `#` and has no space after them becomes a level-1 heading holding the
 *     whole line as text.
 *   - Fenced code blocks opened with backticks or tildes. The info string is
 *     the rest of the opening line, trimmed.
 *   - Thematic breaks: three or more `-`, `*` or `_` of one kind, with optional
 *     spaces between them.
 *   - Block quotes, with other blocks (including nested quotes) inside. Every
 *     line of a quote needs its own `>`.
 *   - Bullet lists (`-`, `*`, `+`) and ordered lists (`1.`). An item continues
 *     on the following lines while they are indented by at least two spaces.
 *     Task items (`[ ]`, `[x]`, `[X]`) are read in bullet lists only.
 *   - Tables: a header row with a `|`, then a delimiter row whose cells are
 *     `---`, `:---`, `---:` or `:---:` (at least three dashes), then rows for
 *     as long as lines contain a `|`.
 *   - HTML blocks, and inline HTML. A line that starts with an HTML tag, or
 *     with a `<` that has no `>` after it on the line, starts an HTML block,
 *     and the whole line belongs to the block.
 *   - Emphasis (`*a*`, `_a_`), strong (`**a**`, `__a__`), `***a***` as strong
 *     emphasis, strikethrough (`~~a~~`), code spans, links and images with an
 *     optional title in double quotes, `<url>` and `<email>` autolinks, bare
 *     `http://` and `https://` addresses, backslash escapes for ASCII
 *     punctuation (`\*`, `\_`, ...), and hard breaks (two trailing spaces or a
 *     backslash).
 *
 * ==What it does not read==
 *   - Setext headings, indented code blocks, link reference definitions and
 *     lazy continuation lines in a quote.
 *   - Nested lists: an indented `- b` under `- a` is a sibling item, not a
 *     child.
 *   - Loose lists: a blank line ends a list, so the next item starts a new list
 *     (an ordered one starts at its own number). Lists are always tight.
 *   - YAML frontmatter. A text whose first line is `---`, that has another
 *     `---` line below it, and whose lines between look like YAML (`key: value`
 *     lines, indented or list lines, comments or blanks) is rejected. A
 *     thematic break at the start with prose between it and the next one is
 *     read normally.
 *   - A `\|` inside a table cell: it still splits the cell.
 *
 * Some inputs read differently from what you may expect. An asterisk inside a
 * word starts emphasis (`2*3*4` has emphasized `3`), while an underscore
 * between two letters or digits does not (`snake_case_name` stays text). A bare
 * address stops before trailing punctuation (`.`, `,`, `;`, `:`, `!`, `?`, `'`,
 * `"`, `*`, `_`, `~` and an unmatched `)`), and `<b>hi</b> there` at the start
 * of a line is one HTML block, not a paragraph. U+0000 is replaced with U+FFFD,
 * as CommonMark requires for security. Block quotes and list items nested
 * deeper than 100 levels give a `Left`, as does an ordered-list marker above
 * 2147483647 (`2147483648. a`).
 *
 * @example
 *   {{{
 * val markdown = "# Release 1.4\n\n- Faster startup\n- Fixed `--dry-run`"
 *
 * val doc = Parser.parse(markdown).toOption.get
 * val kinds = doc.blocks.map(_.productPrefix)
 * // Chunk(Heading,BulletList)
 * val html = doc.toHtmlFragment
 * // <h1>Release 1.4</h1><ul><li><p>Faster startup</p></li><li><p>Fixed <code>--dry-run</code></p></li></ul>
 *   }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/docs/ Docs]]
 */
object Parser {

  /** The deepest nesting of block quotes and list items the parser accepts. */
  private val MaxNestingDepth: Int = 100

  private val NestingErrorMessage: String = s"Nesting too deep (max is $MaxNestingDepth)"

  private def isNestingError(err: ParseError): Boolean = err.message == NestingErrorMessage

  /**
   * Parses a markdown string into a Doc.
   *
   * The input is split on `\n`, so a `\r` left by Windows line endings stays at
   * the end of the text of each line. The document's metadata is always empty.
   *
   * @param input
   *   The markdown string to parse
   * @return
   *   Either a [[ParseError]] with position info, or the parsed [[Doc]]
   *
   * @example
   *   {{{
   * val ok = Parser.parse("# Hello")
   * val count = ok.map(_.blocks.size)
   * // Right(1)
   *
   * val failed = Parser.parse("```\ncode")
   * val message = failed.left.map(err => s"line \${err.line}: \${err.message}")
   * // Left(line 2: Unclosed code fence)
   *   }}}
   */
  def parse(input: String): Either[ParseError, Doc] = {
    val sanitized = input.replace("\u0000", "\uFFFD")
    val state     = new ParserState(sanitized)
    state.parseDocument()
  }

  private class ParserState(input: String, depth: Int = 0) {
    private val lines: Array[String] = input.split("\n", -1)
    private var lineIndex: Int       = 0

    private def nestingError(): ParseError =
      ParseError(NestingErrorMessage, lineIndex + 1, 1, currentLine)

    def parseDocument(): Either[ParseError, Doc] =
      for {
        _      <- checkFrontmatter()
        blocks <- parseBlocks()
      } yield Doc(blocks)

    private def checkFrontmatter(): Either[ParseError, Unit] =
      if (lines.nonEmpty && lines(0).trim == "---") {
        var i       = 1
        var endLine = -1
        while (i < lines.length && endLine < 0) {
          if (lines(i).trim == "---") endLine = i
          i += 1
        }
        if (endLine > 1 && looksLikeYaml(lines.slice(1, endLine))) {
          Left(ParseError("Frontmatter is not supported", 1, 1, lines(0)))
        } else {
          Right(())
        }
      } else {
        Right(())
      }

    private def looksLikeYaml(lines: Array[String]): Boolean = {
      def isKeyLine(line: String): Boolean = {
        val trimmed = line.trim
        trimmed.nonEmpty && !trimmed.startsWith("#") &&
        trimmed.matches("""(?:"[^"]*"|'[^']*'|[A-Za-z0-9_.-]+)\s*:.*""")
      }
      def isListItem(line: String): Boolean = line.trim.startsWith("- ")
      def isYamlLine(line: String): Boolean = {
        val trimmed = line.trim
        trimmed.isEmpty || trimmed.startsWith("#") || line.startsWith(" ") || line.startsWith("\t") ||
        isListItem(line) || isKeyLine(line)
      }
      lines.nonEmpty && lines.exists(line => isKeyLine(line) || isListItem(line)) && lines.forall(isYamlLine)
    }

    private def parseBlocks(): Either[ParseError, Chunk[Block]] = {
      val blocks = Chunk.newBuilder[Block]

      while (lineIndex < lines.length) {
        skipBlankLines()
        if (lineIndex < lines.length) {
          parseBlock() match {
            case Left(err)    => return Left(err)
            case Right(block) => blocks += block
          }
        }
      }

      Right(blocks.result())
    }

    private def skipBlankLines(): Unit =
      while (lineIndex < lines.length && lines(lineIndex).trim.isEmpty) {
        lineIndex += 1
      }

    private def currentLine: String =
      if (lineIndex < lines.length) lines(lineIndex) else ""

    private def parseBlock(): Either[ParseError, Block] = {
      val line = currentLine

      if (line.startsWith("#")) {
        parseHeading()
      } else if (line.startsWith("```") || line.startsWith("~~~")) {
        parseCodeBlock()
      } else if (isThematicBreak(line)) {
        lineIndex += 1
        Right(ThematicBreak)
      } else if (line.startsWith(">")) {
        parseBlockQuote()
      } else if (isBulletListItem(line)) {
        parseBulletList()
      } else if (isOrderedListItem(line)) {
        parseOrderedList()
      } else if (isTableStart()) {
        parseTable()
      } else if (line.startsWith("<") && isHtmlBlockStart(line)) {
        parseHtmlBlock()
      } else {
        parseParagraph()
      }
    }

    private def parseHeading(): Either[ParseError, Heading] = {
      val line   = currentLine
      val hashes = line.takeWhile(_ == '#')
      val level  = hashes.length

      if (level > 6) {
        return Left(ParseError(s"Invalid heading level: $level (max is 6)", lineIndex + 1, 1, line))
      }

      HeadingLevel.fromInt(level) match {
        case None =>
          Left(ParseError(s"Invalid heading level: $level", lineIndex + 1, 1, line))
        case Some(headingLevel) =>
          val rest = line.drop(level)
          if (rest.nonEmpty && rest.head != ' ') {
            lineIndex += 1
            val inlines = parseInlines(line)
            Right(Heading(HeadingLevel.H1, Chunk(Paragraph(inlines).content: _*)))
          } else {
            var content = rest.dropWhile(_ == ' ')
            content = content.reverse.dropWhile(_ == '#').dropWhile(_ == ' ').reverse
            lineIndex += 1
            val inlines = parseInlines(content)
            Right(Heading(headingLevel, inlines))
          }
      }
    }

    private def parseCodeBlock(): Either[ParseError, CodeBlock] = {
      val startLine  = currentLine
      val fenceChar  = startLine.head
      val fenceCount = startLine.takeWhile(_ == fenceChar).length
      val info       = startLine.drop(fenceCount).trim
      val infoOpt    = if (info.isEmpty) None else Some(info)

      lineIndex += 1
      val codeLines = Chunk.newBuilder[String]

      while (lineIndex < lines.length) {
        val line = currentLine
        if (line.startsWith(fenceChar.toString * fenceCount) && line.trim == fenceChar.toString * fenceCount) {
          lineIndex += 1
          return Right(CodeBlock(infoOpt, codeLines.result().toList.mkString("\n")))
        }
        codeLines += line
        lineIndex += 1
      }

      Left(ParseError("Unclosed code fence", lineIndex, 1, startLine))
    }

    private def isThematicBreak(line: String): Boolean = {
      val trimmed = line.trim
      if (trimmed.length < 3) return false

      val chars = trimmed.filterNot(_ == ' ')
      if (chars.length < 3) return false

      val first = chars.head
      (first == '-' || first == '*' || first == '_') && chars.forall(_ == first)
    }

    private def parseBlockQuote(): Either[ParseError, BlockQuote] = {
      if (depth >= MaxNestingDepth) return Left(nestingError())

      val quoteLines = Chunk.newBuilder[String]

      while (lineIndex < lines.length && currentLine.startsWith(">")) {
        val line    = currentLine
        val content = if (line.length > 1 && line(1) == ' ') line.drop(2) else line.drop(1)
        quoteLines += content
        lineIndex += 1
      }

      val innerInput = quoteLines.result().toList.mkString("\n")
      val innerState = new ParserState(innerInput, depth + 1)
      innerState.parseBlocks().map(blocks => BlockQuote(blocks))
    }

    private def isBulletListItem(line: String): Boolean = {
      val trimmed = line.dropWhile(_ == ' ')
      if (trimmed.isEmpty) return false
      val marker = trimmed.head
      (marker == '-' || marker == '*' || marker == '+') &&
      trimmed.length > 1 && trimmed(1) == ' '
    }

    private def isOrderedListItem(line: String): Boolean = {
      val trimmed = line.dropWhile(_ == ' ')
      val digits  = trimmed.takeWhile(_.isDigit)
      digits.nonEmpty && trimmed.length > digits.length &&
      trimmed(digits.length) == '.' &&
      trimmed.length > digits.length + 1 &&
      trimmed(digits.length + 1) == ' '
    }

    private def parseBulletList(): Either[ParseError, BulletList] = {
      if (depth >= MaxNestingDepth) return Left(nestingError())

      val items = Chunk.newBuilder[ListItem]

      while (lineIndex < lines.length && isBulletListItem(currentLine)) {
        val line    = currentLine
        val trimmed = line.dropWhile(_ == ' ')
        val content = trimmed.drop(2)

        val (checked, itemContent) = parseTaskListMarker(content)

        lineIndex += 1

        val continuationLines = Chunk.newBuilder[String]
        continuationLines += itemContent

        while (lineIndex < lines.length && isListContinuation(currentLine)) {
          continuationLines += currentLine.dropWhile(_ == ' ')
          lineIndex += 1
        }

        val itemText    = continuationLines.result().toList.mkString("\n")
        val innerState  = new ParserState(itemText, depth + 1)
        val innerBlocks = innerState.parseBlocks() match {
          case Right(blocks)                    => blocks
          case Left(err) if isNestingError(err) => return Left(err)
          case Left(_)                          => Chunk.empty
        }

        val finalBlocks =
          if (innerBlocks.isEmpty) Chunk(Paragraph(parseInlines(itemText)))
          else innerBlocks

        items += ListItem(finalBlocks, checked)
      }

      Right(BulletList(items.result(), tight = true))
    }

    private def parseTaskListMarker(content: String): (Option[Boolean], String) =
      if (content.startsWith("[ ] ")) {
        (Some(false), content.drop(4))
      } else if (content.startsWith("[x] ") || content.startsWith("[X] ")) {
        (Some(true), content.drop(4))
      } else {
        (None, content)
      }

    private def isListContinuation(line: String): Boolean = {
      val trimmed = line.dropWhile(_ == ' ')
      trimmed.nonEmpty &&
      !isBulletListItem(line) &&
      !isOrderedListItem(line) &&
      line.startsWith("  ")
    }

    private def parseOrderedList(): Either[ParseError, OrderedList] = {
      if (depth >= MaxNestingDepth) return Left(nestingError())

      val items = Chunk.newBuilder[ListItem]
      var start = 1

      var first = true
      while (lineIndex < lines.length && isOrderedListItem(currentLine)) {
        val line    = currentLine
        val trimmed = line.dropWhile(_ == ' ')
        val digits  = trimmed.takeWhile(_.isDigit)
        val num     = digits.toIntOption match {
          case Some(value) => value
          case None        => return Left(ParseError(s"Invalid ordered list start: $digits", lineIndex + 1, 1, line))
        }

        if (first) {
          start = num
          first = false
        }

        val content = trimmed.drop(digits.length + 2)
        lineIndex += 1

        val continuationLines = Chunk.newBuilder[String]
        continuationLines += content

        while (lineIndex < lines.length && isListContinuation(currentLine)) {
          continuationLines += currentLine.dropWhile(_ == ' ')
          lineIndex += 1
        }

        val itemText    = continuationLines.result().toList.mkString("\n")
        val innerState  = new ParserState(itemText, depth + 1)
        val innerBlocks = innerState.parseBlocks() match {
          case Right(blocks)                    => blocks
          case Left(err) if isNestingError(err) => return Left(err)
          case Left(_)                          => Chunk.empty
        }

        val finalBlocks =
          if (innerBlocks.isEmpty) Chunk(Paragraph(parseInlines(itemText)))
          else innerBlocks

        items += ListItem(finalBlocks, None)
      }

      Right(OrderedList(start, items.result(), tight = true))
    }

    private def isTableStart(): Boolean =
      if (lineIndex + 1 >= lines.length) false
      else {
        val line1 = currentLine
        val line2 = lines(lineIndex + 1)
        line1.contains("|") && isTableDelimiterRow(line2)
      }

    private def isTableDelimiterRow(line: String): Boolean = {
      val trimmed = line.trim
      if (!trimmed.contains("|")) return false

      val cells = splitTableRow(trimmed)
      cells.forall { cell =>
        val c = cell.trim
        c.matches(":?-{3,}:?")
      }
    }

    private def splitTableRow(line: String): Array[String] = {
      var l = line.trim
      if (l.startsWith("|")) l = l.drop(1)
      if (l.endsWith("|")) l = l.dropRight(1)
      l.split("\\|").map(_.trim)
    }

    private def parseTable(): Either[ParseError, Table] = {
      val headerLine    = currentLine
      val delimiterLine = lines(lineIndex + 1)

      val headerCells = splitTableRow(headerLine).map(cell => parseInlines(cell))
      val header      = TableRow(Chunk.fromIterable(headerCells.toSeq))

      val alignments = splitTableRow(delimiterLine).map { cell =>
        val c = cell.trim
        if (c.startsWith(":") && c.endsWith(":")) Alignment.Center
        else if (c.startsWith(":")) Alignment.Left
        else if (c.endsWith(":")) Alignment.Right
        else Alignment.None
      }

      lineIndex += 2

      val rows = Chunk.newBuilder[TableRow]
      while (lineIndex < lines.length && currentLine.contains("|")) {
        val rowCells = splitTableRow(currentLine).map(cell => parseInlines(cell))
        rows += TableRow(Chunk.fromIterable(rowCells.toSeq))
        lineIndex += 1
      }

      Right(Table(header, Chunk.fromIterable(alignments.toSeq), rows.result()))
    }

    private def isHtmlBlockStart(line: String): Boolean = {
      val trimmed = line.trim
      if (!trimmed.startsWith("<")) return false

      val closeAngle = trimmed.indexOf('>')
      if (closeAngle < 0) return true

      val tagContent = trimmed.substring(1, closeAngle)

      if (tagContent.contains("@") && !tagContent.contains(" ")) return false
      if (tagContent.startsWith("http://") || tagContent.startsWith("https://")) return false

      val tagName = tagContent.takeWhile(c => c.isLetter || c == '/' || c == '!')
      (tagName.nonEmpty && tagName.head.isLetter) || tagName.startsWith("/") || tagName.startsWith("!")
    }

    private def parseHtmlBlock(): Either[ParseError, HtmlBlock] = {
      val htmlLines = Chunk.newBuilder[String]

      while (lineIndex < lines.length) {
        val line = currentLine
        htmlLines += line
        lineIndex += 1

        if (line.contains("</") || line.endsWith("/>") || line.trim.isEmpty) {
          if (lineIndex < lines.length && lines(lineIndex).trim.isEmpty) {
            return Right(HtmlBlock(htmlLines.result().toList.mkString("\n")))
          }
          if (line.trim.isEmpty || !lines.lift(lineIndex).exists(_.startsWith("<"))) {
            return Right(HtmlBlock(htmlLines.result().toList.mkString("\n")))
          }
        }
      }

      Right(HtmlBlock(htmlLines.result().toList.mkString("\n")))
    }

    private def parseParagraph(): Either[ParseError, Paragraph] = {
      val paraLines = Chunk.newBuilder[String]

      while (lineIndex < lines.length) {
        val line = currentLine
        if (line.trim.isEmpty) {
          lineIndex += 1
          val content = paraLines.result().toList
          return Right(Paragraph(parseInlinesWithBreaks(content)))
        }
        if (
          line.startsWith("#") || line.startsWith("```") || line.startsWith("~~~") ||
          line.startsWith(">") || isBulletListItem(line) || isOrderedListItem(line) ||
          isThematicBreak(line) || (line.startsWith("<") && isHtmlBlockStart(line))
        ) {
          val content = paraLines.result().toList
          return Right(Paragraph(parseInlinesWithBreaks(content)))
        }
        paraLines += line
        lineIndex += 1
      }

      val content = paraLines.result().toList
      Right(Paragraph(parseInlinesWithBreaks(content)))
    }

    private def parseInlinesWithBreaks(lines: List[String]): Chunk[Inline] = {
      val result   = Chunk.newBuilder[Inline]
      var prevLine = ""
      var first    = true

      for (line <- lines) {
        if (!first) {
          if (prevLine.endsWith("  ") || prevLine.endsWith("\\")) {
            result += HardBreak
          } else {
            result += SoftBreak
          }
        }

        val cleanLine =
          if (line.endsWith("  ")) line.dropRight(2)
          else if (line.endsWith("\\")) line.dropRight(1)
          else line

        result ++= parseInlines(cleanLine)
        prevLine = line
        first = false
      }

      result.result()
    }

    private def isAsciiPunctuation(c: Char): Boolean =
      (c >= '!' && c <= '/') || (c >= ':' && c <= '@') || (c >= '[' && c <= '`') || (c >= '{' && c <= '~')

    private def isIntrawordUnderscore(text: String, pos: Int, runLength: Int): Boolean =
      text.charAt(pos) == '_' && {
        val prev    = if (pos > 0) text.charAt(pos - 1) else '\u0000'
        val nextIdx = pos + runLength
        val next    = if (nextIdx < text.length) text.charAt(nextIdx) else '\u0000'
        prev.isLetterOrDigit && next.isLetterOrDigit
      }

    private def trimTrailingPunctuation(url: String): String = {
      var end      = url.length
      var continue = true
      while (continue && end > 0) {
        val c = url.charAt(end - 1)
        if (".,;:!?'\"*_~".indexOf(c) >= 0) {
          end -= 1
        } else if (c == ')') {
          val prefix = url.substring(0, end)
          if (prefix.count(_ == ')') > prefix.count(_ == '(')) end -= 1
          else continue = false
        } else {
          continue = false
        }
      }
      url.substring(0, end)
    }

    private def isEscapedAt(text: String, index: Int): Boolean = {
      var i     = index - 1
      var count = 0
      while (i >= 0 && text.charAt(i) == '\\') {
        count += 1
        i -= 1
      }
      count % 2 == 1
    }

    private def findUnescapedChar(text: String, ch: Char, from: Int): Int = {
      var idx = text.indexOf(ch, from)
      while (idx >= 0 && isEscapedAt(text, idx)) {
        idx = text.indexOf(ch, idx + 1)
      }
      idx
    }

    private def findUnescapedDelimiter(
      text: String,
      delimiter: String,
      startOffset: Int,
      checkUnderscore: Boolean
    ): Int = {
      var idx = text.indexOf(delimiter, startOffset)
      while (idx >= 0) {
        val valid = idx > startOffset && !isEscapedAt(text, idx) &&
          (!checkUnderscore || !isIntrawordUnderscore(text, idx, delimiter.length))
        if (valid) return idx
        idx = text.indexOf(delimiter, idx + 1)
      }
      -1
    }

    private def normalizeCodeSpan(raw: String): String =
      if (raw.length >= 2 && raw.startsWith(" ") && raw.endsWith(" ") && raw.exists(_ != ' '))
        raw.substring(1, raw.length - 1)
      else raw

    private def parseInlines(text: String): Chunk[Inline] = {
      val result = Chunk.newBuilder[Inline]
      var pos    = 0

      while (pos < text.length) {
        val remaining     = text.substring(pos)
        val underscoreRun = remaining.takeWhile(_ == '_').length

        if (underscoreRun > 0 && isIntrawordUnderscore(text, pos, underscoreRun)) {
          result += Text("_" * underscoreRun)
          pos += underscoreRun
        } else if (remaining.startsWith("\\") && remaining.length > 1 && isAsciiPunctuation(remaining.charAt(1))) {
          result += Text(remaining.charAt(1).toString)
          pos += 2
        } else if (remaining.startsWith("***") || remaining.startsWith("___")) {
          val marker = remaining.head
          val endIdx = findUnescapedDelimiter(remaining, marker.toString * 3, 3, marker == '_')
          if (endIdx > 3) {
            val inner = remaining.substring(3, endIdx)
            result += Strong(Chunk(Emphasis(parseInlines(inner))))
            pos += endIdx + 3
          } else {
            val endIdx2 = findUnescapedDelimiter(remaining, marker.toString * 2, 2, marker == '_')
            if (endIdx2 > 2) {
              val inner = remaining.substring(2, endIdx2)
              result += Strong(parseInlines(inner))
              pos += endIdx2 + 2
            } else {
              result += Text(marker.toString)
              pos += 1
            }
          }
        } else if (remaining.startsWith("**") || remaining.startsWith("__")) {
          val marker    = remaining.substring(0, 2)
          val markerCh  = remaining.head
          val endIdx    = findUnescapedDelimiter(remaining, marker, 2, markerCh == '_')
          val hasTriple = endIdx > 2 && endIdx + 2 < remaining.length && remaining(endIdx + 2) == markerCh
          if (hasTriple) {
            val inner = remaining.substring(2, endIdx + 1)
            result += Strong(parseInlines(inner))
            pos += endIdx + 3
          } else if (endIdx > 2) {
            val inner = remaining.substring(2, endIdx)
            result += Strong(parseInlines(inner))
            pos += endIdx + 2
          } else {
            result += Text(marker)
            pos += 2
          }
        } else if (remaining.startsWith("~~")) {
          val endIdx = findUnescapedDelimiter(remaining, "~~", 2, checkUnderscore = false)
          if (endIdx > 2) {
            val inner = remaining.substring(2, endIdx)
            result += Strikethrough(parseInlines(inner))
            pos += endIdx + 2
          } else {
            result += Text("~~")
            pos += 2
          }
        } else if (remaining.startsWith("*") || remaining.startsWith("_")) {
          val marker = remaining.head
          val endIdx = findUnescapedDelimiter(remaining, marker.toString, 1, marker == '_')
          if (endIdx > 1) {
            val inner = remaining.substring(1, endIdx)
            result += Emphasis(parseInlines(inner))
            pos += endIdx + 1
          } else {
            result += Text(marker.toString)
            pos += 1
          }
        } else if (remaining.startsWith("``")) {
          val backtickCount = remaining.takeWhile(_ == '`').length
          val afterOpening  = remaining.drop(backtickCount)
          val endIdx        = afterOpening.indexOf("`" * backtickCount)
          if (endIdx >= 0) {
            val code = normalizeCodeSpan(afterOpening.substring(0, endIdx))
            result += Code(code)
            pos += backtickCount + endIdx + backtickCount
          } else {
            result += Text("`" * backtickCount)
            pos += backtickCount
          }
        } else if (remaining.startsWith("`")) {
          val endIdx = remaining.indexOf('`', 1)
          if (endIdx > 1) {
            val code = normalizeCodeSpan(remaining.substring(1, endIdx))
            result += Code(code)
            pos += endIdx + 1
          } else {
            result += Text("`")
            pos += 1
          }
        } else if (remaining.startsWith("![")) {
          val closeBracket = findUnescapedChar(remaining, ']', 2)
          if (closeBracket > 2 && remaining.length > closeBracket + 1 && remaining(closeBracket + 1) == '(') {
            val closeParen = findUnescapedChar(remaining, ')', closeBracket + 2)
            if (closeParen > closeBracket + 2) {
              val alt          = remaining.substring(2, closeBracket)
              val urlPart      = remaining.substring(closeBracket + 2, closeParen)
              val (url, title) = parseUrlAndTitle(urlPart)
              result += Image(alt, url, title)
              pos += closeParen + 1
            } else {
              result += Text("!")
              pos += 1
            }
          } else {
            result += Text("!")
            pos += 1
          }
        } else if (remaining.startsWith("[")) {
          val closeBracket = findUnescapedChar(remaining, ']', 1)
          if (closeBracket > 1 && remaining.length > closeBracket + 1 && remaining(closeBracket + 1) == '(') {
            val closeParen = findUnescapedChar(remaining, ')', closeBracket + 2)
            if (closeParen > closeBracket + 2) {
              val linkText     = remaining.substring(1, closeBracket)
              val urlPart      = remaining.substring(closeBracket + 2, closeParen)
              val (url, title) = parseUrlAndTitle(urlPart)
              result += Link(parseInlines(linkText), url, title)
              pos += closeParen + 1
            } else {
              result += Text("[")
              pos += 1
            }
          } else {
            result += Text("[")
            pos += 1
          }
        } else if (remaining.startsWith("<")) {
          val closeAngle = remaining.indexOf('>', 1)
          if (closeAngle > 1) {
            val content = remaining.substring(1, closeAngle)
            if (content.contains("@") && !content.contains(" ")) {
              result += Autolink(content, isEmail = true)
              pos += closeAngle + 1
            } else if (content.startsWith("http://") || content.startsWith("https://")) {
              result += Autolink(content, isEmail = false)
              pos += closeAngle + 1
            } else {
              result += HtmlInline(remaining.substring(0, closeAngle + 1))
              pos += closeAngle + 1
            }
          } else {
            result += Text("<")
            pos += 1
          }
        } else if (remaining.startsWith("https://") || remaining.startsWith("http://")) {
          val urlEnd  = remaining.indexWhere(c => c == ' ' || c == '\n' || c == '\t', 0)
          val rawUrl  = if (urlEnd > 0) remaining.substring(0, urlEnd) else remaining
          val trimmed = trimTrailingPunctuation(rawUrl)
          val url     = if (trimmed.isEmpty) rawUrl else trimmed
          result += Autolink(url, isEmail = false)
          pos += url.length
        } else {
          val nextSpecial = findNextSpecial(remaining)
          if (nextSpecial > 0) {
            result += Text(remaining.substring(0, nextSpecial))
            pos += nextSpecial
          } else if (nextSpecial == 0) {
            result += Text(remaining.head.toString)
            pos += 1
          } else {
            result += Text(remaining)
            pos = text.length
          }
        }
      }

      mergeAdjacentText(result.result())
    }

    private def unescapeMarkdown(text: String): String = {
      val sb = new StringBuilder(text.length)
      var i  = 0
      while (i < text.length) {
        val c = text.charAt(i)
        if (c == '\\' && i + 1 < text.length && isAsciiPunctuation(text.charAt(i + 1))) {
          sb.append(text.charAt(i + 1))
          i += 2
        } else {
          sb.append(c)
          i += 1
        }
      }
      sb.toString
    }

    private def parseUrlAndTitle(urlPart: String): (String, Option[String]) = {
      val trimmed  = urlPart.trim
      var quoteIdx = -1
      var i        = 0
      while (i < trimmed.length && quoteIdx < 0) {
        if (trimmed.charAt(i) == '"' && !isEscapedAt(trimmed, i)) quoteIdx = i
        i += 1
      }
      if (quoteIdx > 0) {
        val urlRaw   = trimmed.substring(0, quoteIdx).trim
        var titleEnd = -1
        i = trimmed.length - 1
        while (i > quoteIdx && titleEnd < 0) {
          if (trimmed.charAt(i) == '"' && !isEscapedAt(trimmed, i)) titleEnd = i
          i -= 1
        }
        if (titleEnd > quoteIdx) {
          val title = trimmed.substring(quoteIdx + 1, titleEnd)
          (unescapeMarkdown(urlRaw), Some(unescapeMarkdown(title)))
        } else {
          (unescapeMarkdown(trimmed), None)
        }
      } else {
        (unescapeMarkdown(trimmed), None)
      }
    }

    private def findNextSpecial(text: String): Int = {
      var i = 0
      while (i < text.length) {
        val c = text(i)
        if (c == '\\' || c == '*' || c == '_' || c == '`' || c == '[' || c == '!' || c == '<' || c == '~') {
          return i
        }
        if (i + 6 < text.length && text.substring(i, i + 7) == "http://") {
          return i
        }
        if (i + 7 < text.length && text.substring(i, i + 8) == "https://") {
          return i
        }
        i += 1
      }
      -1
    }

    private def mergeAdjacentText(inlines: Chunk[Inline]): Chunk[Inline] = {
      if (inlines.isEmpty) return inlines

      val result     = Chunk.newBuilder[Inline]
      val pending    = new StringBuilder
      var hasPending = false

      def flush(): Unit =
        if (hasPending) {
          result += Text(pending.toString)
          pending.clear()
          hasPending = false
        }

      for (inline <- inlines) {
        inline match {
          case Text(value) =>
            pending.append(value)
            hasPending = true
          case other =>
            flush()
            result += other
        }
      }

      flush()
      result.result()
    }
  }
}
