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

package consumer

import zio.blocks.schema._
import zio.blocks.schema.binding.Binding
import zio.blocks.schema.json._
import zio.blocks.schema.json.JsonTestUtils.{decode, encode, roundTrip}
import zio.blocks.typeid.TypeId
import zio.test._

object DirectRecordEncodingSpec extends SchemaBaseSpec {
  case class Person(id: Long, name: String, age: Int, address: String, childrenAges: List[Int])
  object Person extends CompanionOptics[Person] {
    implicit val schema: Schema[Person] = Schema.derived
    val age: Lens[Person, Int]          = $(_.age)
  }
  case class Team(lead: Person, members: List[Person])
  case class Primitives(
    flag: Boolean,
    b: Byte,
    s: Short,
    i: Int,
    l: Long,
    f: Float,
    d: Double,
    c: Char,
    text: String
  )
  case class Envelope[A](item: Option[A], items: List[A])
  case class Node(value: Int, next: Option[Node])
  case class Labeled(@Modifier.rename("display name") name: String, @Modifier.rename("quote\"key") note: String)
  case class Email(value: String)
  object Email { implicit val schema: Schema[Email] = Schema[String].transform[Email](Email(_), _.value) }
  case class Contact(email: Email, label: Option[String], children: List[Email])
  enum Shape derives Schema {
    case Circle(radius: Int)
    case Rect(width: Int, height: Int)
  }

  private val person: Person = Person(7L, "Ada", 36, "London", List(3, 5))

