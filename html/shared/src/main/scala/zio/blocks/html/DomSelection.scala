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

import zio.blocks.chunk.{Chunk, ChunkBuilder}

/**
 * A list of nodes picked from a [[Dom]] tree, with methods to narrow, navigate
 * and read them. `Dom#select` returns one; each method returns a new selection
 * or the extracted values, and none of them changes the tree. Use it to check
 * rendered pages in tests or to pull data out of a template.
 *
 * {{{
 * val shop = div(
 *   nav(a(href := "/", "Home"), a(href := "/cart", "Cart")),
 *   ul(className := "products", li(className := "product", "Tea"), li(className := "product sale", "Cake"))
 * )
 * shop.select(CssSelector.Class("product")).texts
 * // Chunk(Tea,Cake)
 * shop.select(CssSelector.Element("nav") > CssSelector.Element("a")).attrs("href")
 * // Chunk(/,/cart)
 * }}}
 *
 * The fluent style chains steps:
 *
 * {{{
 * val dom = div(div(ul(li(p("Fresh bread")), li(p("Cheese")))))
 * dom.select(CssSelector.Element("div")).children.select(CssSelector.Element("p")).texts
 * // Chunk(Fresh bread,Cheese)
 * }}}
 *
 * Attribute reads follow the renderer's merge rules: the last `:=` beats
 * earlier ones, `+=` values are joined after it, and an attribute the renderer
 * leaves out (such as a disabled boolean attribute or `false` `BooleanValue`)
 * does not count. Void elements built with the DSL, such as `img(...)` and
 * `input(...)`, are element nodes for selection and filtering.
 *
 * @see
 *   [[https://zioblocks.com/reference/html/#dom-querying-with-domselection DOM Querying with DomSelection]]
 */
