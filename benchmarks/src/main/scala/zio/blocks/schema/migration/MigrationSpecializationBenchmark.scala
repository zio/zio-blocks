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

import org.openjdk.jmh.annotations._
import zio.blocks.BaseBenchmark
import zio.blocks.schema._

/**
 * Compares the dynamic, register and direct plans of the production Migration
 * API.
 */
class MigrationSpecializationBenchmark extends BaseBenchmark {
  import MigrationBenchmarkFixtures._

  private val sourceSchema = PersonV1.schema
  private val targetSchema = PersonV2.schema

  val directMigration: Migration[PersonV1, PersonV2] =
    Migration
      .newBuilder[PersonV1, PersonV2]
      .addField(_.age, SchemaExpr.literal(0))
      .build

  val registerMigration: Migration[PersonV1, PersonV2] =
    Migration.fromDynamic[PersonV1, PersonV2](directMigration.dynamicMigration)

  val handWritten: PersonV1 => Either[SchemaError, PersonV2] =
    (value: PersonV1) => Right(PersonV2(value.name, 0))

  private val dynamicActions  = directMigration.dynamicMigration
  private val sourceDynamic   = sourceSchema.toDynamicValue(PersonV1("Alice"))
  private val migratedDynamic = dynamicActions(sourceDynamic).toOption.get
  var input: PersonV1         = PersonV1("Alice")
  var dv: DynamicValue        = sourceDynamic

  @Benchmark
  def dynamic: Either[SchemaError, PersonV2] = {
    val dynamicValue = sourceSchema.toDynamicValue(input)
    dynamicActions(dynamicValue).flatMap(targetSchema.fromDynamicValue)
  }

  @Benchmark
  def register: Either[SchemaError, PersonV2] = registerMigration(input)

  @Benchmark
  def direct: Either[SchemaError, PersonV2] = directMigration(input)

  @Benchmark
  def handWrittenDirect: Either[SchemaError, PersonV2] = handWritten(input)

  @Benchmark
  def sourceToDynamicValue: DynamicValue = sourceSchema.toDynamicValue(input)

  @Benchmark
  def dynamicValueToTarget: Either[SchemaError, PersonV2] =
    targetSchema.fromDynamicValue(migratedDynamic)

  @Benchmark
  def actionsOnDynamicValue: Either[SchemaError, DynamicValue] = dynamicActions(dv)
}

/**
 * Measures one-time plan construction cost for the register and direct plans.
 */
class MigrationPlanConstructionBenchmark extends BaseBenchmark {
  import MigrationBenchmarkFixtures._

  private val sampleMigration: Migration[PersonV1, PersonV2] =
    Migration
      .newBuilder[PersonV1, PersonV2]
      .addField(_.age, SchemaExpr.literal(0))
      .build

  private val sampleActions = sampleMigration.dynamicMigration

  @Benchmark
  @BenchmarkMode(Array(Mode.AverageTime))
  @OutputTimeUnit(java.util.concurrent.TimeUnit.MICROSECONDS)
  def registerPlan: Migration[PersonV1, PersonV2] =
    Migration.fromDynamic[PersonV1, PersonV2](sampleActions)

  @Benchmark
  @BenchmarkMode(Array(Mode.AverageTime))
  @OutputTimeUnit(java.util.concurrent.TimeUnit.MICROSECONDS)
  def directPlan: Migration[PersonV1, PersonV2] =
    Migration
      .newBuilder[PersonV1, PersonV2]
      .addField(_.age, SchemaExpr.literal(0))
      .build
}
