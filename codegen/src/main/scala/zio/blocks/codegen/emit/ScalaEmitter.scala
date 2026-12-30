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

package zio.blocks.codegen.emit

import zio.blocks.codegen.ir._

/**
 * Emits Scala source code from the codegen IR. [[ScalaEmitter.emit]] turns a
 * whole `ScalaFile` into the text of a `.scala` file; the other methods emit
 * one piece (a type reference, an annotation, a field, an import, a type
 * definition, a member) and are useful for tests or for assembling output by
 * hand. An [[EmitterConfig]] chooses Scala 3 or Scala 2 syntax, indentation,
 * import sorting and trailing commas.
 *
 * Type, field, member and parameter names are wrapped in backquotes when they
 * are Scala 2 or Scala 3 keywords or not plain identifiers; a name containing a
 * backquote or a line break is rejected with `IllegalArgumentException`. Enum
 * case names, package and import paths, annotation names and derived type names
 * escape each dot-separated segment the same way; raw type references are
 * checked to use only safe Scala type syntax characters. Doc comments escape
 * comment openers and closers so comment text cannot break out of the comment.
 * In Scala 2 output, an extension block's implicit class name is derived from
 * the emitted parameter type with non-identifier characters removed. The output
 * is not checked by a compiler, and a few IR fields are accepted but never
 * emitted (known bugs, listed on `Enum`, `SealedTrait`, `Field`,
 * `AbstractClass` and `EnumCase.ParameterizedCase`).
 *
 * {{{
 * import zio.blocks.codegen.ir._
 * import zio.blocks.codegen.emit.{EmitterConfig, ScalaEmitter}
 *
 * val user = CaseClass(
 *   "User",
 *   fields = List(Field("id", TypeRef.Long), Field("email", TypeRef.String)),
 *   derives = List("Schema")
 * )
 * val file = ScalaFile(
 *   PackageDecl("com.example"),
 *   imports = List(Import.WildcardImport("zio.blocks.schema")),
 *   types = List(user)
 * )
 *
 * ScalaEmitter.emit(file)
 * // package com.example
 * //
 * // import zio.blocks.schema.*
 * //
 * // case class User(
 * //   id: Long,
 * //   email: String,
 * // ) derives Schema
 *
 * ScalaEmitter.emit(file, EmitterConfig.scala2)
 * // package com.example
 * //
 * // import zio.blocks.schema._
 * //
 * // case class User(
 * //   id: Long,
 * //   email: String
 * // )
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/codegen/scala-emitter/ ScalaEmitter]]
 */
object ScalaEmitter {

  /**
   * Emits a Scala type reference as a string. A name that contains a `.` or one
   * of `()[]=>` is written as is after checking that it only uses safe Scala
   * type syntax characters; any other name that is a keyword or not a plain
   * identifier is wrapped in backquotes.
   *
   * @param typeRef
   *   The type reference to emit
   * @return
   *   The Scala type string (e.g., "String", "List[Int]", "Map[String, Int]")
   * @throws IllegalArgumentException
   *   if a raw type name contains characters that could escape type position
   */
  def emitTypeRef(typeRef: TypeRef): String = typeRef.name match {
    case "|" => typeRef.typeArgs.map(emitTypeRef).mkString(" | ")
    case "&" => typeRef.typeArgs.map(emitTypeRef).mkString(" & ")
    case _   =>
      val safeName =
        if (typeRef.name.contains('.') || typeRef.name.exists(c => "()[]=>".contains(c))) {
          rejectUnsafeTypeRefName(typeRef.name)
          typeRef.name
        } else escapeName(typeRef.name)
      if (typeRef.typeArgs.isEmpty) safeName
      else s"${safeName}[${typeRef.typeArgs.map(emitTypeRef).mkString(", ")}]"
  }

