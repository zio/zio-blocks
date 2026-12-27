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
import zio.blocks.typeid.{Owner, TypeId, TypeRepr}
import zio.prelude.{Newtype, Subtype}
import zio.test._
import zio.test.Assertion._

object ZIOPreludeSupportSpec extends SchemaBaseSpec {
  def spec: Spec[TestEnvironment, Any] = suite("ZIOPreludeSupportSpec")(
    test("derive schemas for cases classes with subtype and newtype fields") {
      val value = new Planet(Name("Earth"), Kilogram(5.97e24), Meter(6378000.0), Some(Meter(1.5e15)))
      assert(Planet.name.get(value))(equalTo(Name("Earth"))) &&
      assert(Planet.name_wrapped.getOption(value))(isSome(equalTo("Earth"))) &&
      assert(Planet.mass.get(value))(equalTo(Kilogram(5.97e24))) &&
      assert(Planet.radius.get(value))(equalTo(Meter(6378000.0))) &&
      assert(Planet.name_wrapped.replace(value, ""))(equalTo(value)) &&
      assert(Planet.name_wrapped.replace(value, "Cradle"))(
        equalTo(new Planet(Name("Cradle"), Kilogram(5.97e24), Meter(6378000.0), Some(Meter(1.5e15))))
      ) &&
      assert(Planet.mass.replace(value, Kilogram(5.970001e24)))(
        equalTo(new Planet(Name("Earth"), Kilogram(5.970001e24), Meter(6378000.0), Some(Meter(1.5e15))))
      ) &&
      assert(Planet.schema.fromDynamicValue(Planet.schema.toDynamicValue(value)))(isRight(equalTo(value))) &&
      assert(Planet.name.focus.typeId)(
        equalTo(
          TypeId.opaque[Name](
            "Name",
            Owner.fromPackagePath("zio.blocks.schema").term("ZIOPreludeSupportSpec"),
            representation = TypeRepr.Ref(TypeId.string)
          )
        )
      ) &&
      assert(Planet.mass.focus.typeId)(
        equalTo(
          TypeId.opaque[Kilogram](
            "Kilogram",
            Owner.fromPackagePath("zio.blocks.schema").term("ZIOPreludeSupportSpec"),
            representation = TypeRepr.Ref(TypeId.double)
          )
        )
      ) &&
      assert(Planet.radius.focus.typeId)(
        equalTo(
          TypeId.opaque[Meter](
            "Meter",
            Owner.fromPackagePath("zio.blocks.schema").term("ZIOPreludeSupportSpec"),
            representation = TypeRepr.Ref(TypeId.double)
          )
        )
      ) &&
      assert(Planet.distanceFromSun.focus.typeId)(
        equalTo(
          TypeId.of[Option[Meter]]
        )
      )
    },
    test("derive schemas for cases classes and generic tuples with newtypes") {
      val value = new NRecord(
        NInt(1),
        NFloat(2.0f),
        NLong(3L),
        NDouble(4.0),
        NBoolean(true),
        NByte(6: Byte),
        NChar('7'),
        NShort(8: Short),
        NUnit(()),
        NString("VVV")
      )
      val schema = Schema.derived[NRecord]
      assert(schema.fromDynamicValue(schema.toDynamicValue(value)))(isRight(equalTo(value)))
    },
    test("record fields of newtypes with a transformed schema and no given TypeId use the macro's register layout") {
      val schema = Schema.derived[Scored]
      val record = schema.reflect.asRecord.get
      val layout = Reflect.Record.usedRegisters(Reflect.Record.registers(record.fields.map(_.value).toArray))
      val codec  = schema.derive(JsonFormat)
      val value  = Scored(Score(7), Weight(2.5), Rank(3L), "x")
      assert(layout)(equalTo(record.binding.asInstanceOf[Binding.Record[Scored]].constructor.usedRegisters)) &&
      assert(codec.decode(codec.encode(value)))(isRight(equalTo(value)))
    },
    test("TypeId.of a newtype is opaque, named after its companion, with the wrapped type as its representation") {
      assert(TypeId.of[Score.Type])(
        equalTo(TypeId.opaque[Score.Type]("Score", zioPreludeOwner, representation = TypeRepr.Ref(TypeId.int)))
      )
    },
    test("a derived newtype schema has the TypeId that TypeId.of gives") {
      assert(Schema.derived[NInt.Type].reflect.typeId)(equalTo(TypeId.of[NInt.Type])) &&
      assert(Schema.derived[NString.Type].reflect.typeId)(equalTo(TypeId.of[NString.Type])) &&
      assert(Schema.derived[BoxedNewtype.Type].reflect.typeId)(equalTo(TypeId.of[BoxedNewtype.Type])) &&
      assert(TypeId.of[BoxedNewtype.Type].name)(equalTo("BoxedNewtype")) &&
      assert(TypeId.of[BoxedNewtype.Type].isOpaque)(isFalse)
    },
    test("implicit Either schemas preserve primitive layouts for newtypes") {
      implicit val intSchema: Schema[NInt.Type]   = Schema.derived[NInt.Type]
      implicit val longSchema: Schema[NLong.Type] = Schema.derived[NLong.Type]

      def eitherSchema[A: Schema, B: Schema]: Schema[Either[A, B]] = Schema[Either[A, B]]

      val schema = eitherSchema[NInt.Type, NLong.Type]
      val left   = Left(NInt(1)): Either[NInt.Type, NLong.Type]
      val right  = Right(NLong(2L)): Either[NInt.Type, NLong.Type]

      assert(schema.fromDynamicValue(schema.toDynamicValue(left)))(isRight(equalTo(left))) &&
      assert(schema.fromDynamicValue(schema.toDynamicValue(right)))(isRight(equalTo(right)))
    }
  )

