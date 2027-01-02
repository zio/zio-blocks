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

package zio.blocks.config.hocon

/**
 * A hand-written, zero-dependency HOCON parser suitable for JVM and Scala.js.
 *
 * Two-pass approach:
 *   1. Parse text into a raw AST that may contain unresolved substitutions.
 *   2. Resolve substitutions in a second pass, detecting circular references.
 */
object HoconParser {

  private[hocon] val MaxNestingDepth: Int   = 256
  private[hocon] val MaxExpandedChars: Long = 1024L * 1024L

  private final class ExpansionBudget(var remaining: Long)

  private[hocon] final case class IncludedResource(
    content: String,
    includeResolver: String => Option[IncludedResource] = _ => None
  )

  /**
   * Parse a HOCON string and return the resolved AST. Objects, arrays and
   * dotted key paths nested deeper than `MaxNestingDepth` (256) containers, and
   * substitution chains longer than that, are rejected with an error instead of
   * overflowing the stack. The values that substitutions expand to are limited
   * to a total of 1 MiB: each substitution is charged for its keys and text,
   * and at least 1 for every value in it, including empty strings, arrays and
   * objects.
   *
   * @param includeCallback
   *   returns the text of the resource named in an `include "file"` directive,
   *   or `None` to skip the include without an error. The default skips every
   *   include. Includes inside text the callback returns are skipped, a known
   *   bug.
   */
  def parse(
    input: String,
    includeCallback: String => Option[String] = _ => None
  ): Either[HoconError, HoconValue] =
    parse(input, includeCallback, MaxNestingDepth)

  /**
   * Like `parse`, with `maxNestingDepth` as the maximum number of nested
   * objects/arrays, dotted key-path segments and substitution-chain links. A
   * value of 0 or less fails with a [[HoconError]].
   */
  def parse(
    input: String,
    includeCallback: String => Option[String],
    maxNestingDepth: Int
  ): Either[HoconError, HoconValue] =
    parseWithResolver(
      input,
      resource => includeCallback(resource).map(content => IncludedResource(content)),
      maxNestingDepth
    )

  private[hocon] def parseWithResolver(
    input: String,
    includeResolver: String => Option[IncludedResource]
  ): Either[HoconError, HoconValue] =
    parseWithResolver(input, includeResolver, MaxNestingDepth)

  private[hocon] def parseWithResolver(
    input: String,
    includeResolver: String => Option[IncludedResource],
    maxNestingDepth: Int
  ): Either[HoconError, HoconValue] =
    if (maxNestingDepth <= 0)
      Left(HoconError(s"maxNestingDepth must be positive (got $maxNestingDepth)", 0, 0))
    else {
      val normalized = input.replace("\r\n", "\n").replace("\r", "\n")
      val lexer      = new Lexer(normalized, maxNestingDepth)
      try {
        val raw = lexer.parseRoot(includeResolver)
        resolve(raw, maxNestingDepth).left.map { msg =>
          HoconError(msg, 0, 0)
        }
      } catch {
        case e: HoconError => Left(e)
      }
    }

  // ── Internal AST that may contain unresolved substitutions ──────────

  private sealed trait RawValue
  private case class RawObj(fields: Seq[(String, RawValue, Boolean)]) extends RawValue // Boolean = isAppend (+=)
  private case class RawArr(elements: Seq[RawValue])                  extends RawValue
  private case class RawStr(value: String)                            extends RawValue
  private case class RawNum(value: Double)                            extends RawValue
  private case class RawBool(value: Boolean)                          extends RawValue
  private case object RawNull                                         extends RawValue
  private case class RawSubst(path: String, optional: Boolean)        extends RawValue
  private case class RawConcat(parts: Seq[RawValue])                  extends RawValue

  // ── Lexer / Parser (pass 1) ────────────────────────────────────────

  private class Lexer(input: String, maxNestingDepth: Int) {
    private val len: Int   = input.length
    private var pos: Int   = 0
    private var depth: Int = 0

    private def ch: Char     = if (pos < len) input.charAt(pos) else '\u0000'
    private def eof: Boolean = pos >= len

