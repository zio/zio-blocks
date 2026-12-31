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

/**
 * Represents an XML qualified name with an optional namespace URI and prefix.
 *
 * [[XmlReader]] resolves `xmlns` and `xmlns:prefix` declarations into
 * `namespace` for elements and prefixed attributes, and drops the declarations
 * from the attribute list.
 *
 * {{{
 * import zio.blocks.chunk.Chunk
 *
 * val feed = XmlName.parse("{http://www.w3.org/2005/Atom}atom:feed")
 *
 * feed.qualifiedName                            // atom:feed
 * Xml.Element(feed, Chunk.empty, Chunk.empty).print // <atom:feed xmlns:atom="http://www.w3.org/2005/Atom"/>
 * }}}
 *
 * @param localName
 *   The local part of the name (without prefix)
 * @param prefix
 *   Optional namespace prefix. The writer prints the name as
 *   `prefix:localName`.
 * @param namespace
 *   Optional namespace URI. On an element name or a prefixed attribute name,
 *   the writer adds an `xmlns` (or `xmlns:prefix`) declaration for it; an
 *   unprefixed attribute name's namespace is not written. A prefix with no
 *   namespace is written without a declaration, which [[XmlReader]] rejects as
 *   an undeclared prefix.
 */
final case class XmlName(localName: String, prefix: Option[String] = None, namespace: Option[String] = None) {

  /** Returns true if this name has a namespace. */
  def hasNamespace: Boolean = namespace.isDefined

  /** Returns the namespace URI or empty string if none. */
  def namespaceOrEmpty: String = namespace match {
    case Some(ns) => ns
    case _        => ""
  }

  /** Creates a new XmlName with the given namespace. */
  def withNamespace(ns: String): XmlName = copy(namespace = new Some(ns))

  /** Creates a new XmlName without namespace. */
  def withoutNamespace: XmlName = copy(namespace = None)

  /** Creates a new XmlName with the given prefix. */
  def withPrefix(p: String): XmlName = copy(prefix = new Some(p))

  /** Creates a new XmlName without prefix. */
  def withoutPrefix: XmlName = copy(prefix = None)

  /**
   * Returns the qualified name as "prefix:localName" or just "localName" if no
   * prefix.
   */
  def qualifiedName: String = prefix match {
    case Some(p) => s"$p:$localName"
    case _       => localName
  }

  override def toString: String = namespace match {
    case Some(ns) =>
      prefix match {
        case Some(p) => s"{$ns}$p:$localName"
        case _       => s"{$ns}$localName"
      }
    case _ => qualifiedName
  }
}

/** Constructors and a parser for [[XmlName]]. */
object XmlName {

  /** Creates an XmlName with just a local name (no namespace or prefix). */
  def apply(localName: String): XmlName = new XmlName(localName, None, None)

  /**
   * Creates an XmlName with a local name and a namespace URI, without a prefix.
   */
  def apply(localName: String, namespace: String): XmlName = new XmlName(localName, None, new Some(namespace))

  /**
   * Parses an XmlName from a string in the format "{namespace}localName",
   * "{namespace}prefix:localName", "prefix:localName", or "localName". A string
   * that starts with `{` but has no closing `}` becomes the local name as is.
   */
  def parse(s: String): XmlName =
    if (s.startsWith("{")) {
      val endBrace = s.indexOf('}')
      if (endBrace > 0) {
        val ns   = s.substring(1, endBrace)
        val rest = s.substring(endBrace + 1)
        if (rest.contains(":")) {
          val colonIdx = rest.indexOf(':')
          new XmlName(rest.substring(colonIdx + 1), new Some(rest.substring(0, colonIdx)), new Some(ns))
        } else new XmlName(rest, None, new Some(ns))
      } else new XmlName(s, None, None)
    } else if (s.contains(":")) {
      val colonIdx = s.indexOf(':')
      new XmlName(s.substring(colonIdx + 1), new Some(s.substring(0, colonIdx)), None)
    } else new XmlName(s, None, None)
}
