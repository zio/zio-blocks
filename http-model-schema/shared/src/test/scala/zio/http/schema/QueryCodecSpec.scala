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

package zio.http.schema

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.blocks.schema.{DynamicValue, PrimitiveValue, Schema}
import zio.blocks.schema.SchemaError
import zio.blocks.typeid.TypeId
import zio.http.QueryParams
import zio.http.QueryParamsBuilder
import zio.test._

import java.util.UUID
import scala.util.Try

object QueryCodecSpec extends ZIOSpecDefault {
  final case class Simple(page: Int, name: String, active: Boolean)
  object Simple {
    implicit val schema: Schema[Simple] = Schema.derived[Simple]
  }

  // Query keys are the field names as they are, so two names that differ only
  // in letter case stay distinct and must not be treated as a wire-key clash.
  final case class CaseDistinctFields(requestId: Int, RequestId: Int)
  object CaseDistinctFields {
    implicit val schema: Schema[CaseDistinctFields] = Schema.derived[CaseDistinctFields]
  }

  final case class OptionalFields(page: Option[Int], name: Option[String])
  object OptionalFields {
    implicit val schema: Schema[OptionalFields] = Schema.derived[OptionalFields]
  }

  final case class MultiValues(tags: List[String], ids: Chunk[Int])
  object MultiValues {
    implicit val schema: Schema[MultiValues] = Schema.derived[MultiValues]
  }

  final case class MaybeFields(page: Maybe[Int], name: Maybe[String])
  object MaybeFields {
    implicit val schema: Schema[MaybeFields] = Schema.derived[MaybeFields]
  }

  final case class OptionalMulti(tags: Option[List[String]], ids: Maybe[Chunk[Int]])
  object OptionalMulti {
    implicit val schema: Schema[OptionalMulti] = Schema.derived[OptionalMulti]
  }

  final case class Paging(
    limit: Int = 20,
    offset: Int = 0,
    label: Option[String] = Some("all"),
    tags: List[String] = List("default")
  )
  object Paging {
    implicit val schema: Schema[Paging] = Schema.derived[Paging]
  }

  // Deriving the codec during companion initialization must not force the
  // field default accessors before the companion has finished initializing.
  final case class CompanionDefaults(limit: Int = 20)
  object CompanionDefaults {
    implicit val schema: Schema[CompanionDefaults] = Schema.derived[CompanionDefaults]
    val codec: QueryCodec[CompanionDefaults]       = Schema[CompanionDefaults].derive(DefaultQueryFormat)
  }

  final case class UserId(value: String) extends AnyVal
  object UserId {
    implicit val schema: Schema[UserId] = Schema[String].transform(UserId(_), _.value)
  }

  final case class CustomChild(page: Int, name: String)
  object CustomChild {
    implicit val schema: Schema[CustomChild] = Schema.derived[CustomChild]
  }

  final case class Wrapped(id: UserId)
  object Wrapped {
    implicit val schema: Schema[Wrapped] = Schema.derived[Wrapped]
  }

  final case class RichPrimitives(
    shortValue: Short,
    byteValue: Byte,
    bigIntValue: BigInt,
    bigDecimalValue: BigDecimal,
    uuidValue: UUID,
    charValue: Char
  )
  object RichPrimitives {
    implicit val schema: Schema[RichPrimitives] = Schema.derived[RichPrimitives]
  }