    private def lineCol: (Int, Int) = {
      var line = 1
      var col  = 1
      var i    = 0
      while (i < pos && i < len) {
        if (input.charAt(i) == '\n') { line += 1; col = 1 }
        else col += 1
        i += 1
      }
      (line, col)
    }

    private def error(msg: String): Nothing = {
      val (l, c) = lineCol
      throw HoconError(msg, l, c)
    }

    // ── Whitespace / comment helpers ──────────────────────────────────

    private def skipWhitespaceAndComments(): Unit =
      while (!eof) {
        val c = ch
        if (c == ' ' || c == '\t' || c == '\n') { pos += 1 }
        else if (c == '#') skipToEndOfLine()
        else if (c == '/' && pos + 1 < len && input.charAt(pos + 1) == '/') skipToEndOfLine()
        else return
      }

    private def skipToEndOfLine(): Unit = {
      while (!eof && ch != '\n') pos += 1
      if (!eof) pos += 1 // skip the \n
    }

    private def skipComma(): Unit = {
      skipWhitespaceAndComments()
      if (!eof && ch == ',') pos += 1
    }

    // ── Root parsing ─────────────────────────────────────────────────

    def parseRoot(includeResolver: String => Option[IncludedResource]): RawValue = {
      skipWhitespaceAndComments()
      if (eof) return RawObj(Seq.empty)
      if (ch == '{') parseObject(includeResolver)
      else {
        // Root braces optional: treat as object fields
        val fields = parseObjectFields(includeResolver)
        RawObj(fields)
      }
    }

    // ── Object ───────────────────────────────────────────────────────

    private def parseObject(includeResolver: String => Option[IncludedResource]): RawObj = {
      expect('{')
      depth += 1
      if (depth > maxNestingDepth) error(s"Nesting depth exceeded (max $maxNestingDepth)")
      try {
        val fields = parseObjectFields(includeResolver)
        skipWhitespaceAndComments()
        expect('}')
        RawObj(fields)
      } finally depth -= 1
    }

    private def parseObjectFields(
      includeResolver: String => Option[IncludedResource]
    ): Seq[(String, RawValue, Boolean)] = {
      val buf = new scala.collection.mutable.ArrayBuffer[(String, RawValue, Boolean)]()
      while (true) {
        skipWhitespaceAndComments()
        if (eof || ch == '}') return buf.toSeq
        if (isInclude) {
          handleInclude(includeResolver, buf)
          skipComma()
        } else {
          val key = parseKey()
          skipWhitespaceAndComments()
          if (eof) error("Unexpected end of input after key")

          if (ch == '{') {
            // Key followed by { means nested object without separator
            val value = parseObject(includeResolver)
            buf += ((key, value, false))
          } else if (ch == '+' && pos + 1 < len && input.charAt(pos + 1) == '=') {
            pos += 2 // skip +=
            skipWhitespaceAndComments()
            val value = parseValue(includeResolver)
            buf += ((key, value, true))
          } else {
            if (ch == '=' || ch == ':') pos += 1
            else error(s"Expected '=', ':', or '{' after key '$key', got '${ch}'")
            skipWhitespaceAndComments()
            val value = parseValue(includeResolver)
            buf += ((key, value, false))
          }
          skipComma()
        }
      }
      // `while(true)` keeps the parser structure simple; this return satisfies the
      // type checker even though control flow exits above.
      buf.toSeq // unreachable but needed for compiler
    }

    // ── Key parsing ──────────────────────────────────────────────────