final case class DomSelection(nodes: Chunk[Dom]) extends AnyVal {

  // ─────────────────────────────────────────────────────────────────────────
  // Size Operations
  // ─────────────────────────────────────────────────────────────────────────

  /** Returns `true` if this selection contains no nodes. */
  def isEmpty: Boolean = nodes.isEmpty

  /** Returns `true` if this selection contains at least one node. */
  def nonEmpty: Boolean = nodes.nonEmpty

  /** Returns the number of selected nodes. */
  def length: Int = nodes.length

  // ─────────────────────────────────────────────────────────────────────────
  // Extraction
  // ─────────────────────────────────────────────────────────────────────────

  /** Returns the selected nodes. */
  def toChunk: Chunk[Dom] = nodes

  /** Returns the first node, or `None` when the selection is empty. */
  def headOption: Option[Dom] =
    if (nodes.isEmpty) None
    else new Some(nodes(0))

  // ─────────────────────────────────────────────────────────────────────────
  // Selection
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * Returns the elements below the nodes of this selection that match
   * `selector`, in document order. The selected nodes themselves are not
   * candidates, except as the left side of `>` (child) or `>>` (descendant).
   *
   * Matching covers tag, class, id, `*`, attribute selectors, `&`, `|`, `not`,
   * the `>` child, `>>` descendant and `+`/`~` sibling combinators, including
   * nested combinators, and each matching element is returned once. Void
   * elements built with the DSL, such as `img(...)` and `input(...)`, match
   * like other elements. [[CssSelector.Raw]] is parsed as CSS selector text and
   * follows the same rules; a Raw selector that cannot be parsed makes the
   * whole selector match nothing. Pseudo-classes other than `:not` and
   * pseudo-elements are ignored, so `li().firstChild` matches every `li`.
   *
   * {{{
   * val shop = div(
   *   nav(a(href := "/", "Home"), a(href := "/cart", "Cart")),
   *   ul(className := "products", li(className := "product", "Tea"), li(className := "product sale", "Cake"))
   * )
   * shop.select(CssSelector.Element("li") & CssSelector.Class("sale")).texts
   * // Chunk(Cake)
   * }}}
   */
  def select(selector: CssSelector): DomSelection =
    DomSelection.prepareSelector(selector) match {
      case Some(prepared) =>
        val builder = ChunkBuilder.make[Dom]()
        var i       = 0
        while (i < nodes.length) {
          DomSelection.collectMatches(nodes(i), prepared, builder)
          i += 1
        }
        new DomSelection(builder.result())
      case None => DomSelection.empty
    }

  // ─────────────────────────────────────────────────────────────────────────
  // Navigation
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * Returns the direct children of the element nodes in this selection, text
   * nodes included.
   */
  def children: DomSelection = {
    val builder = ChunkBuilder.make[Dom]()
    var i       = 0
    while (i < nodes.length) {
      nodes(i) match {
        case el: Dom.Element =>
          var j = 0
          while (j < el.children.length) {
            builder += el.children(j)
            j += 1
          }
        case _ => ()
      }
      i += 1
    }
    new DomSelection(builder.result())
  }

  /**
   * Returns every node below the element nodes in this selection, text nodes
   * included, in depth-first pre-order. The selected nodes themselves are not
   * included.
   */
  def descendants: DomSelection = {
    val builder = ChunkBuilder.make[Dom]()
    var i       = 0
    while (i < nodes.length) {
      nodes(i) match {
        case el: Dom.Element =>
          DomSelection.collectAllDescendants(el, builder)
        case _ => ()
      }
      i += 1
    }
    new DomSelection(builder.result())
  }

  /**
   * Returns a selection of the first node, or this selection when it is empty.
   */
  def first: DomSelection =
    if (nodes.isEmpty) this
    else new DomSelection(Chunk.single(nodes(0)))

  /**
   * Returns a selection of the last node, or this selection when it is empty.
   */
  def last: DomSelection =
    if (nodes.isEmpty) this
    else new DomSelection(Chunk.single(nodes(nodes.length - 1)))

  /**
   * Returns a selection of the node at `index`, or an empty selection when
   * `index` is out of range.
   */
  def apply(index: Int): DomSelection =
    if (index < 0 || index >= nodes.length) DomSelection.empty
    else new DomSelection(Chunk.single(nodes(index)))

  // ─────────────────────────────────────────────────────────────────────────
  // Element-specific
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * Keeps only the element nodes: [[Dom.Element]] and [[Dom.Element.Void]]
   * values, so void elements built with the DSL such as `img(...)` stay.
   */
  def elements: DomSelection = new DomSelection(nodes.filter(DomSelection.isElementNode))

  /**
   * Returns one string per text or element node: a text node's content, or the
   * text of every text node below an element, concatenated without separators.
   * Other nodes, including void elements, are skipped.
   */
  def texts: Chunk[String] = {
    val builder = ChunkBuilder.make[String]()
    var i       = 0
    while (i < nodes.length) {
      nodes(i) match {
        case Dom.Text(content) => builder += content
        case el: Dom.Element   => builder += DomSelection.extractText(el)
        case _                 => ()
      }
      i += 1
    }
    builder.result()
  }

  /**
   * Returns the value of attribute `name` for each element node that has one,
   * with repeated attributes merged as rendering does and an attribute the
   * renderer leaves out skipped. Void elements expose their attributes too.
   */
  def attrs(name: String): Chunk[String] = {
    val builder = ChunkBuilder.make[String]()
    var i       = 0
    while (i < nodes.length) {
      DomSelection.getAttributeValue(nodes(i), name) match {
        case Some(v) => builder += v
        case None    => ()
      }
      i += 1
    }
    builder.result()
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Filtering
  // ─────────────────────────────────────────────────────────────────────────

  /** Keeps the nodes that satisfy `predicate`. */
  def filter(predicate: Dom => Boolean): DomSelection =
    new DomSelection(nodes.filter(predicate))

  /** Keeps the element nodes, void elements included, whose tag is `tag`. */
  def withTag(tag: String): DomSelection = new DomSelection(nodes.filter {
    case el: Dom.Element     => el.tag == tag
    case v: Dom.Element.Void => v.tag == tag
    case _                   => false
  })

  /**
   * Keeps the element nodes, void elements included, that have the class `cls`.
   */
  def withClass(cls: String): DomSelection = new DomSelection(nodes.filter {
    case el: Dom.Element     => DomSelection.hasClass(el, cls)
    case v: Dom.Element.Void => DomSelection.hasClass(v, cls)
    case _                   => false
  })

  /**
   * Keeps the element nodes, void elements included, whose `id` is `idValue`.
   */
  def withId(idValue: String): DomSelection = new DomSelection(nodes.filter {
    case el: Dom.Element     => DomSelection.hasAttributeValue(el, "id", idValue)
    case v: Dom.Element.Void => DomSelection.hasAttributeValue(v, "id", idValue)
    case _                   => false
  })

  /**
   * Keeps the element nodes, void elements included, that have attribute `name`
   * with any rendered value. A disabled boolean attribute or a `false`
   * `BooleanValue` renders nothing and does not count.
   */
  def withAttribute(name: String): DomSelection = new DomSelection(nodes.filter {
    case el: Dom.Element     => DomSelection.hasAttribute(el, name)
    case v: Dom.Element.Void => DomSelection.hasAttribute(v, name)
    case _                   => false
  })

  /**
   * Keeps the element nodes, void elements included, whose attribute `name`
   * equals `value`.
   */
  def withAttribute(name: String, value: String): DomSelection = new DomSelection(nodes.filter {
    case el: Dom.Element     => DomSelection.hasAttributeValue(el, name, value)
    case v: Dom.Element.Void => DomSelection.hasAttributeValue(v, name, value)
    case _                   => false
  })

  // ─────────────────────────────────────────────────────────────────────────
  // Modification
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * Returns a selection with `f` applied to each [[Dom.Element]] node; other
   * nodes, including void elements, are kept as they are. The tree the nodes
   * came from is not changed.
   */
  def modifyAll(f: Dom.Element => Dom.Element): DomSelection =
    new DomSelection(nodes.map {
      case el: Dom.Element => f(el)
      case other           => other
    })

  /**
   * Returns a selection of the same length holding `replacement` in every
   * position. The tree the nodes came from is not changed.
   */
  def replaceAll(replacement: Dom): DomSelection =
    new DomSelection(nodes.map(_ => replacement))

  /**
   * Returns an empty selection. The tree the nodes came from is not changed.
   */
  def removeAll: DomSelection = DomSelection.empty

  // ─────────────────────────────────────────────────────────────────────────
  // Combinators
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * Returns the nodes of this selection followed by those of `other`,
   * duplicates kept.
   */
  def ++(other: DomSelection): DomSelection =
    new DomSelection(nodes ++ other.nodes)
}

/** Constructors for [[DomSelection]]. */
object DomSelection {

  /** An empty selection. */
  val empty: DomSelection = new DomSelection(Chunk.empty)

  /** Creates a selection holding `dom`. */
  def single(dom: Dom): DomSelection = new DomSelection(Chunk.single(dom))

  /** Creates a selection holding `nodes`, in order. */
  def fromChunk(nodes: Chunk[Dom]): DomSelection = new DomSelection(nodes)

  /**
   * Selects the elements below `root` that match `selector`; the same as
   * `root.select(selector)`.
   */
  def select(root: Dom, selector: CssSelector): DomSelection =
    new DomSelection(Chunk.single(root)).select(selector)

  // ─── Internal helpers ────────────────────────────────────────────────

  private[html] def isElementNode(node: Dom): Boolean = node match {
    case _: Dom.Element      => true
    case _: Dom.Element.Void => true
    case _                   => false
  }

  private def tagEquals(node: Dom, tag: String): Boolean = node match {
    case el: Dom.Element     => el.tag == tag
    case v: Dom.Element.Void => v.tag == tag
    case _                   => false
  }

  private def attributesOf(node: Dom): Chunk[Dom.Attribute] = node match {
    case el: Dom.Element     => el.attributes
    case v: Dom.Element.Void => v.attributes
    case _                   => Chunk.empty
  }

  private final class NodeContext(
    val node: Dom,
    val parent: NodeContext,
    val siblings: Chunk[Dom],
    val index: Int
  )

  /**
   * Matches `node` against `selector` without parent or sibling context. The
   * simple selectors and `Raw` selectors match; combinators that need a parent
   * or sibling (`Child`, `Descendant`, `AdjacentSibling`, `GeneralSibling`)
   * return `false`.
   */
  private[html] def selectorMatches(node: Dom, selector: CssSelector): Boolean =
    prepareSelector(selector) match {
      case Some(prepared) =>
        val context = new NodeContext(node, null, Chunk.empty, 0)
        matches(context, prepared)
      case None => false
    }

  private def prepareSelector(selector: CssSelector): Option[CssSelector] =
    selector match {
      case CssSelector.Raw(value)                  => CssSelectorParser.parse(value).toOption
      case CssSelector.And(left, right)            => preparePair(left, right)((a, b) => CssSelector.And(a, b))
      case CssSelector.Or(left, right)             => preparePair(left, right)((a, b) => CssSelector.Or(a, b))
      case CssSelector.Child(parent, child)        => preparePair(parent, child)((a, b) => CssSelector.Child(a, b))
      case CssSelector.Descendant(parent, child)   => preparePair(parent, child)((a, b) => CssSelector.Descendant(a, b))
      case CssSelector.AdjacentSibling(prev, next) =>
        preparePair(prev, next)((a, b) => CssSelector.AdjacentSibling(a, b))
      case CssSelector.GeneralSibling(prev, next) =>
        preparePair(prev, next)((a, b) => CssSelector.GeneralSibling(a, b))
      case CssSelector.Not(inner, negated)             => preparePair(inner, negated)((a, b) => CssSelector.Not(a, b))
      case CssSelector.Attribute(inner, attr, matcher) =>
        prepareSelector(inner).map(CssSelector.Attribute(_, attr, matcher))
      case CssSelector.PseudoClass(inner, pseudoClass) =>
        prepareSelector(inner).map(CssSelector.PseudoClass(_, pseudoClass))
      case CssSelector.PseudoElement(inner, pseudoElement) =>
        prepareSelector(inner).map(CssSelector.PseudoElement(_, pseudoElement))
      case element: CssSelector.Element => Some(element)
      case cls: CssSelector.Class       => Some(cls)
      case id: CssSelector.Id           => Some(id)
      case CssSelector.Universal        => Some(CssSelector.Universal)
    }

  private def preparePair(
    left: CssSelector,
    right: CssSelector
  )(build: (CssSelector, CssSelector) => CssSelector): Option[CssSelector] =
    prepareSelector(left) match {
      case None        => None
      case Some(pleft) =>
        prepareSelector(right) match {
          case None         => None
          case Some(pright) => Some(build(pleft, pright))
        }
    }

  private def matches(context: NodeContext, selector: CssSelector): Boolean =
    selector match {
      case CssSelector.Element(tag)                    => tagEquals(context.node, tag)
      case CssSelector.Class(cls)                      => hasClass(context.node, cls)
      case CssSelector.Id(idVal)                       => hasAttributeValue(context.node, "id", idVal)
      case CssSelector.Universal                       => true
      case CssSelector.And(a, b)                       => matches(context, a) && matches(context, b)
      case CssSelector.Or(a, b)                        => matches(context, a) || matches(context, b)
      case CssSelector.Not(inner, neg)                 => matches(context, inner) && !matches(context, neg)
      case CssSelector.Attribute(inner, attr, matcher) =>
        matches(context, inner) && matchesAttribute(context.node, attr, matcher)
      case CssSelector.PseudoClass(inner, _)   => matches(context, inner)
      case CssSelector.PseudoElement(inner, _) => matches(context, inner)
      case CssSelector.Raw(_)                  => false
      case CssSelector.Child(parent, child)    =>
        matches(context, child) && context.parent != null && matches(context.parent, parent)
      case CssSelector.Descendant(ancestor, descendant) =>
        matches(context, descendant) && hasMatchingAncestor(context.parent, ancestor)
      case CssSelector.AdjacentSibling(previous, next) =>
        matches(context, next) && matchesPrecedingSibling(context, previous, adjacentOnly = true)
      case CssSelector.GeneralSibling(previous, sibling) =>
        matches(context, sibling) && matchesPrecedingSibling(context, previous, adjacentOnly = false)
    }

  private def hasMatchingAncestor(parent: NodeContext, selector: CssSelector): Boolean = {
    var current = parent
    while (current != null) {
      if (matches(current, selector)) return true
      current = current.parent
    }
    false
  }

  private def matchesPrecedingSibling(
    context: NodeContext,
    selector: CssSelector,
    adjacentOnly: Boolean
  ): Boolean = {
    var i = context.index - 1
    while (i >= 0) {
      val sibling = context.siblings(i)
      if (isElementNode(sibling)) {
        val siblingContext = new NodeContext(sibling, context.parent, context.siblings, i)
        if (matches(siblingContext, selector)) return true
        if (adjacentOnly) return false
      }
      i -= 1
    }
    false
  }

  private def matchesAttribute(node: Dom, attr: String, matcher: Option[CssSelector.AttributeMatch]): Boolean =
    matcher match {
      case None    => hasAttribute(node, attr)
      case Some(m) =>
        getAttributeValue(node, attr) match {
          case None    => false
          case Some(v) =>
            m match {
              case CssSelector.AttributeMatch.Exact(expected)    => v == expected
              case CssSelector.AttributeMatch.Contains(sub)      => sub.nonEmpty && v.indexOf(sub) >= 0
              case CssSelector.AttributeMatch.StartsWith(prefix) =>
                prefix.nonEmpty && v.startsWith(prefix)
              case CssSelector.AttributeMatch.EndsWith(suffix) =>
                suffix.nonEmpty && v.endsWith(suffix)
              case CssSelector.AttributeMatch.WhitespaceContains(word) =>
                word.nonEmpty && v.split("\\s+").exists(_ == word)
              case CssSelector.AttributeMatch.HyphenPrefix(hyphenPrefix) =>
                hyphenPrefix.nonEmpty && (v == hyphenPrefix || v.startsWith(hyphenPrefix + "-"))
            }
        }
    }

  /**
   * Collects descendants of `root`, including void elements, matching
   * `selector` in document order.
   */
  private def collectMatches(root: Dom, selector: CssSelector, builder: ChunkBuilder[Dom]): Unit =
    root match {
      case el: Dom.Element =>
        val rootContext = new NodeContext(el, null, Chunk.empty, 0)
        collectChildMatches(el.children, rootContext, selector, builder)
      case _ => ()
    }

  private def collectChildMatches(
    children: Chunk[Dom],
    parent: NodeContext,
    selector: CssSelector,
    builder: ChunkBuilder[Dom]
  ): Unit = {
    var i = 0
    while (i < children.length) {
      val child        = children(i)
      val childContext = new NodeContext(child, parent, children, i)
      if (isElementNode(child) && matches(childContext, selector)) builder += child
      child match {
        case el: Dom.Element => collectChildMatches(el.children, childContext, selector, builder)
        case _               => ()
      }
      i += 1
    }
  }

  /** Collects every node below `el`, of any kind. */
  private def collectAllDescendants(el: Dom.Element, builder: ChunkBuilder[Dom]): Unit = {
    var i = 0
    while (i < el.children.length) {
      val child = el.children(i)
      builder += child
      child match {
        case childEl: Dom.Element => collectAllDescendants(childEl, builder)
        case _                    => ()
      }
      i += 1
    }
  }

  /** Extracts concatenated text content from an element. */
  private[html] def extractText(el: Dom.Element): String = {
    val sb = new java.lang.StringBuilder
    extractTextImpl(el, sb)
    sb.toString
  }

  private def extractTextImpl(node: Dom, sb: java.lang.StringBuilder): Unit = node match {
    case Dom.Text(content) => sb.append(content)
    case el: Dom.Element   =>
      var i = 0
      while (i < el.children.length) {
        extractTextImpl(el.children(i), sb)
        i += 1
      }
    case _ => ()
  }

  /** Checks whether a node has class `cls` as resolved by rendering. */
  private[html] def hasClass(node: Dom, cls: String): Boolean =
    getAttributeValue(node, "class") match {
      case Some(value) => splitContains(value, cls)
      case None        => false
    }

  private def splitContains(spaceDelimited: String, target: String): Boolean = {
    val len = spaceDelimited.length
    val tl  = target.length
    if (tl == 0 || len == 0) return false
    var start = 0
    while (start < len) {
      while (start < len && spaceDelimited.charAt(start) == ' ') start += 1
      var end = start
      while (end < len && spaceDelimited.charAt(end) != ' ') end += 1
      if (end - start == tl && spaceDelimited.regionMatches(start, target, 0, tl)) return true
      start = end
    }
    false
  }

  /** Checks if a node has an attribute with the given name as rendered. */
  private[html] def hasAttribute(node: Dom, name: String): Boolean = {
    val attrs = Dom.resolveAttributes(attributesOf(node))
    var i     = 0
    while (i < attrs.length) {
      attrs(i) match {
        case Dom.Attribute.KeyValue(n, value) if n == name =>
          val present = value match {
            case Dom.AttributeValue.StringValue(_)        => true
            case Dom.AttributeValue.MultiValue(values, _) => values.nonEmpty
            case Dom.AttributeValue.JsValue(_)            => true
            case Dom.AttributeValue.BooleanValue(v)       => v
          }
          if (present) return true
        case Dom.Attribute.BooleanAttribute(n, enabled) if n == name =>
          if (enabled) return true
        case _ => ()
      }
      i += 1
    }
    false
  }

  /** Checks if a node has an attribute with the given name and value. */
  private[html] def hasAttributeValue(node: Dom, name: String, value: String): Boolean =
    getAttributeValue(node, name) match {
      case Some(v) => v == value
      case None    => false
    }

  /**
   * Returns the rendered value of attribute `name`, merging repeated attributes
   * as rendering does; attributes the renderer leaves out return `None`.
   */
  private[html] def getAttributeValue(node: Dom, name: String): Option[String] = {
    val attrs = Dom.resolveAttributes(attributesOf(node))
    var i     = 0
    while (i < attrs.length) {
      attrs(i) match {
        case Dom.Attribute.KeyValue(n, value) if n == name =>
          return (value match {
            case Dom.AttributeValue.StringValue(v)          => new Some(v)
            case Dom.AttributeValue.MultiValue(values, sep) =>
              if (values.isEmpty) None
              else {
                val sb = new java.lang.StringBuilder
                var j  = 0
                while (j < values.length) {
                  if (j > 0) sb.append(sep.render)
                  sb.append(values(j))
                  j += 1
                }
                new Some(sb.toString)
              }
            case Dom.AttributeValue.BooleanValue(v) => if (v) new Some("true") else None
            case Dom.AttributeValue.JsValue(js)     => new Some(js.value)
          })
        case _ => ()
      }
      i += 1
    }
    None
  }
}
