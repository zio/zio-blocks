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

package zio.blocks.schema.thrift

import zio.blocks.schema._
import zio.test._
import java.nio.ByteBuffer

/**
 * Tests for wrapper/newtype encoding and decoding with ThriftFormat.
 */
object ThriftWrapperSpec extends SchemaBaseSpec {

  case class UserId(value: Long)

  object UserId {
    implicit val schema: Schema[UserId] =
      Schema[Long].transform[UserId](x => new UserId(x), _.value)
  }

  case class Email(value: String)

  object Email {
    private val EmailRegex = "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+$".r

    implicit val schema: Schema[Email] =
      Schema[String].transform[Email](
        {
          case x @ EmailRegex(_*) => new Email(x)
          case _                  => throw SchemaError.validationFailed("expected e-mail")
        },
        _.value
      )
  }

  case class Counter(value: Int)

  object Counter {
    implicit val schema: Schema[Counter] = Schema[Int].transform[Counter](x => new Counter(x), _.value)
  }

  case class Percentage(value: Double)

  object Percentage {
    implicit val schema: Schema[Percentage] = Schema[Double].transform[Percentage](x => new Percentage(x), _.value)
  }

  case class Flag(value: Boolean)

  object Flag {
    implicit val schema: Schema[Flag] = Schema[Boolean].transform[Flag](x => new Flag(x), _.value)
  }

  case class Initial(value: Char)

  object Initial {
    implicit val schema: Schema[Initial] = Schema[Char].transform[Initial](x => new Initial(x), _.value)
  }

  case class Flags(value: Byte)

  object Flags {
    implicit val schema: Schema[Flags] = Schema[Byte].transform[Flags](x => new Flags(x), _.value)
  }

  case class ShortId(value: Short)

  object ShortId {
    implicit val schema: Schema[ShortId] = Schema[Short].transform[ShortId](x => new ShortId(x), _.value)
  }

  case class Score(value: Float)

  object Score {
    implicit val schema: Schema[Score] = Schema[Float].transform[Score](x => new Score(x), _.value)
  }

  case class UserWithWrapper(id: UserId, name: String)

  object UserWithWrapper {
    implicit val schema: Schema[UserWithWrapper] = Schema.derived
  }

  case class NestedWrapper(outer: UserId, inner: Email)

  object NestedWrapper {
    implicit val schema: Schema[NestedWrapper] = Schema.derived
  }

  case class WrapperInList(items: List[UserId])

  object WrapperInList {
    implicit val schema: Schema[WrapperInList] = Schema.derived
  }

  case class WrapperInOption(maybeId: Option[UserId])

  object WrapperInOption {
    implicit val schema: Schema[WrapperInOption] = Schema.derived
  }

  case class EventV2(service: String, traceId: UserId)

  object EventV2 {
    implicit val schema: Schema[EventV2] = Schema.derived
  }

  case class EventV1(service: String)

  object EventV1 {
    implicit val schema: Schema[EventV1] = Schema.derived
  }

  case class PingV2(host: String, ack: Unit)

  object PingV2 {
    implicit val schema: Schema[PingV2] = Schema.derived
  }

  case class PingV1(host: String)

  object PingV1 {
    implicit val schema: Schema[PingV1] = Schema.derived
  }

  sealed trait WrappedVariant

  object WrappedVariant {
    case class Active(id: UserId) extends WrappedVariant

    implicit val schema: Schema[WrappedVariant] = Schema.derived
  }

  def roundTrip[A](value: A)(implicit schema: Schema[A]): TestResult = {
    val bytes = schema.encode(ThriftFormat)(value)
    assertTrue(schema.decode(ThriftFormat)(bytes) == Right(value))
  }