    private def parseKey(): String = {
      val sb = new java.lang.StringBuilder()
      while (
        !eof && !isKeySeparator(ch) && ch != '{' && ch != '}' && ch != '[' && ch != ']' &&
        ch != ',' && ch != '\n' && ch != '#'
      ) {
        if (ch == '/' && pos + 1 < len && input.charAt(pos + 1) == '/') {
          val result = sb.toString.trim
          if (result.isEmpty) error("Empty key")
          return result
        } else if (ch == '"') {
          val s =
            if (pos + 2 < len && input.charAt(pos + 1) == '"' && input.charAt(pos + 2) == '"') parseTripleQuotedString()
            else parseQuotedString()
          sb.append('"')
          var i = 0
          while (i < s.length) {
            val c = s.charAt(i)
            if (c == '"' || c == '\\') sb.append('\\')
            sb.append(c)
            i += 1
          }
          sb.append('"')
          var j = pos
          while (j < len && (input.charAt(j) == ' ' || input.charAt(j) == '\t' || input.charAt(j) == '\r')) j += 1
          if (j < len) {
            val nc = input.charAt(j)
            val ok =
              nc == '.' || nc == '=' || nc == ':' || nc == '+' || nc == '{' || nc == '}' ||
                nc == '[' || nc == ']' || nc == ',' || nc == '\n' || nc == '#' ||
                (nc == '/' && j + 1 < len && input.charAt(j + 1) == '/')
            if (!ok && j != pos) error(s"Unexpected character '$nc' after quoted key")
          }
          pos = j
        } else {
          sb.append(ch)
          pos += 1
        }
      }
      val result = sb.toString.trim
      if (result.isEmpty) error("Empty key")
      result
    }

    private def isKeySeparator(c: Char): Boolean = c == '=' || c == ':' || c == '+' // += handled by caller

    // ── Value parsing ────────────────────────────────────────────────

    private def parseValue(includeResolver: String => Option[IncludedResource]): RawValue = {
      skipWhitespaceAndComments()
      if (eof) error("Unexpected end of input, expected a value")
      val first = parseSingleValue(includeResolver)
      // Value concatenation: if immediately followed by more non-separator content on the same line, concat
      val parts = new scala.collection.mutable.ArrayBuffer[RawValue]()
      parts += first
      while (!eof && !isValueTerminator) {
        skipInlineWhitespace()
        if (eof || isValueTerminator) return if (parts.size == 1) parts(0) else RawConcat(parts.toSeq)
        val before = pos
        val next   = parseSingleValue(includeResolver)
        if (pos == before) {
          // no progress, break
          return if (parts.size == 1) parts(0) else RawConcat(parts.toSeq)
        }
        parts += next
      }
      if (parts.size == 1) parts(0) else RawConcat(parts.toSeq)
    }

    private def isValueTerminator: Boolean = {
      val c = ch
      c == '\n' || c == ',' || c == '}' || c == ']' || c == '#' ||
      (c == '/' && pos + 1 < len && input.charAt(pos + 1) == '/')
    }

    private def parseSingleValue(includeResolver: String => Option[IncludedResource]): RawValue = {
      skipInlineWhitespace()
      if (eof) error("Unexpected end of input, expected a value")
      val c = ch
      if (c == '{') parseObject(includeResolver)
      else if (c == '[') parseArray(includeResolver)
      else if (c == '"') {
        if (pos + 2 < len && input.charAt(pos + 1) == '"' && input.charAt(pos + 2) == '"')
          RawStr(parseTripleQuotedString())
        else RawStr(parseQuotedString())
      } else if (c == '$' && pos + 1 < len && input.charAt(pos + 1) == '{') parseSubstitution()
      else parseUnquotedValue()
    }

    private def skipInlineWhitespace(): Unit =
      while (!eof && (ch == ' ' || ch == '\t')) pos += 1

    // ── Array ────────────────────────────────────────────────────────

    private def parseArray(includeResolver: String => Option[IncludedResource]): RawArr = {
      expect('[')
      depth += 1
      if (depth > maxNestingDepth) error(s"Nesting depth exceeded (max $maxNestingDepth)")
      try {
        val buf = new scala.collection.mutable.ArrayBuffer[RawValue]()
        skipWhitespaceAndComments()
        if (eof) error("Unterminated array, expected ']'")
        if (ch == ']') { pos += 1; return RawArr(buf.toSeq) }
        while (true) {
          skipWhitespaceAndComments()
          if (eof) error("Unterminated array, expected ']'")
          if (ch == ']') { pos += 1; return RawArr(buf.toSeq) }
          if (ch == '}') error("Unexpected '}' in array, expected ']'")
          if (ch == ',') error("Unexpected ',' in array")
          val before = pos
          // Parse one value per element, so `["a" "b"]` has two elements rather than
          // one concatenated string; unquoted text stops at ',', ']', a newline, a
          // quote, a comment or a brace.
          val value = parseSingleValue(includeResolver)
          if (pos == before) error("Failed to parse array element")
          buf += value
          skipWhitespaceAndComments()
          if (eof) error("Unterminated array, expected ']'")
          if (ch == ']') { pos += 1; return RawArr(buf.toSeq) }
          if (ch == '}') error("Unexpected '}' in array, expected ']' or ','")
          if (ch == ',') {
            pos += 1
            skipWhitespaceAndComments()
            if (eof) error("Unterminated array, expected ']' after ','")
            if (ch == ']') { pos += 1; return RawArr(buf.toSeq) }
            // trailing comma handled; otherwise loop to parse next element
          } else {
            // No comma: newline/comment separated. `skipWhitespaceAndComments` already
            // consumed newlines and comments, so if next is ']' we will handle at top.
            // Otherwise continue to parse next element without explicit separator.
            // If next char starts a value, the loop will parse it; whitespace-only
            // separation without comma is permissively allowed.
          }
        }
        // `while(true)` is intentional here; this return is only present to satisfy
        // the type checker after the early returns above.
        RawArr(buf.toSeq) // unreachable
      } finally depth -= 1
    }

