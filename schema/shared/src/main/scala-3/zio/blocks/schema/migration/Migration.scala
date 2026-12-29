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

import scala.util.control.NonFatal
import zio.blocks.chunk.Chunk
import zio.blocks.schema.{Schema, SchemaError}

/**
 * A `Migration[A, B]` turns a value of one version of a type into the next. The
 * [[dynamicMigration]] actions are the canonical data representation: they can
 * be inspected, reversed and composed. When the migration is built, it compiles
 * a [[MigrationPlan]] once from `sourceSchema`, `targetSchema` and the actions,
 * and every [[apply]] runs that plan: a specialized plan reads and writes
 * fields directly (or, on Scala 3, through macro-generated field accesses and a
 * constructor call), while an unsupported migration runs the canonical
 * `DynamicValue` path. A specialized plan always returns the same result and
 * the same structured `SchemaError` as the dynamic path.
 *
 * Build one with [[Migration.newBuilder]], whose `build` checks at compile time
 * that every field of `B` is provided and every field of `A` is handled. Either
 * schema can be a structural one (JVM only), so an old version can be described
 * without keeping its case class.
 *
 * {{{
 * // scala-3-only
 * import zio.blocks.schema.migration._
 *
 * case class BookV1(title: String, pages: Int)
 * object BookV1 { implicit val schema: Schema[BookV1] = Schema.derived }
 * case class BookV2(name: String, pages: Int, edition: Int)
 * object BookV2 { implicit val schema: Schema[BookV2] = Schema.derived }
 *
 * val migration = Migration
 *   .newBuilder[BookV1, BookV2]
 *   .renameField(_.title, _.name)
 *   .addField(_.edition, SchemaExpr.literal(1))
 *   .build
 *
 * migration(BookV1("Zionomicon", 600))            // Right(BookV2("Zionomicon", 600, 1))
 * migration.reverse(BookV2("Zionomicon", 600, 2)) // Right(BookV1("Zionomicon", 600))
 * }}}
 *
 * @tparam A
 *   the source type
 * @tparam B
 *   the target type
 * @param sourceSchema
 *   converts the input to a `DynamicValue`
 * @param targetSchema
 *   converts the migrated `DynamicValue` to the result
 * @param dynamicMigration
 *   the actions, without the types
 * @param plan
 *   the compiled execution plan, selected when the migration is built
 * @see
 *   [[https://zioblocks.com/reference/schema/migration/ Migration]]
 */
final class Migration[A, B] private[migration] (
  val sourceSchema: Schema[A],
  val targetSchema: Schema[B],
  val dynamicMigration: DynamicMigration,
  private val run: A => Either[SchemaError, B],
  val plan: MigrationPlan
) {

  /**
   * Migrates `value`. Returns `Left` with the error of the first action that
   * fails (see [[DynamicMigration#apply]]), or with the error of converting the
   * migrated value to a `B`.
   *
   * The migration runs its [[plan]], which was compiled once when the migration
   * was built. Every plan produces the same result and the same structured
   * errors as the dynamic path; see [[MigrationPlan]].
   */
  def apply(value: A): Either[SchemaError, B] = run(value)

  /**
   * Returns a migration that applies this migration's actions, then those of
   * `that`. The result uses this migration's source schema and the target
   * schema of `that`.
   *
   * The composed migration is specialized only when this migration's target
   * schema equals `that`'s source schema, so the shared schema boundary is
   * validated; otherwise it runs the canonical dynamic path.
   */
  def ++[C](that: Migration[B, C]): Migration[A, C] = {
    val combined = dynamicMigration ++ that.dynamicMigration
    if (targetSchema == that.sourceSchema)
      Migration.uncompiled(sourceSchema, that.targetSchema, combined)
    else
      Migration.dynamicFallback(sourceSchema, that.targetSchema, combined, "intermediate schema mismatch in ++")
  }

  /** Same as `++`. */
  def andThen[C](that: Migration[B, C]): Migration[A, C] = this ++ that

  /**
   * Returns the migration from `B` back to `A`: the actions reversed one by
   * one, in reverse order (see [[MigrationAction#reverse]]). It is computed
   * from the actions alone, so it can fail at run time: a reversed
   * `TransformField`, `ChangeFieldType`, `OptionalizeField` or collection
   * transform always fails, a reversed `MandateField` is an `OptionalizeField`
   * with the same `optionalKind` that wraps the value back into the optional,
   * and a dropped field comes back with its `defaultForReverse`, not its old
   * value.
   */
  def reverse: Migration[B, A] =
    Migration.uncompiled(targetSchema, sourceSchema, dynamicMigration.reverse)

  /**
   * Returns `true` when this migration has no actions. It can still fail, when
   * the source value does not convert to a `B`.
   */
  def isEmpty: Boolean = dynamicMigration.isEmpty

  /** Returns the number of actions. */
  def size: Int = dynamicMigration.size

  /** Returns the actions, in the order they run. */
  def actions: Chunk[MigrationAction] = dynamicMigration.actions

  override def equals(other: Any): Boolean =
    other match {
      case that: Migration[_, _] =>
        sourceSchema == that.sourceSchema &&
        targetSchema == that.targetSchema &&
        dynamicMigration == that.dynamicMigration
      case _ => false
    }

  override def hashCode(): Int = {
    var result = sourceSchema.hashCode()
    result = 31 * result + targetSchema.hashCode()
    result = 31 * result + dynamicMigration.hashCode()
    result
  }

  override def toString: String =
    s"Migration($sourceSchema,$targetSchema,$dynamicMigration)"
}

