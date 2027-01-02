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

package zio.blocks.schema.avro

import org.apache.avro.{Schema => AvroSchema}
import org.apache.avro.Schema.Parser
import org.apache.avro.generic.GenericDatumReader
import org.apache.avro.io.{BinaryDecoder, BinaryEncoder, DecoderFactory}
import zio.blocks.schema._
import zio.blocks.typeid.TypeId
import zio.test._

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

/**
 * Cross-SDK Avro binary decoding conformance and hardening vectors, following
 * Apache Avro's shared `share/test/data/binary-rejections.json` suite
 * (AVRO-4304), `TestBinaryDecoder`, `TestGenericDatumReader` (negative and
 * Long.MinValue blocks), fastavro's `test_binary_decoder.py` /
 * `test_schemaless.py` and apache-avro's `recursion_depth_deser.rs`.
 */
object AvroSecurityConformanceSpec extends SchemaBaseSpec {

  sealed trait Choice

  object Choice {
    case object A extends Choice
    case object B extends Choice

    implicit val schema: Schema[Choice] = Schema.derived
  }

  final case class Recursive(i: Int, ln: List[Recursive])

  object Recursive {
    implicit val schema: Schema[Recursive] = Schema.derived
  }

  final case class Empty()

  object Empty {
    implicit val schema: Schema[Empty] = Schema.derived
  }

  private def fromHex(hex: String): Array[Byte] = {
    val clean = hex.replaceAll("\\s", "")
    clean.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
  }

  /**
   * Writes block counts and terminators, with no element bytes between them.
   */
  private def blockCounts(counts: Long*): Array[Byte] =
    counts.toArray.flatMap(Schema[Long].derive(AvroFormat).encode(_))

  private def rejectsOnAllPaths[A](codec: AvroCodec[A], bytes: Array[Byte]): Boolean =
    codec.decode(bytes).isLeft &&
      codec.decode(ByteBuffer.wrap(bytes)).isLeft &&
      codec.decode(new ByteArrayInputStream(bytes)).isLeft

  private def apacheRead(schemaJson: String, bytes: Array[Byte]): Any =
    new GenericDatumReader[Any](new Parser().parse(schemaJson))
      .read(null, DecoderFactory.get().binaryDecoder(bytes, null))

  private def deepRecursiveBytes(depth: Int): Array[Byte] = {
    val bytes = new Array[Byte](3 * depth - 1)
    var i     = 0
    while (i < depth - 1) {
      bytes(i * 2) = 0
      bytes(i * 2 + 1) = 2 // one element block
      i += 1
    }
    val leaf = 2 * (depth - 1)
    bytes(leaf) = 0     // i = 0
    bytes(leaf + 1) = 0 // empty list terminator
    bytes
  }

