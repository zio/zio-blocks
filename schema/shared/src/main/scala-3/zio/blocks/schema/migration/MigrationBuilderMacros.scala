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

package zio.blocks.schema.migration

import scala.annotation.tailrec
import scala.quoted.*
import zio.blocks.maybe.Maybe
import zio.blocks.schema.SchemaExpr

/** Macro implementations of the `MigrationBuilder` methods. */
object MigrationBuilderMacros {

  private def refinementFieldTypes(using q: Quotes)(tpe: q.reflect.TypeRepr): Map[String, q.reflect.TypeRepr] = {
    import q.reflect.*

    def loop(current: TypeRepr, acc: List[(String, TypeRepr)]): List[(String, TypeRepr)] =
      current.dealias match {
        case Refinement(parent, fieldName, fieldInfo) if fieldName != "<none>" =>
          loop(parent, (fieldName -> fieldInfo) :: acc)
        case _ => acc
      }

    loop(tpe, Nil).reverse.toMap
  }

  private def fieldTypes(using q: Quotes)(tpe: q.reflect.TypeRepr): Map[String, q.reflect.TypeRepr] = {
    import q.reflect.*

    val dealiased = tpe.dealias
    val sym       = dealiased.typeSymbol

    if (sym.flags.is(Flags.Case) && sym.caseFields.nonEmpty)
      sym.caseFields.map(field => field.name -> dealiased.memberType(field)).toMap
    else
      refinementFieldTypes(dealiased)
  }

