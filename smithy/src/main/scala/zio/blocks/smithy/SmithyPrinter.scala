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

package zio.blocks.smithy

/**
 * Serializes a `SmithyModel` to Smithy IDL text; `SmithyModel#prettyPrint`
 * calls it.
 *
 * The printer writes the version statement, namespace, use statements, metadata
 * (sorted by key), shape definitions and apply statements, each group separated
 * by blank lines. A `@documentation` trait with a string value becomes `///`
 * comment lines (unless the text contains a carriage return, which is written
 * as an escaped string trait instead), and every trait of an apply statement
 * gets its own `apply` line. A shape's mixins are written as `with [...]` after
 * its name, and a member's `@default` trait is written before it like any other
 * trait. Invalid identifiers or namespaces throw `IllegalArgumentException`
 * rather than emitting malformed or injected IDL. Trait ids in `smithy.api` are
 * written without their namespace, and so are shape references in `smithy.api`,
 * in the model's namespace or with an empty namespace.
 *
 * {{{
 * val model = SmithyModel("2.0", "com.example", Nil, Map.empty, List(
 *   ShapeDefinition("MyString", StringShape("MyString"))
 * ))
 * val idl = model.prettyPrint
 * // "\$version: \"2.0\"\n\nnamespace com.example\n\nstring MyString\n"
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/smithy/#serializing-models Serializing Models]]
 */