  def spec: Spec[TestEnvironment, Any] = suite("AvroSecurityConformanceSpec")(
    suite("shared AVRO-4304 must-reject binary vectors")(
      test("rejects overlong int and long varints") {
        assertTrue(
          rejectsOnAllPaths(Schema[Long].derive(AvroFormat), fromHex("80808080808080808080")),
          rejectsOnAllPaths(Schema[Int].derive(AvroFormat), fromHex("8080808080"))
        )
      },
      test("rejects negative string and bytes lengths") {
        assertTrue(
          rejectsOnAllPaths(Schema[String].derive(AvroFormat), fromHex("01")),
          rejectsOnAllPaths(Schema[BigInt].derive(AvroFormat), fromHex("01"))
        )
      },
      test("rejects negative and out-of-range union and enum indexes") {
        val option = Schema[Option[Int]].derive(AvroFormat)
        val choice = Schema[Choice].derive(AvroFormat)
        assertTrue(
          rejectsOnAllPaths(option, fromHex("01")),
          rejectsOnAllPaths(option, fromHex("0a")),
          rejectsOnAllPaths(choice, fromHex("01")),
          rejectsOnAllPaths(choice, fromHex("0a"))
        )
      },
      test("rejects array block count Long.MinValue") {
        assertTrue(
          rejectsOnAllPaths(Schema[List[Int]].derive(AvroFormat), fromHex("ffffffffffffffffff0102"))
        )
      }
    ),
    suite("Avro collection blocks")(
      test("decodes negative-count array blocks written by canonical Avro encoders") {
        val codec        = Schema[List[Int]].derive(AvroFormat)
        val singleBlock  = fromHex("050602040600")   // count -3, byte size 3, items 1,2,3, end
        val multiple     = fromHex("04020401020600") // block 1, block 2, block -1, end
        val schemaJson   = "{\"type\":\"array\",\"items\":\"int\"}"
        val apacheSingle = apacheRead(schemaJson, singleBlock).asInstanceOf[java.util.List[Any]]
        val apacheMulti  = apacheRead(schemaJson, multiple).asInstanceOf[java.util.List[Any]]
        assertTrue(
          codec.decode(singleBlock) == Right(List(1, 2, 3)),
          codec.decode(multiple) == Right(List(1, 2, 3)),
          apacheSingle.toArray.toSeq == Seq(1, 2, 3),
          apacheMulti.toArray.toSeq == Seq(1, 2, 3)
        )
      },
      test("decodes negative-count map blocks written by canonical Avro encoders") {
        val codec         = Schema[Map[String, Int]].derive(AvroFormat)
        val bytes         = fromHex("010602610200") // count -1, byte size 3, "a" -> 1, end
        val schemaJson    = "{\"type\":\"map\",\"values\":\"int\"}"
        val apacheReadMap = apacheRead(schemaJson, bytes).asInstanceOf[java.util.Map[AnyRef, AnyRef]]
        val entry         = apacheReadMap.entrySet().iterator().next()
        assertTrue(
          codec.decode(bytes) == Right(Map("a" -> 1)),
          apacheReadMap.size() == 1,
          entry.getKey.toString == "a",
          entry.getValue.toString == "1"
        )
      },
      test("rejects a negative block byte size") {
        val codec = Schema[List[Int]].derive(AvroFormat)
        // count -1 (01), block byte size -1 (01), end
        val result = codec.decode(fromHex("010100"))
        assertTrue(result.isLeft && result.left.toOption.exists(_.getMessage.contains("block byte size")))
      }
    ),
    suite("zero-byte collection elements")(
      test("rejects a few bytes declaring millions of zero-byte elements") {
        // zig-zag long 2000000, then the end of the array or map
        val bytes = fromHex("8092f40100")
        assertTrue(
          rejectsOnAllPaths(Schema[List[Unit]].derive(AvroFormat), bytes),
          rejectsOnAllPaths(Schema[List[Empty]].derive(AvroFormat), bytes),
          rejectsOnAllPaths(Schema[Map[Unit, Unit]].derive(AvroFormat), bytes)
        )
      },
      test("reports the limit for collections and maps") {
        val bytes = blockCounts(AvroCodec.maxZeroSizeElements + 1L, 0L)
        assertTrue(
          Schema[List[Unit]].derive(AvroFormat).decode(bytes).left.map(_.getMessage) ==
            Left("Expected zero-byte collection elements not greater than 1048576, got 1048577 at: ."),
          Schema[Map[Empty, Unit]].derive(AvroFormat).decode(bytes).left.map(_.getMessage) ==
            Left("Expected zero-byte map elements not greater than 1048576, got 1048577 at: .")
        )
      },
      test("counts elements across blocks and nested collections") {
        val max    = AvroCodec.maxZeroSizeElements.toLong
        val flat   = Schema[List[Unit]].derive(AvroFormat)
        val nested = Schema[List[List[Unit]]].derive(AvroFormat)
        assertTrue(
          rejectsOnAllPaths(flat, blockCounts(1L, max, 0L)),
          // two inner lists: one element, then `max` elements
          rejectsOnAllPaths(nested, blockCounts(2L, 1L, 0L, max, 0L, 0L))
        )
      },
      test("decodes zero-byte elements up to the limit, counting each value separately") {
        val list  = Schema[List[Unit]].derive(AvroFormat)
        val value = List.fill(AvroCodec.maxZeroSizeElements)(())
        val bytes = list.encode(value)
        val maps  = Schema[Map[Unit, Empty]].derive(AvroFormat)
        val map   = Map(() -> Empty())
        val empty = Schema[List[Empty]].derive(AvroFormat)
        val items = List.fill(1000)(Empty())
        assertTrue(
          list.decode(bytes) == Right(value),
          list.decode(ByteBuffer.wrap(bytes)) == Right(value),
          list.decode(new ByteArrayInputStream(bytes)) == Right(value),
          maps.decode(maps.encode(map)) == Right(map),
          empty.decode(empty.encode(items)) == Right(items)
        )
      },
      test("does not limit elements that take input") {
        val codec = Schema[List[String]].derive(AvroFormat)
        val value = List.fill(AvroCodec.maxZeroSizeElements + 1)("")
        assertTrue(codec.decode(codec.encode(value)) == Right(value))
      },
      test("limits elements of a custom primitive codec that writes nothing") {
        val codec = Schema[List[Int]]
          .deriving(AvroFormat.deriver)
          .instance(
            TypeId.int,
            new AvroCodec[Int] {
              val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.NULL)

              def decodeValue(decoder: BinaryDecoder): Int = 7

              def encodeValue(value: Int, encoder: BinaryEncoder): Unit = ()
            }
          )
          .derive
        assertTrue(
          codec.decode(codec.encode(List(7, 7))) == Right(List(7, 7)),
          rejectsOnAllPaths(codec, blockCounts(AvroCodec.maxZeroSizeElements + 1L, 0L))
        )
      },
      test("DynamicValue elements always take input") {
        val codec = Schema[DynamicValue].derive(AvroFormat)
        // Sequence, Record and Map, each declaring 2000000 entries and ending there
        assertTrue(
          rejectsOnAllPaths(codec, fromHex("068092f401")),
          rejectsOnAllPaths(codec, fromHex("028092f401")),
          rejectsOnAllPaths(codec, fromHex("088092f401"))
        )
      }
    ),
    suite("recursion bounds")(
      test("rejects deeply nested recursive records without overflowing the stack") {
        val codec                                                         = Schema[Recursive].derive(AvroFormat)
        val bytes                                                         = deepRecursiveBytes(100000)
        val result                                                        = codec.decode(bytes)
        val bufferResult                                                  = codec.decode(ByteBuffer.wrap(bytes))
        val streamResult                                                  = codec.decode(new ByteArrayInputStream(bytes))
        def hasRecursionError(e: Either[SchemaError, Recursive]): Boolean =
          e.isLeft && e.left.toOption.exists(_.getMessage.contains("Maximum recursion depth exceeded"))
        assertTrue(hasRecursionError(result), hasRecursionError(bufferResult), hasRecursionError(streamResult))
      },
      test("accepts bounded recursion and rejects a fixed depth deterministically") {
        val codec                     = Schema[Recursive].derive(AvroFormat)
        def nested(n: Int): Recursive = {
          var value = Recursive(0, Nil)
          var i     = 0
          while (i < n) {
            value = Recursive(0, List(value))
            i += 1
          }
          value
        }
        val shallow = nested(10)
        val deeper  = nested(AvroCodec.maxNestingDepth)
        assertTrue(
          codec.decode(codec.encode(shallow)) == Right(shallow),
          codec.decode(codec.encode(deeper)).isLeft &&
            codec
              .decode(codec.encode(deeper))
              .left
              .toOption
              .exists(_.getMessage.contains("Maximum recursion depth exceeded"))
        )
      }
    )
  )
}
