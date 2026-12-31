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

package zio.blocks.schema.xml

import zio.blocks.chunk.{Chunk, ChunkBuilder}
import scala.collection.mutable.HashSet

/**
 * Parses XML text into an [[Xml]] tree.
 *
 * The parser accepts one root element, optionally preceded by processing
 * instructions and comments (which it drops). A `<!DOCTYPE ...>` declaration is
 * rejected with an [[XmlCodecError]] and entities are never expanded, so
 * external-entity (XXE) and entity-expansion attacks are not possible. Content
 * other than comments, processing instructions and whitespace after the root
 * element is rejected.
 *
 * The five predefined entities (`&amp;`, `&lt;`, `&gt;`, `&quot;`, `&apos;`)
 * and decimal and hexadecimal character references such as `&#233;` and
 * `&#xE9;` are decoded; invalid code points (including surrogates, `&#0;` and
 * values above `U+10FFFF`) are rejected.
 *
 * Names must start with an ASCII letter, `_` or `:`, and a qualified name has
 * at most one colon with non-empty prefix and local name. `xmlns` and
 * `xmlns:prefix` declarations are resolved into [[XmlName]]'s `namespace` (for
 * elements and prefixed attributes) and are not kept as attributes. The `xml`
 * prefix is bound to `http://www.w3.org/XML/1998/namespace`; an undeclared
 * prefix or two attributes with the same namespace and local name is an error.
 * A closing tag must match the opening tag's prefix and local name. Literal
 * whitespace in an attribute value is normalized to a space, as XML 1.0
 * requires, while character references are kept.
 *
 * @see
 *   [[https://zioblocks.com/reference/schema/built-in-codecs/xml/ XML]]
 */
object XmlReader {

  /**
   * Parses an XML string; a leading UTF-8 BOM is skipped. With the default
   * `config`, text is trimmed and whitespace-only text is dropped; see
   * [[ReaderConfig]].
   *
   * {{{
   * XmlReader.read("<?xml version=\"1.0\"?><greeting lang=\"en\">  hi  </greeting>")
   * // Element(greeting,Chunk((lang,en)),Chunk(Text(hi)))
   * }}}
   *
   * @throws zio.blocks.schema.xml.XmlCodecError
   *   if the input is malformed or exceeds a limit of `config`; the message
   *   ends with `(line: L, column: C)`
   */
  def read(input: String, config: ReaderConfig = ReaderConfig.default): Xml = {
    val withoutBom = if (input.startsWith("\uFEFF")) input.substring(1) else input
    new XmlReaderImpl(withoutBom, config).parse()
  }

  /**
   * Reads XML from a byte array.
   *
   * Note: This method always decodes bytes as UTF-8. For other encodings,
   * decode the bytes to a String first and use the `read` method.
   *
   * @throws zio.blocks.schema.xml.XmlCodecError
   *   if the input is malformed or exceeds a limit of `config`
   */
  def readFromBytes(input: Array[Byte], config: ReaderConfig = ReaderConfig.default): Xml =
    read(new String(input, "UTF-8"), config)

  private class XmlReaderImpl(input: String, config: ReaderConfig) {
    private var pos                                        = 0
    private var line                                       = 1
    private var column                                     = 1
    private var depth                                      = 0
    private val xmlNamespaceUri                            = "http://www.w3.org/XML/1998/namespace"
    private var namespaceScopes: List[Map[String, String]] =
      List(Map("xml" -> xmlNamespaceUri))

    def parse(): Xml = {
      var root: Xml.Element = null
      while (root eq null) {
        skipWhitespace()
        if (current == '<' && peek() == '?') {
          advance() // skip '<'
          advance() // skip '?'
          parseProcessingInstructionContent()
        } else if (current == '<' && peek() == '!') {
          if (peek(2) == '-' && peek(3) == '-') {
            advance()
            advance()
            parseCommentAfterOpenMarker()
          } else if (peek(2) == 'D') {
            error("DOCTYPE declarations are not supported")
          } else {
            error("Invalid markup")
          }
        } else if (current == '<') {
          root = parseElement()
        } else if (current == '\u0000') {
          error("Expected root element")
        } else {
          error("Expected '<'")
        }
      }
      var done = false
      while (!done) {
        skipWhitespace()
        if (current == '\u0000') done = true
        else if (current == '<' && peek() == '?') {
          advance()
          advance()
          parseProcessingInstructionContent()
        } else if (current == '<' && peek() == '!' && peek(2) == '-' && peek(3) == '-') {
          advance()
          advance()
          parseCommentAfterOpenMarker()
        } else {
          error("Unexpected content after root element")
        }
      }
      root
    }

