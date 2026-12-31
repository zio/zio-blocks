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

import zio.blocks.chunk.Chunk

import java.nio.charset.Charset

/**
 * Serializes [[Xml]] trees to XML strings and bytes, on the JVM and Scala.js.
 * `Xml#print` and the encoding methods of [[XmlCodec]] call it.
 *
 * In text it escapes `&`, `<` and `>`; in attribute values `&`, `<`, `"` and
 * `'`. Because XML parsers normalize literal line ends and attribute
 * whitespace, it writes a carriage return in text, and a newline, tab or
 * carriage return in an attribute value, as a character reference such as
 * `&#13;`. It emits `xmlns` declarations for element and prefixed attribute
 * namespaces, and throws `IllegalArgumentException` when the same prefix is
 * bound to different namespaces or a prefixed name has an empty namespace. It
 * writes CDATA, comments and processing instructions as they are, without
 * checking them, so a CDATA value containing `]]>` or a comment containing `--`
 * produces malformed XML (a known bug).
 */
object XmlWriter {

  /**
   * Writes an XML node to a string.
   *
   * @param xml
   *   The XML node to write
   * @param config
   *   Writer configuration
   * @return
   *   XML string representation
   */
  def write(xml: Xml, config: WriterConfig = WriterConfig.default): String = {
    val sb = new java.lang.StringBuilder
    if (config.includeDeclaration) {
      sb.append("<?xml version=\"1.0\" encoding=\"").append(config.encoding).append("\"?>")
      if (config.indentStep > 0) sb.append('\n')
    }
    writeNode(xml, sb, 0, config)
    sb.toString
  }

  /**
   * Writes an XML node to a byte array.
   *
   * {{{
   * val bytes = XmlWriter.writeToBytes(Xml.Element("ok"))
   * new String(bytes, "UTF-8") // <ok/>
   * }}}
   *
   * @param xml
   *   The XML node to write
   * @param config
   *   Writer configuration
   * @return
   *   XML byte array in the specified encoding
   * @throws java.nio.charset.UnsupportedCharsetException
   *   if `config.encoding` names a charset the platform does not support
   * @throws java.nio.charset.IllegalCharsetNameException
   *   if `config.encoding` is not a legal charset name
   */
  def writeToBytes(xml: Xml, config: WriterConfig = WriterConfig.default): Array[Byte] =
    write(xml, config).getBytes(Charset.forName(config.encoding))

  private def writeNode(xml: Xml, sb: java.lang.StringBuilder, depth: Int, config: WriterConfig): Unit =
    xml match {
      case t: Xml.Text                   => sb.append(escapeText(t.value))
      case cd: Xml.CData                 => sb.append("<![CDATA[").append(cd.value).append("]]>")
      case c: Xml.Comment                => sb.append("<!--").append(c.value).append("-->")
      case pi: Xml.ProcessingInstruction =>
        sb.append("<?").append(pi.target)
        if (pi.data.nonEmpty) {
          sb.append(' ').append(pi.data)
        }
        sb.append("?>")
      case e: Xml.Element => writeElement(e.name, e.attributes, e.children, sb, depth, config)
    }

