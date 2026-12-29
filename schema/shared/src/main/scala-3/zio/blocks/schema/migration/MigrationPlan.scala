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
 * The cases are:
 *   - [[MigrationPlan.Direct]]: a Scala 3 `MigrationBuilder#build` expression
 *     whose actions are known at compile time was compiled into direct field
 *     accesses and a target constructor call.
 *   - [[MigrationPlan.Register]]: the schemas' register layouts were compiled
 *     into a sequence of register writes and a constructor call. This plan
 *     works on JVM and Scala.js.
 *   - [[MigrationPlan.DynamicFallback]]: the actions cannot be specialized, so
 *     the migration runs the canonical `DynamicValue` path. `reason` explains
 *     why specialization was skipped.
 *
 * A specialized plan always produces the same result and the same structured
 * [[zio.blocks.schema.SchemaError]] as the dynamic path would.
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
sealed trait MigrationPlan extends Product with Serializable {

  /**
   * The number of target-field writes in a specialized plan; `0` for a
   * [[MigrationPlan.DynamicFallback]].
   */
  def steps: Int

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

  /**
   * A Scala 3 compile-time direct plan with `steps` target-field writes.
   *
   * A Direct plan assumes the schemas' record bindings match the case class's
   * standard constructor and field accessors: it reads source fields and calls
   * the target constructor directly. A schema with a hand-built
   * `Binding.Record` that transforms values differently should use
   * [[Migration.fromDynamic]] (or let the register plan run) instead.
   */
  final case class Direct(steps: Int) extends MigrationPlan {
    def fallbackReason: Option[String] = None
  }

  /** A register-layout plan with `steps` target-field writes. */
  final case class Register(steps: Int) extends MigrationPlan {
    def fallbackReason: Option[String] = None
  }

  /** The dynamic path, selected because `reason` names an unsupported case. */
  final case class DynamicFallback(reason: String) extends MigrationPlan {
    def steps: Int                     = 0
    def fallbackReason: Option[String] = Some(reason)
  }
}
