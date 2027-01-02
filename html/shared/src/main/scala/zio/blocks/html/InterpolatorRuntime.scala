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

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.{Absent, Present}

/**
 * Run-time support for the `css`, `selector`, `js` and `html` interpolators. It
 * is public because the code the macros generate, on Scala 2 and Scala 3, calls
 * it at the use site; it is not a stable user-facing API.
 */
object InterpolatorRuntime {

  /**
   * Joins the parts and converted values into [[Css.Raw]]; throws
   * `java.lang.IllegalArgumentException` when the counts do not fit.
   */
  def buildCss(sc: StringContext, args: Seq[String]): Css = {
    require(args.length == sc.parts.length - 1, "wrong number of arguments for interpolation")
    val sb        = new java.lang.StringBuilder
    val partsIter = sc.parts.iterator
    val argsIter  = args.iterator
    while (partsIter.hasNext) {
      sb.append(partsIter.next())
      if (argsIter.hasNext) sb.append(argsIter.next())
    }
    Css.Raw(sb.toString)
  }

  /**
   * Joins the parts and converted values into [[CssSelector.Raw]]; throws
   * `java.lang.IllegalArgumentException` when the counts do not fit.
   */
  def buildSelector(sc: StringContext, args: Seq[String]): CssSelector = {
    require(args.length == sc.parts.length - 1, "wrong number of arguments for interpolation")
    val sb        = new java.lang.StringBuilder
    val partsIter = sc.parts.iterator
    val argsIter  = args.iterator
    while (partsIter.hasNext) {
      sb.append(partsIter.next())
      if (argsIter.hasNext) sb.append(argsIter.next())
    }
    CssSelector.Raw(sb.toString)
  }

  /**
   * Joins the parts and converted values into [[Js]]; throws
   * `java.lang.IllegalArgumentException` when the counts do not fit.
   */
  def buildJs(sc: StringContext, args: Seq[String]): Js = {
    require(args.length == sc.parts.length - 1, "wrong number of arguments for interpolation")
    val sb        = new java.lang.StringBuilder
    val partsIter = sc.parts.iterator
    val argsIter  = args.iterator
    while (partsIter.hasNext) {
      sb.append(partsIter.next())
      if (argsIter.hasNext) sb.append(argsIter.next())
    }
    Js(sb.toString)
  }

  /**
   * Parses the template with the values in place and returns its single root,
   * or [[Dom.Empty]] for an empty template; throws
   * `java.lang.IllegalArgumentException` for more than one root.
   *
   * Every value is first replaced by a marker so parsing sees only the
   * template. Content values and attribute values are then substituted into the
   * parsed tree, and entities are decoded once, so rendering escapes every
   * value and template entity exactly once.
   */
  def buildHtml(sc: StringContext, args: Seq[Either[String, Chunk[Dom]]]): Dom = {
    require(args.length == sc.parts.length - 1, "wrong number of arguments for interpolation")
    val contentArgs = args.zipWithIndex.collect { case (Right(chunk), idx) => (idx, chunk) }.toMap
    val attrArgs    = args.zipWithIndex.collect { case (Left(value), idx) => (idx, value) }.toMap
    val parsed      = parseHtml(markedTemplate(sc.parts))
    val substituted = substituteArgs(parsed, contentArgs, attrArgs, inRawText = false)
    if (substituted.isEmpty) Dom.Empty
    else if (substituted.length == 1) substituted(0)
    else {
      throw new IllegalArgumentException(
        "html interpolator requires a single root element. " +
          s"Found ${substituted.length} top-level nodes. Wrap them in a parent element: html\"<div>...</div>\""
      )
    }
  }

  // Reserved sentinel unlikely to appear in user content; if present, behavior is undefined
  private final val SentinelStr  = "\u0000\u0001"
  private final val SentinelChar = '\u0000'

  /** The template with the value at index `i` written as a marker. */
  private def markedTemplate(parts: Seq[String]): String = {
    val sb = new java.lang.StringBuilder
    var i  = 0
    while (i < parts.length) {
      if (i > 0) {
        sb.append(SentinelStr)
        sb.append(i - 1)
        sb.append(SentinelStr)
      }
      sb.append(parts(i))
      i += 1
    }
    sb.toString
  }

