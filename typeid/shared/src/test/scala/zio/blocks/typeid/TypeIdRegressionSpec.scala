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

import zio.test._

object TypeIdRegressionSpec extends ZIOSpecDefault {

  def spec = suite("TypeId regression")(
    test("isSum is true for derived Either and Option") {
      assertTrue(
        TypeId.of[Option[Int]].isSum,
        TypeId.of[Option[Int]].isOption,
        TypeId.of[Either[String, Int]].isSum,
        TypeId.of[Either[String, Int]].isEither,
        !TypeId.of[List[Int]].isSum
      )
    },
    test("implicitly derived TypeId keeps type arguments for standard types") {
      def summonTypeId[A](implicit id: TypeId[A]): TypeId[A] = id
      val listId                                             = summonTypeId[List[Int]]
      val optionId                                           = summonTypeId[Option[String]]
      val mapId                                              = summonTypeId[Map[String, Int]]
      assertTrue(
        listId.fullName == "scala.collection.immutable.List",
        listId.typeArgs == List(TypeRepr.Ref(TypeId.int)),
        listId.toString == "List[Int]",
        optionId.fullName == "scala.Option",
        optionId.typeArgs == List(TypeRepr.Ref(TypeId.string)),
        optionId.toString == "Option[String]",
        mapId.fullName == "scala.collection.immutable.Map",
        mapId.typeArgs.length == 2
      )
    }
  )
}
