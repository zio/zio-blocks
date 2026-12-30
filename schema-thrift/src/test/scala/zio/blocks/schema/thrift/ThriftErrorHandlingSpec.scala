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
import org.apache.thrift.protocol._
import org.apache.thrift.transport.TMemoryBuffer

/**
 * Tests for error handling and edge cases in ThriftFormat.
 */
object ThriftErrorHandlingSpec extends SchemaBaseSpec {

  case class SimpleRecord(id: Int, name: String)

  object SimpleRecord {
    implicit val schema: Schema[SimpleRecord] = Schema.derived
  }

  case class RecordWithOption(value: Option[Int])

  object RecordWithOption {
    implicit val schema: Schema[RecordWithOption] = Schema.derived
  }

  case class RecordWithDefault(id: Int = 7, name: String = "fallback")

  object RecordWithDefault {
    implicit val schema: Schema[RecordWithDefault] = Schema.derived
  }

  sealed trait SimpleVariant

  object SimpleVariant {
    case class IntCase(value: Int)       extends SimpleVariant
    case class StringCase(value: String) extends SimpleVariant

    implicit val schema: Schema[SimpleVariant] = Schema.derived
  }

  case class DeepNested(
    level1: Level1
  )

  object DeepNested {
    implicit val schema: Schema[DeepNested] = Schema.derived
  }

  case class Level1(level2: Level2)

  object Level1 {
    implicit val schema: Schema[Level1] = Schema.derived
  }

  case class Level2(level3: Level3)

  object Level2 {
    implicit val schema: Schema[Level2] = Schema.derived
  }

  case class Level3(value: Int)

  object Level3 {
    implicit val schema: Schema[Level3] = Schema.derived
  }

  def roundTrip[A](value: A)(implicit schema: Schema[A]): TestResult = {
    val bytes = schema.encode(ThriftFormat)(value)
    assertTrue(schema.decode(ThriftFormat)(bytes) == Right(value))
  }