  /** Where the parser puts an interpolated value of an `html` template. */
  private[html] sealed trait ValuePosition

  private[html] object ValuePosition {
    case object AttrValue extends ValuePosition
    case object Content   extends ValuePosition
    case object Script    extends ValuePosition
    case object Style     extends ValuePosition
  }

  /**
   * The position of each value, by index, as `buildHtml` will see it. A value
   * that is in none of these places, such as one inside a comment, has no
   * entry. The macro uses this to pick the conversion, so it cannot disagree
   * with the run-time parser.
   */
  private[html] def valuePositions(parts: Seq[String]): Map[Int, ValuePosition] = {
    val result = Map.newBuilder[Int, ValuePosition]

    def mark(text: String, position: ValuePosition): Unit = {
      val segments = text.split(SentinelStr, -1)
      var i        = 1
      while (i < segments.length) {
        segments(i).toIntOption.foreach(index => result += index -> position)
        i += 2
      }
    }

    def visit(node: Dom): Unit = node match {
      case el: Dom.Element =>
        el.attributes.foreach {
          case Dom.Attribute.KeyValue(_, Dom.AttributeValue.StringValue(value)) =>
            mark(value, ValuePosition.AttrValue)
          case _ => ()
        }
        if (el.escapeText) el.children.foreach(visit)
        else {
          val position = if (el.tag == "script") ValuePosition.Script else ValuePosition.Style
          el.children.foreach {
            case Dom.Text(content) => mark(content, position)
            case child             => visit(child)
          }
        }
      case Dom.Text(content) => mark(content, ValuePosition.Content)
      case _                 => ()
    }

    parseHtml(markedTemplate(parts)).foreach(visit)
    result.result()
  }

  /**
   * The source text of a value inside `<script>` or `<style>`. The macro allows
   * only [[Js]] (script), [[Css]], [[CssLength]] and [[CssColor]] (style),
   * numbers, booleans and an `Option` or `Maybe` of these. A `Maybe` arrives as
   * its value, as [[zio.blocks.maybe.Absent]] or in a
   * [[zio.blocks.maybe.Present]] wrapper.
   */
  def rawText(value: Any): String = value match {
    case js: Js              => js.value
    case css: Css            => css.render
    case length: CssLength   => length.render
    case color: CssColor     => color.render
    case option: Option[?]   => option.fold("")(rawText)
    case Absent              => ""
    case present: Present[?] => rawText(present.value)
    case other               => other.toString
  }

  private val voidElements: Set[String] = Dom.voidElements

  private val rawContentElements: Set[String] = Set("script", "style")

