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

package zio.blocks.typeid

import java.io.{ByteArrayOutputStream, NotSerializableException, ObjectOutputStream}
import zio.test._

object TypeIdSerializationJvmSpec extends ZIOSpecDefault {

  private def isJavaSerializable(value: Any): Boolean = {
    val out = new ObjectOutputStream(new ByteArrayOutputStream())
    try {
      out.writeObject(value)
      true
    } catch {
      case _: NotSerializableException => false
    } finally out.close()
  }

  def spec = suite("TypeId Java serialization")(
    test("union and intersection TypeRepr values are serializable") {
      val union        = TypeRepr.Union(List(TypeRepr.Ref(TypeId.int), TypeRepr.Ref(TypeId.string)))
      val intersection = TypeRepr.Intersection(List(TypeRepr.Ref(TypeId.int), TypeRepr.Ref(TypeId.string)))
      assertTrue(
        isJavaSerializable(union),
        isJavaSerializable(intersection)
      )
    },
    test("a TypeId alias holding a union TypeRepr is serializable") {
      val union = TypeRepr.Union(List(TypeRepr.Ref(TypeId.int), TypeRepr.Ref(TypeId.string)))
      val alias = TypeId.alias[Any]("IntOrString", Owner.Root, aliased = union)
      assertTrue(isJavaSerializable(alias))
    }
  )
}
