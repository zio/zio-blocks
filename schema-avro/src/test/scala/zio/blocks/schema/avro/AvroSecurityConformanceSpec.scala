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

import org.apache.avro.Schema.Parser
import org.apache.avro.generic.GenericDatumReader
import org.apache.avro.io.DecoderFactory
import zio.blocks.schema._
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

  private def fromHex(hex: String): Array[Byte] = {
    val clean = hex.replaceAll("\\s", "")
    clean.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
  }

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