  /**
   * Parses an HTML fragment leniently into top-level nodes, dropping comments
   * and doctypes and closing unclosed elements at the end.
   */
  def parseHtml(input: String): Chunk[Dom] = {
    val len    = input.length
    val result = Chunk.newBuilder[Dom]
    val stack  = new java.util.ArrayDeque[StackFrame]()
    var pos    = 0

    while (pos < len) {
      val ch = input.charAt(pos)
      if (ch == '<' && pos + 1 < len) {
        val next = input.charAt(pos + 1)
        if (next == '/') {
          val gtPos = indexOf(input, '>', pos + 2)
          if (gtPos < 0) {
            addText(result, stack, input.substring(pos))
            pos = len
          } else {
            val tagName = input.substring(pos + 2, gtPos).trim.toLowerCase
            popToTag(stack, result, tagName)
            pos = gtPos + 1
          }
        } else if (next == '!' || next == '?') {
          val isComment = next == '!' && pos + 3 < len && input.charAt(pos + 2) == '-' && input.charAt(pos + 3) == '-'
          if (isComment) {
            val endComment = input.indexOf("-->", pos + 4)
            if (endComment < 0) {
              addText(result, stack, input.substring(pos))
              pos = len
            } else {
              pos = endComment + 3
            }
          } else {
            val gtPos = indexOf(input, '>', pos + 2)
            if (gtPos < 0) {
              addText(result, stack, input.substring(pos))
              pos = len
            } else {
              pos = gtPos + 1
            }
          }
        } else {
          val tagParseResult = parseOpenTag(input, pos)
          if (tagParseResult == null) {
            addText(result, stack, "<")
            pos += 1
          } else {
            val tagName   = tagParseResult.tagName
            val attrs     = tagParseResult.attributes
            val selfClose = tagParseResult.selfClosing
            val endPos    = tagParseResult.endPos

            if (selfClose || voidElements.contains(tagName)) {
              val elem = createElement(tagName, attrs, Chunk.empty)
              addChild(result, stack, elem)
              pos = endPos
            } else if (rawContentElements.contains(tagName)) {
              val contentEnd = indexOfEndTag(input, tagName, endPos)
              if (contentEnd < 0) {
                val rawContent = input.substring(endPos)
                val children   = textChunk(rawContent)
                val elem       = createElement(tagName, attrs, children)
                addChild(result, stack, elem)
                pos = len
              } else {
                val rawContent = input.substring(endPos, contentEnd)
                val children   = textChunk(rawContent)
                val elem       = createElement(tagName, attrs, children)
                addChild(result, stack, elem)
                pos = indexOf(input, '>', contentEnd) + 1
              }
            } else {
              stack.push(new StackFrame(tagName, attrs))
              pos = endPos
            }
          }
        }
      } else if (ch == SentinelChar && pos + 1 < len && input.charAt(pos + 1) == '\u0001') {
        // Sentinel marker for interpolation: \u0000\u0001INDEX\u0000\u0001
        val endSentinel = input.indexOf(SentinelStr, pos + 2)
        if (endSentinel < 0) {
          addText(result, stack, input.substring(pos))
          pos = len
        } else {
          val indexStr = input.substring(pos + 2, endSentinel)
          // Store sentinel in Dom.Text for later substitution
          addText(result, stack, SentinelStr + indexStr + SentinelStr)
          pos = endSentinel + 2
        }
      } else {
        val textEnd = nextSpecialChar(input, pos + 1)
        val text    = input.substring(pos, textEnd)
        addText(result, stack, text)
        pos = textEnd
      }
    }

    while (!stack.isEmpty) {
      val frame    = stack.pop()
      val children = frame.childrenResult()
      val elem     = createElement(frame.tagName, frame.attributes, children)
      addChild(result, stack, elem)
    }

    result.result()
  }

  private def substituteArgs(
    nodes: Chunk[Dom],
    contentArgs: Map[Int, Chunk[Dom]],
    attrArgs: Map[Int, String],
    inRawText: Boolean
  ): Chunk[Dom] = {
    val result = Chunk.newBuilder[Dom]
    var i      = 0
    while (i < nodes.length) {
      nodes(i) match {
        case Dom.Text(content) =>
          appendSubstitutedText(content, contentArgs, inRawText, result)
        case el: Dom.Element =>
          val newAttrs    = substituteAttributes(el.attributes, attrArgs)
          val substituted = substituteArgs(el.children, contentArgs, attrArgs, inRawText = !el.escapeText)
          val newChildren = if (el.escapeText) substituted else joinText(substituted)
          result += el.withAttributes(newAttrs).withChildren(newChildren)
        case other =>
          result += other
      }
      i += 1
    }
    result.result()
  }

  /**
   * Makes one text node of a raw-text body, so that `render(indent)` adds no
   * line breaks between the code and the values in it.
   */
  private def joinText(nodes: Chunk[Dom]): Chunk[Dom] =
    if (nodes.forall(_.isInstanceOf[Dom.Text]))
      textChunk(nodes.collect { case Dom.Text(content) => content }.mkString)
    else nodes