  def spec: Spec[TestEnvironment, Any] = suite("DirectRecordEncodingSpec")(
    test("eligible Person has a DirectFields deconstructor and exact JSON parity") {
      val schema        = Schema.derived[Person]
      val codec         = schema.derive(JsonCodecDeriver)
      val deconstructor = schema.reflect.asRecord.get.recordBinding.asInstanceOf[Binding.Record[Person]].deconstructor
      val ast           = Json.Object(
        "id"           -> Json.Number(7L),
        "name"         -> Json.String("Ada"),
        "age"          -> Json.Number(36),
        "address"      -> Json.String("London"),
        "childrenAges" -> Json.Array(Json.Number(3), Json.Number(5))
      )
      assertTrue(
        deconstructor.isInstanceOf[zio.blocks.schema.binding.internal.DirectFields[?]],
        codec.encodeValue(person) == ast
      ) &&
      roundTrip(person, """{"id":7,"name":"Ada","age":36,"address":"London","childrenAges":[3,5]}""", codec)
    },
    test("empty collections, transient config, and pretty output") {
      val codec       = Schema.derived[Person].derive(JsonCodecDeriver)
      val keepEmpty   = Schema.derived[Person].derive(JsonCodecDeriver.withTransientEmptyCollection(false))
      val emptyPerson = Person(1L, "Bob", 40, "Paris", Nil)
      encode(emptyPerson, """{"id":1,"name":"Bob","age":40,"address":"Paris"}""", codec) &&
      encode(emptyPerson, """{"id":1,"name":"Bob","age":40,"address":"Paris","childrenAges":[]}""", keepEmpty) &&
      encode(
        Person(1L, "Ada", 36, "London", Nil),
        "{\n  \"id\": 1,\n  \"name\": \"Ada\",\n  \"age\": 36,\n  \"address\": \"London\"\n}",
        codec,
        WriterConfig.withIndentionStep(2)
      )
    },
    test("nested products, escaped or Unicode fields and values") {
      val team = Team(
        Person(1L, "Ada", 36, "London", List(3)),
        List(Person(2L, "Bob", 40, "Paris", Nil), Person(3L, "Cy", 20, "Rome", List(5, 6)))
      )
      val teamJson =
        """{"lead":{"id":1,"name":"Ada","age":36,"address":"London","childrenAges":[3]},"members":[""" +
          """{"id":2,"name":"Bob","age":40,"address":"Paris"},{"id":3,"name":"Cy","age":20,"address":"Rome","childrenAges":[5,6]}]}"""
      val unicode      = Person(2L, "Zoë \"Z\" \\ ★", 29, "北京", List(1))
      val unicodeCodec = Schema.derived[Person].derive(JsonCodecDeriver)
      val unicodeJson  = """{"id":2,"name":"Zoë \"Z\" \\ ★","age":29,"address":"北京","childrenAges":[1]}"""
      val escapedJson  =
        "{\"id\":2,\"name\":\"Zo\\u00eb \\\"Z\\\" \\\\ \\u2605\",\"age\":29,\"address\":\"\\u5317\\u4eac\",\"childrenAges\":[1]}"
      roundTrip(team, teamJson, Schema.derived[Team].derive(JsonCodecDeriver)) &&
      encode(unicode, unicodeJson, unicodeCodec) &&
      encode(unicode, escapedJson, unicodeCodec, WriterConfig.withEscapeUnicode(true)) &&
      roundTrip(
        Labeled("Ada", "x"),
        """{"display name":"Ada","quote\"key":"x"}""",
        Schema.derived[Labeled].derive(JsonCodecDeriver)
      )
    },
    test("primitive fields, generic optionals, wrappers, and recursion") {
      val envelopeCodec           = Schema.derived[Envelope[String]].derive(JsonCodecDeriver)
      val primitivesSchema        = Schema.derived[Primitives]
      val primitivesDeconstructor =
        primitivesSchema.reflect.asRecord.get.recordBinding.asInstanceOf[Binding.Record[Primitives]].deconstructor
      val primitives = Primitives(true, 1: Byte, 2: Short, 3, 4L, 5.5f, 6.25, 'x', "text")
      val contact    = Contact(Email("ada@example.com"), Some("work"), List(Email("ops@example.com")))
      assertTrue(
        primitivesDeconstructor.isInstanceOf[zio.blocks.schema.binding.internal.DirectFields[?]]
      ) &&
      roundTrip(
        primitives,
        """{"flag":true,"b":1,"s":2,"i":3,"l":4,"f":5.5,"d":6.25,"c":"x","text":"text"}""",
        primitivesSchema.derive(JsonCodecDeriver)
      ) &&
      roundTrip(Envelope[String](Some("a"), List("b", "c")), """{"item":"a","items":["b","c"]}""", envelopeCodec) &&
      encode(Envelope[String](None, Nil), "{}", envelopeCodec) &&
      roundTrip(
        contact,
        """{"email":"ada@example.com","label":"work","children":["ops@example.com"]}""",
        Schema.derived[Contact].derive(JsonCodecDeriver)
      ) &&
      roundTrip(
        Node(1, Some(Node(2, None))),
        """{"value":1,"next":{"value":2}}""",
        Schema.derived[Node].derive(JsonCodecDeriver)
      )
    },
    test("deriver.withInstance overrides the String primitive codec") {
      val reverse = new JsonCodec[String] {
        def decodeValue(in: JsonReader): String           = in.readString().reverse
        def encodeValue(x: String, out: JsonWriter): Unit = out.writeVal(x.reverse)
      }
      val codec = Schema.derived[Person].derive(JsonCodecDeriver.withInstance[String](reverse))
      val value = Person(7L, "Ada", 36, "London", List(3))
      assertTrue(
        codec.encodeToString(value) == """{"id":7,"name":"adA","age":36,"address":"nodnoL","childrenAges":[3]}""",
        codec.decode(codec.encode(value)) == Right(value)
      )
    },
    test("custom List field codec resolves through direct record encoding and keeps empty suppression") {
      val joined = new JsonCodec[List[Int]] {
        def decodeValue(in: JsonReader): List[Int] =
          in.readString().split(",").iterator.filter(_.nonEmpty).map(_.toInt).toList
        def encodeValue(x: List[Int], out: JsonWriter): Unit = out.writeVal(x.mkString(","))
      }
      val codec = Schema
        .derived[Person]
        .derive(
          JsonCodecDeriver.withInstance[Person, List[Int]](TypeId.of[Person], "childrenAges", joined)
        )
      val value = Person(7L, "Ada", 36, "London", List(3, 5, 9))
      assertTrue(
        codec.encodeToString(value) ==
          """{"id":7,"name":"Ada","age":36,"address":"London","childrenAges":"3,5,9"}""",
        codec.decode(codec.encode(value)) == Right(value),
        codec.encodeToString(Person(7L, "Ada", 36, "London", Nil)) ==
          """{"id":7,"name":"Ada","age":36,"address":"London"}"""
      )
    },
    test("runtime default edits apply after the original schema was encoded and cached") {
      val base        = Schema.derived[Person]
      val baseCodec   = base.jsonCodec
      val edited      = base.defaultValue(Person.age, 21)
      val editedCodec = edited.derive(JsonCodecDeriver)
      val value       = Person(1L, "Ada", 21, "London", Nil)
      encode(value, """{"id":1,"name":"Ada","age":21,"address":"London"}""", baseCodec) &&
      encode(value, """{"id":1,"name":"Ada","address":"London"}""", editedCodec) &&
      decode("""{"id":1,"name":"Ada","address":"London"}""", value, editedCodec)
    },
    test("discriminator field variants keep exact JSON parity") {
      val codec = Schema[Shape].derive(JsonCodecDeriver.withDiscriminatorKind(DiscriminatorKind.Field("type")))
      roundTrip[Shape](Shape.Circle(3), """{"type":"Circle","radius":3}""", codec) &&
      roundTrip[Shape](Shape.Rect(2, 4), """{"type":"Rect","width":2,"height":4}""", codec)
    }
  )
}