  /**
   * Expands `addField`: appends a `MigrationAction.AddField` at the target path
   * and adds `Changeset.AddField` of the field path to the changeset type.
   */
  def addFieldImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    target: Expr[B => Any],
    default: Expr[SchemaExpr[_, _]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] = {
    import q.reflect.*

    val fieldPath = extractFieldPathFromTerm(target.asTerm)
    checkTransitionAtCallSite[A, CS]("addField", Nil, List(fieldPath))
    val fieldNameType = ConstantType(StringConstant(fieldPath))
    val addedWrapped  = TypeRepr.of[Changeset.AddField].appliedTo(fieldNameType)
    val newCSType     = AndType(TypeRepr.of[CS], addedWrapped)

    newCSType.asType match {
      case '[newCs] =>
        '{
          val targetPath = SelectorMacros.toPath[B, Any]($target)
          new MigrationBuilder[A, B, newCs](
            $builder.sourceSchema,
            $builder.targetSchema,
            $builder.actions :+ MigrationAction.AddField(targetPath, $default.toDynamic)
          )
        }
    }
  }

  /**
   * Expands `dropField`: appends a `MigrationAction.DropField` at the source
   * path and adds `Changeset.DropField` of the field path to the changeset
   * type.
   */
  def dropFieldImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    source: Expr[A => Any],
    defaultForReverse: Expr[SchemaExpr[_, _]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] = {
    import q.reflect.*

    val fieldPath = extractFieldPathFromTerm(source.asTerm)
    checkTransitionAtCallSite[A, CS]("dropField", List(fieldPath), Nil)
    val fieldNameType  = ConstantType(StringConstant(fieldPath))
    val droppedWrapped = TypeRepr.of[Changeset.DropField].appliedTo(fieldNameType)
    val newCSType      = AndType(TypeRepr.of[CS], droppedWrapped)

    newCSType.asType match {
      case '[newCs] =>
        '{
          val sourcePath = SelectorMacros.toPath[A, Any]($source)
          new MigrationBuilder[A, B, newCs](
            $builder.sourceSchema,
            $builder.targetSchema,
            $builder.actions :+ MigrationAction.DropField(sourcePath, $defaultForReverse.toDynamic)
          )
        }
    }
  }

  /**
   * Expands `renameField`: appends a `MigrationAction.RenameField` to the last
   * field name of `to` and adds `Changeset.RenameField` of both field paths to
   * the changeset type.
   */
  def renameFieldImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    from: Expr[A => Any],
    to: Expr[B => Any]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] = {
    import q.reflect.*

    val fromFieldPath = extractFieldPathFromTerm(from.asTerm)
    val toFieldPath   = extractFieldPathFromTerm(to.asTerm)
    if (fromFieldPath == toFieldPath)
      report.errorAndAbort(
        s"renameField requires different source and target field names, got '$fromFieldPath' for both."
      )
    checkTransitionAtCallSite[A, CS]("renameField", List(fromFieldPath), List(toFieldPath))
    val toLeafName     = extractLeafFieldName(to.asTerm)
    val fromFieldType  = ConstantType(StringConstant(fromFieldPath))
    val toFieldType    = ConstantType(StringConstant(toFieldPath))
    val toNameExpr     = Expr(toLeafName)
    val renamedWrapped = TypeRepr.of[Changeset.RenameField].appliedTo(List(fromFieldType, toFieldType))
    val newCSType      = AndType(TypeRepr.of[CS], renamedWrapped)

    newCSType.asType match {
      case '[newCs] =>
        '{
          val fromPath = SelectorMacros.toPath[A, Any]($from)
          new MigrationBuilder[A, B, newCs](
            $builder.sourceSchema,
            $builder.targetSchema,
            $builder.actions :+ MigrationAction.RenameField(fromPath, $toNameExpr)
          )
        }
    }
  }

  /**
   * Expands `transformField`: aborts compilation when the two selectors give
   * different field paths, otherwise appends a `MigrationAction.TransformField`
   * and adds `Changeset.TransformField` to the changeset type.
   */
  def transformFieldImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    from: Expr[A => Any],
    to: Expr[B => Any],
    transform: Expr[SchemaExpr[_, _]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] = {
    import q.reflect.*

    val fromFieldPath = extractFieldPathFromTerm(from.asTerm)
    val toFieldPath   = extractFieldPathFromTerm(to.asTerm)
    if (fromFieldPath != toFieldPath)
      report.errorAndAbort(
        s"transformField requires the same field name in source and target, " +
          s"got '$fromFieldPath' and '$toFieldPath'. " +
          s"Use renameField followed by transformField for rename-and-transform."
      )
    checkTransitionAtCallSite[A, CS]("transformField", List(fromFieldPath), List(toFieldPath))
    val fromFieldType      = ConstantType(StringConstant(fromFieldPath))
    val toFieldType        = ConstantType(StringConstant(toFieldPath))
    val transformedWrapped = TypeRepr.of[Changeset.TransformField].appliedTo(List(fromFieldType, toFieldType))
    val newCSType          = AndType(TypeRepr.of[CS], transformedWrapped)

    newCSType.asType match {
      case '[newCs] =>
        '{
          val fromPath = SelectorMacros.toPath[A, Any]($from)
          new MigrationBuilder[A, B, newCs](
            $builder.sourceSchema,
            $builder.targetSchema,
            $builder.actions :+ MigrationAction.TransformField(fromPath, $transform.toDynamic)
          )
        }
    }
  }

  /**
   * Expands `mandateField`: aborts compilation when the two selectors give
   * different field paths, otherwise appends a `MigrationAction.MandateField`
   * and adds `Changeset.MandateField` to the changeset type.
   */
  def mandateFieldImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    source: Expr[A => Any],
    target: Expr[B => Any],
    default: Expr[SchemaExpr[_, _]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] = {
    import q.reflect.*

    val sourceFieldPath = extractFieldPathFromTerm(source.asTerm)
    val targetFieldPath = extractFieldPathFromTerm(target.asTerm)
    val kindExpr        = optionalKindExpr(extractSelectedType(source.asTerm), "mandateField", sourceFieldPath)
    val targetType      = extractSelectedType(target.asTerm)
    if (targetType <:< TypeRepr.of[Option[Any]] || isMaybeType(targetType))
      report.errorAndAbort(
        s"mandateField requires target field '$targetFieldPath' to be a non-optional type (neither Option nor Maybe), " +
          s"but found '${targetType.show}'."
      )
    if (sourceFieldPath != targetFieldPath)
      report.errorAndAbort(
        s"mandateField requires the same field name in source and target, " +
          s"got '$sourceFieldPath' and '$targetFieldPath'. " +
          s"Use renameField followed by mandateField for rename-and-mandate."
      )
    checkTransitionAtCallSite[A, CS]("mandateField", List(sourceFieldPath), List(targetFieldPath))
    val sourceFieldType = ConstantType(StringConstant(sourceFieldPath))
    val targetFieldType = ConstantType(StringConstant(targetFieldPath))
    val mandatedWrapped = TypeRepr.of[Changeset.MandateField].appliedTo(List(sourceFieldType, targetFieldType))
    val newCSType       = AndType(TypeRepr.of[CS], mandatedWrapped)

    newCSType.asType match {
      case '[newCs] =>
        '{
          val sourcePath = SelectorMacros.toPath[A, Any]($source)
          new MigrationBuilder[A, B, newCs](
            $builder.sourceSchema,
            $builder.targetSchema,
            $builder.actions :+ MigrationAction.MandateField(sourcePath, $default.toDynamic, $kindExpr)
          )
        }
    }
  }

  /**
   * Expands `optionalizeField`: aborts compilation when the two selectors give
   * different field paths, otherwise appends a
   * `MigrationAction.OptionalizeField` and adds `Changeset.OptionalizeField` to
   * the changeset type.
   */
  def optionalizeFieldImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    source: Expr[A => Any],
    target: Expr[B => Any]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] = {
    import q.reflect.*

    val sourceFieldPath = extractFieldPathFromTerm(source.asTerm)
    val targetFieldPath = extractFieldPathFromTerm(target.asTerm)
    val targetKindExpr  = optionalKindExpr(extractSelectedType(target.asTerm), "optionalizeField", targetFieldPath)
    if (sourceFieldPath != targetFieldPath)
      report.errorAndAbort(
        s"optionalizeField requires the same field name in source and target, " +
          s"got '$sourceFieldPath' and '$targetFieldPath'. " +
          s"Use renameField followed by optionalizeField for rename-and-optionalize."
      )
    // Source-side check: reject already-Option/Maybe source (would double-wrap at runtime).
    val sourceType = extractSelectedType(source.asTerm)
    if (sourceType <:< TypeRepr.of[Option[Any]] || isMaybeType(sourceType))
      report.errorAndAbort(
        s"optionalizeField requires source field '$sourceFieldPath' to be a non-optional type (neither Option nor Maybe), " +
          s"but found '${sourceType.show}'. " +
          s"optionalizeField wraps the value in Option or Maybe at runtime."
      )
    checkTransitionAtCallSite[A, CS]("optionalizeField", List(sourceFieldPath), List(targetFieldPath))
    val sourceFieldType     = ConstantType(StringConstant(sourceFieldPath))
    val targetFieldType     = ConstantType(StringConstant(targetFieldPath))
    val optionalizedWrapped = TypeRepr.of[Changeset.OptionalizeField].appliedTo(List(sourceFieldType, targetFieldType))
    val newCSType           = AndType(TypeRepr.of[CS], optionalizedWrapped)

    newCSType.asType match {
      case '[newCs] =>
        '{
          val sourcePath = SelectorMacros.toPath[A, Any]($source)
          new MigrationBuilder[A, B, newCs](
            $builder.sourceSchema,
            $builder.targetSchema,
            $builder.actions :+ MigrationAction.OptionalizeField(sourcePath, $targetKindExpr)
          )
        }
    }
  }

  /**
   * Expands `changeFieldType`: appends a `MigrationAction.ChangeFieldType` at
   * the source path and adds `Changeset.ChangeFieldType` of the field path to
   * the changeset type.
   */
  def changeFieldTypeImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    source: Expr[A => Any],
    converter: Expr[SchemaExpr[_, _]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] = {
    import q.reflect.*

    val sourceFieldPath = extractFieldPathFromTerm(source.asTerm)
    checkTransitionAtCallSite[A, CS]("changeFieldType", List(sourceFieldPath), List(sourceFieldPath))
    val sourceFieldType    = ConstantType(StringConstant(sourceFieldPath))
    val typeChangedWrapped = TypeRepr.of[Changeset.ChangeFieldType].appliedTo(List(sourceFieldType))
    val newCSType          = AndType(TypeRepr.of[CS], typeChangedWrapped)

    newCSType.asType match {
      case '[newCs] =>
        '{
          val sourcePath = SelectorMacros.toPath[A, Any]($source)
          new MigrationBuilder[A, B, newCs](
            $builder.sourceSchema,
            $builder.targetSchema,
            $builder.actions :+ MigrationAction.ChangeFieldType(sourcePath, $converter.toDynamic)
          )
        }
    }
  }

  def transformElementsImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    at: Expr[A => Iterable[?]],
    transform: Expr[SchemaExpr[_, _]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, CS]] = {
    import q.reflect.*

    val fieldPath = extractFieldPathFromTerm(at.asTerm)
    checkTransitionAtCallSite[A, CS]("transformElements", List(fieldPath), List(fieldPath))
    '{
      val path = SelectorMacros.toPath[A, Iterable[?]]($at)
      new MigrationBuilder[A, B, CS](
        $builder.sourceSchema,
        $builder.targetSchema,
        $builder.actions :+ MigrationAction.TransformElements(path, $transform.toDynamic)
      )
    }
  }

  def transformKeysImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    at: Expr[A => Map[?, ?]],
    transform: Expr[SchemaExpr[_, _]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, CS]] = {
    import q.reflect.*

    val fieldPath = extractFieldPathFromTerm(at.asTerm)
    checkTransitionAtCallSite[A, CS]("transformKeys", List(fieldPath), List(fieldPath))
    '{
      val path = SelectorMacros.toPath[A, Map[?, ?]]($at)
      new MigrationBuilder[A, B, CS](
        $builder.sourceSchema,
        $builder.targetSchema,
        $builder.actions :+ MigrationAction.TransformKeys(path, $transform.toDynamic)
      )
    }
  }

  def transformValuesImpl[A: Type, B: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    at: Expr[A => Map[?, ?]],
    transform: Expr[SchemaExpr[_, _]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, CS]] = {
    import q.reflect.*

    val fieldPath = extractFieldPathFromTerm(at.asTerm)
    checkTransitionAtCallSite[A, CS]("transformValues", List(fieldPath), List(fieldPath))
    '{
      val path = SelectorMacros.toPath[A, Map[?, ?]]($at)
      new MigrationBuilder[A, B, CS](
        $builder.sourceSchema,
        $builder.targetSchema,
        $builder.actions :+ MigrationAction.TransformValues(path, $transform.toDynamic)
      )
    }
  }

  /**
   * Expands `migrateField` with an explicit migration: appends a
   * `MigrationAction.MigrateField` at the selected path and adds
   * `Changeset.MigrateField` of the field path, plus a
   * `Changeset.SourceFieldName` for every field of `F1` and a
   * `Changeset.TargetFieldName` for every field of `F2` at any depth under that
   * path, to the changeset type.
   */
  def migrateFieldExplicitImpl[A: Type, B: Type, F1: Type, F2: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    source: Expr[A => F1],
    migration: Expr[Migration[F1, F2]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] = {
    import q.reflect.*

    val sourceFieldPath = extractFieldPathFromTerm(source.asTerm)

    val nestedSourceFields = extractNestedFieldNames[F1]
    val nestedTargetFields = extractNestedFieldNames[F2]

    var newCSType           = TypeRepr.of[CS]
    val sourceFieldNameType = ConstantType(StringConstant(sourceFieldPath))
    val migratedWrapped     = TypeRepr.of[Changeset.MigrateField].appliedTo(sourceFieldNameType)
    newCSType = AndType(newCSType, migratedWrapped)

    for (nestedField <- nestedSourceFields) {
      val dotPath             = s"$sourceFieldPath.$nestedField"
      val dotPathType         = ConstantType(StringConstant(dotPath))
      val dotPathFieldWrapped = TypeRepr.of[Changeset.SourceFieldName].appliedTo(dotPathType)
      newCSType = AndType(newCSType, dotPathFieldWrapped)
    }

    // `migrateField` takes only a source selector, so the target field has the same
    // path (completeness validation reports it if B lacks it), and the emitted
    // MigrateField keeps the source path since the runtime navigates the source.
    val targetFieldPrefix = sourceFieldPath

    // Transition check uses only the selected path: nested source field names are
    // not reliably enumerable for structural refinement types (their Refinement
    // fieldInfo is a method/expr type), and nested coverage is validated by the
    // nested migration itself.
    checkTransitionAtCallSite[A, CS](
      "migrateField",
      List(sourceFieldPath),
      List(targetFieldPrefix)
    )

    for (nestedField <- nestedTargetFields) {
      val dotPath             = s"$targetFieldPrefix.$nestedField"
      val dotPathType         = ConstantType(StringConstant(dotPath))
      val dotPathFieldWrapped = TypeRepr.of[Changeset.TargetFieldName].appliedTo(dotPathType)
      newCSType = AndType(newCSType, dotPathFieldWrapped)
    }

    newCSType.asType match {
      case '[newCs] =>
        '{
          val sourcePath = SelectorMacros.toPath[A, F1]($source)
          new MigrationBuilder[A, B, newCs](
            $builder.sourceSchema,
            $builder.targetSchema,
            $builder.actions :+ MigrationAction.MigrateField(sourcePath, $migration.dynamicMigration)
          )
        }
    }
  }

  /**
   * Expands `migrateField` with an implicit migration, as
   * `migrateFieldExplicitImpl` does.
   */
  def migrateFieldImplicitImpl[A: Type, B: Type, F1: Type, F2: Type, CS: Type](
    builder: Expr[MigrationBuilder[A, B, CS]],
    source: Expr[A => F1],
    migration: Expr[Migration[F1, F2]]
  )(using q: Quotes): Expr[MigrationBuilder[A, B, ?]] =
    migrateFieldExplicitImpl[A, B, F1, F2, CS](builder, source, migration)

  private def extractNestedFieldNames[T: Type](using q: Quotes): List[String] = {
    import q.reflect.*

    def loop(tpe: TypeRepr, prefix: String): List[String] =
      fieldTypes(tpe).toList.flatMap { case (name, fieldType) =>
        val fieldName = if (prefix.isEmpty) name else s"$prefix.$name"
        val nested    = loop(fieldType, fieldName)
        fieldName :: nested
      }

    loop(TypeRepr.of[T], "")
  }

  private def extractFieldPathFromTerm(term: Any)(using q: Quotes): String = {
    import q.reflect.*

    def structuralFieldAccess(t: Term): Option[(Term, String)] = SelectorMacros.extractSelectDynamic(t)

    @tailrec
    def toPathBody(t: Term): Term = t match {
      case Inlined(_, _, inlinedBlock)                     => toPathBody(inlinedBlock)
      case Block(List(DefDef(_, _, _, Some(pathBody))), _) => pathBody
      case _                                               => report.errorAndAbort(s"Expected a lambda expression, got '${t.show}'")
    }

    def extractPath(t: Term): List[String] = t match {
      case Select(parent, fieldName)                       => extractPath(parent) :+ fieldName
      case other if structuralFieldAccess(other).isDefined =>
        val (parent, fieldName) = structuralFieldAccess(other).get
        extractPath(parent) :+ fieldName
      case Ident(_) => Nil
      case _        => report.errorAndAbort(s"Cannot extract field path from: ${t.show}")
    }

    val pathBody = toPathBody(term.asInstanceOf[Term])
    val segments = extractPath(pathBody)
    if (segments.isEmpty) {
      report.errorAndAbort("Selector must access at least one field")
    }
    segments.mkString(".")
  }

  private def extractLeafFieldName(term: Any)(using q: Quotes): String = {
    import q.reflect.*

    def structuralFieldAccess(t: Term): Option[(Term, String)] = SelectorMacros.extractSelectDynamic(t)

    @tailrec
    def toPathBody(t: Term): Term = t match {
      case Inlined(_, _, inlinedBlock)                     => toPathBody(inlinedBlock)
      case Block(List(DefDef(_, _, _, Some(pathBody))), _) => pathBody
      case _                                               => report.errorAndAbort(s"Expected a lambda expression, got '${t.show}'")
    }

    @tailrec
    def extractLastFieldName(t: Term): String = t match {
      case Select(_, fieldName)                            => fieldName
      case other if structuralFieldAccess(other).isDefined => structuralFieldAccess(other).get._2
      case Inlined(_, _, inner)                            => extractLastFieldName(inner)
      case Block(List(DefDef(_, _, _, Some(body))), _)     => extractLastFieldName(body)
      case Ident(_)                                        => report.errorAndAbort("Selector must access at least one field")
      case _                                               => report.errorAndAbort(s"Cannot extract field name from: ${t.show}")
    }

    val pathBody = toPathBody(term.asInstanceOf[Term])
    extractLastFieldName(pathBody)
  }

  private def extractSelectedType(term: Any)(using q: Quotes): q.reflect.TypeRepr = {
    import q.reflect.*

    @tailrec
    def toPathBody(t: Term): Term = t match {
      case Inlined(_, _, inlinedBlock)                     => toPathBody(inlinedBlock)
      case Block(List(DefDef(_, _, _, Some(pathBody))), _) => pathBody
      case _                                               => report.errorAndAbort(s"Expected a lambda expression, got '${t.show}'")
    }

    toPathBody(term.asInstanceOf[Term]).tpe.widen.dealias
  }

  private def isMaybeType(using q: Quotes)(tpe: q.reflect.TypeRepr): Boolean = {
    import q.reflect.*

    val t = tpe.widen.dealias
    (t <:< TypeRepr.of[Maybe[Any]]) || t.typeSymbol.fullName == "zio.blocks.maybe.Maybe"
  }

  private def optionalKindExpr(using
    q: Quotes
  )(
    tpe: q.reflect.TypeRepr,
    opLabel: String,
    fieldPath: String
  ): Expr[OptionalKind] = {
    import q.reflect.*

    val t = tpe.widen.dealias
    if (t <:< TypeRepr.of[Option[Any]]) '{ OptionalKind.Option }
    else if (isMaybeType(t)) '{ OptionalKind.Maybe }
    else report.errorAndAbort(s"$opLabel requires field '$fieldPath' to be Option or Maybe, but found '${t.show}'")
  }

  private def checkTransitionAtCallSite[A: Type, CS: Type](
    opLabel: String,
    consumed: List[String],
    produced: List[String]
  )(using q: Quotes): Unit = {
    import q.reflect.*

    val (priorHandled, priorProvided) = MigrationValidationMacros.extractHandledAndProvided[CS]
    val sourceFields                  = MigrationValidationMacros.extractFieldNamesWithNested[A]("")
    val canEnumerateSource            = sourceFields.nonEmpty
    if (canEnumerateSource) {
      // A consumed root also removes its descendants from the source shape unless the
      // same root is re-provided (in-place transforms, migrateField).
      val reProvided   = priorHandled.intersect(priorProvided)
      val droppedRoots = priorHandled -- reProvided
      val droppedPaths =
        sourceFields.filter(n => droppedRoots.exists(r => n == r || n.startsWith(r + ".")))
      val present = (sourceFields -- droppedPaths) ++ priorProvided
      val missing = consumed.distinct.filterNot(present.contains)
      if (missing.nonEmpty)
        report.errorAndAbort(
          s"$opLabel failed: field '${missing.head}' is not present (absent from source or already consumed)."
        )
      val afterConsume = present -- consumed
      val conflicts    = produced.distinct.filter(afterConsume.contains)
      if (conflicts.nonEmpty)
        report.errorAndAbort(
          s"$opLabel failed: field '${conflicts.head}' already exists in the current migration state; this is an invalid transition."
        )
      val missingParent = produced.distinct.filter(_.contains('.')).find { p =>
        val parent = p.substring(0, p.lastIndexOf('.'))
        !afterConsume.contains(parent) && !produced.contains(parent)
      }
      missingParent.foreach { p =>
        val parent = p.substring(0, p.lastIndexOf('.'))
        report.errorAndAbort(
          s"$opLabel failed: field '$p' requires parent field '$parent' to be present."
        )
      }
    } else {
      // Source fields not enumerable (e.g. empty case class): lenient fallback — track only prior ops.
      val present = priorProvided
      val missing = consumed.distinct.filter(n => priorHandled.contains(n) && !priorProvided.contains(n))
      if (missing.nonEmpty)
        report.errorAndAbort(s"$opLabel failed: field '${missing.head}' is not present (already consumed).")
      val afterConsume = present -- consumed
      val conflicts    = produced.distinct.filter(afterConsume.contains)
      if (conflicts.nonEmpty)
        report.errorAndAbort(
          s"$opLabel failed: field '${conflicts.head}' already exists in the current migration state; this is an invalid transition."
        )
      val missingParent = produced.distinct.filter(_.contains('.')).find { p =>
        val parent = p.substring(0, p.lastIndexOf('.'))
        !afterConsume.contains(parent) && !produced.contains(parent)
      }
      missingParent.foreach { p =>
        val parent = p.substring(0, p.lastIndexOf('.'))
        report.errorAndAbort(
          s"$opLabel failed: field '$p' requires parent field '$parent' to be present."
        )
      }
    }
  }

}