  private val zioPreludeOwner: Owner = Owner.fromPackagePath("zio.blocks.schema").term("ZIOPreludeSupportSpec")

  type Name = Name.Type

  object Name extends Newtype[String] {
    override def assertion = assert(!zio.prelude.Assertion.isEmptyString)

    implicit val typeId: TypeId[Name] =
      TypeId.opaque[Name]("Name", zioPreludeOwner, representation = TypeRepr.Ref(TypeId.string))
    implicit val schema: Schema[Name] = Schema[String]
      .transform[Name](
        s =>
          if (s.length > 0) s.asInstanceOf[Name]
          else throw SchemaError.validationFailed("String must not be empty"),
        (n: Name) => n.asInstanceOf[String]
      )
  }

  type Kilogram = Kilogram.Type

  object Kilogram extends Subtype[Double] {
    implicit val typeId: TypeId[Kilogram] =
      TypeId.opaque[Kilogram]("Kilogram", zioPreludeOwner, representation = TypeRepr.Ref(TypeId.double))
    implicit val schema: Schema[Kilogram] = Schema[Double]
      .transform[Kilogram](_.asInstanceOf[Kilogram], _.asInstanceOf[Double])
  }

  type Meter = Meter.Type

  object Meter extends Newtype[Double] {
    implicit val typeId: TypeId[Meter] =
      TypeId.opaque[Meter]("Meter", zioPreludeOwner, representation = TypeRepr.Ref(TypeId.double))
    implicit val schema: Schema[Meter] =
      Schema[Double].transform[Meter](_.asInstanceOf[Meter], _.asInstanceOf[Double])
  }

  case class Planet(name: Name, mass: Kilogram, radius: Meter, distanceFromSun: Option[Meter])

  object Planet extends CompanionOptics[Planet] {
    implicit val schema: Schema[Planet]              = Schema.derived
    val name: Lens[Planet, Name]                     = $(_.name)
    val mass: Lens[Planet, Kilogram]                 = $(_.mass)
    val radius: Lens[Planet, Meter]                  = $(_.radius)
    val distanceFromSun: Lens[Planet, Option[Meter]] = $(_.distanceFromSun)
    val name_wrapped: Optional[Planet, String]       = $(_.name.wrapped[String])
  }

  object NInt extends Newtype[Int]

  object NFloat extends Newtype[Float]

  object NLong extends Newtype[Long]

  object NDouble extends Newtype[Double]

  object NBoolean extends Newtype[Boolean]

  object NByte extends Newtype[Byte]

  object NChar extends Newtype[Char]

  object NShort extends Newtype[Short]

  object NUnit extends Newtype[Unit]

  object NString extends Newtype[String]

  case class NRecord(
    i: NInt.Type,
    f: NFloat.Type,
    l: NLong.Type,
    d: NDouble.Type,
    bl: NBoolean.Type,
    b: NByte.Type,
    c: NChar.Type,
    sh: NShort.Type,
    u: NUnit.Type,
    s: NString.Type
  )

  object Score extends Newtype[Int] {
    implicit val schema: Schema[Score.Type] = Schema[Int].transform[Score.Type](Score.wrap(_), Score.unwrap(_))
  }

  object Weight extends Subtype[Double] {
    implicit val schema: Schema[Weight.Type] = Schema[Double].transform[Weight.Type](Weight.wrap(_), Weight.unwrap(_))
  }

  type Rank = Rank.Type

  object Rank extends Newtype[Long] {
    implicit val schema: Schema[Rank] = Schema[Long].transform[Rank](Rank.wrap(_), Rank.unwrap(_))
  }

  case class Scored(score: Score.Type, weight: Weight.Type, rank: Rank, label: String)

  case class Box(value: Int)

  object BoxedNewtype extends Newtype[Box]
}
