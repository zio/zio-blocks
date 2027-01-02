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

import org.apache.thrift.TConfiguration
import org.apache.thrift.protocol._
import org.apache.thrift.transport.{TMemoryBuffer, TMemoryTransport}
import zio.blocks.chunk.Chunk
import zio.blocks.schema._
import zio.test._

import scala.collection.mutable.ArrayBuffer

/**
 * Malformed-input, resource-bound, recursion and wire-compatibility coverage,
 * following Apache Thrift's Go (`max_container_size_test.go`,
 * `recursion_depth_test.go`), Python (`test_recursion_depth.py`,
 * `test_protocol_string_length_limit.py`) and Rust fuzz suites, plus
 * libthrift's `TBinaryProtocol`/`TProtocol` limits.
 */
object ThriftSecuritySpec extends SchemaBaseSpec {

  final case class SimpleRecord(id: Int, name: String)

  object SimpleRecord {
    implicit val schema: Schema[SimpleRecord] = Schema.derived
  }

  final case class RecursiveNode(value: Int, next: Option[RecursiveNode])

  object RecursiveNode {
    implicit val schema: Schema[RecursiveNode] = Schema.derived
  }

  final case class RecursiveList(children: List[RecursiveList])

  object RecursiveList {
    implicit val schema: Schema[RecursiveList] = Schema.derived
  }

  private def failsWith[A](result: Either[SchemaError, A], expected: String): Boolean =
    result.isLeft && result.left.toOption.exists(_.getMessage.contains(expected))

  private def nestedUnknownStructs(levels: Int): Array[Byte] = {
    val bytes = ArrayBuffer.empty[Byte]
    bytes += 12.toByte // TType.STRUCT
    bytes += 0.toByte
    bytes += 99.toByte
    var i = 1
    while (i < levels) {
      bytes += 12.toByte
      bytes += 0.toByte
      bytes += 99.toByte
      i += 1
    }
    // STOP bytes closing every nested struct and the root field scan.
    var j = 0
    while (j <= levels) {
      bytes += 0.toByte
      j += 1
    }
    bytes.toArray
  }

  private def decodeWithHighLimit[A](codec: ThriftCodec[A], bytes: Array[Byte]): A = {
    val highLimit = new TConfiguration(
      TConfiguration.DEFAULT_MAX_MESSAGE_SIZE,
      TConfiguration.DEFAULT_MAX_FRAME_SIZE,
      1024
    )
    codec.decodeValue(new TBinaryProtocol(new TMemoryTransport(highLimit, bytes)))
  }

  def spec: Spec[TestEnvironment, Any] = suite("ThriftSecuritySpec")(
    suite("malformed container headers")(
      test("rejects huge and negative list counts without allocating them") {
        val codec = Schema[List[Int]].derive(ThriftFormat)
        val huge  = Array[Byte](8, 0x7f, -1, -1, -1)
        val neg   = Array[Byte](8, -1, -1, -1, -1)
        assertTrue(
          failsWith(codec.decode(huge), "Thrift protocol error"),
          failsWith(codec.decode(neg), "Thrift protocol error")
        )
      },
      test("rejects huge and negative map counts without allocating them") {
        val codec = Schema[Map[String, Int]].derive(ThriftFormat)
        val huge  = Array[Byte](11, 8, 0x7f, -1, -1, -1)
        val neg   = Array[Byte](11, 8, -1, -1, -1, -1)
        assertTrue(
          failsWith(codec.decode(huge), "Thrift protocol error"),
          failsWith(codec.decode(neg), "Thrift protocol error")
        )
      },
      test("rejects strings and binaries with truncated payloads") {
        val string      = Schema[String].derive(ThriftFormat)
        val bigInt      = Schema[BigInt].derive(ThriftFormat)
        val truncString = Array[Byte](0, 0, 0, 5, 'a', 'b')
        val truncBinary = Array[Byte](0, 0, 0, 5, 1, 2)
        assertTrue(
          failsWith(string.decode(truncString), "Thrift protocol error"),
          failsWith(bigInt.decode(truncBinary), "Thrift protocol error")
        )
      }
    ),
    suite("recursion limits")(
      test("round-trips bounded recursive records, encodes deeper ones and rejects decoding them") {
        val codec   = Schema[RecursiveNode].derive(ThriftFormat)
        val shallow = RecursiveNode(1, Some(RecursiveNode(2, Some(RecursiveNode(3, None)))))
        var deep    = RecursiveNode(0, None)
        var i       = 0
        while (i < 100) {
          deep = RecursiveNode(i, Some(deep))
          i += 1
        }
        val deepBytes = codec.encode(deep)
        assertTrue(
          codec.decode(codec.encode(shallow)) == Right(shallow),
          decodeWithHighLimit(codec, deepBytes) == deep,
          failsWith(codec.decode(deepBytes), "Recursion depth")
        )
      },
      test("rejects deeply nested unknown fields skipped during decoding") {
        val codec = SimpleRecord.schema.derive(ThriftFormat)
        val bytes = nestedUnknownStructs(70)
        assertTrue(failsWith(codec.decode(bytes), "Thrift protocol error"))
      },
      test("encodes records nested through lists beyond the decode limit") {
        val codec = Schema[RecursiveList].derive(ThriftFormat)
        var deep  = RecursiveList(Nil)
        var i     = 0
        while (i < 70) {
          deep = RecursiveList(List(deep))
          i += 1
        }
        val bytes = codec.encode(deep)
        assertTrue(
          decodeWithHighLimit(codec, bytes) == deep,
          failsWith(codec.decode(bytes), "Recursion depth")
        )
      },
      test("encodes a deep DynamicValue beyond the decode limit") {
        val codec              = Schema[DynamicValue].derive(ThriftFormat)
        var deep: DynamicValue = DynamicValue.Null
        val leaf: DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Int(1))
        var i                  = 0
        while (i < 100) {
          deep = i % 4 match {
            case 0 => new DynamicValue.Sequence(Chunk(deep))
            case 1 => new DynamicValue.Record(Chunk(("a", deep)))
            case 2 => new DynamicValue.Variant("A", deep)
            case _ => new DynamicValue.Map(Chunk((leaf, deep)))
          }
          i += 1
        }
        val bytes = codec.encode(deep)
        assertTrue(
          decodeWithHighLimit(codec, bytes) == deep,
          failsWith(codec.decode(bytes), "Recursion depth")
        )
      }
    ),
    suite("wire compatibility")(
      test("record bytes match a manual TBinaryProtocol encoding") {
        val codec  = SimpleRecord.schema.derive(ThriftFormat)
        val value  = SimpleRecord(42, "hi")
        val buffer = new TMemoryBuffer(64)
        val proto  = new TBinaryProtocol(buffer)
        proto.writeFieldBegin(new TField("id", TType.I32, 1))
        proto.writeI32(42)
        proto.writeFieldEnd()
        proto.writeFieldBegin(new TField("name", TType.STRING, 2))
        proto.writeString("hi")
        proto.writeFieldEnd()
        proto.writeFieldStop()
        proto.writeStructEnd()
        val expected = buffer.getArray.take(buffer.length())
        assertTrue(
          java.util.Arrays.equals(codec.encode(value), expected),
          codec.decode(expected) == Right(value)
        )
      }
    )
  )
}
