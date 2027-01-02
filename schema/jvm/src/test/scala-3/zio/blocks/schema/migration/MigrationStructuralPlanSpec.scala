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

import scala.language.reflectiveCalls
import zio.blocks.schema._
import zio.test._

object MigrationStructuralPlanSpec extends SchemaBaseSpec {

  private def literal[A: Schema](value: A): SchemaExpr[Any, A] = SchemaExpr.literal(value)

  private def dynamicOutcome[A, B](migration: Migration[A, B], value: A): Either[SchemaError, B] = {
    val dynamicValue = migration.sourceSchema.toDynamicValue(value)
    migration.dynamicMigration(dynamicValue).flatMap(migration.targetSchema.fromDynamicValue)
  }

  def spec: Spec[TestEnvironment, Any] = suite("MigrationStructuralPlanSpec")(
    test("structural source record uses the register plan and matches the dynamic path") {
      type PersonV0 = { def firstName: String }
      def makePersonV0(name: String): PersonV0      = new { def firstName: String = name }
      implicit val personV0Schema: Schema[PersonV0] = Schema.derived[PersonV0]

      final case class PersonV2(fullName: String)
      implicit val personV2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

      val migration = Migration
        .newBuilder[PersonV0, PersonV2]
        .renameField(_.firstName, _.fullName)
        .build
      val input = makePersonV0("Alice")

      assertTrue(
        migration.plan == MigrationPlan.Register,
        migration(input) == Right(PersonV2("Alice")),
        migration(input) == dynamicOutcome(migration, input)
      )
    },
    test("structural target record uses the register plan and matches the dynamic path") {
      final case class PersonV1(name: String)
      implicit val personV1Schema: Schema[PersonV1] = Schema.derived[PersonV1]

      type PersonV2 = { def name: String; def age: Int }
      implicit val personV2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

      val migration = Migration.fromDynamic[PersonV1, PersonV2](
        DynamicMigration.single(
          MigrationAction.AddField(DynamicOptic.root.field("age"), literal(0).toDynamic)
        )
      )
      def fields(value: PersonV2): (Any, Any) = {
        val selectDynamic = value.getClass.getMethod("selectDynamic", classOf[String])
        (selectDynamic.invoke(value, "name"), selectDynamic.invoke(value, "age"))
      }
      val input       = PersonV1("Alice")
      val specialized = migration(input).map(fields)
      val dynamic     = dynamicOutcome(migration, input).map(fields)

      assertTrue(
        migration.plan == MigrationPlan.Register,
        specialized == Right(("Alice", 0)),
        dynamic == Right(("Alice", 0))
      )
    }
  )
}
