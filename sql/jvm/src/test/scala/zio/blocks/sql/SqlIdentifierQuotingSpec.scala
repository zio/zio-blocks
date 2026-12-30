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

import zio.test._
import zio.blocks.schema._
import java.sql.DriverManager

object SqlIdentifierQuotingSpec extends ZIOSpecDefault {
  private val _ = Class.forName("org.sqlite.JDBC")

  case class QuotedOrder(@Modifier.id id: Int, @Modifier.rename("order") order: Int)
  object QuotedOrder {
    implicit val schema: Schema[QuotedOrder] = Schema.derived
  }

  case class MixedCase(@Modifier.id id: Int, @Modifier.rename("Select") select: Int)
  object MixedCase {
    implicit val schema: Schema[MixedCase] = Schema.derived
  }

  private given DbCodec[QuotedOrder] = QuotedOrder.schema.deriving(DbCodecDeriver).derive
  private given DbCodec[MixedCase]   = MixedCase.schema.deriving(DbCodecDeriver).derive
  private given DbCodec[Int]         = implicitly[Schema[Int]].deriving(DbCodecDeriver).derive
  private val intCodec: DbCodec[Int] = summon[DbCodec[Int]]

  private def withFreshDb[A](f: JdbcTransactor => A): A = {
    val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
    val tx   = new JdbcTransactor(() => conn, SqlDialect.SQLite) {
      override def connect[B](f: DbCon ?=> B): B = {
        val dbConn       = new JdbcConnection(conn)
        given con: DbCon = new DbCon {
          val connection: DbConnection = dbConn
          val dialect: SqlDialect      = SqlDialect.SQLite
          val logger: SqlLogger        = SqlLogger.noop
        }
        f
      }
    }
    try f(tx)
    finally conn.close()
  }

  def spec: Spec[TestEnvironment, Any] = suite("SqlIdentifierQuotingSpec")(
    test("DDL and Repo work with a reserved-word table and column on SQLite") {
      withFreshDb { tx =>
        val table = Table.derived[QuotedOrder]("order")
        val repo  = Repo(table, "id", intCodec, (_: QuotedOrder).id)
        tx.connect {
          val createSql = table.createTable(SqlDialect.SQLite).sql(SqlDialect.SQLite)
          assertTrue(
            createSql ==
              "CREATE TABLE IF NOT EXISTS \"order\" (\n  \"id\" INTEGER NOT NULL,\n  \"order\" INTEGER NOT NULL\n)"
          )
          table.createTable(SqlDialect.SQLite).update
          repo.insert(QuotedOrder(1, 10))
          repo.insert(QuotedOrder(2, 20))
          val rows = repo.all.sortBy(_.id)
          val page = (Frag.literal("SELECT * FROM \"order\"") ++
            Frag.keysetAfter(table, "order", DbValue.DbInt(10), 10)).query[QuotedOrder]
          table.dropTable.update
          assertTrue(rows == List(QuotedOrder(1, 10), QuotedOrder(2, 20)), page.map(_.id) == List(2))
        }
      }
    },
    test("DDL and Repo preserve mixed-case table and column names") {
      val table = Table.derived[MixedCase](TableNamingPolicy.Custom(_ => "MixOrder"))
      withFreshDb { tx =>
        val repo = Repo(table, "id", intCodec, (_: MixedCase).id)
        tx.connect {
          val createSql = table.createTable(SqlDialect.PostgreSQL).sql(SqlDialect.PostgreSQL)
          table.createTable(SqlDialect.SQLite).update
          repo.insert(MixedCase(1, 7))
          val rows = repo.all
          table.dropTable.update
          assertTrue(
            createSql ==
              "CREATE TABLE IF NOT EXISTS \"MixOrder\" (\n  \"id\" INTEGER NOT NULL,\n  \"Select\" INTEGER NOT NULL\n)",
            rows == List(MixedCase(1, 7))
          )
        }
      }
    }
  )
}