  def spec: Spec[TestEnvironment, Any] = suite("QueryCodec")(
    test("round-trips simple primitive record") {
      val codec   = Schema[Simple].derive(DefaultQueryFormat)
      val value   = Simple(42, "alice", active = true)
      val encoded = codec.encodeToQueryParams(value)

      assertTrue(
        encoded == QueryParams("page" -> "42", "name" -> "alice", "active" -> "true"),
        codec.decode(encoded) == Right(value)
      )
    },
    test("round-trips option fields with absent key as None") {
      val codec   = Schema[OptionalFields].derive(DefaultQueryFormat)
      val value   = OptionalFields(page = Some(7), name = None)
      val encoded = codec.encodeToQueryParams(value)

      assertTrue(
        encoded == QueryParams("page" -> "7"),
        codec.decode(encoded) == Right(value),
        codec.decode(QueryParams.empty) == Right(OptionalFields(None, None))
      )
    },
    test("round-trips maybe fields with absent keys as Maybe.absent") {
      val codec   = Schema[MaybeFields].derive(DefaultQueryFormat)
      val value   = MaybeFields(page = Maybe.present(7), name = Maybe.absent)
      val encoded = codec.encodeToQueryParams(value)

      assertTrue(
        encoded == QueryParams("page" -> "7"),
        codec.decode(encoded) == Right(value),
        codec.decode(QueryParams.empty) == Right(MaybeFields(Maybe.absent, Maybe.absent))
      )
    },
    test("reports malformed maybe field values") {
      val codec  = Schema[MaybeFields].derive(DefaultQueryFormat)
      val result = codec.decode(QueryParams("page" -> "abc"))

      assertTrue(
        result.isLeft,
        result.left.exists(_.message.contains("Cannot parse 'abc' as Int"))
      )
    },
    test("round-trips list and chunk fields as repeated params") {
      val codec   = Schema[MultiValues].derive(DefaultQueryFormat)
      val value   = MultiValues(List("a", "b"), Chunk(1, 2, 3))
      val encoded = codec.encodeToQueryParams(value)

      assertTrue(
        encoded == QueryParams("tags" -> "a", "tags" -> "b", "ids" -> "1", "ids" -> "2", "ids" -> "3"),
        codec.decode(encoded) == Right(value)
      )
    },
    test("round-trips wrapper fields") {
      val codec   = Schema[Wrapped].derive(DefaultQueryFormat)
      val value   = Wrapped(UserId("user-1"))
      val encoded = codec.encodeToQueryParams(value)

      assertTrue(
        encoded == QueryParams("id" -> "user-1"),
        codec.decode(encoded) == Right(value)
      )
    },
    test("round-trips remaining primitive branches") {
      val codec   = Schema[RichPrimitives].derive(DefaultQueryFormat)
      val uuid    = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
      val value   = RichPrimitives(7, 3, BigInt("1234567890123456789"), BigDecimal("12.34"), uuid, 'z')
      val encoded = codec.encodeToQueryParams(value)

      assertTrue(
        codec.decode(encoded) == Right(value),
        encoded.getFirst("shortValue").contains("7"),
        encoded.getFirst("byteValue").contains("3"),
        encoded.getFirst("bigIntValue").contains("1234567890123456789"),
        encoded.getFirst("bigDecimalValue").contains("12.34"),
        encoded.getFirst("uuidValue").contains(uuid.toString),
        encoded.getFirst("charValue").contains("z")
      )
    },
    test("supports top-level primitive, sequence, and wrapper codecs") {
      val intCodec     = Schema[Int].derive(DefaultQueryFormat)
      val listCodec    = Schema[List[Int]].derive(DefaultQueryFormat)
      val wrapperCodec = Schema[UserId].derive(DefaultQueryFormat)
      val optionCodec  = Schema[Option[Int]].derive(DefaultQueryFormat)

      assertTrue(
        intCodec.encodeToQueryParams(42) == QueryParams("value" -> "42"),
        intCodec.decode(QueryParams("value" -> "42")) == Right(42),
        listCodec.encodeToQueryParams(List(1, 2)) == QueryParams("value" -> "1", "value" -> "2"),
        listCodec.decode(QueryParams("value" -> "1", "value" -> "2")) == Right(List(1, 2)),
        wrapperCodec.encodeToQueryParams(UserId("wrapped")) == QueryParams("value" -> "wrapped"),
        wrapperCodec.decode(QueryParams("value" -> "wrapped")) == Right(UserId("wrapped")),
        optionCodec.encodeToQueryParams(None) == QueryParams.empty,
        optionCodec.encodeToQueryParams(Some(3)) == QueryParams("value" -> "3"),
        optionCodec.decode(QueryParams.empty) == Right(None),
        optionCodec.decode(QueryParams("value" -> "3")) == Right(Some(3))
      )
    },
    test("respects BindingInstance override for primitive codec") {
      val customIntCodec = new QueryCodec[Int] {
        def encode(value: Int, output: QueryParamsBuilder): Unit =
          output.add("value", s"custom-$value")

        def decode(input: QueryParams): Either[SchemaError, Int] =
          input.getFirst("value").toOption match {
            case Some(s) if s.startsWith("custom-") =>
              Right(s.stripPrefix("custom-").toInt)
            case other =>
              Left(SchemaError(s"Expected custom- prefix, got: $other"))
          }
      }
      val codec = Schema[Int].deriving(QueryCodecDeriver).instance(TypeId.int, customIntCodec).derive

      val encoded = codec.encodeToQueryParams(42)

      assertTrue(
        encoded == QueryParams("value" -> "custom-42"),
        codec.decode(encoded) == Right(42)
      )
    },
    test("nested encodeToQueryParams does not corrupt the outer builder") {
      val pageCodec   = Schema[Int].derive(DefaultQueryFormat)
      val searchCodec = new QueryCodec[Int] {
        def encode(value: Int, output: QueryParamsBuilder): Unit = {
          output.add("status", "open")
          val page = pageCodec.encodeToQueryParams(value)
          output.add("page", page.getFirst("value").toOption.get)
        }
        def decode(input: QueryParams): Either[SchemaError, Int] = Left(SchemaError("unused"))
      }
      val failingCodec = new QueryCodec[Int] {
        def encode(value: Int, output: QueryParamsBuilder): Unit = throw new RuntimeException("boom")
        def decode(input: QueryParams): Either[SchemaError, Int] = Left(SchemaError("unused"))
      }
      val failure = Try(failingCodec.encodeToQueryParams(1))
      assertTrue(
        searchCodec.encodeToQueryParams(2) == QueryParams("status" -> "open", "page" -> "2"),
        failure.isFailure,
        searchCodec.encodeToQueryParams(3) == QueryParams("status" -> "open", "page" -> "3")
      )
    },
    test("round-trips delimiter and plus characters safely") {
      val codec    = Schema[Simple].derive(DefaultQueryFormat)
      val value    = Simple(1, "a&b=c#d%20+e", active = false)
      val encoded  = codec.encodeToQueryParams(value)
      val reparsed = QueryParams.fromEncoded(encoded.encode)
      assertTrue(
        encoded.size == 3,
        encoded.get("name") == Maybe.present(Chunk("a&b=c#d%20+e")),
        reparsed == encoded,
        codec.decode(reparsed) == Right(value)
      )
    },
    test("respects custom child codec for record fields") {
      val customIntCodec = new QueryCodec[Int] {
        def encode(value: Int, output: QueryParamsBuilder): Unit =
          output.add("value", s"custom-$value")

        def decode(input: QueryParams): Either[SchemaError, Int] =
          input
            .getFirst("value")
            .fold[Either[SchemaError, Int]](
              Left(SchemaError("Expected custom- prefix, got: absent"))
            ) { s =>
              if (s.startsWith("custom-")) Right(s.stripPrefix("custom-").toInt)
              else Left(SchemaError(s"Expected custom- prefix, got: $s"))
            }
      }
      val codec   = Schema[CustomChild].deriving(QueryCodecDeriver).instance(TypeId.int, customIntCodec).derive
      val value   = CustomChild(42, "alice")
      val encoded = codec.encodeToQueryParams(value)

      assertTrue(
        encoded == QueryParams("page" -> "custom-42", "name" -> "alice"),
        codec.decode(encoded) == Right(value),
        codec.decode(QueryParams("page" -> "42", "name" -> "alice")).isLeft
      )
    },
    test("honors custom Int inside optional, sequence and wrapper fields") {
      import CustomCodecFixtures._

      val codec   = Schema[NestedInts].deriving(QueryCodecDeriver).instance(TypeId.int, prefixedQueryIntCodec()).derive
      val value   = NestedInts(Some(1), List(2, 3), Tag(4))
      val encoded = codec.encodeToQueryParams(value)

      assertTrue(
        encoded == QueryParams("maybe" -> "custom-1", "many" -> "custom-2", "many" -> "custom-3", "tag" -> "custom-4"),
        codec.decode(encoded) == Right(value),
        codec.decode(QueryParams("tag" -> "custom-5")) == Right(NestedInts(None, Nil, Tag(5))),
        codec.decode(QueryParams("maybe" -> "1", "many" -> "2", "tag" -> "4")).isLeft
      )
    },
    test("rejects custom field codecs that bypass the canonical value key") {
      import CustomCodecFixtures._

      val topLevel = Schema[Int].deriving(QueryCodecDeriver).instance(TypeId.int, offKeyQueryIntCodec).derive
      val record   = Schema[CustomChild].deriving(QueryCodecDeriver).instance(TypeId.int, offKeyQueryIntCodec).derive

      assertTrue(
        topLevel.decode(topLevel.encodeToQueryParams(1)) == Right(1),
        Try(record.encodeToQueryParams(CustomChild(1, "alice"))).isFailure
      )
    },
    test("accumulates custom field errors across a record") {
      import CustomCodecFixtures._

      val codec  = Schema[IntPair].deriving(QueryCodecDeriver).instance(TypeId.int, prefixedQueryIntCodec()).derive
      val result = codec.decode(QueryParams("first" -> "bad", "second" -> "worse"))

      assertTrue(
        result.swap.exists(_.errors.size == 2),
        result.swap.exists(_.message.contains("Expected custom- prefix"))
      )
    },
    test("composes custom Int through top-level Option") {
      import CustomCodecFixtures._

      val codec =
        Schema[Option[Int]].deriving(QueryCodecDeriver).instance(TypeId.int, prefixedQueryIntCodec()).derive

      assertTrue(
        codec.encodeToQueryParams(Some(1)) == QueryParams("value" -> "custom-1"),
        codec.encodeToQueryParams(None) == QueryParams.empty,
        codec.decode(QueryParams("value" -> "custom-1")) == Right(Some(1)),
        codec.decode(QueryParams.empty) == Right(None),
        codec.decode(QueryParams("value" -> "1")).isLeft
      )
    },
    test("honors an installed derived Option codec with a customized child") {
      import CustomCodecFixtures._

      val installed =
        Schema[Option[Int]].deriving(QueryCodecDeriver).instance(TypeId.int, prefixedQueryIntCodec()).derive
      val codec =
        Schema[OptBox].deriving(QueryCodecDeriver).instance(TypeId.of[OptBox], "maybe", installed).derive
      val value = OptBox(Some(3))

      assertTrue(
        codec.encodeToQueryParams(value) == QueryParams("maybe" -> "custom-3"),
        codec.decode(QueryParams("maybe" -> "custom-3")) == Right(value),
        codec.decode(QueryParams("maybe" -> "3")).isLeft
      )
    },
    test("reports malformed top-level char values") {
      val codec = Schema[Char].derive(DefaultQueryFormat)

      assertTrue(
        codec.decode(QueryParams("value" -> "too-long")).swap.exists(_.message.contains("Expected single character"))
      )
    },
    test("decodes every value of an Option or Maybe of a sequence") {
      val codec   = Schema[OptionalMulti].derive(DefaultQueryFormat)
      val value   = OptionalMulti(Some(List("gift", "rush")), Maybe.present(Chunk(1, 2, 3)))
      val encoded = codec.encodeToQueryParams(value)
      assertTrue(
        encoded == QueryParams("tags" -> "gift", "tags" -> "rush", "ids" -> "1", "ids" -> "2", "ids" -> "3"),
        codec.decode(encoded) == Right(value),
        codec.decode(QueryParams("tags" -> "one")) == Right(OptionalMulti(Some(List("one")), Maybe.absent))
      )
    },
    test("decodes a top-level Option of a sequence from all values") {
      val codec = Schema[Option[List[Int]]].derive(DefaultQueryFormat)
      assertTrue(
        codec.decode(QueryParams("value" -> "1", "value" -> "2")) == Right(Some(List(1, 2))),
        codec.decode(QueryParams.empty) == Right(None)
      )
    },
    test("applies field defaults when a parameter is absent") {
      val codec = Schema[Paging].derive(DefaultQueryFormat)
      assertTrue(
        codec.decode(QueryParams.empty) == Right(Paging()),
        codec.decode(QueryParams("limit" -> "5")) == Right(Paging(limit = 5)),
        codec.decode(QueryParams("limit" -> "5", "offset" -> "2", "label" -> "x", "tags" -> "a", "tags" -> "b")) ==
          Right(Paging(5, 2, Some("x"), List("a", "b"))),
        codec.decode(QueryParams("limit" -> "abc")).isLeft
      )
    },
    test("derives a defaulted codec during companion initialization") {
      assertTrue(CompanionDefaults.codec.decode(QueryParams.empty) == Right(CompanionDefaults()))
    },
    test("query derivation keeps identity keys, so case-distinct field names do not collide") {
      val codec = Schema[CaseDistinctFields].derive(DefaultQueryFormat)

      assertTrue(
        codec.decode(QueryParams("requestId" -> "1", "RequestId" -> "2")) == Right(CaseDistinctFields(1, 2))
      )
    },
    test("rejects unsupported top-level map and dynamic schemas") {
      val mapCodec     = Schema[Map[String, Int]].derive(DefaultQueryFormat)
      val dynamicCodec = Schema[DynamicValue].derive(DefaultQueryFormat)
      val dynamicValue = DynamicValue.Primitive(PrimitiveValue.Int(1))

      assertTrue(
        Try(mapCodec.encodeToQueryParams(Map("a" -> 1))).isFailure,
        Try(dynamicCodec.encodeToQueryParams(dynamicValue)).isFailure
      )
    }
  ) @@ TestAspect.timeout(zio.Duration.fromSeconds(60))
}