  def spec = suite("ThriftErrorHandlingSpec")(
    suite("truncated input handling")(
      test("decode with empty input returns error") {
        val result = Schema[SimpleRecord].decode(ThriftFormat)(Array.emptyByteArray)
        assertTrue(result.isLeft)
      },
      test("decode with only STOP field decodes Option as None and uses defaults") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)
        protocol.writeFieldStop()

        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[RecordWithOption].decode(ThriftFormat)(bytes)
        assertTrue(
          result == Right(RecordWithOption(None)),
          Schema[RecordWithDefault].decode(ThriftFormat)(bytes) == Right(RecordWithDefault())
        )
      },
      test("rejects a struct that omits a required field") {
        val result = Schema[SimpleRecord].decode(ThriftFormat)(Array[Byte](0))
        assertTrue(
          result.isLeft &&
            result.left.toOption.exists(_.getMessage.contains("Missing field: id")) &&
            result.left.toOption.exists(_.getMessage.contains(".id"))
        )
      },
      test("skips a field whose Thrift type does not match") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)
        protocol.writeFieldBegin(new TField("id", TType.I64, 1))
        protocol.writeI64(42L)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("name", TType.STRING, 2))
        protocol.writeString("mismatch")
        protocol.writeFieldEnd()
        protocol.writeFieldStop()
        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[SimpleRecord].decode(ThriftFormat)(bytes)
        assertTrue(
          result.isLeft && result.left.toOption.exists(_.getMessage.contains("Missing field: id"))
        )
      },
      test("rejects bytes after the first value") {
        val codec = Schema[SimpleRecord].derive(ThriftFormat)
        val bytes = codec.encode(SimpleRecord(1, "x"))
        val extra = bytes ++ Array[Byte](1, 2)
        assertTrue(
          codec.decode(extra).isLeft &&
            codec.decode(extra).left.toOption.exists(_.getMessage.contains("Trailing bytes after the Thrift value")),
          codec.decode(ByteBuffer.wrap(extra)).isLeft
        )
      },
      test("rejects a variant field with the wrong Thrift type") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)
        protocol.writeFieldBegin(new TField("", TType.I64, 1))
        protocol.writeI64(42L)
        protocol.writeFieldStop()
        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[SimpleVariant].decode(ThriftFormat)(bytes)
        assertTrue(
          result.isLeft && result.left.toOption.exists(_.getMessage.contains("Expected Thrift type"))
        )
      }
    ),
    suite("skip unknown field types")(
      test("skip unknown BOOL field") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)

        protocol.writeStructBegin(new TStruct("Simple"))
        protocol.writeFieldBegin(new TField("id", TType.I32, 1))
        protocol.writeI32(42)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("name", TType.STRING, 2))
        protocol.writeString("test")
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("unknown", TType.BOOL, 99))
        protocol.writeBool(true)
        protocol.writeFieldEnd()
        protocol.writeFieldStop()
        protocol.writeStructEnd()

        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[SimpleRecord].decode(ThriftFormat)(bytes)

        assertTrue(result == Right(SimpleRecord(42, "test")))
      },
      test("skip unknown I16 field") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)

        protocol.writeStructBegin(new TStruct("Simple"))
        protocol.writeFieldBegin(new TField("id", TType.I32, 1))
        protocol.writeI32(100)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("unknown", TType.I16, 50))
        protocol.writeI16(12345)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("name", TType.STRING, 2))
        protocol.writeString("hello")
        protocol.writeFieldEnd()
        protocol.writeFieldStop()
        protocol.writeStructEnd()

        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[SimpleRecord].decode(ThriftFormat)(bytes)

        assertTrue(result == Right(SimpleRecord(100, "hello")))
      },
      test("skip unknown I64 field") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)

        protocol.writeStructBegin(new TStruct("Simple"))
        protocol.writeFieldBegin(new TField("id", TType.I32, 1))
        protocol.writeI32(200)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("unknown", TType.I64, 77))
        protocol.writeI64(Long.MaxValue)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("name", TType.STRING, 2))
        protocol.writeString("world")
        protocol.writeFieldEnd()
        protocol.writeFieldStop()
        protocol.writeStructEnd()

        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[SimpleRecord].decode(ThriftFormat)(bytes)

        assertTrue(result == Right(SimpleRecord(200, "world")))
      },
      test("skip unknown DOUBLE field") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)

        protocol.writeStructBegin(new TStruct("Simple"))
        protocol.writeFieldBegin(new TField("id", TType.I32, 1))
        protocol.writeI32(300)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("unknown", TType.DOUBLE, 88))
        protocol.writeDouble(3.14159)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("name", TType.STRING, 2))
        protocol.writeString("pi")
        protocol.writeFieldEnd()
        protocol.writeFieldStop()
        protocol.writeStructEnd()

        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[SimpleRecord].decode(ThriftFormat)(bytes)

        assertTrue(result == Right(SimpleRecord(300, "pi")))
      },
      test("skip unknown BYTE field") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)

        protocol.writeStructBegin(new TStruct("Simple"))
        protocol.writeFieldBegin(new TField("unknown", TType.BYTE, 66))
        protocol.writeByte(127)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("id", TType.I32, 1))
        protocol.writeI32(400)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("name", TType.STRING, 2))
        protocol.writeString("byte-skip")
        protocol.writeFieldEnd()
        protocol.writeFieldStop()
        protocol.writeStructEnd()

        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[SimpleRecord].decode(ThriftFormat)(bytes)

        assertTrue(result == Right(SimpleRecord(400, "byte-skip")))
      }
    ),
    suite("skip complex unknown fields")(
      test("skip unknown set field") {
        val transport = new TMemoryBuffer(1024)
        val protocol  = new TBinaryProtocol(transport)

        protocol.writeStructBegin(new TStruct("Simple"))
        protocol.writeFieldBegin(new TField("id", TType.I32, 1))
        protocol.writeI32(500)
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("unknownSet", TType.SET, 33))
        protocol.writeSetBegin(new TSet(TType.STRING, 2))
        protocol.writeString("item1")
        protocol.writeString("item2")
        protocol.writeSetEnd()
        protocol.writeFieldEnd()
        protocol.writeFieldBegin(new TField("name", TType.STRING, 2))
        protocol.writeString("set-skip")
        protocol.writeFieldEnd()
        protocol.writeFieldStop()
        protocol.writeStructEnd()

        val bytes  = transport.getArray().take(transport.length())
        val result = Schema[SimpleRecord].decode(ThriftFormat)(bytes)

        assertTrue(result == Right(SimpleRecord(500, "set-skip")))
      }
    ),
    suite("deeply nested structures")(
      test("encode/decode deeply nested record") {
        val deep = DeepNested(Level1(Level2(Level3(42))))
        roundTrip(deep)
      }
    ),
    suite("byte arrays")(
      test("encode/decode SimpleRecord") {
        val value  = SimpleRecord(111, "heap")
        val bytes  = Schema[SimpleRecord].encode(ThriftFormat)(value)
        val result = Schema[SimpleRecord].decode(ThriftFormat)(bytes)
        assertTrue(result == Right(value))
      },
      test("decode a slice of the input array") {
        val value  = SimpleRecord(222, "direct")
        val codec  = Schema[SimpleRecord].derive(ThriftFormat)
        val bytes  = codec.encode(value)
        val padded = new Array[Byte](bytes.length + 8)
        System.arraycopy(bytes, 0, padded, 4, bytes.length)
        val result = codec.decode(padded, 4, 4 + bytes.length)
        assertTrue(result == Right(value))
      }
    )
  )
}
