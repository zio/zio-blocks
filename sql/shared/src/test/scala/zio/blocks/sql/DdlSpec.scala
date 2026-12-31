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

package zio.blocks.sql

import zio.test.*

object DdlSpec extends ZIOSpecDefault {
  def spec = suite("DdlSpec")(
    suite("createTable")(
      test("generates CREATE TABLE IF NOT EXISTS with quoted columns") {
        val columns = IndexedSeq(
          ColumnDef("id", "INTEGER", false),
          ColumnDef("name", "TEXT", false),
          ColumnDef("email", "TEXT", true)
        )
        val frag = Ddl.createTable("users", columns)
        assertTrue(
          frag.sql(SqlDialect.PostgreSQL) ==
            "CREATE TABLE IF NOT EXISTS \"users\" (\n  \"id\" INTEGER NOT NULL,\n  \"name\" TEXT NOT NULL,\n  \"email\" TEXT\n)"
        )
      },
      test("nullable columns omit NOT NULL") {
        val columns = IndexedSeq(ColumnDef("bio", "TEXT", true))
        assertTrue(
          Ddl.createTable("profiles", columns).sql(SqlDialect.PostgreSQL) ==
            "CREATE TABLE IF NOT EXISTS \"profiles\" (\n  \"bio\" TEXT\n)"
        )
      },
      test("non-nullable columns include NOT NULL") {
        val columns = IndexedSeq(ColumnDef("id", "INTEGER", false))
        assertTrue(
          Ddl.createTable("items", columns).sql(SqlDialect.PostgreSQL) ==
            "CREATE TABLE IF NOT EXISTS \"items\" (\n  \"id\" INTEGER NOT NULL\n)"
        )
      },
      test("multiple columns are comma-separated") {
        val columns = IndexedSeq(
          ColumnDef("a", "INTEGER", false),
          ColumnDef("b", "TEXT", false),
          ColumnDef("c", "REAL", true)
        )
        assertTrue(
          Ddl.createTable("t", columns).sql(SqlDialect.PostgreSQL) ==
            "CREATE TABLE IF NOT EXISTS \"t\" (\n  \"a\" INTEGER NOT NULL,\n  \"b\" TEXT NOT NULL,\n  \"c\" REAL\n)"
        )
      },
      test("quotes reserved-word and mixed-case table and column names") {
        val columns = IndexedSeq(
          ColumnDef("order", "INTEGER", false),
          ColumnDef("Group", "TEXT", true)
        )
        assertTrue(
          Ddl.createTable("select", columns).sql(SqlDialect.PostgreSQL) ==
            "CREATE TABLE IF NOT EXISTS \"select\" (\n  \"order\" INTEGER NOT NULL,\n  \"Group\" TEXT\n)"
        )
      },
      test("PostgreSQL type names in column definitions") {
        val columns = IndexedSeq(
          ColumnDef("active", "BOOLEAN", false),
          ColumnDef("data", "BYTEA", false),
          ColumnDef("id", "UUID", false)
        )
        assertTrue(
          Ddl.createTable("pg_table", columns).sql(SqlDialect.PostgreSQL) ==
            "CREATE TABLE IF NOT EXISTS \"pg_table\" (\n  \"active\" BOOLEAN NOT NULL,\n  \"data\" BYTEA NOT NULL,\n  \"id\" UUID NOT NULL\n)"
        )
      },
      test("SQLite type names in column definitions") {
        val columns = IndexedSeq(
          ColumnDef("active", "INTEGER", false),
          ColumnDef("data", "BLOB", false),
          ColumnDef("id", "TEXT", false)
        )
        assertTrue(
          Ddl.createTable("sqlite_table", columns).sql(SqlDialect.SQLite) ==
            "CREATE TABLE IF NOT EXISTS \"sqlite_table\" (\n  \"active\" INTEGER NOT NULL,\n  \"data\" BLOB NOT NULL,\n  \"id\" TEXT NOT NULL\n)"
        )
      },
      test("result is a parameterless Frag") {
        val columns = IndexedSeq(ColumnDef("x", "INTEGER", false))
        val frag    = Ddl.createTable("t", columns)
        assertTrue(frag.params.isEmpty)
      },
      test("rejects invalid table identifiers") {
        val columns = IndexedSeq(ColumnDef("id", "INTEGER", false))
        val error   = try {
          Ddl.createTable("users; DROP TABLE users", columns)
          throw new AssertionError("Expected IllegalArgumentException")
        } catch {
          case e: IllegalArgumentException => e
        }
        assertTrue(error.getMessage.contains("Invalid SQL table identifier"))
      },
      test("rejects invalid column identifiers") {
        val error = try {
          Ddl.createTable("users", IndexedSeq(ColumnDef("name desc", "TEXT", false)))
          throw new AssertionError("Expected IllegalArgumentException")
        } catch {
          case e: IllegalArgumentException => e
        }
        assertTrue(error.getMessage.contains("Invalid SQL column identifier"))
      },
      test("rejects identifiers with embedded quotes or SQL fragments") {
        val badTable  = scala.util.Try(Ddl.createTable("users\" --", IndexedSeq(ColumnDef("id", "INTEGER", false))))
        val badColumn =
          scala.util.Try(Ddl.createTable("users", IndexedSeq(ColumnDef("id\"; DROP TABLE users", "INTEGER", false))))
        assertTrue(
          badTable.isFailure,
          badTable.failed.get.isInstanceOf[IllegalArgumentException],
          badColumn.isFailure,
          badColumn.failed.get.isInstanceOf[IllegalArgumentException]
        )
      },
      test("accepts SQL type names with precision, spaces and array suffix") {
        val columns = IndexedSeq(
          ColumnDef("tags", "TEXT[]", false),
          ColumnDef("price", "NUMERIC(10, 2)", false),
          ColumnDef("name", "character varying(255)", false),
          ColumnDef("ts", "timestamp(6) with time zone", true),
          ColumnDef("loc", "geography(Point,4326)", true)
        )
        val sql = Ddl.createTable("types_table", columns).sql(SqlDialect.PostgreSQL)
        assertTrue(
          sql ==
            "CREATE TABLE IF NOT EXISTS \"types_table\" (\n" +
            "  \"tags\" TEXT[] NOT NULL,\n" +
            "  \"price\" NUMERIC(10, 2) NOT NULL,\n" +
            "  \"name\" character varying(255) NOT NULL,\n" +
            "  \"ts\" timestamp(6) with time zone,\n" +
            "  \"loc\" geography(Point,4326)\n" +
            ")"
        )
      },
      test("rejects SQL injection and constraint clauses in column sqlType") {
        val badTypes = List(
          "TEXT); DROP TABLE users; --",
          "TEXT DEFAULT 'x'",
          "INTEGER DEFAULT 0",
          "TEXT CHECK (length(x) > 0)",
          "TEXT NOT NULL",
          "TEXT COLLATE NOCASE",
          "TEXT PRIMARY KEY",
          "TEXT; DELETE FROM users",
          "TEXT /* comment */"
        )
        val attempts = badTypes.map { sqlType =>
          scala.util.Try(Ddl.createTable("users", IndexedSeq(ColumnDef("x", sqlType, nullable = false))))
        }
        assertTrue(
          attempts.forall(_.isFailure),
          attempts.forall(_.failed.get.isInstanceOf[IllegalArgumentException]),
          attempts.forall(_.failed.get.getMessage.contains("Invalid SQL column type"))
        )
      }
    ),
    suite("dropTable")(
      test("generates DROP TABLE IF EXISTS with quoted table name") {
        val frag = Ddl.dropTable("users")
        assertTrue(frag.sql(SqlDialect.PostgreSQL) == "DROP TABLE IF EXISTS \"users\"")
      },
      test("quotes reserved-word table names") {
        assertTrue(
          Ddl.dropTable("order").sql(SqlDialect.SQLite) == "DROP TABLE IF EXISTS \"order\""
        )
      },
      test("result is a parameterless Frag") {
        val frag = Ddl.dropTable("t")
        assertTrue(frag.params.isEmpty)
      },
      test("rejects invalid drop-table identifiers") {
        val error = try {
          Ddl.dropTable("orders cascade")
          throw new AssertionError("Expected IllegalArgumentException")
        } catch {
          case e: IllegalArgumentException => e
        }
        assertTrue(error.getMessage.contains("Invalid SQL table identifier"))
      }
    )
  )
}