  /**
   * Emits a type parameter with optional variance and bounds.
   *
   * @param tp
   *   The TypeParam to emit
   * @return
   *   The Scala type parameter string (e.g., "+A", "A <: Serializable")
   */
  def emitTypeParam(tp: TypeParam): String = {
    val sb = new StringBuilder
    tp.variance match {
      case Variance.Covariant     => sb.append("+")
      case Variance.Contravariant => sb.append("-")
      case Variance.Invariant     => ()
    }
    sb.append(escapeName(tp.name))
    if (tp.typeParams.nonEmpty)
      sb.append("[").append(tp.typeParams.map(emitTypeParam).mkString(", ")).append("]")
    tp.lowerBound.foreach(lb => sb.append(" >: ").append(emitTypeRef(lb)))
    tp.upperBound.foreach(ub => sb.append(" <: ").append(emitTypeRef(ub)))
    tp.contextBounds.foreach(cb => sb.append(": ").append(emitTypeRef(cb)))
    sb.toString
  }

  private def typeParamsToTypeRefs(tps: List[TypeParam]): List[TypeRef] =
    tps.map(tp => TypeRef(tp.name))

  /**
   * Emits a Scala annotation as a string.
   *
   * @param annotation
   *   The annotation to emit
   * @return
   *   The Scala annotation string (e.g., "@required", "@deprecated(message =
   *   \"use v2\")")
   */
  def emitAnnotation(annotation: Annotation): String = {
    val name = emitQualifiedName(annotation.name, "annotation name")
    if (annotation.args.isEmpty) s"@$name"
    else {
      val argsStr = annotation.args.map { case (k, v) => s"${escapeName(k)} = $v" }.mkString(", ")
      s"@$name($argsStr)"
    }
  }

  /**
   * Emits a case class field as a string, including annotations and default
   * values.
   *
   * @param field
   *   The field to emit
   * @param config
   *   The emitter configuration; not read
   * @return
   *   The field string, with each annotation on its own line above the field
   *   declaration
   */
  def emitField(field: Field, @scala.annotation.unused config: EmitterConfig): String = {
    val typeStr    = emitTypeRef(field.typeRef)
    val defaultStr = field.defaultValue.fold("")(d => s" = $d")
    val fieldStr   = s"${escapeName(field.name)}: $typeStr$defaultStr"
    if (field.annotations.isEmpty) fieldStr
    else {
      val annotStrs = field.annotations.map(emitAnnotation)
      (annotStrs :+ fieldStr).mkString("\n")
    }
  }

  /**
   * Emits a Scala import statement using Scala 3 syntax by default.
   *
   * @param imp
   *   The import to emit
   * @return
   *   The Scala import string
   */
  def emitImport(imp: Import): String = emitImport(imp, EmitterConfig.default)

  /**
   * Emits a Scala import statement respecting the given configuration.
   *
   * @param imp
   *   The import to emit
   * @param config
   *   The emitter configuration (controls Scala 2 vs 3 syntax)
   * @return
   *   The Scala import string
   */
  def emitImport(imp: Import, config: EmitterConfig): String = imp match {
    case Import.SingleImport(path, name) =>
      s"import ${emitQualifiedName(path, "import path")}.${checkedName(name, "import name")}"
    case Import.WildcardImport(path) =>
      val wildcard = if (config.scala3Syntax) "*" else "_"
      s"import ${emitQualifiedName(path, "import path")}.$wildcard"
    case Import.RenameImport(path, from, to) =>
      val arrow = if (config.scala3Syntax) "as" else "=>"
      s"import ${emitQualifiedName(path, "import path")}.{${checkedName(from, "import name")} $arrow ${checkedName(to, "import alias")}}"
    case Import.GroupImport(path, names) =>
      if (names.isEmpty) ""
      else
        s"import ${emitQualifiedName(path, "import path")}.{${names.map(n => checkedName(n, "import name")).mkString(", ")}}"
  }

  /**
   * Emits a Scala package declaration.
   *
   * @param pkg
   *   The package declaration to emit
   * @return
   *   The Scala package declaration string (e.g., "package com.example"), or an
   *   empty string for an empty path
   */
  def emitPackageDecl(pkg: PackageDecl): String =
    if (pkg.path.isEmpty) "" else s"package ${emitQualifiedName(pkg.path, "package path")}"