    private def current: Char =
      if (pos < input.length) input.charAt(pos)
      else '\u0000'

    private def peek(offset: Int = 1): Char = {
      val p = pos + offset
      if (p < input.length) input.charAt(p) else '\u0000'
    }

    private def advance(): Unit =
      if (pos < input.length) {
        if (current == '\n') {
          line += 1
          column = 1
        } else column += 1
        pos += 1
      }

    private def error(msg: String): Nothing =
      throw new XmlCodecError(Nil, s"$msg (line: $line, column: $column)")

    private def isWhitespace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'

    private def skipWhitespace(): Unit =
      while (isWhitespace(current)) advance()

    private def isNameStartChar(c: Char): Boolean = {
      val a = c | 0x20
      (a >= 'a' && a <= 'z') || c == '_' || c == ':'
    }

    private def isNameChar(c: Char): Boolean =
      isNameStartChar(c) || (c >= '0' && c <= '9') || c == '-' || c == '.'

    private def parseElement(): Xml.Element = {
      if (current != '<') error("Expected '<'")
      advance()
      val rawName        = parseName()
      val rawAttributes  = parseAttributes()
      val (scope, attrs) = resolveNamespaces(rawAttributes)
      val name           = resolveElementName(rawName, scope)
      skipWhitespace()
      var children = Chunk.empty[Xml]
      if (current == '/' && peek() == '>') {
        advance()
        advance()
      } else {
        if (current != '>') error("Expected '>' or '/>'")
        advance()
        depth += 1
        if (depth > config.maxDepth) error(s"Maximum depth ${config.maxDepth} exceeded")
        namespaceScopes = scope :: namespaceScopes
        children = parseChildren(name)
        namespaceScopes = namespaceScopes.tail
        depth -= 1
      }
      new Xml.Element(name, attrs, children)
    }

    private def resolveNamespaces(
      rawAttributes: Chunk[(XmlName, String)]
    ): (Map[String, String], Chunk[(XmlName, String)]) = {
      val parentScope = namespaceScopes.head
      var scope       = parentScope

      var idx = 0
      while (idx < rawAttributes.length) {
        val (attrName, attrValue) = rawAttributes(idx)
        if (attrName.prefix.isEmpty && attrName.localName == "xmlns") {
          if (attrValue.isEmpty) scope = scope - "" else scope = scope.updated("", attrValue)
        } else if (attrName.prefix.contains("xmlns")) {
          val prefix = attrName.localName
          if (prefix == "xmlns") error("Invalid namespace declaration for the reserved prefix 'xmlns'")
          if (prefix == "xml") {
            if (attrValue != xmlNamespaceUri) error("The 'xml' prefix cannot be bound to another namespace")
          } else if (attrValue.isEmpty) {
            error(s"Namespace declaration for prefix '$prefix' cannot be empty")
          }
          scope = scope.updated(prefix, attrValue)
        }
        idx += 1
      }

      val resolved = ChunkBuilder.make[(XmlName, String)]()
      val seen     = new HashSet[String]()
      var i        = 0
      while (i < rawAttributes.length) {
        val (attrName, attrValue) = rawAttributes(i)
        val isDecl                = (attrName.prefix.isEmpty && attrName.localName == "xmlns") ||
          attrName.prefix.contains("xmlns")
        if (!isDecl) {
          val resolvedName =
            attrName.prefix match {
              case Some(p) =>
                scope.get(p) match {
                  case Some(uri) => attrName.copy(namespace = new Some(uri))
                  case None      => error(s"Undeclared namespace prefix '$p'")
                }
              case None => attrName.withoutNamespace
            }
          val key = resolvedName.namespaceOrEmpty + "\u0000" + resolvedName.localName
          if (!seen.add(key))
            error(s"Duplicate attribute '${nameDisplay(resolvedName)}'")
          resolved.addOne((resolvedName, attrValue))
        }
        i += 1
      }

      (scope, resolved.result())
    }

    private def resolveElementName(name: XmlName, scope: Map[String, String]): XmlName =
      name.prefix match {
        case Some(p) =>
          scope.get(p) match {
            case Some(uri) => name.copy(namespace = new Some(uri))
            case None      => error(s"Undeclared namespace prefix '$p'")
          }
        case None =>
          scope.get("") match {
            case Some(uri) if uri.nonEmpty => name.copy(namespace = new Some(uri))
            case _                         => name.withoutNamespace
          }
      }