    // ── Strings ──────────────────────────────────────────────────────

    private def parseQuotedString(): String = {
      expect('"')
      val sb = new java.lang.StringBuilder()
      while (!eof) {
        val c = ch
        if (c == '\\') {
          pos += 1
          if (eof) error("Unexpected end of input in string escape")
          val escaped = ch
          pos += 1
          escaped match {
            case 'n'  => sb.append('\n')
            case 't'  => sb.append('\t')
            case 'r'  => sb.append('\r')
            case '\\' => sb.append('\\')
            case '"'  => sb.append('"')
            case '/'  => sb.append('/')
            case 'b'  => sb.append('\b')
            case 'f'  => sb.append('\f')
            case 'u'  =>
              if (pos + 4 > len) error("Invalid unicode escape")
              val hex = input.substring(pos, pos + 4)
              try {
                sb.append(Integer.parseInt(hex, 16).toChar)
                pos += 4
              } catch { case _: NumberFormatException => error(s"Invalid unicode escape: \\u$hex") }
            case other => sb.append('\\').append(other)
          }
        } else if (c == '"') {
          pos += 1
          return sb.toString
        } else {
          sb.append(c)
          pos += 1
        }
      }
      error("Unterminated quoted string")
    }

    private def parseTripleQuotedString(): String = {
      pos += 3 // skip opening """
      val sb = new java.lang.StringBuilder()
      while (!eof) {
        if (ch == '"' && pos + 2 < len && input.charAt(pos + 1) == '"' && input.charAt(pos + 2) == '"') {
          pos += 3
          return sb.toString
        }
        sb.append(ch)
        pos += 1
      }
      error("Unterminated triple-quoted string")
    }

    // ── Unquoted values ──────────────────────────────────────────────

    private def parseUnquotedValue(): RawValue = {
      val sb = new java.lang.StringBuilder()
      while (!eof) {
        val c = ch
        if (c == '\n' || c == ',' || c == '}' || c == ']' || c == '#' || c == '{' || c == '[' || c == '"') {
          val result = sb.toString.trim
          if (result.isEmpty) return RawStr("")
          return interpretUnquoted(result)
        }
        if (c == '/' && pos + 1 < len && input.charAt(pos + 1) == '/') {
          val result = sb.toString.trim
          return interpretUnquoted(result)
        }
        if (c == '$' && pos + 1 < len && input.charAt(pos + 1) == '{') {
          val result = sb.toString.trim
          if (result.isEmpty) return parseSubstitution()
          // We have text before a substitution — return what we have
          return interpretUnquoted(result)
        }
        sb.append(c)
        pos += 1
      }
      val result = sb.toString.trim
      if (result.isEmpty) RawStr("")
      else interpretUnquoted(result)
    }

    private def interpretUnquoted(s: String): RawValue =
      if (s == "true") RawBool(true)
      else if (s == "false") RawBool(false)
      else if (s == "null") RawNull
      else {
        // Try number
        try {
          if (s.contains('.') || s.contains('e') || s.contains('E')) {
            val d = java.lang.Double.parseDouble(s)
            if (!d.isNaN && !d.isInfinite) return RawNum(d)
          } else {
            val l = java.lang.Long.parseLong(s)
            return RawNum(l.toDouble)
          }
        } catch { case _: NumberFormatException => () }
        RawStr(s)
      }

