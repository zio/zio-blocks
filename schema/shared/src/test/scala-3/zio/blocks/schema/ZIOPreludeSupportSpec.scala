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
    test("derive schemas for options with newtypes and subtypes") {
      val schema1 = Schema.derived[Option[Name]]
      val schema2 = Schema.derived[Option[Kilogram]]
      val schema3 = Schema.derived[Option[Meter]]
      val schema4 = Schema.derived[Option[EmojiDataId]]
      val value1  = Option(Name("Earth"))
      val value2  = Option(Kilogram(5.97e24))
      val value3  = Option(Meter(6378000.0))
      val value4  = Option(EmojiDataId(123))
      assert(schema1.fromDynamicValue(schema1.toDynamicValue(value1)))(isRight(equalTo(value1))) &&
      assert(schema2.fromDynamicValue(schema2.toDynamicValue(value2)))(isRight(equalTo(value2))) &&
      assert(schema3.fromDynamicValue(schema3.toDynamicValue(value3)))(isRight(equalTo(value3))) &&
      assert(schema4.fromDynamicValue(schema4.toDynamicValue(value4)))(isRight(equalTo(value4))) &&
      assert(schema1.reflect.typeId)(
        equalTo(TypeId.of[Option[Name]])
      ) &&
      assert(schema2.reflect.typeId)(
        equalTo(TypeId.of[Option[Kilogram]])
      ) &&
      assert(schema3.reflect.typeId)(
        equalTo(TypeId.of[Option[Meter]])
      ) &&
      assert(schema4.reflect.typeId)(
        equalTo(TypeId.of[Option[EmojiDataId]])
      )
    },
    test("derive schemas for collections with newtypes and subtypes") {
      val schema1 = Schema.derived[List[Name]]
      val schema2 = Schema.derived[Vector[Kilogram]]
      val schema3 = Schema.derived[Set[Meter]]
      val schema4 = Schema.derived[Map[EmojiDataId, Name]]
      val value1  = List(Name("Earth"), Name("Mars"))
      val value2  = Vector(Kilogram(5.97e24), Kilogram(5.970001e24))
      val value3  = Set(Meter(6378000.0))
      val value4  = Map(EmojiDataId(123) -> Name("Batmen"))
      assert(schema1.fromDynamicValue(schema1.toDynamicValue(value1)))(isRight(equalTo(value1))) &&
      assert(schema2.fromDynamicValue(schema2.toDynamicValue(value2)))(isRight(equalTo(value2))) &&
      assert(schema3.fromDynamicValue(schema3.toDynamicValue(value3)))(isRight(equalTo(value3))) &&
      assert(schema4.fromDynamicValue(schema4.toDynamicValue(value4)))(isRight(equalTo(value4))) &&
      assert(schema1.reflect.typeId)(
        equalTo(TypeId.of[List[Name]])
      ) &&
      assert(schema2.reflect.typeId)(
        equalTo(TypeId.of[Vector[Kilogram]])
      ) &&
      assert(schema3.reflect.typeId)(
        equalTo(TypeId.of[Set[Meter]])
      ) &&
      assert(schema4.reflect.typeId)(
        equalTo(TypeId.of[Map[EmojiDataId, Name]])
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
    },
    test("TypeId.of uses user-provided given TypeId when available") {
      val schemaTypeId  = Schema[Name].reflect.typeId
      val derivedTypeId = TypeId.of[Name]
      assert(schemaTypeId)(equalTo(derivedTypeId)) &&
      assert(schemaTypeId.name)(equalTo("Name")) &&
      assert(schemaTypeId.owner)(equalTo(zioPreludeOwner))
    },
    test("TypeId.of for collections uses given TypeId for element types") {
      val schemaListTypeId  = Schema.derived[List[Name]].reflect.typeId
      val derivedListTypeId = TypeId.of[List[Name]]
      val schemaMapTypeId   = Schema.derived[Map[EmojiDataId, Name]].reflect.typeId
      val derivedMapTypeId  = TypeId.of[Map[EmojiDataId, Name]]
      assert(schemaListTypeId)(equalTo(derivedListTypeId)) &&
      assert(schemaMapTypeId)(equalTo(derivedMapTypeId))
    },
    test("TypeId.of auto-derives when no given TypeId is available") {
      val derivedTypeId1 = TypeId.of[NInt.Type]
      val derivedTypeId2 = TypeId.of[NInt.Type]
      assert(derivedTypeId1)(equalTo(derivedTypeId2)) &&
      assert(derivedTypeId1.name)(equalTo("NInt")) &&
      assert(derivedTypeId1.owner)(
        equalTo(Owner.fromPackagePath("zio.blocks.schema").term("ZIOPreludeSupportSpec"))
      )
    }
  )

  private val zioPreludeOwner: Owner = Owner.fromPackagePath("zio.blocks.schema").term("ZIOPreludeSupportSpec")

  type Name = Name.Type

  object Name extends Newtype[String] {
    override inline def assertion: zio.prelude.Assertion[String] = !zio.prelude.Assertion.isEmptyString

    given TypeId[Name]                = TypeId.opaque("Name", zioPreludeOwner, representation = TypeRepr.Ref(TypeId.string))
    implicit val schema: Schema[Name] = Schema[String]
      .transform(
        s =>
          if (s.length > 0) s.asInstanceOf[Name]
          else throw SchemaError.validationFailed("String must not be empty"),
        _.asInstanceOf[String]
      )

  }

  type Kilogram = Kilogram.Type

  object Kilogram extends Newtype[Double] {
    given TypeId[Kilogram]                = TypeId.opaque("Kilogram", zioPreludeOwner, representation = TypeRepr.Ref(TypeId.double))
    implicit val schema: Schema[Kilogram] =
      Schema[Double].transform(_.asInstanceOf[Kilogram], _.asInstanceOf[Double])
  }

  type Meter = Meter.Type

  object Meter extends Subtype[Double] {
    given TypeId[Meter]                = TypeId.opaque("Meter", zioPreludeOwner, representation = TypeRepr.Ref(TypeId.double))
    implicit val schema: Schema[Meter] =
      Schema[Double].transform(_.asInstanceOf[Meter], _.asInstanceOf[Double])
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

  type EmojiDataId = EmojiDataId.Type

  object EmojiDataId extends Subtype[Int] {
    given TypeId[EmojiDataId]                = TypeId.opaque("EmojiDataId", zioPreludeOwner, representation = TypeRepr.Ref(TypeId.int))
    implicit val schema: Schema[EmojiDataId] =
      Schema[Int].transform(_.asInstanceOf[EmojiDataId], _.asInstanceOf[Int])
  }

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