    private def parseName(): XmlName = {
      if (!isNameStartChar(current)) error("Invalid element name")
      val sb = new java.lang.StringBuilder
      while (isNameChar(current)) {
        sb.append(current)
        advance()
      }
      val fullName = sb.toString
      val colonIdx = fullName.indexOf(':')
      if (colonIdx == 0 || colonIdx == fullName.length - 1)
        error(s"Invalid qualified name '$fullName'")
      if (colonIdx > 0) {
        if (fullName.indexOf(':', colonIdx + 1) >= 0) error(s"Invalid qualified name '$fullName'")
        new XmlName(fullName.substring(colonIdx + 1), new Some(fullName.substring(0, colonIdx)), None)
      } else new XmlName(fullName)
    }

    private def nameDisplay(name: XmlName): String = name.prefix match {
      case Some(p) => s"$p:${name.localName}"
      case None    => name.localName
    }

    private def parseAttributes(): Chunk[(XmlName, String)] = {
      val attrs = ChunkBuilder.make[(XmlName, String)]()
      val seen  = new HashSet[String]()
      while (true) {
        skipWhitespace()
        val ch = current
        if (ch == '>' || ch == '/' || ch == '?') return attrs.result()
        if (attrs.knownSize >= config.maxAttributes) error(s"Maximum attributes ${config.maxAttributes} exceeded")
        val attrName = parseName()
        val attrKey  = nameDisplay(attrName)
        if (!seen.add(attrKey)) error(s"Duplicate attribute '$attrKey'")
        skipWhitespace()
        if (current != '=') error("Expected '=' after attribute name")
        advance()
        skipWhitespace()
        val quote = current
        if (quote != '"' && quote != '\'') error("Expected quote after '='")
        advance()
        attrs.addOne((attrName, parseAttributeValue(quote)))
      }
      attrs.result()
    }

    private def parseAttributeValue(quote: Char): String = {
      val sb       = new java.lang.StringBuilder
      var ch: Char = 0
      while ({
        ch = current
        ch != quote && ch != '\u0000'
      }) {
        if (ch == '&') sb.append(parseEntityReference())
        else if (ch == '\r') {
          advance()
          if (current == '\n') advance()
          sb.append(' ')
        } else if (ch == '\n' || ch == '\t') {
          advance()
          sb.append(' ')
        } else {
          sb.append(ch)
          advance()
        }
        if (sb.length > config.maxTextLength)
          error(s"Attribute value length ${sb.length} exceeds maximum ${config.maxTextLength}")
      }
      if (current != quote) error("Unclosed attribute value")
      advance()
      sb.toString
    }

    private def parseChildren(parentName: XmlName): Chunk[Xml] = {
      val children = ChunkBuilder.make[Xml]()
      while (true) {
        if (!config.preserveWhitespace) skipWhitespace()
        if (current == '<') {
          if (peek() == '/') {
            parseClosingTag(parentName)
            return children.result()
          } else if (peek() == '!') {
            advance()
            advance()
            if (current == '-' && peek() == '-') children.addOne(parseCommentAfterOpenMarker())
            else if (current == '[' && peek() == 'C') children.addOne(parseCDataAfterOpenBracket())
            else error("Invalid markup")
          } else if (peek() == '?') children.addOne(parseProcessingInstructionAfterOpen())
          else children.addOne(parseElement())
        } else if (current == '\u0000') error(s"Unclosed element '${parentName.localName}'")
        else {
          val text = parseText()
          if (text.nonEmpty) {
            val finalText =
              if (config.preserveWhitespace) text
              else text.trim
            if (finalText.nonEmpty) children.addOne(new Xml.Text(finalText))
          }
        }
      }
      children.result()
    }

    private def parseClosingTag(expectedName: XmlName): Unit = {
      if (current != '<') error("Expected '<'")
      advance()
      if (current != '/') error("Expected '/'")
      advance()
      val closingName = parseName()
      if (closingName.localName != expectedName.localName || closingName.prefix != expectedName.prefix) {
        error(
          s"Mismatched closing tag: expected '${nameDisplay(expectedName)}', got '${nameDisplay(closingName)}'"
        )
      }
      skipWhitespace()
      if (current != '>') error("Expected '>'")
      advance()
    }

    private def parseText(): String = {
      val sb       = new java.lang.StringBuilder
      var ch: Char = 0
      while ({
        ch = current
        ch != '<' && ch != '\u0000'
      }) {
        if (ch == '&') sb.append(parseEntityReference())
        else {
          sb.append(ch)
          advance()
        }
      }
      if (sb.length > config.maxTextLength) {
        error(s"Text length ${sb.length} exceeds maximum ${config.maxTextLength}")
      }
      sb.toString
    }

