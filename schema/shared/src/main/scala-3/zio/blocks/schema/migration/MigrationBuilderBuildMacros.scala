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

import scala.quoted.*
import zio.blocks.schema.SchemaError

/**
 * Macro implementation of `MigrationBuilder#build`. It derives a direct typed
 * migration candidate from the `Changeset` marker types; at run time the
 * register compiler verifies the candidate against the actual actions and
 * silently demotes it to a register plan or the dynamic fallback when anything
 * is unsupported or ambiguous.
 */
object MigrationBuilderBuildMacros {

  private final case class Markers(
    adds: Set[String],
    drops: Set[String],
    renames: List[(String, String)],
    transforms: List[(String, String)],
    changes: Set[String]
  )

  private sealed trait Binding
  private object Binding {
    final case class Copy(sourceField: String) extends Binding
    case object Const                          extends Binding
  }

  def buildImpl[A: Type, B: Type, CS: Type](using
    q: Quotes
  )(
    builder: Expr[MigrationBuilder[A, B, CS]]
  ): Expr[Migration[A, B]] = {
    import q.reflect.*

    val fallback: Expr[Migration[A, B]] = '{
      val __builder = $builder
      Migration.uncompiled[A, B](
        __builder.sourceSchema,
        __builder.targetSchema,
        new DynamicMigration(__builder.actions)
      )
    }

    def extractString(tpe: TypeRepr): Option[String] =
      tpe.dealias match {
        case ConstantType(StringConstant(value)) => Some(value)
        case _                                   => None
      }

    def parseMarkers: Option[Markers] = {
      val adds       = scala.collection.mutable.Set.empty[String]
      val drops      = scala.collection.mutable.Set.empty[String]
      val renames    = scala.collection.mutable.ListBuffer.empty[(String, String)]
      val transforms = scala.collection.mutable.ListBuffer.empty[(String, String)]
      val changes    = scala.collection.mutable.Set.empty[String]
      var failed     = false

      def fail(): Unit = failed = true

      def parse(tpe: TypeRepr): Unit =
        if (!failed) {
          val dealiased = tpe.dealias
          dealiased match {
            case AndType(left, right) =>
              parse(left)
              parse(right)
            case t if t =:= TypeRepr.of[Any] => ()
            case AppliedType(tycon, args)    =>
              tycon.typeSymbol.name match {
                case "AddField" =>
                  extractString(args.head) match {
                    case Some(name) => adds += name
                    case None       => fail()
                  }
                case "DropField" =>
                  extractString(args.head) match {
                    case Some(name) => drops += name
                    case None       => fail()
                  }
                case "RenameField" if args.length == 2 =>
                  (extractString(args.head), extractString(args(1))) match {
                    case (Some(from), Some(to)) => renames += ((from, to))
                    case _                      => fail()
                  }
                case "TransformField" if args.length == 2 =>
                  (extractString(args.head), extractString(args(1))) match {
                    case (Some(from), Some(to)) => transforms += ((from, to))
                    case _                      => fail()
                  }
                case "ChangeFieldType" =>
                  extractString(args.head) match {
                    case Some(name) => changes += name
                    case None       => fail()
                  }
                case _ => fail()
              }
            case _ => fail()
          }
        }

      parse(TypeRepr.of[CS])
      if (failed) None
      else Some(Markers(adds.toSet, drops.toSet, renames.toList, transforms.toList, changes.toSet))
    }

