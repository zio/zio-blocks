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

package zio.blocks.html

/**
 * Parses CSS selector text (a [[CssSelector.Raw]]) into the selector ADT so
 * `Dom#select` can match it. Supports type, universal, class, id and attribute
 * selectors, `:not(...)`, pseudo-class and pseudo-element syntax (ignored by
 * matching like their ADT cases), the child, descendant and sibling
 * combinators, and comma-separated selector lists.
 */
private[html] object CssSelectorParser {

  private final class ParseFailure(message: String) extends RuntimeException(message)

  def parse(input: String): Either[String, CssSelector] =
    if (input.trim.isEmpty) Left("Empty CSS selector")
    else {
      val parser = new Parser(input)
      try Right(parser.parseSelectorList(stopAtParen = false))
      catch {
        case failure: ParseFailure => Left(failure.getMessage)
      }
    }

  private final class Parser(input: String) {
    private val length = input.length
    private var pos    = 0

    def parseSelectorList(stopAtParen: Boolean): CssSelector = {
      skipWhitespace()
      var result = parseComplexSelector(stopAtParen)
      skipWhitespace()
      while (pos < length && peek() == ',') {
        pos += 1
        skipWhitespace()
        result = CssSelector.Or(result, parseComplexSelector(stopAtParen))
        skipWhitespace()
      }
      if (!stopAtParen && pos != length) fail("Unexpected character: " + peek())
      result
    }

    private def parseComplexSelector(stopAtParen: Boolean): CssSelector = {
      var left     = parseCompoundSelector()
      var continue = true
      while (continue) {
        val hadWhitespace = skipWhitespace()
        if (pos >= length || peek() == ',' || (stopAtParen && peek() == ')')) continue = false
        else {
          val c = peek()
          if (c == '>' || c == '+' || c == '~') {
            pos += 1
            skipWhitespace()
            val right = parseCompoundSelector()
            left = c match {
              case '>' => CssSelector.Child(left, right)
              case '+' => CssSelector.AdjacentSibling(left, right)
              case _   => CssSelector.GeneralSibling(left, right)
            }
          } else if (hadWhitespace) {
            left = CssSelector.Descendant(left, parseCompoundSelector())
          } else {
            fail("Unexpected character: " + c)
          }
        }
      }
      left
    }

    private def parseCompoundSelector(): CssSelector = {
      var current: CssSelector = null
      while (pos < length && startsSimpleSelector(peek())) {
        current = parseSimpleSelector(current)
      }
      if (current == null) fail("Expected a selector")
      current
    }

    private def parseSimpleSelector(current: CssSelector): CssSelector = {
      val base = if (current == null) CssSelector.Universal else current
      peek() match {
        case '*' =>
          pos += 1
          combine(current, CssSelector.Universal)
        case '#' =>
          pos += 1
          val name = readIdentifier()
          if (name.isEmpty) fail("Expected an id after #")
          combine(current, CssSelector.Id(name))
        case '.' =>
          pos += 1
          val name = readIdentifier()
          if (name.isEmpty) fail("Expected a class name after .")
          combine(current, CssSelector.Class(name))
        case '[' => parseAttribute(base)
        case ':' => parsePseudo(base)
        case _   =>
          val tag = readIdentifier()
          if (tag.isEmpty) fail("Expected an element name")
          combine(current, CssSelector.Element(tag))
      }
    }

    private def combine(current: CssSelector, simple: CssSelector): CssSelector =
      if (current == null) simple else CssSelector.And(current, simple)

    private def parseAttribute(base: CssSelector): CssSelector = {
      pos += 1
      skipWhitespace()
      val name = readIdentifier()
      if (name.isEmpty) fail("Expected an attribute name")
      skipWhitespace()
      if (pos < length && peek() == ']') {
        pos += 1
        CssSelector.Attribute(base, name, None)
      } else {
        val matcherKind = readAttributeMatcher()
        skipWhitespace()
        val value = readAttributeValue()
        skipWhitespace()
        if (pos >= length || peek() != ']') fail("Expected ] after attribute selector")
        pos += 1
        val matcher = matcherKind match {
          case 1 => CssSelector.AttributeMatch.WhitespaceContains(value)
          case 2 => CssSelector.AttributeMatch.HyphenPrefix(value)
          case 3 => CssSelector.AttributeMatch.StartsWith(value)
          case 4 => CssSelector.AttributeMatch.EndsWith(value)
          case 5 => CssSelector.AttributeMatch.Contains(value)
          case _ => CssSelector.AttributeMatch.Exact(value)
        }
        CssSelector.Attribute(base, name, Some(matcher))
      }
    }

    private def readAttributeMatcher(): Int = {
      if (pos >= length) fail("Expected ] after attribute selector")
      val c = peek()
      if (c == '=') {
        pos += 1
        0
      } else if (pos + 1 < length && charAt(pos + 1) == '=') {
        val kind = c match {
          case '~' => 1
          case '|' => 2
          case '^' => 3
          case '$' => 4
          case '*' => 5
          case _   => fail("Unsupported attribute matcher: " + c)
        }
        pos += 2
        kind
      } else fail("Expected an attribute matcher")
    }

    private def readAttributeValue(): String =
      if (pos < length && (peek() == '"' || peek() == '\'')) readQuotedString(peek())
      else {
        val value = readIdentifier()
        if (value.isEmpty) fail("Expected an attribute value")
        value
      }

    private def readQuotedString(quote: Char): String = {
      pos += 1
      val sb = new java.lang.StringBuilder
      while (pos < length && peek() != quote) {
        if (peek() == '\\') sb.append(readEscape())
        else {
          sb.append(peek())
          pos += 1
        }
      }
      if (pos >= length) fail("Unterminated attribute value")
      pos += 1
      sb.toString
    }

    private def parsePseudo(base: CssSelector): CssSelector = {
      pos += 1
      val isElement = pos < length && peek() == ':'
      if (isElement) pos += 1
      val name = readIdentifier()
      if (name.isEmpty) fail("Expected a pseudo-class name")
      if (!isElement && name == "not" && pos < length && peek() == '(') {
        pos += 1
        val negated = parseSelectorList(stopAtParen = true)
        skipWhitespace()
        if (pos >= length || peek() != ')') fail("Expected ) after :not(")
        pos += 1
        CssSelector.Not(base, negated)
      } else {
        val fullName = if (pos < length && peek() == '(') readPseudoArguments(name) else name
        if (isElement) CssSelector.PseudoElement(base, fullName)
        else CssSelector.PseudoClass(base, fullName)
      }
    }

    private def readPseudoArguments(name: String): String = {
      val sb = new java.lang.StringBuilder(name)
      sb.append('(')
      pos += 1
      var depth = 1
      while (pos < length && depth > 0) {
        val c = peek()
        sb.append(c)
        pos += 1
        if (c == '(') depth += 1
        else if (c == ')') depth -= 1
      }
      if (depth != 0) fail("Unterminated pseudo-class arguments")
      sb.toString
    }

    private def readIdentifier(): String = {
      val sb = new java.lang.StringBuilder
      while (pos < length && isIdentifierChar(peek())) {
        if (peek() == '\\') sb.append(readEscape())
        else {
          sb.append(peek())
          pos += 1
        }
      }
      sb.toString
    }

    private def readEscape(): String = {
      pos += 1
      if (pos >= length) fail("Dangling escape in selector")
      val c = peek()
      if (isHexDigit(c)) {
        var value = 0
        var count = 0
        while (pos < length && count < 6 && isHexDigit(peek())) {
          value = value * 16 + hexValue(peek())
          pos += 1
          count += 1
        }
        if (pos < length && isWhitespace(peek())) pos += 1
        if (value == 0 || value > 0x10ffff) "\ufffd"
        else new String(Character.toChars(value))
      } else {
        pos += 1
        c.toString
      }
    }

    private def startsSimpleSelector(c: Char): Boolean =
      c == '*' || c == '#' || c == '.' || c == '[' || c == ':' || isIdentifierStart(c)

    private def isIdentifierStart(c: Char): Boolean =
      c == '-' || c == '_' || c == '\\' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c >= 0x80

    private def isIdentifierChar(c: Char): Boolean =
      isIdentifierStart(c) || (c >= '0' && c <= '9')

    private def isWhitespace(c: Char): Boolean =
      c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f'

    private def skipWhitespace(): Boolean = {
      val start = pos
      while (pos < length && isWhitespace(peek())) pos += 1
      pos > start
    }

    private def isHexDigit(c: Char): Boolean =
      (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')

    private def hexValue(c: Char): Int =
      if (c >= '0' && c <= '9') c - '0'
      else if (c >= 'a' && c <= 'f') c - 'a' + 10
      else c - 'A' + 10

    private def peek(): Char = input.charAt(pos)

    private def charAt(index: Int): Char = input.charAt(index)

    private def fail(message: String): Nothing = throw new ParseFailure(message)
  }
}