  /**
   * Organizes imports by deduplicating and optionally sorting them.
   *
   * @param imports
   *   The list of imports to organize
   * @param config
   *   The emitter configuration (controls whether sorting is applied)
   * @return
   *   The organized list of imports; empty group imports are dropped
   */
  def organizeImports(imports: List[Import], config: EmitterConfig): List[Import] = {
    val deduped = imports.distinct.filter {
      case Import.GroupImport(_, names) => names.nonEmpty
      case _                            => true
    }
    if (config.sortImports) deduped.sortBy(importSortKey)
    else deduped
  }

  private def importSortKey(imp: Import): String = imp match {
    case Import.SingleImport(path, name)     => s"$path.$name"
    case Import.WildcardImport(path)         => s"$path.*"
    case Import.RenameImport(path, from, to) => s"$path.$from"
    case Import.GroupImport(path, names)     => s"$path.${names.headOption.getOrElse("")}"
  }

  private def ind(level: Int, config: EmitterConfig): String =
    " " * (level * config.indentWidth)

  /**
   * Emits a complete Scala source file as a string: the package line, a blank
   * line and the imports (organized by `organizeImports`), then each type
   * definition after a blank line.
   *
   * @param file
   *   The ScalaFile IR node to emit
   * @param config
   *   The emitter configuration (defaults to EmitterConfig.default)
   * @return
   *   The complete Scala source code as a string
   */
  def emit(file: ScalaFile, config: EmitterConfig = EmitterConfig.default): String = {
    val sb     = new StringBuilder
    val pkgStr = emitPackageDecl(file.packageDecl)
    if (pkgStr.nonEmpty) {
      sb.append(pkgStr).append("\n")
    }
    val organized   = organizeImports(file.imports, config)
    val importLines = organized.map(imp => emitImport(imp, config)).filter(_.nonEmpty)
    if (importLines.nonEmpty) {
      sb.append("\n")
      importLines.foreach { line =>
        sb.append(line)
        sb.append("\n")
      }
    }
    file.types.foreach { typeDef =>
      sb.append("\n")
      sb.append(emitTypeDefinition(typeDef, config, 0))
      sb.append("\n")
    }
    sb.toString
  }

  /**
   * Emits any TypeDefinition by dispatching to the appropriate method.
   *
   * @param typeDef
   *   The type definition to emit
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala code for the type definition
   */
  def emitTypeDefinition(typeDef: TypeDefinition, config: EmitterConfig, indent: Int = 0): String =
    typeDef match {
      case cc: CaseClass     => emitCaseClass(cc, config, indent)
      case st: SealedTrait   => emitSealedTrait(st, config, indent)
      case en: Enum          => emitEnum(en, config, indent)
      case od: ObjectDef     => emitObjectDef(od, config, indent)
      case nt: Newtype       => emitNewtype(nt, config, indent)
      case t: Trait          => emitTrait(t, config, indent)
      case ac: AbstractClass => emitAbstractClass(ac, config, indent)
      case ot: OpaqueType    => emitOpaqueType(ot, config, indent)
      case ta: TypeAlias     => emitTypeAlias(ta, config, indent)
    }

  /**
   * Emits a case class definition.
   *
   * @param cc
   *   The CaseClass IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala case class code
   */
  def emitCaseClass(cc: CaseClass, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)
    val inner  = ind(indent + 1, config)

    appendDoc(sb, prefix, cc.doc)
    cc.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    sb.append(prefix).append("case class ").append(escapeName(cc.name))
    if (cc.typeParams.nonEmpty)
      sb.append("[").append(cc.typeParams.map(emitTypeParam).mkString(", ")).append("]")
    sb.append("(")

    if (cc.fields.isEmpty) {
      sb.append(")")
    } else {
      sb.append("\n")
      cc.fields.zipWithIndex.foreach { case (field, idx) =>
        val fieldStr   = emitField(field, config)
        val fieldLines = fieldStr.split("\n")
        fieldLines.init.foreach { line =>
          sb.append(inner).append(line).append("\n")
        }
        sb.append(inner).append(fieldLines.last)
        if (config.trailingCommas || idx < cc.fields.length - 1)
          sb.append(",")
        sb.append("\n")
      }
      sb.append(prefix).append(")")
    }

