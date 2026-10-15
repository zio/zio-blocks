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

package zio.blocks.schema

import zio.blocks.maybe.Maybe
import zio.test._

object MaybeDynamicValueSpec extends ZIOSpecDefault {

  def spec = suite("Maybe DynamicValue round-trip")(
    test("round-trips present Int") {
      val schema = Schema[Maybe[Int]]
      val value  = Maybe.present(42)
      assertTrue(schema.fromDynamicValue(schema.toDynamicValue(value)) == Right(value))
    },
    test("round-trips absent Int") {
      val schema = Schema[Maybe[Int]]
      val value  = Maybe.absent[Int]
      assertTrue(schema.fromDynamicValue(schema.toDynamicValue(value)) == Right(value))
    },
    test("round-trips present String") {
      val schema = Schema[Maybe[String]]
      val value  = Maybe.present("hello")
      assertTrue(schema.fromDynamicValue(schema.toDynamicValue(value)) == Right(value))
    },
    test("round-trips present null String without losing presence") {
      val schema = Schema[Maybe[String]]
      val value  = Maybe.present(null: String)
      assertTrue(schema.fromDynamicValue(schema.toDynamicValue(value)) == Right(value))
    },
    test("round-trips present Unit") {
      val schema = Schema[Maybe[Unit]]
      val value  = Maybe.present(())
      assertTrue(schema.fromDynamicValue(schema.toDynamicValue(value)) == Right(value))
    }
  )
}
