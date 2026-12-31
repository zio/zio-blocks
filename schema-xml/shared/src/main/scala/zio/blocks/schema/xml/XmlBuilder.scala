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

/**
 * A fluent builder for constructing XML nodes programmatically.
 *
 * Provides factory methods for creating XML nodes and an ElementBuilder class
 * for building elements with a fluent API.
 *
 * Example:
 * {{{
 * val elem = XmlBuilder
 *   .element("root")
 *   .attr("id", "1")
 *   .attr("class", "main")
 *   .child(XmlBuilder.element("child").text("content").build)
 *   .build
 *
 * elem.print // <root id="1" class="main"><child>content</child></root>
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/schema/built-in-codecs/xml/ XML]]
 */
object XmlBuilder {

  /**
   * Creates an ElementBuilder for constructing an element with the given local
   * name.
   *
   * @param name
   *   The local name of the element
   * @return
   *   An ElementBuilder for fluent construction
   */
  def element(name: String): ElementBuilder = new ElementBuilder(XmlName(name), Chunk.empty, Chunk.empty)

  /**
   * Creates an ElementBuilder for constructing an element with the given
   * XmlName.
   *
   * @param name
   *   The XmlName (possibly with namespace) of the element
   * @return
   *   An ElementBuilder for fluent construction
   */
  def element(name: XmlName): ElementBuilder = new ElementBuilder(name, Chunk.empty, Chunk.empty)

  /**
   * Creates a Text node with the given content.
   *
   * @param value
   *   The text content
   * @return
   *   A Text node
   */
  def text(value: String): Xml.Text = new Xml.Text(value)

  /**
   * Creates a CData node with the given content.
   *
   * @param value
   *   The CDATA content
   * @return
   *   A CData node
   */
  def cdata(value: String): Xml.CData = new Xml.CData(value)

  /**
   * Creates a Comment node with the given content.
   *
   * @param value
   *   The comment content
   * @return
   *   A Comment node
   */
  def comment(value: String): Xml.Comment = new Xml.Comment(value)

  /**
   * Creates a ProcessingInstruction node with the given target and data.
   *
   * @param target
   *   The processing instruction target
   * @param data
   *   The processing instruction data
   * @return
   *   A ProcessingInstruction node
   */
  def processingInstruction(target: String, data: String): Xml.ProcessingInstruction =
    new Xml.ProcessingInstruction(target, data)

  /**
   * A fluent builder for constructing XML elements.
   *
   * Accumulates attributes and children, allowing them to be added in any order
   * via method chaining.
   *
   * @param name
   *   The element name
   * @param attributes
   *   Accumulated attributes
   * @param children
   *   Accumulated children
   */
  final case class ElementBuilder(
    name: XmlName,
    attributes: Chunk[(XmlName, String)],
    children: Chunk[Xml]
  ) {

    /**
     * Adds an attribute with a string name. The attribute is appended: an
     * existing attribute with the same name is kept, so the element can end up
     * with both.
     *
     * @param name
     *   The attribute name
     * @param value
     *   The attribute value
     * @return
     *   A new ElementBuilder with the attribute added
     */
    def attr(name: String, value: String): ElementBuilder = attr(XmlName(name), value)

    /**
     * Adds an attribute with an XmlName (possibly namespaced). The writer
     * prints the name's prefix and adds an `xmlns:prefix` declaration for a
     * prefixed attribute's namespace when it is not already declared.
     *
     * @param name
     *   The attribute name (possibly with namespace)
     * @param value
     *   The attribute value
     * @return
     *   A new ElementBuilder with the attribute added
     */
    def attr(name: XmlName, value: String): ElementBuilder = copy(attributes = attributes :+ (name, value))

    /**
     * Adds a single child node.
     *
     * @param xml
     *   The child node to add
     * @return
     *   A new ElementBuilder with the child added
     */
    def child(xml: Xml): ElementBuilder = copy(children = children :+ xml)

    /**
     * Adds multiple child nodes.
     *
     * @param xmls
     *   The child nodes to add
     * @return
     *   A new ElementBuilder with all children added
     */
    def children(xmls: Xml*): ElementBuilder = copy(children = children ++ Chunk.from(xmls))

    /**
     * Adds a text node as a child.
     *
     * @param value
     *   The text content
     * @return
     *   A new ElementBuilder with the text node added
     */
    def text(value: String): ElementBuilder = child(new Xml.Text(value))

    /**
     * Builds and returns the final Element.
     *
     * @return
     *   The constructed Xml.Element
     */
    def build: Xml.Element = new Xml.Element(name, attributes, children)
  }
}