    val allExtends =
      if (cc.isValueClass && !cc.extendsTypes.exists(_.name == "AnyVal")) TypeRef("AnyVal") :: cc.extendsTypes
      else cc.extendsTypes
    if (allExtends.nonEmpty)
      sb.append(" extends ").append(allExtends.map(emitTypeRef).mkString(" with "))

    if (config.scala3Syntax && cc.derives.nonEmpty)
      sb.append(" derives ")
        .append(cc.derives.map(d => emitQualifiedName(d, "derived type name")).mkString(", "))

    cc.companion.foreach { comp =>
      sb.append("\n")
      sb.append(emitCompanionObject(cc.name, comp, config, indent))
    }

    sb.toString
  }

  /**
   * Emits a sealed trait definition.
   *
   * @param st
   *   The SealedTrait IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala sealed trait code
   */
  def emitSealedTrait(st: SealedTrait, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)

    appendDoc(sb, prefix, st.doc)
    st.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    sb.append(prefix).append("sealed trait ").append(escapeName(st.name))
    if (st.typeParams.nonEmpty)
      sb.append("[").append(st.typeParams.map(emitTypeParam).mkString(", ")).append("]")
    if (st.extendsTypes.nonEmpty)
      sb.append(" extends ").append(st.extendsTypes.map(emitTypeRef).mkString(" with "))
    st.selfType.foreach { selfTp =>
      sb.append(" { self: ").append(emitTypeRef(selfTp)).append(" => }")
    }
    if (st.cases.nonEmpty || st.companion.isDefined) {
      val companionMembers                = st.companion.map(_.members).getOrElse(Nil)
      val caseMembers: List[ObjectMember] = st.cases.map {
        case SealedTraitCase.CaseClassCase(cc) =>
          val extended =
            if (cc.extendsTypes.exists(_.name == st.name)) cc
            else cc.copy(extendsTypes = cc.extendsTypes :+ TypeRef(st.name, typeParamsToTypeRefs(st.typeParams)))
          ObjectMember.NestedType(extended)
        case SealedTraitCase.CaseObjectCase(name) =>
          ObjectMember.NestedType(
            ObjectDef(
              name,
              extendsTypes = List(TypeRef(st.name, typeParamsToTypeRefs(st.typeParams))),
              isCaseObject = true
            )
          )
      }
      val allMembers = caseMembers ++ companionMembers
      sb.append("\n")
      sb.append(emitCompanionObject(st.name, CompanionObject(allMembers), config, indent))
    }

    sb.toString
  }

  /**
   * Emits an enum definition. Uses Scala 3 enum syntax when config.scala3Syntax
   * is true; otherwise emits as sealed trait + companion. The enum's type
   * parameters, `derives` and companion are dropped in both cases (a known
   * bug).
   *
   * @param en
   *   The Enum IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala enum code
   */
  def emitEnum(en: Enum, config: EmitterConfig, indent: Int = 0): String =
    if (config.scala3Syntax) emitEnumScala3(en, config, indent)
    else emitEnumAsSealed(en, config, indent)

  private def emitEnumScala3(en: Enum, config: EmitterConfig, indent: Int): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)
    val inner  = ind(indent + 1, config)

    appendDoc(sb, prefix, en.doc)
    en.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    sb.append(prefix).append("enum ").append(escapeName(en.name))
    if (en.extendsTypes.nonEmpty)
      sb.append(" extends ").append(en.extendsTypes.map(emitTypeRef).mkString(" with "))
    sb.append(" {\n")

    val simples       = en.cases.collect { case EnumCase.SimpleCase(n) => escapeName(n) }
    val parameterized = en.cases.collect { case p: EnumCase.ParameterizedCase => p }

    if (parameterized.isEmpty && simples.nonEmpty) {
      sb.append(inner).append("case ").append(simples.mkString(", ")).append("\n")
    } else {
      en.cases.foreach {
        case EnumCase.SimpleCase(n) =>
          sb.append(inner).append("case ").append(escapeName(n)).append("\n")
        case EnumCase.ParameterizedCase(n, fields, _) =>
          sb.append(inner).append("case ").append(escapeName(n)).append("(")
          sb.append(fields.map(f => emitFieldInline(f, config)).mkString(", "))
          sb.append(")\n")
      }
    }

    sb.append(prefix).append("}")
    sb.toString
  }

  private def emitEnumAsSealed(en: Enum, config: EmitterConfig, indent: Int): String = {
    val cases: List[SealedTraitCase] = en.cases.map {
      case EnumCase.SimpleCase(n) =>
        SealedTraitCase.CaseObjectCase(n)
      case EnumCase.ParameterizedCase(n, fields, _) =>
        SealedTraitCase.CaseClassCase(CaseClass(n, fields))
    }
    val st = SealedTrait(
      name = en.name,
      cases = cases,
      extendsTypes = en.extendsTypes,
      annotations = en.annotations,
      doc = en.doc
    )
    emitSealedTrait(st, config, indent)
  }

  /**
   * Emits an object definition.
   *
   * @param obj
   *   The ObjectDef IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala object code
   */
  def emitObjectDef(obj: ObjectDef, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)

    appendDoc(sb, prefix, obj.doc)
    obj.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    // case object for sealed trait subtypes, otherwise plain object
    sb.append(prefix)
    if (obj.isCaseObject) sb.append("case object ")
    else sb.append("object ")
    sb.append(escapeName(obj.name))

    if (obj.extendsTypes.nonEmpty)
      sb.append(" extends ").append(obj.extendsTypes.map(emitTypeRef).mkString(" with "))

    if (obj.members.nonEmpty) {
      sb.append(" {\n")
      obj.members.foreach { member =>
        sb.append(emitObjectMember(member, config, indent + 1))
      }
      sb.append(prefix).append("}")
    }

    sb.toString
  }

  /**
   * Emits a newtype definition (object extending Newtype[T] + type alias). The
   * generated code needs a `Newtype` class in scope; this library does not
   * provide one.
   *
   * @param nt
   *   The Newtype IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala newtype code
   */
  def emitNewtype(nt: Newtype, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)

    appendDoc(sb, prefix, nt.doc)
    nt.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    sb.append(prefix).append("object ").append(escapeName(nt.name))
    sb.append(" extends Newtype[").append(emitTypeRef(nt.wrappedType)).append("]")
    sb.append("\n")
    sb.append(prefix)
      .append("type ")
      .append(escapeName(nt.name))
      .append(" = ")
      .append(escapeName(nt.name))
      .append(".Type")
    sb.toString
  }

  /**
   * Emits a non-sealed trait definition.
   *
   * @param t
   *   The Trait IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala trait code
   */
  def emitTrait(t: Trait, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)

    appendDoc(sb, prefix, t.doc)
    t.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    sb.append(prefix).append("trait ").append(escapeName(t.name))
    if (t.typeParams.nonEmpty)
      sb.append("[").append(t.typeParams.map(emitTypeParam).mkString(", ")).append("]")
    if (t.extendsTypes.nonEmpty)
      sb.append(" extends ").append(t.extendsTypes.map(emitTypeRef).mkString(" with "))

    val hasSelfType = t.selfType.isDefined
    if (t.members.nonEmpty || hasSelfType) {
      sb.append(" {\n")
      t.selfType.foreach { st =>
        sb.append(ind(indent + 1, config)).append("self: ").append(emitTypeRef(st)).append(" =>\n")
      }
      t.members.foreach { member =>
        sb.append(emitObjectMember(member, config, indent + 1))
      }
      sb.append(prefix).append("}")
    }

    t.companion.foreach { comp =>
      sb.append("\n")
      sb.append(emitCompanionObject(t.name, comp, config, indent))
    }

    sb.toString
  }

  /**
   * Emits an abstract class definition.
   *
   * @param ac
   *   The AbstractClass IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala abstract class code
   */
  def emitAbstractClass(ac: AbstractClass, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)
    val inner  = ind(indent + 1, config)

    appendDoc(sb, prefix, ac.doc)
    ac.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    sb.append(prefix).append("abstract class ").append(escapeName(ac.name))
    if (ac.typeParams.nonEmpty)
      sb.append("[").append(ac.typeParams.map(emitTypeParam).mkString(", ")).append("]")

    if (ac.fields.nonEmpty) {
      sb.append("(")
      sb.append("\n")
      ac.fields.zipWithIndex.foreach { case (field, idx) =>
        val fieldStr   = emitField(field, config)
        val fieldLines = fieldStr.split("\n")
        fieldLines.init.foreach { line =>
          sb.append(inner).append(line).append("\n")
        }
        sb.append(inner).append(fieldLines.last)
        if (config.trailingCommas || idx < ac.fields.length - 1)
          sb.append(",")
        sb.append("\n")
      }
      sb.append(prefix).append(")")
    }

    if (ac.extendsTypes.nonEmpty)
      sb.append(" extends ").append(ac.extendsTypes.map(emitTypeRef).mkString(" with "))

    if (ac.members.nonEmpty) {
      sb.append(" {\n")
      ac.members.foreach { member =>
        sb.append(emitObjectMember(member, config, indent + 1))
      }
      sb.append(prefix).append("}")
    }

    ac.companion.foreach { comp =>
      sb.append("\n")
      sb.append(emitCompanionObject(ac.name, comp, config, indent))
    }

    sb.toString
  }

  /**
   * Emits an opaque type definition.
   *
   * In Scala 3 mode, emits `opaque type Name = UnderlyingType`. In Scala 2
   * mode, falls back to `type Name = UnderlyingType`.
   *
   * @param ot
   *   The OpaqueType IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala opaque type code
   */
  def emitOpaqueType(ot: OpaqueType, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)

    appendDoc(sb, prefix, ot.doc)
    ot.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    sb.append(prefix)
    if (config.scala3Syntax) sb.append("opaque ") else ()
    sb.append("type ").append(escapeName(ot.name))
    ot.upperBound.foreach { ub =>
      sb.append(" <: ").append(emitTypeRef(ub))
    }
    sb.append(" = ").append(emitTypeRef(ot.underlyingType))

    ot.companion.foreach { comp =>
      sb.append("\n")
      sb.append(emitCompanionObject(ot.name, comp, config, indent))
    }

    sb.toString
  }

  /**
   * Emits a companion object for a type. The result starts with a newline; the
   * type emitters write another newline before it, so their output has a blank
   * line between the type and its companion.
   *
   * @param name
   *   The name of the companion object (same as the type it accompanies)
   * @param companion
   *   The CompanionObject IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala companion object code
   */
  def emitCompanionObject(
    name: String,
    companion: CompanionObject,
    config: EmitterConfig,
    indent: Int = 0
  ): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)

    sb.append("\n").append(prefix).append("object ").append(escapeName(name))
    if (companion.members.isEmpty) {
      sb.toString
    } else {
      sb.append(" {\n")
      companion.members.foreach { member =>
        sb.append(emitObjectMember(member, config, indent + 1))
      }
      sb.append(prefix).append("}")
      sb.toString
    }
  }

  /**
   * Emits a type alias definition, `type Name[A] = Target`.
   *
   * @param ta
   *   The TypeAlias IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala type alias code
   */
  def emitTypeAlias(ta: TypeAlias, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)
    appendDoc(sb, prefix, ta.doc)
    ta.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }
    sb.append(prefix).append("type ").append(escapeName(ta.name))
    if (ta.typeParams.nonEmpty)
      sb.append("[").append(ta.typeParams.map(emitTypeParam).mkString(", ")).append("]")
    sb.append(" = ").append(emitTypeRef(ta.typeRef))
    sb.toString
  }

  /**
   * Emits a method definition. A method without a body is emitted as an
   * abstract `def`. An implicit method becomes `implicit def` in Scala 2 syntax
   * and `given def`, which Scala 3 rejects, in Scala 3 syntax (a known bug).
   *
   * @param method
   *   The Method IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala method code
   */
  def emitMethod(method: Method, config: EmitterConfig, indent: Int = 0): String = {
    val sb     = new StringBuilder
    val prefix = ind(indent, config)

    appendDoc(sb, prefix, method.doc)
    method.annotations.foreach { a =>
      sb.append(prefix).append(emitAnnotation(a)).append("\n")
    }

    sb.append(prefix)
    if (method.isOverride) sb.append("override ")
    if (method.isImplicit) {
      if (config.scala3Syntax) sb.append("given ")
      else sb.append("implicit ")
    }
    sb.append("def ").append(escapeName(method.name))

    if (method.typeParams.nonEmpty)
      sb.append("[").append(method.typeParams.map(emitTypeParam).mkString(", ")).append("]")

    method.params.foreach { paramList =>
      sb.append("(")
      paramList.modifier match {
        case ParamListModifier.Implicit =>
          sb.append(if (config.scala3Syntax) "using " else "implicit ")
        case ParamListModifier.Using =>
          sb.append(if (config.scala3Syntax) "using " else "implicit ")
        case ParamListModifier.Normal => ()
      }
      sb.append(paramList.params.map(emitMethodParam).mkString(", "))
      sb.append(")")
    }

    sb.append(": ").append(emitTypeRef(method.returnType))

    method.body.foreach { b =>
      sb.append(" = ").append(b)
    }

    sb.toString
  }

  /**
   * Emits an object member (val, def, type alias, nested type or extension
   * block), followed by a newline.
   *
   * @param member
   *   The ObjectMember IR node
   * @param config
   *   The emitter configuration
   * @param indent
   *   The current indentation level (defaults to 0)
   * @return
   *   The emitted Scala member code
   */
  def emitObjectMember(member: ObjectMember, config: EmitterConfig, indent: Int = 0): String = {
    val prefix = ind(indent, config)
    member match {
      case vm: ObjectMember.ValMember =>
        val sb = new StringBuilder(prefix)
        if (vm.isOverride) sb.append("override ")
        if (vm.isImplicit) {
          if (config.scala3Syntax) sb.append("given ")
          else sb.append("implicit ")
        }
        if (vm.isLazy) sb.append("lazy ")
        sb.append(s"val ${escapeName(vm.name)}: ${emitTypeRef(vm.typeRef)} = ${vm.value}\n")
        sb.toString
      case ObjectMember.DefMember(method) =>
        emitMethod(method, config, indent) + "\n"
      case ObjectMember.TypeAlias(name, typeRef) =>
        s"${prefix}type ${escapeName(name)} = ${emitTypeRef(typeRef)}\n"
      case ObjectMember.NestedType(typeDef) =>
        emitTypeDefinition(typeDef, config, indent) + "\n"
      case ObjectMember.ExtensionBlock(on, methods) =>
        val sb    = new StringBuilder()
        val inner = ind(indent + 1, config)
        if (config.scala3Syntax) {
          if (methods.size == 1) {
            sb.append(s"${prefix}extension (${emitMethodParam(on)})\n")
            sb.append(inner).append(emitMethod(methods.head, config).trim).append("\n")
          } else {
            sb.append(s"${prefix}extension (${emitMethodParam(on)}) {\n")
            methods.foreach { m =>
              sb.append(inner).append(emitMethod(m, config).trim).append("\n")
            }
            sb.append(s"${prefix}}\n")
          }
        } else {
          val className = extensionClassName(on.typeRef)
          sb.append(s"${prefix}implicit class $className(val ${emitMethodParam(on)}) extends AnyVal {\n")
          methods.foreach { m =>
            sb.append(inner).append(emitMethod(m, config).trim).append("\n")
          }
          sb.append(s"${prefix}}\n")
        }
        sb.toString
    }
  }

  private def emitMethodParam(param: MethodParam): String = {
    val defaultStr   = param.defaultValue.fold("")(d => s" = $d")
    val typeStr      = emitTypeRef(param.typeRef)
    val typeWithMods =
      if (param.isByName) s"=> $typeStr"
      else if (param.isVarargs) s"$typeStr*"
      else typeStr
    s"${escapeName(param.name)}: $typeWithMods$defaultStr"
  }

  private def emitFieldInline(field: Field, @scala.annotation.unused config: EmitterConfig): String = {
    val typeStr    = emitTypeRef(field.typeRef)
    val defaultStr = field.defaultValue.fold("")(d => s" = $d")
    val annotStr   =
      if (field.annotations.isEmpty) ""
      else field.annotations.map(emitAnnotation).mkString(" ") + " "
    s"$annotStr${escapeName(field.name)}: $typeStr$defaultStr"
  }

  private val scalaKeywords: Set[String] = Set(
    "abstract",
    "case",
    "catch",
    "class",
    "def",
    "do",
    "else",
    "enum",
    "export",
    "extends",
    "false",
    "final",
    "finally",
    "for",
    "forSome",
    "given",
    "if",
    "implicit",
    "import",
    "lazy",
    "macro",
    "match",
    "new",
    "null",
    "object",
    "override",
    "package",
    "private",
    "protected",
    "return",
    "sealed",
    "super",
    "then",
    "this",
    "throw",
    "trait",
    "true",
    "try",
    "type",
    "val",
    "var",
    "while",
    "with",
    "yield"
  )

  private def rejectUnsafeName(name: String, kind: String): Unit =
    if (name.exists(c => c == '`' || c == '\n' || c == '\r' || c == '\u0000'))
      throw new IllegalArgumentException(s"Invalid Scala $kind: $name")

  private def rejectUnsafeTypeRefName(name: String): Unit = {
    rejectUnsafeName(name, "type reference")
    val allowedPunctuation = "._$()[], =>|&*?#<>:+@-"
    if (!name.forall(c => c.isLetterOrDigit || allowedPunctuation.indexOf(c) >= 0))
      throw new IllegalArgumentException(s"Invalid Scala type reference: $name")
  }

  private def checkedName(name: String, kind: String): String = {
    if (name.isEmpty) throw new IllegalArgumentException(s"Invalid Scala $kind: empty name")
    escapeName(name)
  }

  private def escapeName(name: String): String = {
    rejectUnsafeName(name, "identifier")
    if (scalaKeywords.contains(name) || !name.matches("^[a-zA-Z_][a-zA-Z0-9_]*$"))
      s"`$name`"
    else name
  }

  private def emitQualifiedName(path: String, kind: String): String = {
    if (path.isEmpty) throw new IllegalArgumentException(s"Invalid Scala $kind: empty name")
    val segments = path.split("\\.", -1)
    if (segments.exists(_.isEmpty)) throw new IllegalArgumentException(s"Invalid Scala $kind: $path")
    segments.map(escapeName).mkString(".")
  }

  private def escapeDocText(text: String): String = {
    val sb = new StringBuilder(text.length)
    var i  = 0
    while (i < text.length) {
      val c = text.charAt(i)
      if (c == '/' && i + 1 < text.length && text.charAt(i + 1) == '*') {
        sb.append("/&#42;")
        i += 2
      } else if (c == '*' && i + 1 < text.length && text.charAt(i + 1) == '/') {
        sb.append("*&#47;")
        i += 2
      } else {
        sb.append(c)
        i += 1
      }
    }
    sb.toString
  }

  private def appendDoc(sb: StringBuilder, prefix: String, doc: Option[String]): Unit =
    doc.foreach { d =>
      sb.append(prefix).append("/** ").append(escapeDocText(d)).append(" */\n")
    }

  private def extensionClassName(typeRef: TypeRef): String = {
    val name = emitTypeRef(typeRef).filter(c => c.isLetterOrDigit || c == '_')
    val base =
      if (name.isEmpty) "Value"
      else if (name.head.isDigit) "_" + name
      else name
    escapeName(base + "Ops")
  }
}
