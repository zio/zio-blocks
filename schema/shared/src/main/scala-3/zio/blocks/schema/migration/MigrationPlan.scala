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

/**
 * Describes how a [[Migration]] executes. A migration compiles its plan once,
 * when it is built, and reuses that plan for every value; the plan is never
 * chosen or compiled per value.
 *
 * A plan is either a [[MigrationPlan.Specialized]] plan, which reads and writes
 * fields without building a `DynamicValue`, or a
 * [[MigrationPlan.DynamicFallback]], which runs the canonical `DynamicValue`
 * path. The concrete specialization strategy is internal.
 *
 * {{{
 * import zio.blocks.schema._
 * import zio.blocks.schema.migration._
 *
 * case class PersonV1(name: String)
 * case class PersonV2(name: String, age: Int)
 * object PersonV1 { implicit val schema: Schema[PersonV1] = Schema.derived }
 * object PersonV2 { implicit val schema: Schema[PersonV2] = Schema.derived }
 *
 * val migration = Migration
 *   .newBuilder[PersonV1, PersonV2]
 *   .addField(_.age, SchemaExpr.literal(0))
 *   .build
 *
 * migration.plan.isSpecialized // true
 * }}}
 */
sealed trait MigrationPlan {

  /**
   * The reason specialization was skipped, or `None` when the plan is
   * specialized.
   */
  def fallbackReason: Option[String]

  /** Returns `true` when this plan is specialized. */
  final def isSpecialized: Boolean = fallbackReason.isEmpty
}

/** The kinds of [[MigrationPlan]]. */
object MigrationPlan {

  /** A specialized plan that runs compiled field operations directly. */
  sealed trait Specialized extends MigrationPlan {
    final def fallbackReason: Option[String] = None
  }

  /**
   * A compile-time direct plan. Its schemas' record bindings must match the
   * case class's standard constructor and field accessors; hand-built
   * `Binding.Record` schemas should use [[Migration.fromDynamic]] so the
   * register plan observes those bindings.
   */
  private[migration] case object Direct extends Specialized

  /** A register-layout plan. */
  private[migration] case object Register extends Specialized

  /** The dynamic path, selected because `reason` names an unsupported case. */
  final case class DynamicFallback(reason: String) extends MigrationPlan {
    def fallbackReason: Option[String] = Some(reason)
  }
}