/**
 * Constructors of [[Migration]], the builder entry point [[newBuilder]], and
 * the selector syntax for builder selectors.
 */
object Migration extends MigrationSelectorSyntax with MigrationCompanionVersionSpecific {

  /** Returns the migration with no actions from `A` to itself. */
  def identity[A](implicit schema: Schema[A]): Migration[A, A] =
    uncompiled(schema, schema, DynamicMigration.empty)

  private[migration] def fromAction[A, B](action: MigrationAction)(implicit
    sourceSchema: Schema[A],
    targetSchema: Schema[B]
  ): Migration[A, B] =
    uncompiled(sourceSchema, targetSchema, DynamicMigration.single(action))

  private[migration] def fromActions[A, B](actions: MigrationAction*)(implicit
    sourceSchema: Schema[A],
    targetSchema: Schema[B]
  ): Migration[A, B] =
    uncompiled(sourceSchema, targetSchema, new DynamicMigration(Chunk.fromIterable(actions)))

  /**
   * Creates a migration from `A` to `B` that runs `dynamicMigration`. Nothing
   * checks at compile time that the actions produce a `B`; a mismatch shows up
   * as a `Left` when the migration runs.
   *
   * {{{
   * import zio.blocks.schema.migration._
   *
   * case class BookV1(title: String, pages: Int)
   * object BookV1 { implicit val schema: Schema[BookV1] = Schema.derived }
   * case class BookV2(name: String, pages: Int, edition: Int)
   * object BookV2 { implicit val schema: Schema[BookV2] = Schema.derived }
   *
   * val migration = Migration.fromDynamic[BookV1, BookV2](
   *   DynamicMigration(
   *     MigrationAction.RenameField(DynamicOptic.root.field("title"), "name"),
   *     MigrationAction.AddField(DynamicOptic.root.field("edition"), SchemaExpr.literal(1).toDynamic)
   *   )
   * )
   * migration(BookV1("Zionomicon", 600)) // Right(BookV2("Zionomicon", 600, 1))
   * }}}
   */
  def fromDynamic[A, B](dynamicMigration: DynamicMigration)(implicit
    sourceSchema: Schema[A],
    targetSchema: Schema[B]
  ): Migration[A, B] =
    uncompiled(sourceSchema, targetSchema, dynamicMigration)

  /** Creates a migration from its data, compiling a plan for it. */
  def apply[A, B](
    sourceSchema: Schema[A],
    targetSchema: Schema[B],
    dynamicMigration: DynamicMigration
  ): Migration[A, B] =
    uncompiled(sourceSchema, targetSchema, dynamicMigration)

  /**
   * Extracts the data fields of a migration, matching the former case class.
   */
  def unapply[A, B](migration: Migration[A, B]): Option[(Schema[A], Schema[B], DynamicMigration)] =
    if (migration eq null) None
    else Some((migration.sourceSchema, migration.targetSchema, migration.dynamicMigration))

  private[migration] def uncompiled[A, B](
    sourceSchema: Schema[A],
    targetSchema: Schema[B],
    dynamicMigration: DynamicMigration
  ): Migration[A, B] =
    MigrationPlanCompiler.compile(sourceSchema, targetSchema, dynamicMigration) match {
      case Right(compiled) =>
        new Migration[A, B](
          sourceSchema,
          targetSchema,
          dynamicMigration,
          compiled.run,
          MigrationPlan.Register(compiled.steps)
        )
      case Left(reason) =>
        dynamicFallback(sourceSchema, targetSchema, dynamicMigration, reason)
    }

  private[migration] def withDirectCandidate[A, B](
    sourceSchema: Schema[A],
    targetSchema: Schema[B],
    dynamicMigration: DynamicMigration,
    expected: Vector[(String, MigrationPlanCompiler.PlanBinding)],
    direct: Array[Any] => A => Either[SchemaError, B]
  ): Migration[A, B] =
    MigrationPlanCompiler.compile(sourceSchema, targetSchema, dynamicMigration) match {
      case Right(compiled) if compiled.bindings == expected =>
        try {
          val directRun = direct(compiled.constValues)
          new Migration[A, B](
            sourceSchema,
            targetSchema,
            dynamicMigration,
            directRun,
            MigrationPlan.Direct(compiled.steps)
          )
        } catch {
          case NonFatal(_) =>
            new Migration[A, B](
              sourceSchema,
              targetSchema,
              dynamicMigration,
              compiled.run,
              MigrationPlan.Register(compiled.steps)
            )
        }
      case Right(compiled) =>
        new Migration[A, B](
          sourceSchema,
          targetSchema,
          dynamicMigration,
          compiled.run,
          MigrationPlan.Register(compiled.steps)
        )
      case Left(reason) =>
        dynamicFallback(sourceSchema, targetSchema, dynamicMigration, reason)
    }

  private[migration] def dynamicFallback[A, B](
    sourceSchema: Schema[A],
    targetSchema: Schema[B],
    dynamicMigration: DynamicMigration,
    reason: String
  ): Migration[A, B] = {
    val dynamicRun: A => Either[SchemaError, B] = (value: A) => {
      val dynamicValue = sourceSchema.toDynamicValue(value)
      dynamicMigration.apply(dynamicValue).flatMap(targetSchema.fromDynamicValue)
    }
    new Migration[A, B](
      sourceSchema,
      targetSchema,
      dynamicMigration,
      dynamicRun,
      MigrationPlan.DynamicFallback(reason)
    )
  }
}
