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

package zio.blocks.telemetry.otel

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * The body encoding an OTLP/HTTP exporter may apply before sending. A
 * compressed request sets `Content-Encoding` to the coding's value and sends
 * the result of `compress`; the collector decodes the body before reading the
 * OTLP payload.
 *
 * {{{
 * import zio.blocks.telemetry.otel._
 *
 * val body      = Compression.Gzip.compress("{\"resourceMetrics\":[]}".getBytes("UTF-8"))
 * val encoding  = Compression.Gzip.contentEncoding // Some(gzip)
 * val unchanged = Compression.None.compress("abc".getBytes("UTF-8"))
 * }}}
 */
sealed trait Compression {

  /** The `Content-Encoding` value to send, or `None` for an identity body. */
  def contentEncoding: Option[String]

  /**
   * Returns `bytes`, encoded for this compression, as a new array when
   * compression is applied. `Compression.None` returns `bytes` unchanged.
   */
  def compress(bytes: Array[Byte]): Array[Byte]
}

/** The supported OTLP/HTTP body encodings. */
object Compression {

  /**
   * No compression: the body is sent as UTF-8 OTLP JSON with no encoding
   * header.
   */
  case object None extends Compression {
    def contentEncoding: Option[String] = scala.None

    def compress(bytes: Array[Byte]): Array[Byte] = bytes
  }

  /**
   * Gzip compression, with `Content-Encoding: gzip`. Uses the JDK's
   * `java.util.zip` implementation, so it adds no dependency.
   */
  case object Gzip extends Compression {
    def contentEncoding: Option[String] = Some("gzip")

    def compress(bytes: Array[Byte]): Array[Byte] = {
      val out = new ByteArrayOutputStream(math.max(32, bytes.length / 2))
      val gz  = new GZIPOutputStream(out)
      try gz.write(bytes)
      finally gz.close()
      out.toByteArray
    }
  }
}
