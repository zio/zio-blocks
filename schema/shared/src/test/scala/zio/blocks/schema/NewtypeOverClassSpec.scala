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

import zio.blocks.schema.binding.Binding
import zio.blocks.schema.json.JsonFormat
import zio.prelude.Newtype
import zio.test._
import zio.test.Assertion._

// A newtype over a class, with a schema built from a primitive: it erases to the class, so it stays boxed.
object NewtypeOverClassSpec extends SchemaBaseSpec {

  case class Cents(value: Long)

  object Money extends Newtype[Cents] {
    implicit val schema: Schema[Money.Type] =
      Schema[Long].transform[Money.Type](l => Money(Cents(l)), m => Money.unwrap(m).value)
  }

  case class Order(total: Money.Type, note: String)

  def spec: Spec[TestEnvironment, Any] = suite("NewtypeOverClassSpec")(
    test("a zio-prelude newtype over a class keeps the macro's object register and round-trips") {
      val schema = Schema.derived[Order]
      val record = schema.reflect.asRecord.get
      val layout = Reflect.Record.usedRegisters(Reflect.Record.registers(record.fields.map(_.value).toArray))
      val codec  = schema.derive(JsonFormat)
      val value  = Order(Money(Cents(42L)), "x")
      assert(layout)(equalTo(record.binding.asInstanceOf[Binding.Record[Order]].constructor.usedRegisters)) &&
      assert(codec.decode(codec.encode(value)))(isRight(equalTo(value)))
    }
  )
}