    def directCandidate: Option[Expr[Migration[A, B]]] =
      parseMarkers.flatMap { markers =>
        val sourceType   = TypeRepr.of[A]
        val targetType   = TypeRepr.of[B]
        val sourceSymbol = sourceType.typeSymbol
        val targetSymbol = targetType.typeSymbol

        val sourceIsCase = sourceSymbol.flags.is(Flags.Case) && !sourceSymbol.flags.is(Flags.Module)
        val targetIsCase = targetSymbol.flags.is(Flags.Case) && !targetSymbol.flags.is(Flags.Module)
        val sourceFields = sourceSymbol.caseFields
        val targetFields = targetSymbol.caseFields

        val sourceFieldTypes = sourceFields.map(field => field.name -> sourceType.memberType(field)).toMap
        val targetFieldTypes = targetFields.map(field => field.name -> targetType.memberType(field)).toMap

        val paramLists   = targetSymbol.primaryConstructor.paramSymss.filterNot(_.exists(_.isTypeParam))
        val targetParams =
          if (paramLists.length == 1) paramLists.head else List.empty[Symbol]
        val targetParamNames = targetParams.map(_.name)

        val caseShapeOk =
          sourceIsCase &&
            targetIsCase &&
            sourceFields.nonEmpty &&
            targetFields.nonEmpty &&
            targetParams.nonEmpty &&
            targetParamNames.toSet == targetFieldTypes.keySet &&
            targetParamNames.length == targetFieldTypes.size

        def noNested(name: String): Boolean = !name.contains(".")

        if (!caseShapeOk) None
        else if (
          !markers.adds.forall(noNested) ||
          !markers.drops.forall(noNested) ||
          !markers.renames.forall { case (from, to) => noNested(from) && noNested(to) } ||
          !markers.transforms.forall { case (from, to) => noNested(from) && noNested(to) } ||
          !markers.changes.forall(noNested)
        ) None
        else {
          var bindings = Map.empty[String, Binding]
          var used     = Set.empty[String]
          var invalid  = false

          def consumeSource(name: String): Unit =
            if (used.contains(name) || !sourceFieldTypes.contains(name)) invalid = true
            else used += name

          markers.adds.foreach { name =>
            if (!targetFieldTypes.contains(name) || bindings.contains(name)) invalid = true
            else bindings += name -> Binding.Const
          }

          markers.changes.foreach { name =>
            if (!targetFieldTypes.contains(name) || bindings.contains(name)) invalid = true
            else {
              consumeSource(name)
              bindings += name -> Binding.Const
            }
          }

          markers.transforms.foreach { case (from, to) =>
            if (from != to || !targetFieldTypes.contains(to) || bindings.contains(to)) invalid = true
            else {
              consumeSource(from)
              bindings += to -> Binding.Const
            }
          }

          markers.drops.foreach { name =>
            if (!sourceFieldTypes.contains(name) || used.contains(name)) invalid = true
            else used += name
          }

          markers.renames.foreach { case (from, to) =>
            if (
              from == to ||
              !sourceFieldTypes.contains(from) ||
              !targetFieldTypes.contains(to) ||
              bindings.contains(to)
            ) invalid = true
            else {
              consumeSource(from)
              bindings += to -> Binding.Copy(from)
            }
          }

          targetParamNames.foreach { name =>
            if (!bindings.contains(name) && !invalid) {
              val sourceTypeOpt = sourceFieldTypes.get(name)
              val targetTypeReq = targetFieldTypes(name)
              sourceTypeOpt match {
                case Some(srcTpe) if !used.contains(name) && (srcTpe =:= targetTypeReq) =>
                  bindings += name -> Binding.Copy(name)
                  used += name
                case _ =>
                  invalid = true
              }
            }
          }

          val allSourcesConsumed = sourceFieldTypes.keySet.subsetOf(used)
          if (invalid || !allSourcesConsumed || bindings.keySet != targetParamNames.toSet) None
          else {
            val sourceGetters = sourceFieldTypes.keys.map { name =>
              name -> sourceSymbol.fieldMember(name)
            }.toMap
            val targetConstructor = targetSymbol.primaryConstructor

            val expectedExprs: Vector[Expr[(String, MigrationPlanCompiler.PlanBinding)]] =
              targetParamNames.map { name =>
                val bindingExpr = bindings(name) match {
                  case Binding.Copy(sourceName) =>
                    '{ MigrationPlanCompiler.PlanBinding.Copy(${ Expr(sourceName) }) }
                  case Binding.Const =>
                    '{ MigrationPlanCompiler.PlanBinding.Const }
                }
                '{ (${ Expr(name) }, $bindingExpr) }
              }.toVector

            val expectedExpr: Expr[Vector[(String, MigrationPlanCompiler.PlanBinding)]] =
              '{ Vector[(String, MigrationPlanCompiler.PlanBinding)](${ Varargs(expectedExprs) }: _*) }

            def buildBody(a: Expr[A], consts: Expr[Array[Any]]): Expr[Either[SchemaError, B]] = {
              val argTerms: List[Term] = targetParamNames.zipWithIndex.map { case (name, idx) =>
                bindings(name) match {
                  case Binding.Copy(sourceName) =>
                    Select(a.asTerm, sourceGetters(sourceName))
                  case Binding.Const =>
                    targetFieldTypes(name).asType match {
                      case '[t] =>
                        '{ $consts(${ Expr(idx) }).asInstanceOf[t] }.asTerm
                    }
                }
              }
              val newTarget  = Apply(Select(New(TypeTree.of[B]), targetConstructor), argTerms)
              val targetExpr = newTarget.asExprOf[B]
              '{ (new Right[SchemaError, B]($targetExpr): Either[SchemaError, B]) }
            }

            def makeLambda(consts: Expr[Array[Any]]): Expr[A => Either[SchemaError, B]] =
              '{ (a: A) => ${ buildBody('a, consts) } }

            val directExpr: Expr[Array[Any] => A => Either[SchemaError, B]] = '{ (consts: Array[Any]) =>
              val _ = consts
              ${ makeLambda('consts) }
            }

            Some('{
              val __builder = $builder
              Migration.withDirectCandidate[A, B](
                __builder.sourceSchema,
                __builder.targetSchema,
                new DynamicMigration(__builder.actions),
                $expectedExpr,
                $directExpr
              )
            })
          }
        }
      }

    directCandidate.getOrElse(fallback)
  }
}
