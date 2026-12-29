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

import scala.collection.mutable
import scala.util.control.NonFatal
import zio.blocks.schema._
import zio.blocks.schema.binding._

/**
 * Compiles a [[Migration]]'s schemas and actions into a plan that moves values
 * through the schemas' register layouts without creating a [[DynamicValue]].
 *
 * Specialization is deliberately conservative: any action, field type or
 * literal value whose dynamic semantics cannot be reproduced exactly selects
 * the dynamic path. The compiler also reports the target-field provenance it
 * derived, so a Scala 3 direct plan can verify that the compile-time action
 * markers agree with the actual runtime actions.
 */
private[migration] object MigrationPlanCompiler {

  /** How one target field is provided by a specialized plan. */
  sealed trait PlanBinding extends Product with Serializable

  object PlanBinding {

    /** The target field is copied from the source field `sourceField`. */
    final case class Copy(sourceField: String) extends PlanBinding

    /** The target field is set to a decoded constant literal. */
    case object Const extends PlanBinding
  }

  /** The result of compiling a migration into register operations. */
  final class CompiledPlan[A, B](
    val run: A => Either[SchemaError, B],
    val steps: Int,
    val bindings: Vector[(String, PlanBinding)],
    val constValues: Array[Any]
  )

  /**
   * Compiles `sourceSchema`, `targetSchema` and `dynamicMigration`, or returns
   * the reason the dynamic path is required. `constValues` is aligned with the
   * target record's field order and holds `null` at copied-field positions.
   */
  def compile[A, B](
    sourceSchema: Schema[A],
    targetSchema: Schema[B],
    dynamicMigration: DynamicMigration
  ): Either[String, CompiledPlan[A, B]] =
    try compileRecords(sourceSchema, targetSchema, dynamicMigration)
    catch {
      case NonFatal(error) =>
        Left(s"plan compilation failed: ${error.getClass.getSimpleName}: ${error.getMessage}")
    }

  private sealed trait Provenance
  private object Provenance {
    final case class FromSource(fieldIndex: Int, fieldReflect: Reflect[Binding, Any]) extends Provenance
    final case class Literal(value: DynamicValue)                                     extends Provenance
  }

  private sealed trait Step {
    def run(sourceRegisters: Registers, targetRegisters: Registers): Unit
  }

  private def compileRecords[A, B](
    sourceSchema: Schema[A],
    targetSchema: Schema[B],
    dynamicMigration: DynamicMigration
  ): Either[String, CompiledPlan[A, B]] = {
    val sourceRecord = sourceSchema.reflect.asRecord
    val targetRecord = targetSchema.reflect.asRecord
    (sourceRecord, targetRecord) match {
      case (Some(src), Some(tgt)) => compileRecordPair(src, tgt, dynamicMigration)
      case (None, _)              => Left("source schema is not a record")
      case (_, None)              => Left("target schema is not a record")
    }
  }

  private def compileRecordPair[A, B](
    sourceRecord: Reflect.Record[Binding, A],
    targetRecord: Reflect.Record[Binding, B],
    dynamicMigration: DynamicMigration
  ): Either[String, CompiledPlan[A, B]] = {
    val sourceFields = sourceRecord.fields
    val targetFields = targetRecord.fields
    val fields       = mutable.LinkedHashMap.empty[String, Provenance]

    var sourceIdx = 0
    while (sourceIdx < sourceFields.length) {
      val field = sourceFields(sourceIdx)
      fields.put(field.name, Provenance.FromSource(sourceIdx, field.value.asInstanceOf[Reflect[Binding, Any]]))
      sourceIdx += 1
    }

    val actions = dynamicMigration.actions
    var actIdx  = 0
    var failure = Option.empty[String]

    while (actIdx < actions.length && failure.isEmpty) {
      failure = applySymbolic(actions(actIdx), fields)
      actIdx += 1
    }

    if (failure.nonEmpty) return Left(failure.get)

    val targetFieldNames = targetFields.map(_.name).toSet
    val leftover         = fields.keysIterator.filterNot(targetFieldNames.contains).toList
    if (leftover.nonEmpty)
      return Left(s"source or added fields are not consumed by the target: ${leftover.mkString(", ")}")

    val steps       = new Array[Step](targetFields.length)
    val bindings    = Vector.newBuilder[(String, PlanBinding)]
    val constValues = new Array[Any](targetFields.length)
    var targetIdx   = 0

    while (targetIdx < targetFields.length && failure.isEmpty) {
      val targetField   = targetFields(targetIdx)
      val targetReflect = targetField.value.asInstanceOf[Reflect[Binding, Any]]

      fields.get(targetField.name) match {
        case None =>
          failure = Some(s"target field '${targetField.name}' is not provided")

        case Some(Provenance.FromSource(srcIdx, srcReflect)) =>
          if (srcReflect != targetReflect)
            failure = Some(s"field '${targetField.name}' changes schema type")
          else if (!isSafeReflect(targetReflect, 0))
            failure = Some(s"field '${targetField.name}' has a type that is not safe to specialize: ${targetReflect}")
          else {
            copyStep(sourceRecord, srcIdx, targetRecord, targetIdx) match {
              case Some(step) =>
                steps(targetIdx) = step
                bindings += targetField.name -> PlanBinding.Copy(sourceFields(srcIdx).name)
              case None =>
                failure = Some(s"field '${targetField.name}' has incompatible register kinds")
            }
          }

        case Some(Provenance.Literal(dynamicValue)) =>
          if (!isPrimitiveLiteral(dynamicValue))
            failure = Some(s"literal for field '${targetField.name}' is not a primitive value")
          else if (targetReflect.asPrimitive.isEmpty)
            failure = Some(s"literal for field '${targetField.name}' targets a non-primitive field type")
          else
            targetReflect.fromDynamicValue(dynamicValue) match {
              case Left(error) =>
                failure = Some(s"literal for field '${targetField.name}' does not decode: ${error.message}")
              case Right(value) =>
                steps(targetIdx) = constStep(targetRecord, targetIdx, value)
                bindings += targetField.name -> PlanBinding.Const
                constValues(targetIdx) = value
            }
      }
      targetIdx += 1
    }

    if (failure.nonEmpty) return Left(failure.get)

    val sourceUsed    = sourceRecord.usedRegisters
    val targetUsed    = targetRecord.usedRegisters
    val deconstructor = sourceRecord.deconstructor
    val constructor   = targetRecord.constructor
    val stepCount     = steps.length

    val run: A => Either[SchemaError, B] = (value: A) => {
      val sourceRegisters = Registers(sourceUsed)
      deconstructor.deconstruct(sourceRegisters, RegisterOffset.Zero, value)
      val targetRegisters = Registers(targetUsed)
      var idx             = 0
      while (idx < stepCount) {
        steps(idx).run(sourceRegisters, targetRegisters)
        idx += 1
      }
      new Right[SchemaError, B](constructor.construct(targetRegisters, RegisterOffset.Zero))
    }

    Right(new CompiledPlan[A, B](run, stepCount, bindings.result(), constValues))
  }

  private def applySymbolic(
    action: MigrationAction,
    fields: mutable.LinkedHashMap[String, Provenance]
  ): Option[String] =
    applyAction(action, fields).left.toOption

  private def applyAction(
    action: MigrationAction,
    fields: mutable.LinkedHashMap[String, Provenance]
  ): Either[String, Unit] =
    action match {
      case MigrationAction.AddField(at, default) =>
        for {
          name  <- topLevelFieldName(at)
          value <- literalValue(default)
          _     <-
            if (fields.contains(name)) Left(s"AddField would fail: field '$name' already exists")
            else {
              fields.put(name, Provenance.Literal(value))
              Right(())
            }
        } yield ()

      case MigrationAction.DropField(at, _) =>
        for {
          name <- topLevelFieldName(at)
          _    <-
            if (!fields.contains(name)) Left(s"DropField would fail: field '$name' not found")
            else {
              fields.remove(name)
              Right(())
            }
        } yield ()

      case MigrationAction.RenameField(at, to) =>
        for {
          from <- topLevelFieldName(at)
          _    <-
            if (!fields.contains(from)) Left(s"RenameField would fail: field '$from' not found")
            else if (fields.contains(to)) Left(s"RenameField would fail: field '$to' already exists")
            else {
              val value = fields.remove(from).get
              fields.put(to, value)
              Right(())
            }
        } yield ()

      case MigrationAction.TransformField(at, transform) =>
        replaceWithLiteral(at, transform, fields)

      case MigrationAction.ChangeFieldType(at, converter) =>
        replaceWithLiteral(at, converter, fields)

      case MigrationAction.MandateField(_, _, _) =>
        Left("MandateField is not supported by the specialized plan")

      case MigrationAction.OptionalizeField(_, _) =>
        Left("OptionalizeField is not supported by the specialized plan")

      case MigrationAction.RenameCase(_, _, _) =>
        Left("RenameCase is not supported by the specialized plan")

      case MigrationAction.TransformCase(_, _, _) =>
        Left("TransformCase is not supported by the specialized plan")

      case MigrationAction.MigrateField(_, _) =>
        Left("MigrateField is not supported by the specialized plan")

      case MigrationAction.TransformElements(_, _) =>
        Left("TransformElements is not supported by the specialized plan")

      case MigrationAction.TransformKeys(_, _) =>
        Left("TransformKeys is not supported by the specialized plan")

      case MigrationAction.TransformValues(_, _) =>
        Left("TransformValues is not supported by the specialized plan")

      case MigrationAction.Irreversible(_, _) =>
        Left("Irreversible is not supported by the specialized plan")
    }

  private def replaceWithLiteral(
    at: DynamicOptic,
    expr: DynamicSchemaExpr,
    fields: mutable.LinkedHashMap[String, Provenance]
  ): Either[String, Unit] =
    for {
      name  <- topLevelFieldName(at)
      value <- literalValue(expr)
      _     <-
        if (!fields.contains(name)) Left(s"transform field '$name' not found in source record")
        else {
          fields.put(name, Provenance.Literal(value))
          Right(())
        }
    } yield ()

  private def topLevelFieldName(at: DynamicOptic): Either[String, String] =
    at.nodes match {
      case nodes if nodes.length == 1 =>
        nodes(0) match {
          case DynamicOptic.Node.Field(name) => Right(name)
          case _                             => Left(s"action path is not a field: $at")
        }
      case nodes if nodes.isEmpty =>
        Left("root action path is not supported by the specialized plan")
      case _ =>
        Left(s"nested action path is not supported by the specialized plan: $at")
    }

  private def literalValue(expr: DynamicSchemaExpr): Either[String, DynamicValue] =
    expr match {
      case DynamicSchemaExpr.Literal(value, _) => Right(value)
      case other                               =>
        Left(s"only literal expressions are specialized, got ${other.getClass.getSimpleName}")
    }

  private def isPrimitiveLiteral(value: DynamicValue): Boolean =
    value match {
      case _: DynamicValue.Primitive => true
      case _                         => false
    }

  private def isSafeReflect(reflect: Reflect[Binding, _], depth: Int): Boolean =
    if (depth > 16) false
    else if (reflect.asPrimitive.isDefined) true
    else {
      val record = reflect.asRecord
      if (record.isDefined) {
        val fields = record.get.fields
        var idx    = 0
        var result = true
        while (idx < fields.length && result) {
          result = isSafeReflect(fields(idx).value.asInstanceOf[Reflect[Binding, _]], depth + 1)
          idx += 1
        }
        result
      } else {
        val variant = reflect.asVariant
        if (variant.isDefined) {
          val cases  = variant.get.cases
          var idx    = 0
          var result = true
          while (idx < cases.length && result) {
            result = isSafeReflect(cases(idx).value.asInstanceOf[Reflect[Binding, _]], depth + 1)
            idx += 1
          }
          result
        } else {
          val sequence = reflect.asSequenceUnknown
          if (sequence.isDefined)
            isSafeReflect(sequence.get.sequence.element.asInstanceOf[Reflect[Binding, _]], depth + 1)
          else {
            val map = reflect.asMapUnknown
            if (map.isDefined)
              isSafeReflect(map.get.map.key.asInstanceOf[Reflect[Binding, _]], depth + 1) &&
              isSafeReflect(map.get.map.value.asInstanceOf[Reflect[Binding, _]], depth + 1)
            else false
          }
        }
      }
    }

  private def copyStep(
    sourceRecord: Reflect.Record[Binding, _],
    sourceFieldIdx: Int,
    targetRecord: Reflect.Record[Binding, _],
    targetFieldIdx: Int
  ): Option[Step] = {
    val sourceRegister: Register[_] = sourceRecord.registers(sourceFieldIdx)
    val targetRegister: Register[_] = targetRecord.registers(targetFieldIdx)

    if (sourceRegister.getClass != targetRegister.getClass) None
    else
      sourceRegister match {
        case src: Register.Boolean =>
          val dst = targetRegister.asInstanceOf[Register.Boolean]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              dst.set(targetRegisters, RegisterOffset.Zero, src.get(sourceRegisters, RegisterOffset.Zero))
          })
        case src: Register.Byte =>
          val dst = targetRegister.asInstanceOf[Register.Byte]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              dst.set(targetRegisters, RegisterOffset.Zero, src.get(sourceRegisters, RegisterOffset.Zero))
          })
        case src: Register.Short =>
          val dst = targetRegister.asInstanceOf[Register.Short]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              dst.set(targetRegisters, RegisterOffset.Zero, src.get(sourceRegisters, RegisterOffset.Zero))
          })
        case src: Register.Char =>
          val dst = targetRegister.asInstanceOf[Register.Char]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              dst.set(targetRegisters, RegisterOffset.Zero, src.get(sourceRegisters, RegisterOffset.Zero))
          })
        case src: Register.Int =>
          val dst = targetRegister.asInstanceOf[Register.Int]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              dst.set(targetRegisters, RegisterOffset.Zero, src.get(sourceRegisters, RegisterOffset.Zero))
          })
        case src: Register.Long =>
          val dst = targetRegister.asInstanceOf[Register.Long]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              dst.set(targetRegisters, RegisterOffset.Zero, src.get(sourceRegisters, RegisterOffset.Zero))
          })
        case src: Register.Float =>
          val dst = targetRegister.asInstanceOf[Register.Float]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              dst.set(targetRegisters, RegisterOffset.Zero, src.get(sourceRegisters, RegisterOffset.Zero))
          })
        case src: Register.Double =>
          val dst = targetRegister.asInstanceOf[Register.Double]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              dst.set(targetRegisters, RegisterOffset.Zero, src.get(sourceRegisters, RegisterOffset.Zero))
          })
        case src: Register.Object[_] =>
          val s = src.asInstanceOf[Register.Object[AnyRef]]
          val d = targetRegister.asInstanceOf[Register.Object[AnyRef]]
          Some(new Step {
            def run(sourceRegisters: Registers, targetRegisters: Registers): Unit =
              d.set(targetRegisters, RegisterOffset.Zero, s.get(sourceRegisters, RegisterOffset.Zero))
          })
        case Register.Unit =>
          Some(new Step {
            def run(_sourceRegisters: Registers, _targetRegisters: Registers): Unit = ()
          })
      }
  }

  private def constStep(
    targetRecord: Reflect.Record[Binding, _],
    targetFieldIdx: Int,
    value: Any
  ): Step = {
    val targetRegister: Register[_] = targetRecord.registers(targetFieldIdx)

    targetRegister match {
      case dst: Register.Boolean =>
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            dst.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[Boolean])
        }
      case dst: Register.Byte =>
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            dst.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[Byte])
        }
      case dst: Register.Short =>
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            dst.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[Short])
        }
      case dst: Register.Char =>
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            dst.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[Char])
        }
      case dst: Register.Int =>
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            dst.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[Int])
        }
      case dst: Register.Long =>
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            dst.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[Long])
        }
      case dst: Register.Float =>
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            dst.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[Float])
        }
      case dst: Register.Double =>
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            dst.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[Double])
        }
      case dst: Register.Object[_] =>
        val d = dst.asInstanceOf[Register.Object[AnyRef]]
        new Step {
          def run(_sourceRegisters: Registers, targetRegisters: Registers): Unit =
            d.set(targetRegisters, RegisterOffset.Zero, value.asInstanceOf[AnyRef])
        }
      case Register.Unit =>
        new Step {
          def run(_sourceRegisters: Registers, _targetRegisters: Registers): Unit = ()
        }
    }
  }
}
