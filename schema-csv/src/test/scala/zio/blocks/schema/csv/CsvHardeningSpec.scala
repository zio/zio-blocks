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

import zio.blocks.schema.SchemaBaseSpec
import zio.test._

/**
 * RFC 4180 and CSV hardening coverage compared with Commons CSV, rust-csv and
 * csv-parse.
 */
object CsvHardeningSpec extends SchemaBaseSpec {

  def spec = suite("CsvHardeningSpec")(
    suite("UTF-8 BOM handling")(
      test("readAll skips a leading BOM on the header") {
        val input  = "\uFEFFname,age\r\nAlice,30\r\n"
        val result = CsvReader.readAll(input, CsvConfig.default)
        assertTrue(result == Right((Vector("name", "age"), Vector(Vector("Alice", "30")))))
      },
      test("readHeader skips a leading BOM") {
        val result = CsvReader.readHeader("\uFEFFname,age\r\nAlice,30\r\n", CsvConfig.default)
        assertTrue(result == Right((Vector("name", "age"), 11)))
      },
      test("readAll with hasHeader=false skips a leading BOM in the first data row") {
        val input  = "\uFEFFa,b\r\nc,d\r\n"
        val config = CsvConfig(hasHeader = false)
        val result = CsvReader.readAll(input, config)
        assertTrue(result == Right((Vector.empty, Vector(Vector("a", "b"), Vector("c", "d")))))
      },
      test("BOM-only input yields no rows") {
        val result = CsvReader.readAll("\uFEFF", CsvConfig.default)
        assertTrue(result == Right((Vector.empty, Vector.empty)))
      },
      test("a BOM inside a field is preserved") {
        val result = CsvReader.readAll("a,\uFEFFb\r\n", CsvConfig(hasHeader = false))
        assertTrue(result == Right((Vector.empty, Vector(Vector("a", "\uFEFFb")))))
      }
    ),
    suite("record size bounds")(
      test("accepts a record at the fixed limit") {
        val result = CsvReader.readRowWithLimit("1234567890\r\n", 0, CsvConfig.default, 10)
        assertTrue(result == Right((Vector("1234567890"), 12)))
      },
      test("rejects a field beyond the fixed record limit") {
        val result = CsvReader.readRowWithLimit("abcdefghijk\r\n", 0, CsvConfig.default, 10)
        assertTrue(result.isLeft) &&
        assertTrue(result.left.exists {
          case e: CsvError.ParseError => e.message == "Record length exceeds maximum 10"
          case _                      => false
        })
      },
      test("counts quotes and delimiters in the record size") {
        val result = CsvReader.readRowWithLimit("\"abc\",d\r\n", 0, CsvConfig.default, 6)
        assertTrue(result.isLeft)
      },
      test("the public reader uses the fixed record-size policy") {
        val input = "a,b\r\n123456789,cd\r\ne,f\r\n"
        val fixed = CsvReader.readRowWithLimit(input, 0, CsvConfig.default, CsvReader.MaxRecordSize)
        val pub   = CsvReader.readRow(input, 0, CsvConfig.default)
        assertTrue(CsvReader.MaxRecordSize == 10000000) &&
        assertTrue(fixed == pub)
      },
      test("internal limit helper treats a non-positive limit as unlimited") {
        val field  = "x" * 5000
        val result = CsvReader.readRowWithLimit(field + "\r\n", 0, CsvConfig.default, 0)
        assertTrue(result == Right((Vector(field), field.length + 2)))
      },
      test("large quoted field with multiline content fails cleanly beyond the bound") {
        val input  = "\"" + ("x" * 100) + "\nstill inside\"\r\n"
        val result = CsvReader.readRowWithLimit(input, 0, CsvConfig.default, 32)
        assertTrue(result.isLeft && result.left.exists(_.isInstanceOf[CsvError.ParseError]))
      }
    ),
    suite("RFC 4180 edge cases")(
      test("quote inside an unquoted field is literal text") {
        val result = CsvReader.readRow("a\"b,c\r\n", 0, CsvConfig.default)
        assertTrue(result == Right((Vector("a\"b", "c"), 7)))
      },
      test("trailing delimiter yields an empty final field") {
        val result = CsvReader.readRow("a,b,\r\n", 0, CsvConfig.default)
        assertTrue(result == Right((Vector("a", "b", ""), 6)))
      },
      test("rejects unclosed quote spanning lines") {
        val result = CsvReader.readRow("\"a\nb,c\r\n", 0, CsvConfig.default)
        assertTrue(result.isLeft && result.left.exists {
          case e: CsvError.ParseError => e.message == "Unclosed quoted field"
          case _                      => false
        })
      },
      test("rejects text after a closing quote") {
        val result = CsvReader.readRow("\"a\"b,c\r\n", 0, CsvConfig.default)
        assertTrue(result.isLeft && result.left.exists {
          case e: CsvError.ParseError => e.message == "Unexpected character 'b' after closing quote"
          case _                      => false
        })
      },
      test("custom quote character round-trips doubled quotes") {
        val config = CsvConfig(quoteChar = '\'')
        val row    = IndexedSeq("it's", "a,b", "line\nbreak")
        val text   = CsvWriter.writeRow(row, config)
        val result = CsvReader.readRow(text, 0, config)
        assertTrue(text == "'it''s','a,b','line\nbreak'\r\n") &&
        assertTrue(result == Right((row, text.length)))
      },
      test("multiline CRLF inside a quoted field is preserved") {
        val result = CsvReader.readRow("\"a\r\nb\",c\r\n", 0, CsvConfig.default)
        assertTrue(result == Right((Vector("a\r\nb", "c"), 10)))
      },
      test("empty input and blank lines are handled deterministically") {
        val empty = CsvReader.readAll("", CsvConfig.default)
        val blank = CsvReader.readAll("\r\nx,y\r\n", CsvConfig.default)
        assertTrue(empty == Right((Vector.empty, Vector.empty))) &&
        assertTrue(blank == Right((Vector(""), Vector(Vector("x", "y")))))
      }
    ),
    suite("formula-like cells are preserved verbatim")(
      test("writer does not mutate formula-like cells and reader round-trips them") {
        val cells = IndexedSeq("=SUM(A1:A2)", "+1", "-1", "@cmd|' /C calc'!A0")
        val text  = CsvWriter.writeRow(cells, CsvConfig.default)
        val read  = CsvReader.readRow(text, 0, CsvConfig.default)
        assertTrue(text == "=SUM(A1:A2),+1,-1,@cmd|' /C calc'!A0\r\n") &&
        assertTrue(read == Right((cells, text.length)))
      },
      test("formula-like cell containing a comma is quoted for RFC 4180 safety") {
        val cells = IndexedSeq("=SUM(A1,B1)")
        val text  = CsvWriter.writeRow(cells, CsvConfig.default)
        val read  = CsvReader.readRow(text, 0, CsvConfig.default)
        assertTrue(text == "\"=SUM(A1,B1)\"\r\n") &&
        assertTrue(read == Right((cells, text.length)))
      }
    )
  )
}