private[smithy] object SmithyPrinter {

  private val DocumentationTraitId = ShapeId("smithy.api", "documentation")

  /**
   * Prints a SmithyModel as Smithy IDL text with default 4-space indentation.
   *
   * @param model
   *   the SmithyModel to serialize
   * @return
   *   the Smithy IDL text
   */
  def print(model: SmithyModel): String = print(model, 4)

  /**
   * Prints a SmithyModel as Smithy IDL text with configurable indentation.
   *
   * @param model
   *   the SmithyModel to serialize
   * @param indent
   *   the number of spaces to use for indentation within shapes
   * @return
   *   the Smithy IDL text
   */
  def print(model: SmithyModel, indent: Int): String = {
    val sb         = new StringBuilder
    val pad        = " " * indent
    val localNames = model.shapes.map(_.name).toSet ++ model.useStatements.map(_.name)

    checkedNamespace(model.namespace, "namespace")
    sb.append("$version: \"").append(escapeString(model.version)).append("\"\n")
    sb.append('\n')
    sb.append("namespace ").append(model.namespace).append('\n')

    if (model.useStatements.nonEmpty) {
      sb.append('\n')
      model.useStatements.foreach { id =>
        checkedShapeId(id, "use statement")
        sb.append("use ").append(id.toString).append('\n')
      }
    }

    if (model.metadata.nonEmpty) {
      sb.append('\n')
      model.metadata.toList.sortBy(_._1).foreach { case (key, value) =>
        val printedKey =
          if (isValidSmithyIdentifier(key)) key else "\"" + escapeString(key) + "\""
        sb.append("metadata ").append(printedKey).append(" = ")
        appendNodeValue(sb, value)
        sb.append('\n')
      }
    }

    if (model.shapes.nonEmpty) {
      sb.append('\n')
      val shapeStrings = model.shapes.map(sd => printShapeDefinition(sd, pad, model.namespace, localNames))
      sb.append(shapeStrings.mkString("\n\n"))
      sb.append('\n')
    }

    if (model.applyStatements.nonEmpty) {
      model.applyStatements.foreach { a =>
        val target = checkedApplyTarget(a.target)
        sb.append('\n')
        a.traits.foreach { t =>
          sb.append("apply ").append(target)
          sb.append(' ')
          appendTraitApplication(sb, t, localNames)
          sb.append('\n')
        }
      }
    }

    sb.toString
  }

  private def printShapeDefinition(
    sd: ShapeDefinition,
    pad: String,
    ns: String,
    localNames: Set[String]
  ): String = {
    checkedIdentifier(sd.name, "shape name")
    val sb = new StringBuilder
    appendShapeTraits(sb, sd.shape.traits, "", localNames)
    appendShape(sb, sd, pad, ns, localNames)
    sb.toString
  }

  private def appendShapeTraits(
    sb: StringBuilder,
    traits: List[TraitApplication],
    prefix: String,
    localNames: Set[String]
  ): Unit =
    traits.foreach { t =>
      if (isDocumentation(t))
        appendDocComment(sb, t, prefix, localNames)
      else {
        sb.append(prefix)
        appendTraitApplication(sb, t, localNames)
        sb.append('\n')
      }
    }

  private def isDocumentation(t: TraitApplication): Boolean =
    t.id == DocumentationTraitId

  private def appendDocComment(
    sb: StringBuilder,
    t: TraitApplication,
    prefix: String,
    localNames: Set[String]
  ): Unit =
    t.value match {
      case Some(NodeValue.String(text)) if !text.contains('\r') =>
        text.split("\n", -1).foreach { line =>
          sb.append(prefix).append("///")
          if (line.nonEmpty) sb.append(' ').append(line)
          sb.append('\n')
        }
      case _ =>
        sb.append(prefix)
        appendTraitApplication(sb, t, localNames)
        sb.append('\n')
    }

  private def appendTraitApplication(
    sb: StringBuilder,
    t: TraitApplication,
    localNames: Set[String]
  ): Unit = {
    sb.append('@')
    appendTraitId(sb, t.id, localNames)
    t.value.foreach { v =>
      sb.append('(')
      v match {
        case NodeValue.Object(fields) =>
          appendObjectFields(sb, fields)
        case other =>
          appendNodeValue(sb, other)
      }
      sb.append(')')
    }
  }

  private def appendTraitId(sb: StringBuilder, id: ShapeId, localNames: Set[String]): Unit = {
    if (id.namespace.isEmpty) throw new IllegalArgumentException(s"Invalid Smithy trait id: $id")
    checkedShapeId(id, "trait id")
    if (id.namespace == "smithy.api" && !localNames.contains(id.name)) sb.append(id.name)
    else sb.append(id.toString)
  }

  private def appendMixins(sb: StringBuilder, mixins: List[ShapeId], ns: String): Unit =
    if (mixins.nonEmpty) {
      sb.append(" with [")
      mixins.zipWithIndex.foreach { case (id, i) =>
        sb.append(renderShapeRef(id, ns))
        if (i < mixins.length - 1) sb.append(", ")
      }
      sb.append("]")
    }

  private def appendShape(
    sb: StringBuilder,
    sd: ShapeDefinition,
    pad: String,
    ns: String,
    localNames: Set[String]
  ): Unit =
    sd.shape match {
      case s: BlobShape =>
        sb.append("blob ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: BooleanShape =>
        sb.append("boolean ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: StringShape =>
        sb.append("string ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: ByteShape =>
        sb.append("byte ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: ShortShape =>
        sb.append("short ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: IntegerShape =>
        sb.append("integer ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: LongShape =>
        sb.append("long ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: FloatShape =>
        sb.append("float ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: DoubleShape =>
        sb.append("double ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: BigIntegerShape =>
        sb.append("bigInteger ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: BigDecimalShape =>
        sb.append("bigDecimal ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: TimestampShape =>
        sb.append("timestamp ").append(sd.name); appendMixins(sb, s.mixins, ns)
      case s: DocumentShape =>
        sb.append("document ").append(sd.name); appendMixins(sb, s.mixins, ns)

      case s: EnumShape    => appendEnumShape(sb, sd.name, s, pad, ns, localNames)
      case s: IntEnumShape => appendIntEnumShape(sb, sd.name, s, pad, ns, localNames)

      case s: ListShape      => appendListShape(sb, sd.name, s, pad, ns, localNames)
      case s: MapShape       => appendMapShape(sb, sd.name, s, pad, ns, localNames)
      case s: StructureShape => appendStructureShape(sb, sd.name, s, pad, ns, localNames)
      case s: UnionShape     => appendUnionShape(sb, sd.name, s, pad, ns, localNames)

      case s: ServiceShape   => appendServiceShape(sb, sd.name, s, pad, ns)
      case s: OperationShape => appendOperationShape(sb, sd.name, s, pad, ns)
      case s: ResourceShape  => appendResourceShape(sb, sd.name, s, pad, ns)
    }

  private def appendStructureShape(
    sb: StringBuilder,
    name: String,
    s: StructureShape,
    pad: String,
    ns: String,
    localNames: Set[String]
  ): Unit = {
    sb.append("structure ").append(name)
    appendMixins(sb, s.mixins, ns)
    if (s.members.isEmpty) {
      sb.append(" {}")
    } else {
      sb.append(" {\n")
      s.members.foreach { m =>
        appendShapeTraits(sb, m.traits, pad, localNames)
        sb.append(pad)
          .append(checkedIdentifier(m.name, "member name"))
          .append(": ")
          .append(renderShapeRef(m.target, ns))
          .append('\n')
      }
      sb.append('}')
    }
  }

  private def appendUnionShape(
    sb: StringBuilder,
    name: String,
    s: UnionShape,
    pad: String,
    ns: String,
    localNames: Set[String]
  ): Unit = {
    sb.append("union ").append(name)
    appendMixins(sb, s.mixins, ns)
    if (s.members.isEmpty) {
      sb.append(" {}")
    } else {
      sb.append(" {\n")
      s.members.foreach { m =>
        appendShapeTraits(sb, m.traits, pad, localNames)
        sb.append(pad)
          .append(checkedIdentifier(m.name, "member name"))
          .append(": ")
          .append(renderShapeRef(m.target, ns))
          .append('\n')
      }
      sb.append('}')
    }
  }

  private def appendListShape(
    sb: StringBuilder,
    name: String,
    s: ListShape,
    pad: String,
    ns: String,
    localNames: Set[String]
  ): Unit = {
    sb.append("list ").append(name)
    appendMixins(sb, s.mixins, ns)
    sb.append(" {\n")
    appendShapeTraits(sb, s.member.traits, pad, localNames)
    sb.append(pad)
      .append(checkedIdentifier(s.member.name, "member name"))
      .append(": ")
      .append(renderShapeRef(s.member.target, ns))
      .append('\n')
    sb.append('}')
  }

  private def appendMapShape(
    sb: StringBuilder,
    name: String,
    s: MapShape,
    pad: String,
    ns: String,
    localNames: Set[String]
  ): Unit = {
    sb.append("map ").append(name)
    appendMixins(sb, s.mixins, ns)
    sb.append(" {\n")
    appendShapeTraits(sb, s.key.traits, pad, localNames)
    sb.append(pad)
      .append(checkedIdentifier(s.key.name, "member name"))
      .append(": ")
      .append(renderShapeRef(s.key.target, ns))
      .append('\n')
    appendShapeTraits(sb, s.value.traits, pad, localNames)
    sb.append(pad)
      .append(checkedIdentifier(s.value.name, "member name"))
      .append(": ")
      .append(renderShapeRef(s.value.target, ns))
      .append('\n')
    sb.append('}')
  }

  private def appendEnumShape(
    sb: StringBuilder,
    name: String,
    s: EnumShape,
    pad: String,
    ns: String,
    localNames: Set[String]
  ): Unit = {
    sb.append("enum ").append(name)
    appendMixins(sb, s.mixins, ns)
    if (s.members.isEmpty) {
      sb.append(" {}")
    } else {
      sb.append(" {\n")
      s.members.foreach { m =>
        appendShapeTraits(sb, m.traits, pad, localNames)
        sb.append(pad).append(checkedIdentifier(m.name, "enum member name"))
        m.value.foreach(v => sb.append(" = \"").append(escapeString(v)).append('"'))
        sb.append('\n')
      }
      sb.append('}')
    }
  }

  private def appendIntEnumShape(
    sb: StringBuilder,
    name: String,
    s: IntEnumShape,
    pad: String,
    ns: String,
    localNames: Set[String]
  ): Unit = {
    sb.append("intEnum ").append(name)
    appendMixins(sb, s.mixins, ns)
    if (s.members.isEmpty) {
      sb.append(" {}")
    } else {
      sb.append(" {\n")
      s.members.foreach { m =>
        appendShapeTraits(sb, m.traits, pad, localNames)
        sb.append(pad).append(checkedIdentifier(m.name, "enum member name")).append(" = ").append(m.value).append('\n')
      }
      sb.append('}')
    }
  }

  private def appendServiceShape(
    sb: StringBuilder,
    name: String,
    s: ServiceShape,
    pad: String,
    ns: String
  ): Unit = {
    sb.append("service ").append(name)
    appendMixins(sb, s.mixins, ns)
    sb.append(" {\n")
    s.version.foreach { v =>
      sb.append(pad).append("version: \"").append(escapeString(v)).append("\"\n")
    }
    if (s.operations.nonEmpty)
      appendShapeIdList(sb, "operations", s.operations, pad, ns)
    if (s.resources.nonEmpty)
      appendShapeIdList(sb, "resources", s.resources, pad, ns)
    if (s.errors.nonEmpty)
      appendShapeIdList(sb, "errors", s.errors, pad, ns)
    sb.append('}')
  }

  private def appendOperationShape(
    sb: StringBuilder,
    name: String,
    s: OperationShape,
    pad: String,
    ns: String
  ): Unit = {
    sb.append("operation ").append(name)
    appendMixins(sb, s.mixins, ns)
    sb.append(" {\n")
    s.input.foreach { id =>
      sb.append(pad).append("input: ").append(renderShapeRef(id, ns)).append('\n')
    }
    s.output.foreach { id =>
      sb.append(pad).append("output: ").append(renderShapeRef(id, ns)).append('\n')
    }
    if (s.errors.nonEmpty)
      appendShapeIdList(sb, "errors", s.errors, pad, ns)
    sb.append('}')
  }

  private def appendResourceShape(
    sb: StringBuilder,
    name: String,
    s: ResourceShape,
    pad: String,
    ns: String
  ): Unit = {
    sb.append("resource ").append(name)
    appendMixins(sb, s.mixins, ns)
    sb.append(" {\n")
    if (s.identifiers.nonEmpty) {
      sb.append(pad).append("identifiers: {")
      val entries = s.identifiers.toList.sortBy(_._1)
      entries.zipWithIndex.foreach { case ((k, v), i) =>
        sb.append(checkedIdentifier(k, "resource identifier")).append(": ").append(renderShapeRef(v, ns))
        if (i < entries.length - 1) sb.append(", ")
      }
      sb.append("}\n")
    }
    s.create.foreach(id => sb.append(pad).append("create: ").append(renderShapeRef(id, ns)).append('\n'))
    s.read.foreach(id => sb.append(pad).append("read: ").append(renderShapeRef(id, ns)).append('\n'))
    s.update.foreach(id => sb.append(pad).append("update: ").append(renderShapeRef(id, ns)).append('\n'))
    s.delete.foreach(id => sb.append(pad).append("delete: ").append(renderShapeRef(id, ns)).append('\n'))
    s.list.foreach(id => sb.append(pad).append("list: ").append(renderShapeRef(id, ns)).append('\n'))
    if (s.operations.nonEmpty)
      appendShapeIdList(sb, "operations", s.operations, pad, ns)
    if (s.collectionOperations.nonEmpty)
      appendShapeIdList(sb, "collectionOperations", s.collectionOperations, pad, ns)
    if (s.resources.nonEmpty)
      appendShapeIdList(sb, "resources", s.resources, pad, ns)
    sb.append('}')
  }

  private def appendShapeIdList(
    sb: StringBuilder,
    label: String,
    ids: List[ShapeId],
    pad: String,
    ns: String
  ): Unit = {
    sb.append(pad).append(label).append(": [")
    ids.zipWithIndex.foreach { case (id, i) =>
      sb.append(renderShapeRef(id, ns))
      if (i < ids.length - 1) sb.append(", ")
    }
    sb.append("]\n")
  }

  private def renderShapeRef(id: ShapeId, modelNamespace: String): String = {
    checkedShapeRef(id)
    if (id.namespace.isEmpty || id.namespace == "smithy.api" || id.namespace == modelNamespace) id.name
    else id.toString
  }

  private def appendNodeValue(sb: StringBuilder, v: NodeValue): Unit =
    v match {
      case NodeValue.String(s) =>
        sb.append('"').append(escapeString(s)).append('"')
      case NodeValue.Number(n) =>
        sb.append(n.toString)
      case NodeValue.Boolean(b) =>
        sb.append(if (b) "true" else "false")
      case NodeValue.Null =>
        sb.append("null")
      case NodeValue.Array(vs) =>
        sb.append('[')
        vs.zipWithIndex.foreach { case (item, i) =>
          appendNodeValue(sb, item)
          if (i < vs.length - 1) sb.append(", ")
        }
        sb.append(']')
      case NodeValue.Object(fs) =>
        sb.append('{')
        appendObjectFields(sb, fs)
        sb.append('}')
    }

  private def appendObjectFields(sb: StringBuilder, fields: List[(String, NodeValue)]): Unit =
    fields.zipWithIndex.foreach { case ((key, value), i) =>
      if (isValidSmithyIdentifier(key)) sb.append(key).append(": ")
      else sb.append('"').append(escapeString(key)).append("\": ")
      appendNodeValue(sb, value)
      if (i < fields.length - 1) sb.append(", ")
    }

  private def isAsciiLetter(c: Char): Boolean = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
  private def isAsciiDigit(c: Char): Boolean  = c >= '0' && c <= '9'

  private def isValidSmithyIdentifier(s: String): Boolean =
    s.nonEmpty && (isAsciiLetter(s.charAt(0)) || s.charAt(0) == '_') &&
      s.forall(c => isAsciiLetter(c) || isAsciiDigit(c) || c == '_')

  private def checkedIdentifier(name: String, kind: String): String =
    if (isValidSmithyIdentifier(name)) name
    else throw new IllegalArgumentException(s"Invalid Smithy $kind: $name")

  private def checkedNamespace(namespace: String, kind: String): String = {
    val segments = namespace.split("\\.", -1)
    if (namespace.isEmpty || segments.exists(segment => !isValidSmithyIdentifier(segment)))
      throw new IllegalArgumentException(s"Invalid Smithy $kind: $namespace")
    namespace
  }

  private def checkedShapeRef(id: ShapeId): ShapeId = {
    if (id.namespace.nonEmpty) checkedNamespace(id.namespace, "shape namespace")
    checkedIdentifier(id.name, "shape name")
    id
  }

  private def checkedShapeId(id: ShapeId, kind: String): ShapeId = {
    if (id.namespace.isEmpty) throw new IllegalArgumentException(s"Invalid Smithy $kind: $id")
    checkedShapeRef(id)
    id
  }

  private def checkedApplyTarget(target: String): String =
    if (target.matches("^[A-Za-z_][A-Za-z0-9_.$#]*$")) target
    else throw new IllegalArgumentException(s"Invalid Smithy shape target: $target")

  private def escapeString(s: String): String = {
    val sb = new StringBuilder(s.length)
    var i  = 0
    while (i < s.length) {
      s.charAt(i) match {
        case '"'          => sb.append("\\\"")
        case '\\'         => sb.append("\\\\")
        case '\n'         => sb.append("\\n")
        case '\r'         => sb.append("\\r")
        case '\t'         => sb.append("\\t")
        case '\b'         => sb.append("\\b")
        case '\f'         => sb.append("\\f")
        case c if c < ' ' => sb.append("\\u").append(String.format("%04x", c.toInt: java.lang.Integer))
        case c            => sb.append(c)
      }
      i += 1
    }
    sb.toString
  }
}