  private def appendSubstitutedText(
    text: String,
    contentArgs: Map[Int, Chunk[Dom]],
    inRawText: Boolean,
    result: scala.collection.mutable.Builder[Dom, Chunk[Dom]]
  ): Unit = {
    if (text.indexOf(SentinelStr) < 0) {
      if (text.nonEmpty) {
        val decoded = if (inRawText) text else decodeHtmlEntities(text)
        if (decoded.nonEmpty) result += Dom.Text(decoded)
      }
      return
    }
    val segments = text.split(SentinelStr, -1)
    var i        = 0
    while (i < segments.length) {
      val segment = segments(i)
      if (i % 2 == 0) {
        if (segment.nonEmpty) {
          val decoded = if (inRawText) segment else decodeHtmlEntities(segment)
          if (decoded.nonEmpty) result += Dom.Text(decoded)
        }
      } else {
        try {
          val argIdx = java.lang.Integer.parseInt(segment)
          contentArgs.get(argIdx) match {
            case Some(chunk) => result ++= chunk
            case None        => result += Dom.Text(segment)
          }
        } catch {
          case _: NumberFormatException =>
            result += Dom.Text(if (inRawText) segment else decodeHtmlEntities(segment))
        }
      }
      i += 1
    }
  }

  private def substituteAttributes(
    attrs: Chunk[Dom.Attribute],
    attrArgs: Map[Int, String]
  ): Chunk[Dom.Attribute] = {
    if (attrs.isEmpty) return attrs
    val result = Chunk.newBuilder[Dom.Attribute]
    var i      = 0
    while (i < attrs.length) {
      attrs(i) match {
        case Dom.Attribute.KeyValue(name, Dom.AttributeValue.StringValue(value)) =>
          val replaced = replaceAttrMarkers(value, attrArgs)
          result += Dom.Attribute.KeyValue(
            name,
            Dom.AttributeValue.StringValue(decodeHtmlEntities(replaced))
          )
        case other =>
          result += other
      }
      i += 1
    }
    result.result()
  }

  private def replaceAttrMarkers(value: String, attrArgs: Map[Int, String]): String = {
    if (value.indexOf(SentinelStr) < 0) return value
    val segments = value.split(SentinelStr, -1)
    val sb       = new java.lang.StringBuilder(value.length)
    var i        = 0
    while (i < segments.length) {
      if (i % 2 == 0) sb.append(segments(i))
      else {
        val segment     = segments(i)
        val replacement =
          try attrArgs.getOrElse(java.lang.Integer.parseInt(segment), segment)
          catch { case _: NumberFormatException => segment }
        sb.append(replacement)
      }
      i += 1
    }
    sb.toString
  }

  private def decodeHtmlEntities(s: String): String = {
    if (s.indexOf('&') < 0) return s
    val len = s.length
    val sb  = new java.lang.StringBuilder(len)
    var i   = 0
    while (i < len) {
      val c = s.charAt(i)
      if (c != '&') {
        sb.append(c)
        i += 1
      } else {
        val next = appendDecodedEntity(s, i, sb)
        if (next < 0) {
          sb.append('&')
          i += 1
        } else i = next
      }
    }
    sb.toString
  }

  /** Appends the entity at `start`, returning the index after it, or -1. */
  private def appendDecodedEntity(s: String, start: Int, sb: java.lang.StringBuilder): Int = {
    val len = s.length
    var i   = start + 1
    if (i >= len) return -1

    if (s.charAt(i) == '#') {
      i += 1
      val hex = i < len && (s.charAt(i) == 'x' || s.charAt(i) == 'X')
      if (hex) i += 1
      val digitsStart = i
      val base        = if (hex) 16 else 10
      var value       = 0L
      var overflow    = false
      while (i < len && isEntityDigit(s.charAt(i), hex)) {
        val digit = entityDigitValue(s.charAt(i))
        if (!overflow) {
          value = value * base + digit
          if (value > 0x10ffffL) overflow = true
        }
        i += 1
      }
      if (i == digitsStart || overflow || i >= len || s.charAt(i) != ';') return -1
      val codePoint = value.toInt
      if (codePoint == 0 || (codePoint >= 0xd800 && codePoint <= 0xdfff)) return -1
      sb.appendCodePoint(codePoint)
      i + 1
    } else {
      val semicolon = s.indexOf(';', i)
      if (semicolon < 0) return -1
      val name = s.substring(i, semicolon)
      name match {
        case "amp"  => sb.append('&')
        case "lt"   => sb.append('<')
        case "gt"   => sb.append('>')
        case "quot" => sb.append('"')
        case "apos" => sb.append('\'')
        case _      => return -1
      }
      semicolon + 1
    }
  }