    // ── Substitutions ────────────────────────────────────────────────

    private def parseSubstitution(): RawValue = {
      pos += 2 // skip ${
      val optional = if (!eof && ch == '?') { pos += 1; true }
      else false
      val sb = new java.lang.StringBuilder()
      while (!eof && ch != '}') {
        sb.append(ch)
        pos += 1
      }
      if (eof) error("Unterminated substitution ${...}")
      pos += 1 // skip }
      val path = sb.toString.trim
      if (path.isEmpty) error("Empty substitution path")
      RawSubst(path, optional)
    }

    // ── Include ──────────────────────────────────────────────────────

    private def isInclude: Boolean =
      if (pos + 7 > len) false
      else
        input.charAt(pos) == 'i' &&
        input.charAt(pos + 1) == 'n' &&
        input.charAt(pos + 2) == 'c' &&
        input.charAt(pos + 3) == 'l' &&
        input.charAt(pos + 4) == 'u' &&
        input.charAt(pos + 5) == 'd' &&
        input.charAt(pos + 6) == 'e' && {
          val after = if (pos + 7 < len) input.charAt(pos + 7) else ' '
          after == ' ' || after == '"' || after == '\t'
        }

    private def handleInclude(
      includeResolver: String => Option[IncludedResource],
      buf: scala.collection.mutable.ArrayBuffer[(String, RawValue, Boolean)]
    ): Unit = {
      pos += 7 // skip "include"
      skipInlineWhitespace()
      if (eof || ch != '"') error("Expected quoted string after 'include'")
      val resource = parseQuotedString()
      includeResolver(resource) match {
        case Some(IncludedResource(content, nestedIncludeResolver)) =>
          val parsed = new Lexer(content.replace("\r\n", "\n").replace("\r", "\n"), maxNestingDepth)
            .parseRoot(nestedIncludeResolver)
          parsed match {
            case RawObj(fields) => buf ++= fields
            case _              => error(s"Included resource '$resource' must be an object")
          }
        case None => () // silently ignore missing includes
      }
    }

    // ── Helpers ──────────────────────────────────────────────────────

    private def expect(expected: Char): Unit = {
      if (eof || ch != expected) error(s"Expected '$expected', got '${if (eof) "EOF" else ch.toString}'")
      pos += 1
    }
  }

  // ── Pass 2: Build HoconValue from raw AST, resolving substitutions ──

  private def resolve(raw: RawValue, maxNestingDepth: Int): Either[String, HoconValue] = {
    // First, build the full unresolved tree (merging objects, handling +=)
    val merged = buildMerged(raw, maxNestingDepth)
    // Then resolve substitutions
    resolveSubstitutions(merged, merged, Set.empty, maxNestingDepth, new ExpansionBudget(MaxExpandedChars))
  }

  /**
   * The tree after object merging and `+=` appends, before substitutions are
   * resolved: `MSubst` nodes are the substitutions still to resolve.
   */
  private sealed trait MergedValue
  private case class MObj(fields: Map[String, MergedValue])  extends MergedValue
  private case class MArr(elements: Seq[MergedValue])        extends MergedValue
  private case class MStr(value: String)                     extends MergedValue
  private case class MNum(value: Double)                     extends MergedValue
  private case class MBool(value: Boolean)                   extends MergedValue
  private case object MNull                                  extends MergedValue
  private case class MSubst(path: String, optional: Boolean) extends MergedValue
  private case class MConcat(parts: Seq[MergedValue])        extends MergedValue

