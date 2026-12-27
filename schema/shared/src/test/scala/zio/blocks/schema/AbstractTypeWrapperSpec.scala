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
import zio.test._
import zio.test.Assertion._

// An abstract type member the schema macro doesn't see through, with a transformed schema: stored boxed.
object AbstractTypeWrapperSpec extends SchemaBaseSpec {

  abstract class HandRolled[A] {
    type Type
    def apply(a: A): Type = a.asInstanceOf[Type]
    def value(t: Type): A = t.asInstanceOf[A]
  }

  object UserId extends HandRolled[Int] {
    implicit val schema: Schema[UserId.Type] = Schema[Int].transform[UserId.Type](UserId(_), UserId.value(_))
  }

  case class User(id: UserId.Type, name: String)

  def spec: Spec[TestEnvironment, Any] = suite("AbstractTypeWrapperSpec")(
    test("a field of an abstract type wrapping Int keeps the macro's object register") {
      val schema = Schema.derived[User]
      val record = schema.reflect.asRecord.get
      val layout = Reflect.Record.usedRegisters(Reflect.Record.registers(record.fields.map(_.value).toArray))
      val macroL = record.binding.asInstanceOf[Binding.Record[User]].constructor.usedRegisters
      val codec  = schema.derive(JsonFormat)
      val value  = User(UserId(7), "x")
      assert(layout)(equalTo(macroL)) && assert(codec.decode(codec.encode(value)))(isRight(equalTo(value)))
    }
  )
}
