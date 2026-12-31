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

package zio.blocks.schema.msgpack

import zio.blocks.schema._
import zio.test._

import java.lang.management.ManagementFactory
import java.nio.ByteBuffer

/**
 * Bounds what the decoder allocates, measured with the JVM's thread counter.
 */
object MessagePackAllocationSpec extends SchemaBaseSpec {
  private val dynamicCodec = Schema[DynamicValue].derive(MessagePackFormat)

  private val threads = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]

  private val Levels = 100
  private val Size   = 64 * 1024

  private def fromHex(hex: String): Array[Byte] = MessagePackTestUtils.fromHex(hex)

  private def array32(len: Int): Array[Byte] = ByteBuffer.allocate(5).put(0xdd.toByte).putInt(len).array()

  /**
   * A payload of `Size` bytes with `Levels` nested containers, each declaring
   * about as many elements as the rest of the payload could hold.
   */
  private def nested(header: Int => Array[Byte]): Array[Byte] = {
    val bytes  = new Array[Byte](Size)
    var offset = 0
    var level  = 0
    while (level < Levels) {
      val next = header(Size - offset - 64)
      System.arraycopy(next, 0, bytes, offset, next.length)
      offset += next.length
      level += 1
    }
    bytes
  }

  private def allocatedBytes(payload: Array[Byte]): (Either[SchemaError, DynamicValue], Long) = {
    dynamicCodec.decode(payload) // warm up, so that class loading is not measured
    val before = threads.getCurrentThreadAllocatedBytes
    val result = dynamicCodec.decode(payload)
    (result, threads.getCurrentThreadAllocatedBytes - before)
  }

  def spec: Spec[Any, Any] = suite("MessagePackAllocationSpec")(
    test("allocates in proportion to the input for nested DynamicValue containers") {
      val payloads = List(
        nested(left => fromHex("92a853657175656e6365") ++ array32(left)),
        nested(left => fromHex("92a65265636f7264") ++ array32(left / 2) ++ fromHex("92a166")),
        nested(left => fromHex("92a34d6170") ++ array32(left / 2) ++ fromHex("92"))
      )
      val results = payloads.map(allocatedBytes)
      assertTrue(
        results.forall(_._1.left.exists(_.getMessage.contains("Expected array header"))),
        results.map(_._2).forall(_ < 4L * 1024 * 1024)
      )
    }
  )
}