    private def parseEntityReference(): String = {
      if (current != '&') error("Expected '&'")
      advance()
      val sb       = new java.lang.StringBuilder
      var ch: Char = 0
      while ({
        ch = current
        ch != ';' && ch != '\u0000'
      }) {
        if (sb.length >= 64) error("Entity reference is too long")
        sb.append(ch)
        advance()
      }
      if (current != ';') error("Unclosed entity reference")
      advance()
      val entity = sb.toString
      if (entity.startsWith("#")) parseCharacterReference(entity)
      else
        entity match {
          case "amp"  => "&"
          case "lt"   => "<"
          case "gt"   => ">"
          case "quot" => "\""
          case "apos" => "'"
          case _      => error(s"Unknown entity reference: &$entity;")
        }
    }

    private def parseCharacterReference(entity: String): String = {
      val isHex = entity.length >= 2 && entity.charAt(1) == 'x'
      val from  = if (isHex) 2 else 1
      if (entity.length <= from) error(s"Invalid character reference: &$entity;")
      var cp = 0L
      var i  = from
      while (i < entity.length) {
        val c = entity.charAt(i)
        val d =
          if (c >= '0' && c <= '9') c - '0'
          else if (isHex && c >= 'a' && c <= 'f') c - 'a' + 10
          else if (isHex && c >= 'A' && c <= 'F') c - 'A' + 10
          else error(s"Invalid character reference: &$entity;")
        cp = cp * (if (isHex) 16 else 10) + d
        if (cp > 0x10ffffL) error(s"Character reference out of range: &$entity;")
        i += 1
      }
      if (!isValidXmlCodePoint(cp)) error(s"Invalid character reference: &$entity;")
      new String(Character.toChars(cp.toInt))
    }

    private def isValidXmlCodePoint(cp: Long): Boolean =
      cp == 0x9L || cp == 0xaL || cp == 0xdL ||
        (cp >= 0x20L && cp <= 0xd7ffL) ||
        (cp >= 0xe000L && cp <= 0xfffdL) ||
        (cp >= 0x10000L && cp <= 0x10ffffL)

    private def parseCommentAfterOpenMarker(): Xml.Comment = {
      advance()
      advance()
      val sb = new java.lang.StringBuilder
      while (true) {
        val ch = current
        if (ch == '-' && peek() == '-' && peek(2) == '>') {
          advance()
          advance()
          advance()
          return new Xml.Comment(sb.toString)
        } else if (ch == '\u0000') error("Unclosed comment")
        else {
          if (sb.length >= config.maxTextLength)
            error(s"Comment length exceeds maximum ${config.maxTextLength}")
          sb.append(ch)
          advance()
        }
      }
      new Xml.Comment("") // not reachable
    }

    private def parseCDataAfterOpenBracket(): Xml.CData = {
      if (current != '[') error("Expected '['")
      advance()
      if (!matchString("CDATA[")) error("Expected 'CDATA['")
      val sb = new java.lang.StringBuilder
      while (true) {
        val ch = current
        if (ch == ']' && peek() == ']' && peek(2) == '>') {
          advance()
          advance()
          advance()
          return new Xml.CData(sb.toString)
        } else if (ch == '\u0000') { error("Unclosed CDATA section") }
        else {
          if (sb.length >= config.maxTextLength)
            error(s"CDATA length exceeds maximum ${config.maxTextLength}")
          sb.append(ch)
          advance()
        }
      }
      new Xml.CData("") // not reachable
    }

    private def parseProcessingInstructionAfterOpen(): Xml.ProcessingInstruction = {
      advance()
      advance()
      parseProcessingInstructionContent()
    }

    private def parseProcessingInstructionContent(): Xml.ProcessingInstruction = {
      val target            = parseName()
      val sb                = new java.lang.StringBuilder
      var seenNonWhitespace = false
      while (true) {
        val ch = current
        if (ch == '?' && peek() == '>') {
          advance()
          advance()
          val data    = sb.toString
          val trimmed =
            if (seenNonWhitespace) data.trim
            else ""
          return new Xml.ProcessingInstruction(target.localName, trimmed)
        } else if (ch == '\u0000') {
          error("Unclosed processing instruction")
        } else {
          if (sb.length >= config.maxTextLength)
            error(s"Processing instruction length exceeds maximum ${config.maxTextLength}")
          if (!isWhitespace(ch)) seenNonWhitespace = true
          sb.append(ch)
          advance()
        }
      }
      new Xml.ProcessingInstruction("", "") // not reachable
    }

    private def matchString(s: String): Boolean = {
      val len = s.length
      var idx = 0
      while (idx < len) {
        if (peek(idx) != s.charAt(idx)) return false
        idx += 1
      }
      idx = 0
      while (idx < len) {
        advance()
        idx += 1
      }
      true
    }
  }
}