  private def isEntityDigit(c: Char, hex: Boolean): Boolean =
    (c >= '0' && c <= '9') ||
      (hex && ((c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')))

  private def entityDigitValue(c: Char): Int =
    if (c >= '0' && c <= '9') c - '0'
    else if (c >= 'a' && c <= 'f') c - 'a' + 10
    else c - 'A' + 10

  private final class StackFrame(
    val tagName: String,
    val attributes: Chunk[Dom.Attribute]
  ) {
    private val children = Chunk.newBuilder[Dom]

    def addChild(child: Dom): Unit = children += child

    def childrenResult(): Chunk[Dom] = children.result()
  }

  private final class TagParseResult(
    val tagName: String,
    val attributes: Chunk[Dom.Attribute],
    val selfClosing: Boolean,
    val endPos: Int
  )

  private def createElement(tag: String, attrs: Chunk[Dom.Attribute], children: Chunk[Dom]): Dom.Element =
    if (tag == "script") Dom.Element.Script(attrs, children)
    else if (tag == "style") Dom.Element.Style(attrs, children)
    else Dom.Element.Generic(tag, attrs, children)

  private def textChunk(text: String): Chunk[Dom] =
    if (text.isEmpty) Chunk.empty
    else Chunk(Dom.Text(text))

  private def addChild(
    result: scala.collection.mutable.Builder[Dom, Chunk[Dom]],
    stack: java.util.ArrayDeque[StackFrame],
    child: Dom
  ): Unit =
    if (stack.isEmpty) result += child
    else stack.peek().addChild(child)

  private def addText(
    result: scala.collection.mutable.Builder[Dom, Chunk[Dom]],
    stack: java.util.ArrayDeque[StackFrame],
    text: String
  ): Unit =
    if (text.nonEmpty) addChild(result, stack, Dom.Text(text))

  private def popToTag(
    stack: java.util.ArrayDeque[StackFrame],
    result: scala.collection.mutable.Builder[Dom, Chunk[Dom]],
    tagName: String
  ): Unit = {
    var found = false
    val iter  = stack.iterator()
    while (iter.hasNext && !found) {
      if (iter.next().tagName == tagName) found = true
    }
    if (!found) return
    var done = false
    while (!done && !stack.isEmpty) {
      val frame    = stack.pop()
      val children = frame.childrenResult()
      val elem     = createElement(frame.tagName, frame.attributes, children)
      if (frame.tagName == tagName) {
        addChild(result, stack, elem)
        done = true
      } else {
        addChild(result, stack, elem)
      }
    }
  }

  private def parseOpenTag(input: String, pos: Int): TagParseResult = {
    val len = input.length
    var i   = pos + 1
    while (i < len && input.charAt(i) == ' ') i += 1
    val tagStart = i
    while (i < len) {
      val c = input.charAt(i)
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '>' || c == '/') {
        return parseOpenTagFrom(input, tagStart, i)
      }
      i += 1
    }
    if (i > tagStart) parseOpenTagFrom(input, tagStart, i)
    else null
  }

  private def parseOpenTagFrom(input: String, tagStart: Int, tagEnd: Int): TagParseResult = {
    val len     = input.length
    val tagName = input.substring(tagStart, tagEnd).toLowerCase
    if (tagName.isEmpty) return null

    val firstChar = tagName.charAt(0)
    if (!((firstChar >= 'a' && firstChar <= 'z') || (firstChar >= 'A' && firstChar <= 'Z'))) return null

    val attrs       = Chunk.newBuilder[Dom.Attribute]
    var i           = tagEnd
    var selfClosing = false

    while (i < len) {
      val c = input.charAt(i)
      if (c == '>') {
        return new TagParseResult(tagName, attrs.result(), selfClosing, i + 1)
      } else if (c == '/') {
        selfClosing = true
        i += 1
      } else if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
        i += 1
      } else {
        val attrNameStart = i
        while (i < len) {
          val ac = input.charAt(i)
          if (ac == '=' || ac == ' ' || ac == '\t' || ac == '\n' || ac == '\r' || ac == '>' || ac == '/') {
            return parseAttrContinue(input, tagName, attrs, attrNameStart, i, selfClosing)
          }
          i += 1
        }
        if (i > attrNameStart) {
          attrs += Dom.Attribute.BooleanAttribute(input.substring(attrNameStart, i).toLowerCase)
        }
        return new TagParseResult(tagName, attrs.result(), selfClosing, i)
      }
    }

    new TagParseResult(tagName, attrs.result(), selfClosing, i)
  }

  private def parseAttrContinue(
    input: String,
    tagName: String,
    attrs: scala.collection.mutable.Builder[Dom.Attribute, Chunk[Dom.Attribute]],
    attrNameStart: Int,
    attrNameEnd: Int,
    initialSelfClosing: Boolean
  ): TagParseResult = {
    val len         = input.length
    val attrName    = input.substring(attrNameStart, attrNameEnd).toLowerCase
    var i           = attrNameEnd
    var selfClosing = initialSelfClosing

    while (i < len && isWhitespace(input.charAt(i))) i += 1

    if (i < len && input.charAt(i) == '=') {
      i += 1
      while (i < len && isWhitespace(input.charAt(i))) i += 1

      if (i < len) {
        val quoteChar = input.charAt(i)
        if (quoteChar == '"' || quoteChar == '\'') {
          i += 1
          val valueStart = i
          while (i < len && input.charAt(i) != quoteChar) i += 1
          val value = input.substring(valueStart, i)
          if (i < len) i += 1
          attrs += Dom.Attribute.KeyValue(attrName, Dom.AttributeValue.StringValue(value))
        } else {
          val valueStart = i
          while (i < len && !isWhitespace(input.charAt(i)) && input.charAt(i) != '>' && input.charAt(i) != '/') i += 1
          val value = input.substring(valueStart, i)
          attrs += Dom.Attribute.KeyValue(attrName, Dom.AttributeValue.StringValue(value))
        }
      } else {
        attrs += Dom.Attribute.BooleanAttribute(attrName)
      }
    } else {
      attrs += Dom.Attribute.BooleanAttribute(attrName)
    }

    while (i < len) {
      val c = input.charAt(i)
      if (c == '>') {
        return new TagParseResult(tagName, attrs.result(), selfClosing, i + 1)
      } else if (c == '/') {
        selfClosing = true
        i += 1
      } else if (isWhitespace(c)) {
        i += 1
      } else {
        val nextAttrNameStart = i
        while (i < len) {
          val ac = input.charAt(i)
          if (ac == '=' || isWhitespace(ac) || ac == '>' || ac == '/') {
            return parseAttrContinue(input, tagName, attrs, nextAttrNameStart, i, selfClosing)
          }
          i += 1
        }
        if (i > nextAttrNameStart) {
          attrs += Dom.Attribute.BooleanAttribute(input.substring(nextAttrNameStart, i).toLowerCase)
        }
        return new TagParseResult(tagName, attrs.result(), selfClosing, i)
      }
    }

    new TagParseResult(tagName, attrs.result(), selfClosing, i)
  }

  private def isWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r'

  private def indexOf(s: String, ch: Char, from: Int): Int = {
    var i   = from
    val len = s.length
    while (i < len) {
      if (s.charAt(i) == ch) return i
      i += 1
    }
    -1
  }

  /**
   * The index of the end tag that closes a raw-text element: `</` and the tag
   * name in any case, then whitespace, `/` or `>`, as a browser reads it.
   */
  private def indexOfEndTag(s: String, tagName: String, from: Int): Int = {
    var i = s.indexOf("</", from)
    while (i >= 0) {
      val after = i + 2 + tagName.length
      if (after < s.length && s.regionMatches(true, i + 2, tagName, 0, tagName.length)) {
        val c = s.charAt(after)
        if ((c == '>' || c == '/' || c == '\f' || isWhitespace(c)) && indexOf(s, '>', after) >= 0) return i
      }
      i = s.indexOf("</", i + 2)
    }
    -1
  }

  private def nextSpecialChar(input: String, from: Int): Int = {
    var i   = from
    val len = input.length
    while (i < len) {
      val c = input.charAt(i)
      if (c == '<' || c == SentinelChar) return i
      i += 1
    }
    len
  }
}
