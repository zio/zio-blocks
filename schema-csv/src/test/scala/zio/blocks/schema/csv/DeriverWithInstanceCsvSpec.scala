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

package zio.blocks.schema.csv

import zio.blocks.schema._
import zio.blocks.typeid.TypeId
import zio.test._

import java.nio.charset.StandardCharsets.UTF_8
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import scala.util.control.NonFatal

object DeriverWithInstanceCsvSpec extends SchemaBaseSpec {

  private val basicIsoFmt = DateTimeFormatter.BASIC_ISO_DATE

  private val yyyymmddLocalDateCodec: CsvCodec[LocalDate] = new CsvCodec[LocalDate] {
    val headerNames: IndexedSeq[String] = IndexedSeq("value")

    def encode(value: LocalDate): Array[Byte] = value.format(basicIsoFmt).getBytes(UTF_8)

    def decode(input: Array[Byte]): Either[SchemaError, LocalDate] = decode(input, 0, input.length)

    protected override def decodeSlice(input: Array[Byte], from: Int, to: Int): Either[SchemaError, LocalDate] = {
      val str = new String(input, from, to - from, UTF_8)
      try Right(LocalDate.parse(str, basicIsoFmt))
      catch { case NonFatal(e) => Left(SchemaError(e.getMessage)) }
    }
  }

  case class Meeting(title: String, date: LocalDate)
  object Meeting {
    implicit val schema: Schema[Meeting] = Schema.derived
  }

  private def csvRoundTrip(codec: CsvCodec[Meeting], value: Meeting): Either[SchemaError, Meeting] = {
    val bytes = codec.encode(value)
    codec.decode(bytes)
  }

  private def csvEncode(codec: CsvCodec[Meeting], value: Meeting): String =
    new String(codec.encode(value), UTF_8)

  def spec = suite("DeriverWithInstanceCsvSpec")(
    test("withInstance overrides LocalDate codec") {
      val deriver = CsvCodecDeriver.withInstance[LocalDate](yyyymmddLocalDateCodec)
      val codec   = Schema[Meeting].deriving(deriver).derive
      val meeting = Meeting("retro", LocalDate.of(2025, 8, 1))
      val csv     = csvEncode(codec, meeting)
      assertTrue(csv.contains("20250801"))
    },
    test("withModifier wraps CsvCodecDeriver and still roundtrips") {
      val deriver = CsvCodecDeriver.withModifier(
        TypeId.of[Meeting],
        "title",
        Modifier.alias("subject")
      )
      val codec   = Schema[Meeting].deriving(deriver).derive
      val meeting = Meeting("retro", LocalDate.of(2025, 8, 1))
      assertTrue(csvRoundTrip(codec, meeting) == Right(meeting))
    },
    test("chained overrides accumulate and still roundtrip") {
      val deriver = CsvCodecDeriver
        .withModifier(TypeId.of[Meeting], "title", Modifier.alias("subject"))
        .withModifier(TypeId.of[Meeting], "date", Modifier.alias("when"))
      val codec   = Schema[Meeting].deriving(deriver).derive
      val meeting = Meeting("standup", LocalDate.of(2025, 7, 4))
      assertTrue(csvRoundTrip(codec, meeting) == Right(meeting))
    },
    test("default CsvFormat derivation still works") {
      val codec   = Schema[Meeting].derive(CsvFormat)
      val meeting = Meeting("sync", LocalDate.of(2025, 5, 1))
      assertTrue(
        codec.headerNames == IndexedSeq("title", "date"),
        csvRoundTrip(codec, meeting) == Right(meeting)
      )
    }
  )
}
