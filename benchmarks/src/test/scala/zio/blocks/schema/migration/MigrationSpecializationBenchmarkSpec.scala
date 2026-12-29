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

import zio.test._
import zio.blocks.schema._

object MigrationSpecializationBenchmarkSpec extends SchemaBaseSpec {
  import MigrationBenchmarkFixtures._

  def spec: Spec[TestEnvironment, Any] = suite("MigrationSpecializationBenchmarkSpec")(
    test("all PersonV1 -> PersonV2 paths agree and use the expected plans") {
      val benchmark = new MigrationSpecializationBenchmark
      val expected  = Right(PersonV2("Alice", 0))

      assertTrue(
        benchmark.input == PersonV1("Alice"),
        benchmark.directMigration.plan == MigrationPlan.Direct(2),
        benchmark.registerMigration.plan == MigrationPlan.Register(2),
        benchmark.dynamic == expected,
        benchmark.register == expected,
        benchmark.direct == expected,
        benchmark.handWrittenDirect == expected,
        benchmark.sourceToDynamicValue == benchmark.dv,
        benchmark.dynamicValueToTarget == expected,
        benchmark.actionsOnDynamicValue.isRight
      )
    },
    test("plan construction produces the expected tiers") {
      val benchmark = new MigrationPlanConstructionBenchmark

      assertTrue(
        benchmark.directPlan.plan == MigrationPlan.Direct(2),
        benchmark.registerPlan.plan == MigrationPlan.Register(2)
      )
    }
  )
}