  private def buildMerged(raw: RawValue, maxNestingDepth: Int): MergedValue = raw match {
    case RawObj(fields) =>
      var result = Map.empty[String, MergedValue]
      fields.foreach { case (key, value, isAppend) =>
        val built = buildMerged(value, maxNestingDepth)
        // Handle key path syntax: a.b.c = val -> nested objects
        val pathParts = splitKeyPath(key)
        if (pathParts.size > maxNestingDepth)
          throw HoconError(s"Nesting depth exceeded (max $maxNestingDepth)", 0, 0)
        val nested = wrapInPath(pathParts, built, isAppend, result)
        result = deepMergeMaps(result, nested)
      }
      MObj(result)

    case RawArr(elements) => MArr(elements.map(buildMerged(_, maxNestingDepth)))
    case RawStr(v)        => MStr(v)
    case RawNum(v)        => MNum(v)
    case RawBool(v)       => MBool(v)
    case RawNull          => MNull
    case RawSubst(p, o)   => MSubst(p, o)
    case RawConcat(parts) =>
      val built = parts.map(buildMerged(_, maxNestingDepth))
      MConcat(built)
  }

  private def splitKeyPath(key: String): Seq[String] = {
    // Split on dots outside quotes, as in a."b.c" or a fully quoted "metrics.prefix".
    val parts = new scala.collection.mutable.ArrayBuffer[String]()
    val sb    = new java.lang.StringBuilder()
    var i     = 0
    var inQ   = false
    while (i < key.length) {
      val c = key.charAt(i)
      if (c == '"') { inQ = !inQ; i += 1 }
      else if (c == '\\' && inQ && i + 1 < key.length) {
        val next = key.charAt(i + 1)
        next match {
          case '"'                       => sb.append('"'); i += 2
          case '\\'                      => sb.append('\\'); i += 2
          case '/'                       => sb.append('/'); i += 2
          case 'b'                       => sb.append('\b'); i += 2
          case 'f'                       => sb.append('\f'); i += 2
          case 'n'                       => sb.append('\n'); i += 2
          case 'r'                       => sb.append('\r'); i += 2
          case 't'                       => sb.append('\t'); i += 2
          case 'u' if i + 5 < key.length =>
            try { sb.append(Integer.parseInt(key.substring(i + 2, i + 6), 16).toChar); i += 6 }
            catch { case _: NumberFormatException => sb.append(c); i += 1 }
          case _ => sb.append(c); i += 1
        }
      } else if (c == '.' && !inQ) {
        parts += sb.toString
        sb.setLength(0)
        i += 1
      } else {
        sb.append(c)
        i += 1
      }
    }
    parts += sb.toString
    parts.toSeq
  }

  private def wrapInPath(
    parts: Seq[String],
    value: MergedValue,
    isAppend: Boolean,
    existingRoot: Map[String, MergedValue]
  ): Map[String, MergedValue] =
    if (parts.isEmpty) Map.empty
    else if (parts.size == 1) {
      val key = parts.head
      if (isAppend) {
        existingRoot.get(key) match {
          case Some(MArr(existing)) =>
            value match {
              case MArr(newElements) => Map(key -> MArr(existing ++ newElements))
              case _                 => Map(key -> MArr(existing :+ value))
            }
          case Some(_) =>
            value match {
              case MArr(newElements) => Map(key -> MArr(newElements))
              case _                 => Map(key -> MArr(Seq(value)))
            }
          case None =>
            value match {
              case MArr(newElements) => Map(key -> MArr(newElements))
              case _                 => Map(key -> MArr(Seq(value)))
            }
        }
      } else Map(key -> value)
    } else {
      val key   = parts.head
      val rest  = parts.tail
      val inner = existingRoot.get(key) match {
        case Some(MObj(m)) => wrapInPath(rest, value, isAppend, m)
        case _             => wrapInPath(rest, value, isAppend, Map.empty)
      }
      Map(key -> MObj(inner))
    }

  private def deepMergeMaps(
    left: Map[String, MergedValue],
    right: Map[String, MergedValue]
  ): Map[String, MergedValue] =
    right.foldLeft(left) { case (acc, (k, rv)) =>
      acc.get(k) match {
        case Some(MObj(lf)) =>
          rv match {
            case MObj(rf) => acc.updated(k, MObj(deepMergeMaps(lf, rf)))
            case _        => acc.updated(k, rv)
          }
        case _ => acc.updated(k, rv)
      }
    }

  // ── Substitution resolution ────────────────────────────────────────