  def spec = suite("ThriftWrapperSpec")(
    suite("primitive wrappers")(
      test("encode/decode Long wrapper") {
        check(Gen.long)(x => roundTrip(UserId(x)))
      },
      test("encode/decode Int wrapper") {
        check(Gen.int)(x => roundTrip(Counter(x)))
      },
      test("encode/decode Double wrapper") {
        check(Gen.double)(x => roundTrip(Percentage(x)))
      },
      test("encode/decode Boolean wrapper") {
        check(Gen.boolean)(x => roundTrip(Flag(x)))
      },
      test("encode/decode Char wrapper") {
        check(Gen.char)(x => roundTrip(Initial(x)))
      },
      test("encode/decode Byte wrapper") {
        check(Gen.byte)(x => roundTrip(Flags(x)))
      },
      test("encode/decode Short wrapper") {
        check(Gen.short)(x => roundTrip(ShortId(x)))
      },
      test("encode/decode Float wrapper") {
        check(Gen.float)(x => roundTrip(Score(x)))
      }
    ),
    suite("wrapper in record")(
      test("encode/decode record with wrapper field") {
        roundTrip(UserWithWrapper(UserId(12345L), "Alice"))
      },
      test("encode/decode record with multiple wrapper fields") {
        roundTrip(NestedWrapper(UserId(999L), Email("test@example.com")))
      }
    ),
    suite("wrapper in collections")(
      test("encode/decode list of wrappers") {
        roundTrip(WrapperInList(List(UserId(1L), UserId(2L), UserId(3L))))
      },
      test("encode/decode empty list of wrappers") {
        roundTrip(WrapperInList(List.empty))
      },
      test("encode/decode option of wrapper - Some") {
        roundTrip(WrapperInOption(Some(UserId(42L))))
      },
      test("encode/decode option of wrapper - None") {
        roundTrip(WrapperInOption(None))
      }
    ),
    suite("wrapper edge cases")(
      test("encode/decode wrapper with max Long value") {
        roundTrip(UserId(Long.MaxValue))
      },
      test("encode/decode wrapper with min Long value") {
        roundTrip(UserId(Long.MinValue))
      }
    ),
    suite("field type headers")(
      test("wrapper field carries wrapped type and an older reader skips it") {
        val codec    = Schema[EventV2].derive(ThriftFormat)
        val bytes    = codec.encode(EventV2("billing", UserId(Long.MaxValue)))
        val protocol = new org.apache.thrift.protocol.TBinaryProtocol(
          new org.apache.thrift.transport.TMemoryInputTransport(bytes)
        )
        val first = protocol.readFieldBegin()
        protocol.readString()
        protocol.readFieldEnd()
        val second       = protocol.readFieldBegin()
        val skipProtocol = new org.apache.thrift.protocol.TBinaryProtocol(
          new org.apache.thrift.transport.TMemoryInputTransport(bytes)
        )
        assertTrue(
          first.`type` == org.apache.thrift.protocol.TType.STRING,
          second.`type` == org.apache.thrift.protocol.TType.I64,
          second.id == 2.toShort,
          scala.util
            .Try(
              org.apache.thrift.protocol.TProtocolUtil.skip(skipProtocol, org.apache.thrift.protocol.TType.STRUCT)
            )
            .isSuccess,
          Schema[EventV1].derive(ThriftFormat).decode(bytes) == Right(EventV1("billing"))
        )
      },
      test("list of wrappers declares the wrapped element type") {
        val bytes = Schema[List[UserId]].derive(ThriftFormat).encode(List(UserId(1L)))
        assertTrue(bytes(0) == org.apache.thrift.protocol.TType.I64)
      },
      test("Unit field is an empty struct and an older reader skips it") {
        val codec    = Schema[PingV2].derive(ThriftFormat)
        val bytes    = codec.encode(PingV2("api-1", ()))
        val protocol = new org.apache.thrift.protocol.TBinaryProtocol(
          new org.apache.thrift.transport.TMemoryInputTransport(bytes)
        )
        val first = protocol.readFieldBegin()
        protocol.readString()
        protocol.readFieldEnd()
        val second       = protocol.readFieldBegin()
        val skipProtocol = new org.apache.thrift.protocol.TBinaryProtocol(
          new org.apache.thrift.transport.TMemoryInputTransport(bytes)
        )
        assertTrue(
          first.`type` == org.apache.thrift.protocol.TType.STRING,
          second.`type` == org.apache.thrift.protocol.TType.STRUCT,
          second.id == 2.toShort,
          scala.util
            .Try(
              org.apache.thrift.protocol.TProtocolUtil.skip(skipProtocol, org.apache.thrift.protocol.TType.STRUCT)
            )
            .isSuccess,
          Schema[PingV1].derive(ThriftFormat).decode(bytes) == Right(PingV1("api-1")),
          Schema[PingV2].derive(ThriftFormat).decode(bytes) == Right(PingV2("api-1", ())),
          Schema[PingV2].derive(ThriftFormat).decode(Schema[PingV1].derive(ThriftFormat).encode(PingV1("api-1"))) ==
            Right(PingV2("api-1", ()))
        )
      },
      test("decodes Unit written by older versions with a VOID header") {
        val transport = new org.apache.thrift.transport.TMemoryBuffer(64)
        val protocol  = new org.apache.thrift.protocol.TBinaryProtocol(transport)
        protocol.writeFieldBegin(
          new org.apache.thrift.protocol.TField("host", org.apache.thrift.protocol.TType.STRING, 1)
        )
        protocol.writeString("api-1")
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new org.apache.thrift.protocol.TField("ack", org.apache.thrift.protocol.TType.VOID, 2))
        protocol.writeFieldEnd()
        protocol.writeFieldStop()
        val bytes = transport.getArray().take(transport.length())
        assertTrue(
          Schema[PingV2].derive(ThriftFormat).decode(bytes) == Right(PingV2("api-1", ())),
          Schema[PingV1].derive(ThriftFormat).decode(bytes) == Right(PingV1("api-1"))
        )
      },
      test("wrapper map key and value headers carry the wrapped type") {
        val bytes    = Schema[Map[UserId, UserId]].derive(ThriftFormat).encode(Map(UserId(1L) -> UserId(2L)))
        val protocol = new org.apache.thrift.protocol.TBinaryProtocol(
          new org.apache.thrift.transport.TMemoryInputTransport(bytes)
        )
        val header = protocol.readMapBegin()
        assertTrue(
          header.keyType == org.apache.thrift.protocol.TType.I64,
          header.valueType == org.apache.thrift.protocol.TType.I64,
          header.size == 1
        )
      },
      test("variant case wrapper field carries the wrapped type") {
        val bytes    = Schema[WrappedVariant].derive(ThriftFormat).encode(WrappedVariant.Active(UserId(1L)))
        val protocol = new org.apache.thrift.protocol.TBinaryProtocol(
          new org.apache.thrift.transport.TMemoryInputTransport(bytes)
        )
        val caseField  = protocol.readFieldBegin()
        val innerField = protocol.readFieldBegin()
        assertTrue(
          caseField.`type` == org.apache.thrift.protocol.TType.STRUCT,
          caseField.id == 1.toShort,
          innerField.`type` == org.apache.thrift.protocol.TType.I64,
          innerField.id == 1.toShort
        )
      }
    )
  )
}