  private def writeElement(
    name: XmlName,
    attributes: Chunk[(XmlName, String)],
    children: Chunk[Xml],
    sb: java.lang.StringBuilder,
    depth: Int,
    config: WriterConfig
  ): Unit = {
    sb.append('<')
    writeName(name, sb)
    val declarations     = scala.collection.mutable.LinkedHashMap[String, String]()
    val autoDeclarations = scala.collection.mutable.LinkedHashMap[String, String]()

    def bind(prefix: String, ns: String): Unit = {
      if (prefix.nonEmpty && ns.isEmpty)
        throw new IllegalArgumentException(s"XmlWriter: namespace prefix '$prefix' cannot be empty")
      declarations.get(prefix) match {
        case Some(existing) if existing != ns =>
          throw new IllegalArgumentException(
            s"XmlWriter: conflicting namespace bindings for prefix '$prefix': '$existing' and '$ns'"
          )
        case Some(_) => ()
        case None    => declarations.update(prefix, ns)
      }
    }

    var idx = 0
    while (idx < attributes.length) {
      val attrName = attributes(idx)._1
      if (attrName.prefix.contains("xmlns")) bind(attrName.localName, attributes(idx)._2)
      else if (attrName.prefix.isEmpty && attrName.localName == "xmlns") bind("", attributes(idx)._2)
      idx += 1
    }

    val elementPrefix = name.prefix.getOrElse("")
    name.namespace.foreach { ns =>
      bind(elementPrefix, ns)
      autoDeclarations.getOrElseUpdate(elementPrefix, ns)
    }

    idx = 0
    while (idx < attributes.length) {
      val attrName = attributes(idx)._1
      attrName.namespace.foreach { ns =>
        attrName.prefix match {
          case Some(p) =>
            if (p == "xml") {
              if (ns != "http://www.w3.org/XML/1998/namespace")
                throw new IllegalArgumentException(
                  s"XmlWriter: the 'xml' prefix cannot be bound to '$ns'"
                )
            } else {
              if (name.prefix.contains(p) && name.namespace.isEmpty)
                throw new IllegalArgumentException(
                  s"XmlWriter: conflicting namespace bindings for prefix '$p'"
                )
              bind(p, ns)
              if (!declarations.contains(p) || declarations(p) == ns) autoDeclarations.getOrElseUpdate(p, ns)
            }
          case None => ()
        }
      }
      idx += 1
    }

    // Emit declarations for bindings that are not already written as explicit
    // xmlns attributes.
    val explicitPrefixes = scala.collection.mutable.HashSet[String]()
    idx = 0
    while (idx < attributes.length) {
      val attrName = attributes(idx)._1
      if (attrName.prefix.contains("xmlns")) explicitPrefixes += attrName.localName
      else if (attrName.prefix.isEmpty && attrName.localName == "xmlns") explicitPrefixes += ""
      idx += 1
    }
    autoDeclarations.foreach { case (prefix, ns) =>
      if (!explicitPrefixes.contains(prefix)) {
        sb.append(" xmlns")
        if (prefix.nonEmpty) sb.append(':').append(prefix)
        sb.append("=\"").append(escapeAttribute(ns)).append('"')
      }
    }
    idx = 0
    while (idx < attributes.length) {
      val attr = attributes(idx)
      sb.append(' ')
      writeName(attr._1, sb)
      sb.append("=\"").append(escapeAttribute(attr._2)).append('"')
      idx += 1
    }
    if (children.isEmpty) sb.append("/>")
    else {
      sb.append('>')
      val onlyText = children.length == 1 && children(0).isInstanceOf[Xml.Text]
      if (!onlyText && config.indentStep > 0) {
        idx = 0
        while (idx < children.length) {
          sb.append('\n')
          writeIndent(sb, depth + 1, config.indentStep)
          writeNode(children(idx), sb, depth + 1, config)
          idx += 1
        }
        sb.append('\n')
        writeIndent(sb, depth, config.indentStep)
      } else {
        idx = 0
        while (idx < children.length) {
          writeNode(children(idx), sb, depth + 1, config)
          idx += 1
        }
      }
      sb.append("</")
      writeName(name, sb)
      sb.append('>')
    }
  }

  private def writeName(name: XmlName, sb: java.lang.StringBuilder): Unit = {
    name.prefix.foreach(p => sb.append(p).append(':'))
    sb.append(name.localName)
  }

  private def writeIndent(sb: java.lang.StringBuilder, depth: Int, indentStep: Int): Unit = {
    val total = depth * indentStep
    var idx   = 0
    while (idx < total) {
      sb.append(' ')
      idx += 1
    }
  }

  private def escapeText(text: String): String =
    if (needsEscaping(text)) {
      val len = text.length
      val sb  = new java.lang.StringBuilder(len + 16)
      var idx = 0
      while (idx < len) {
        text.charAt(idx) match {
          case '&'  => sb.append("&amp;")
          case '<'  => sb.append("&lt;")
          case '>'  => sb.append("&gt;")
          case '\r' => sb.append("&#13;")
          case c    => sb.append(c)
        }
        idx += 1
      }
      sb.toString
    } else text

  private def escapeAttribute(attr: String): String =
    if (needsAttributeEscaping(attr)) {
      val len = attr.length
      val sb  = new java.lang.StringBuilder(len + 16)
      var idx = 0
      while (idx < len) {
        attr.charAt(idx) match {
          case '&'  => sb.append("&amp;")
          case '<'  => sb.append("&lt;")
          case '"'  => sb.append("&quot;")
          case '\'' => sb.append("&apos;")
          case '\n' => sb.append("&#10;")
          case '\t' => sb.append("&#9;")
          case '\r' => sb.append("&#13;")
          case c    => sb.append(c)
        }
        idx += 1
      }
      sb.toString
    } else attr

  private def needsEscaping(text: String): Boolean = {
    val len = text.length
    var idx = 0
    while (idx < len) {
      text.charAt(idx) match {
        case '&' | '<' | '>' | '\r' => return true
        case _                      => idx += 1
      }
    }
    false
  }

  private def needsAttributeEscaping(attr: String): Boolean = {
    val len = attr.length
    var idx = 0
    while (idx < len) {
      attr.charAt(idx) match {
        case '&' | '<' | '"' | '\'' | '\n' | '\t' | '\r' => return true
        case _                                           => idx += 1
      }
    }
    false
  }
}