  private def resolveSubstitutions(
    value: MergedValue,
    root: MergedValue,
    resolving: Set[String],
    maxNestingDepth: Int,
    budget: ExpansionBudget
  ): Either[String, HoconValue] =
    value match {
      case MObj(fields) =>
        var result = Map.empty[String, HoconValue]
        val it     = fields.iterator
        while (it.hasNext) {
          val (k, v) = it.next()
          resolveSubstitutions(v, root, resolving, maxNestingDepth, budget) match {
            case Right(resolved) => result = result.updated(k, resolved)
            case Left(err)       => return Left(err)
          }
        }
        Right(HoconValue.Obj(result))

      case MArr(elements) =>
        val builder = new scala.collection.mutable.ArrayBuffer[HoconValue](elements.size)
        val it      = elements.iterator
        while (it.hasNext) {
          resolveSubstitutions(it.next(), root, resolving, maxNestingDepth, budget) match {
            case Right(resolved) => builder += resolved
            case Left(err)       => return Left(err)
          }
        }
        Right(HoconValue.Arr(builder.toSeq))

      case MStr(v)  => Right(HoconValue.Str(v))
      case MNum(v)  => Right(HoconValue.Num(v))
      case MBool(v) => Right(HoconValue.Bool(v))
      case MNull    => Right(HoconValue.Null)

      case MSubst(path, optional) =>
        if (resolving.contains(path))
          Left(s"Circular substitution detected for path: $path")
        else if (resolving.size >= maxNestingDepth)
          Left(s"Substitution nesting depth exceeded (max $maxNestingDepth) for path: $path")
        else {
          lookupPath(root, path) match {
            case Some(found) =>
              resolveSubstitutions(found, root, resolving + path, maxNestingDepth, budget).flatMap { resolved =>
                val size = hoconValueSize(resolved)
                if (size > budget.remaining)
                  Left(s"Substitution expansion exceeds limit ($MaxExpandedChars chars)")
                else {
                  budget.remaining -= size
                  Right(resolved)
                }
              }
            case None =>
              if (optional) Right(HoconValue.Null)
              else Left(s"Unresolved substitution: $${$path}")
          }
        }

      case MConcat(parts) =>
        // Resolve all parts then concatenate as strings
        val sb = new java.lang.StringBuilder()
        val it = parts.iterator
        while (it.hasNext) {
          resolveSubstitutions(it.next(), root, resolving, maxNestingDepth, budget) match {
            case Right(v) => sb.append(hoconValueToString(v))
            case Left(e)  => return Left(e)
          }
        }
        Right(HoconValue.Str(sb.toString))
    }

  // The expansion budget charge for `v`. Every node costs at least 1, so empty
  // strings, arrays and objects can't be multiplied for free.
  private def hoconValueSize(v: HoconValue): Long = v match {
    case HoconValue.Str(s)      => math.max(1L, s.length.toLong)
    case HoconValue.Num(_)      => hoconValueToString(v).length.toLong
    case HoconValue.Bool(_)     => 5L
    case HoconValue.Null        => 4L
    case HoconValue.Obj(fields) =>
      fields.foldLeft(1L) { case (acc, (key, value)) =>
        val next   = acc + key.length.toLong
        val capped = if (next < 0L) Long.MaxValue else next
        val size   = hoconValueSize(value)
        if (capped > Long.MaxValue - size) Long.MaxValue else capped + size
      }
    case HoconValue.Arr(elements) =>
      elements.foldLeft(1L) { (acc, value) =>
        val size = hoconValueSize(value)
        if (acc > Long.MaxValue - size) Long.MaxValue else acc + size
      }
  }

  private def hoconValueToString(v: HoconValue): String = v match {
    case HoconValue.Str(s)  => s
    case HoconValue.Num(n)  => if (n == n.toLong && !n.isInfinite) n.toLong.toString else n.toString
    case HoconValue.Bool(b) => b.toString
    case HoconValue.Null    => "null"
    case _                  => "" // objects/arrays don't stringify well in concat
  }

  private def lookupPath(root: MergedValue, path: String): Option[MergedValue] = {
    val parts                = splitKeyPath(path)
    var current: MergedValue = root
    var i                    = 0
    while (i < parts.length) {
      current match {
        case MObj(fields) =>
          fields.get(parts(i)) match {
            case Some(v) => current = v
            case None    => return None
          }
        case _ => return None
      }
      i += 1
    }
    Some(current)
  }
}
