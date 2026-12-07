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

import zio.blocks.schema.Schema
import zio.blocks.schema.json.JsonCodec
import zio.test.*

import java.sql.DriverManager

/**
 * Manual PostgreSQL integration coverage for [[DbCodec.jsonb]] and
 * [[DbCodec.jsonbOption]].
 *
 * This suite runs when PostgreSQL is reachable at `DB_URL` (or when
 * `PG_JSONB_INTEGRATION=1` forces it), and skips otherwise. It proves that
 * `DbValue.DbJsonb` writes into a real `jsonb` column without the driver's
 * `stringtype=unspecified` setting.
 *
 * Connection variables mirror the other PostgreSQL suites: `DB_URL`,
 * `DB_USERNAME`, `DB_PASSWORD`.
 */
object PgJsonbCodecSpec extends ZIOSpecDefault {

  private val url =
    sys.env.getOrElse("DB_URL", "jdbc:postgresql://localhost:32886/postgres")
  private val user     = sys.env.getOrElse("DB_USERNAME", "postgres")
  private val password = sys.env.getOrElse("DB_PASSWORD", "postgres")

  private lazy val postgresAvailable: Boolean =
    try {
      Class.forName("org.postgresql.Driver")
      val conn = DriverManager.getConnection(url, user, password)
      try true
      finally conn.close()
    } catch {
      case _: Throwable => false
    }

  private val enabled: Boolean =
    sys.env.get("PG_JSONB_INTEGRATION").exists(v => v == "1" || v.equalsIgnoreCase("true")) ||
      postgresAvailable

  private final case class Payload(message: String, count: Int)

  private object Payload {
    implicit val schema: Schema[Payload]       = Schema.derived
    implicit val jsonCodec: JsonCodec[Payload] = schema.jsonCodec
  }

  def spec: Spec[TestEnvironment, Any] = suite("PgJsonbCodecSpec (runs when PostgreSQL is reachable)")(
    test("DbCodec.jsonb writes into a jsonb column without stringtype=unspecified") {
      if (!enabled) assertCompletes
      else {
        Class.forName("org.postgresql.Driver")
        val conn = DriverManager.getConnection(url, user, password)
        try {
          val create = conn.createStatement()
          try {
            create.executeUpdate("DROP TABLE IF EXISTS pg_jsonb_codec_spec")
            create.executeUpdate(
              "CREATE TABLE pg_jsonb_codec_spec (id INTEGER PRIMARY KEY, payload JSONB NOT NULL)"
            )
          } finally create.close()

          val codec  = DbCodec.jsonb[Payload]
          val insert = conn.prepareStatement(
            "INSERT INTO pg_jsonb_codec_spec (id, payload) VALUES (?, ?)"
          )
          try {
            insert.setInt(1, 1)
            codec.writeValue(new JdbcParamWriter(insert), 2, Payload("hello", 2))
            insert.executeUpdate()
          } finally insert.close()

          val select = conn.prepareStatement(
            "SELECT payload FROM pg_jsonb_codec_spec WHERE id = 1"
          )
          try {
            val rs = select.executeQuery()
            try {
              val reader = new JdbcResultReader(rs)
              val hasRow = rs.next()
              if (hasRow) reader.beginRow()
              val decoded = if (hasRow) codec.readValue(reader, 1) else null
              assertTrue(hasRow, decoded == Payload("hello", 2))
            } finally rs.close()
          } finally select.close()
        } finally conn.close()
      }
    },
    test("DbCodec.jsonbOption writes SQL NULL and a jsonb value") {
      if (!enabled) assertCompletes
      else {
        Class.forName("org.postgresql.Driver")
        val conn = DriverManager.getConnection(url, user, password)
        try {
          val create = conn.createStatement()
          try {
            create.executeUpdate("DROP TABLE IF EXISTS pg_jsonb_option_spec")
            create.executeUpdate(
              "CREATE TABLE pg_jsonb_option_spec (id INTEGER PRIMARY KEY, payload JSONB)"
            )
          } finally create.close()

          val codec = DbCodec.jsonbOption[Payload]

          // A fresh statement per row: PgJDBC fixes a parameter's type on the first
          // execution, so a reused statement would not switch from NULL to jsonb.
          def insertRow(id: Int, value: Option[Payload]): Unit = {
            val stmt = conn.prepareStatement(
              "INSERT INTO pg_jsonb_option_spec (id, payload) VALUES (?, ?)"
            )
            try {
              stmt.setInt(1, id)
              codec.writeValue(new JdbcParamWriter(stmt), 2, value)
              stmt.executeUpdate()
            } finally stmt.close()
          }

          insertRow(1, None)
          insertRow(2, Some(Payload("world", 3)))

          val select = conn.prepareStatement(
            "SELECT id, payload FROM pg_jsonb_option_spec ORDER BY id"
          )
          try {
            val rs = select.executeQuery()
            try {
              val reader = new JdbcResultReader(rs)
              val row1   = rs.next()
              if (row1) reader.beginRow()
              val first = if (row1) codec.readValue(reader, 2) else None
              val row2  = rs.next()
              if (row2) reader.beginRow()
              val second = if (row2) codec.readValue(reader, 2) else None
              assertTrue(row1, row2, first == None, second == Some(Payload("world", 3)))
            } finally rs.close()
          } finally select.close()
        } finally conn.close()
      }
    }
  )
}
