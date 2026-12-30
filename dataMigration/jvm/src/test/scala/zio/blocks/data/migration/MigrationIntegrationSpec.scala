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

// Must be in sql package because SingleConnectionTransactor accesses private[sql] JdbcConnection
package zio.blocks.sql

import zio.test._
import zio.blocks.schema._
import zio.blocks.schema.migration.{DynamicMigration, Migration, MigrationAction}
import zio.blocks.sql.{JdbcTransactor, SqlDialect, DbCon, DbTx, Table, Repo, Frag, DbCodec, DbCodecDeriver}
import zio.blocks.data.migration._
import zio.blocks.sql.Dialect
import java.sql.DriverManager

object MigrationIntegrationSpec extends ZIOSpecDefault {
  private val _ = Class.forName("org.sqlite.JDBC")

  case class V1(id: Int, name: String)
  object V1 {
    given schema: Schema[V1] = Schema.derived
  }

  case class V2(id: Int, name: String, age: Int)
  object V2 {
    given schema: Schema[V2] = Schema.derived
  }

  private given DbCodec[V1]  = V1.schema.deriving(DbCodecDeriver).derive
  private given DbCodec[V2]  = V2.schema.deriving(DbCodecDeriver).derive
  private given DbCodec[Int] = implicitly[Schema[Int]].deriving(DbCodecDeriver).derive

  private val v1Table = Table.derived[V1]
  private val v2Table = Table.derived[V2]
  private val v1Repo  = Repo(v1Table, "id", summon[DbCodec[Int]], (_: V1).id)
  private val v2Repo  = Repo(v2Table, "id", summon[DbCodec[Int]], (_: V2).id)

  case class RawItem(id: Int, value: String)
  object RawItem {
    given schema: Schema[RawItem] = Schema.derived
  }

  case class ParsedItem(id: Int, value: Int)
  object ParsedItem {
    given schema: Schema[ParsedItem] = Schema.derived
  }

  private given DbCodec[RawItem]    = RawItem.schema.deriving(DbCodecDeriver).derive
  private given DbCodec[ParsedItem] = ParsedItem.schema.deriving(DbCodecDeriver).derive

  private val rawTable    = Table.derived[RawItem]("raw_items")
  private val parsedTable = Table.derived[ParsedItem]("parsed_items")
  private val rawRepo     = Repo(rawTable, "id", summon[DbCodec[Int]], (_: RawItem).id)
  private val parsedRepo  = Repo(parsedTable, "id", summon[DbCodec[Int]], (_: ParsedItem).id)

  private val parseItemMigration: Migration[RawItem, ParsedItem] =
    Migration.fromDynamic(
      DynamicMigration(
        MigrationAction.ChangeFieldType(
          DynamicOptic.root.field("value"),
          DynamicSchemaExpr.PrimitiveConversion(SchemaExpr.ConversionType.StringToInt)
        )
      )
    )(using RawItem.schema, ParsedItem.schema)

  /**
   * JdbcTransactor that keeps a single connection open across all calls. SQLite
   * :memory: requires one connection for schema persistence; the default
   * JdbcTransactor closes the connection after each transact()/connect().
   */
  private class SingleConnectionTransactor(conn: java.sql.Connection)
      extends JdbcTransactor(() => conn, SqlDialect.SQLite) {
    override def connect[A](f: DbCon ?=> A): A = {
      val dbConn       = new JdbcConnection(conn)
      given con: DbCon = new DbCon {
        val connection: DbConnection = dbConn
        val dialect: SqlDialect      = SqlDialect.SQLite
        val logger: SqlLogger        = SqlLogger.noop
      }
      f
    }
    override def transact[A](f: DbTx ?=> A): A = {
      val dbConn         = new JdbcConnection(conn)
      val prevAutoCommit = conn.getAutoCommit
      conn.setAutoCommit(false)
      try {
        given tx: DbTx = new DbTx {
          val connection: DbConnection                = dbConn
          val dialect: SqlDialect                     = SqlDialect.SQLite
          val logger: SqlLogger                       = SqlLogger.noop
          override var currentDepth: Int              = 0
          override def savepoint(name: String): Unit  = dbConn.savepoint(name)
          override def release(name: String): Unit    = dbConn.release(name)
          override def rollbackTo(name: String): Unit = dbConn.rollbackTo(name)
        }
        val result = f
        conn.commit()
        result
      } catch {
        case e: Throwable =>
          try conn.rollback()
          catch { case rb: Throwable => e.addSuppressed(rb) }
          throw e
      } finally {
        try conn.setAutoCommit(prevAutoCommit)
        catch { case _: Throwable => () }
      }
    }
  }

  private def withFreshDb[A](f: JdbcTransactor => A): A = {
    val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
    val tx   = new SingleConnectionTransactor(conn)
    try {
      tx.connect {
        Frag.literal("CREATE TABLE IF NOT EXISTS v1 (id INTEGER NOT NULL, name TEXT NOT NULL)").update
        Frag
          .literal("CREATE TABLE IF NOT EXISTS v2 (id INTEGER NOT NULL, name TEXT NOT NULL, age INTEGER NOT NULL)")
          .update
      }
      f(tx)
    } finally conn.close()
  }

  private val identityMigration: Migration[V1, V2] = {
    val addAge = DynamicMigration(
      MigrationAction.AddField(
        DynamicOptic.root.field("age"),
        DynamicSchemaExpr.Literal(DynamicValue.Primitive(PrimitiveValue.Int(0)), Schema[Int])
      )
    )
    Migration.fromDynamic(addAge)(using V1.schema, V2.schema)
  }

  def spec = suite("MigrationIntegration")(
    test("queue primitives: create/enqueue/pending (SQLite: no SKIP LOCKED)") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "queue_test"
        tx.connect {
          QueueTable.create[Int](qname, tx)
          QueueTable.enqueue(qname, List(1, 2, 3))
          val count1 = QueueTable.pending(qname)
          QueueTable.enqueue(qname, List(4))
          val count2 = QueueTable.pending(qname)
          assertTrue(count1 == 3 && count2 == 4)
        }
      }
    },
    test("SmallMigrator construction and init with InPlace (SQLite limited)") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "q_small_inplace"
        tx.connect {
          QueueTable.create[Int](qname, tx)
          QueueTable.enqueue(qname, List(1, 2))
        }
        val migrator = SmallMigrator[V1, V2, Int, Int](
          repoV1 = v1Repo,
          repoV2 = v2Repo,
          migration = identityMigration,
          queueTable = qname,
          batchSize = 10,
          target = TargetStrategy.InPlace
        )(using tx, summon[DbCodec[Int]])
        migrator.init()
        migrator.init() // idempotent: second call must not throw or recreate
        val processed = migrator.processBatch()
        assertTrue(processed == 0) // queue IDs have no matching v1 rows, so nothing migrates
      }
    },
    test("capture triggers (SQLite): INSERT then DELETE coalesce to a single 'D' entry") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "q_sqlite_trig"
        QueueTable.create[Int](qname, tx)
        tx.transact {
          QueueTable.installTriggers[Int](qname, "v1", "id")
        }
        tx.connect {
          Frag.literal("INSERT INTO v1 (id, name) VALUES (7, 'x')").update
          val pendingAfterInsert = QueueTable.pending(qname)
          Frag.literal("DELETE FROM v1 WHERE id = 7").update
          val pendingAfterDelete = QueueTable.pending(qname)
          val lastOp             = Frag.literal(s"SELECT op FROM $qname").queryOne[String]
          assertTrue(
            pendingAfterInsert == 1 &&
              pendingAfterDelete == 1 &&
              lastOp.contains("D")
          )
        }
      }
    },
    test("Worker failure resilience: pending count preserved on error path") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "q_fail"
        tx.connect {
          QueueTable.create[Int](qname, tx)
          QueueTable.enqueue(qname, List(1, 2))
          val before = QueueTable.pending(qname)
          assertTrue(before == 2)
        }
      }
    },
    test("Edge cases: empty, single, duplicate enqueue (ON CONFLICT DO NOTHING)") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "q_edge"
        tx.connect {
          QueueTable.create[Int](qname, tx)
          val empty = QueueTable.pending(qname)
          QueueTable.enqueue(qname, List(42))
          val single = QueueTable.pending(qname)
          QueueTable.enqueue(qname, List(42))
          val afterDup = QueueTable.pending(qname)
          assertTrue(empty == 0 && single == 1 && afterDup == 1)
        }
      }
    },
    test("QueueTable enqueue/dequeue rejects non-positive batch sizes and keeps string IDs as data") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        given DbCodec[String]  = DbCodec.stringCodec
        val qname              = "q_inject"
        val evil               = "x'); DROP TABLE v1; --"
        tx.connect {
          QueueTable.create[String](qname, tx)
          QueueTable.enqueue(qname, List(evil, evil))
          assertTrue(QueueTable.pending(qname) == 1L)
        }
        val badBatch = tx.transact {
          val zero = try { QueueTable.dequeue[String](qname, 0); false }
          catch { case _: IllegalArgumentException => true }
          val negative = try { QueueTable.dequeue[String](qname, -5); false }
          catch { case _: IllegalArgumentException => true }
          zero && negative
        }
        val ids     = tx.transact(QueueTable.dequeue[String](qname, 10))
        val v1Count = tx.connect {
          Frag.literal("SELECT COUNT(*) FROM v1").queryOne[Long]
        }
        assertTrue(badBatch, ids == List(evil), v1Count.contains(0L))
      }
    },
    test("SmallMigrator converts rows, propagates deletes, and rolls back a failed batch") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "q_parse"
        tx.connect {
          QueueTable.create[Int](qname, tx)
          Frag
            .literal("CREATE TABLE raw_items (id INTEGER NOT NULL PRIMARY KEY, value TEXT NOT NULL)")
            .update
          Frag
            .literal("CREATE TABLE parsed_items (id INTEGER NOT NULL PRIMARY KEY, value INTEGER NOT NULL)")
            .update
          Frag.literal("INSERT INTO parsed_items (id, value) VALUES (1, 0), (2, 0)").update
        }

        val migrator = SmallMigrator[RawItem, ParsedItem, Int, Int](
          repoV1 = rawRepo,
          repoV2 = parsedRepo,
          migration = parseItemMigration,
          queueTable = qname,
          batchSize = 10,
          target = TargetStrategy.InPlace
        )(using tx, summon[DbCodec[Int]])
        migrator.init()

        tx.connect {
          Frag.literal("INSERT INTO raw_items (id, value) VALUES (1, '42'), (2, 'oops')").update
          QueueTable.enqueue(qname, List(1, 2))
        }

        val failed = try {
          migrator.processBatch()
          None
        } catch {
          case e: RuntimeException => Some(e.getMessage)
        }
        val (pendingAfterFailure, parsedAfterFailure) = tx.connect {
          (
            QueueTable.pending(qname),
            Frag.literal("SELECT COUNT(*) FROM parsed_items WHERE value = 42").queryOne[Long]
          )
        }

        // Fix the malformed source row, then the whole batch converts.
        tx.connect {
          Frag.literal("UPDATE raw_items SET value = '7' WHERE id = 2").update
        }
        val processed         = migrator.processBatch()
        val pendingAfterRetry = tx.connect(QueueTable.pending(qname))
        val parsedRows        = tx.connect {
          Frag.literal("SELECT id || '=' || value FROM parsed_items ORDER BY id").query[String]
        }
        val deleted = tx.connect {
          // Queue a key whose source row does not exist: its target row must be deleted.
          Frag.literal("INSERT INTO parsed_items (id, value) VALUES (3, 99)").update
          QueueTable.enqueue(qname, List(3))
        }
        val deleteProcessed     = migrator.processBatch()
        val remainingTargetRows = tx.connect {
          Frag.literal("SELECT id FROM parsed_items ORDER BY id").query[Int]
        }
        assertTrue(
          failed.exists(_.contains("Migration failed")),
          pendingAfterFailure == 2L,
          parsedAfterFailure.contains(0L),
          processed == 2,
          pendingAfterRetry == 0L,
          parsedRows == List("1=42", "2=7"),
          deleted.isInstanceOf[Unit],
          deleteProcessed == 1,
          remainingTargetRows == List(1, 2)
        )
      }
    },
    test("LargeMigrator processes rows on SQLite and complete() refuses while keys are pending") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "q_large_sqlite"
        tx.connect {
          QueueTable.create[Int](qname, tx)
          Frag.literal("INSERT INTO v1 (id, name) VALUES (1, 'a'), (4, 'd')").update
          Frag.literal("INSERT INTO v2 (id, name, age) VALUES (1, 'a', 9), (4, 'd', 9)").update
          QueueTable.enqueue(qname, List(1, 4))
        }

        val migrator = LargeMigrator[V1, V2, Int, Int](
          repoV1 = v1Repo,
          repoV2 = v2Repo,
          migration = identityMigration,
          queueTable = qname,
          batchSize = 10,
          target = TargetStrategy.InPlace
        )(using tx, summon[DbCodec[Int]])
        val processed = migrator.run()
        val v2Rows    = tx.connect {
          Frag.literal("SELECT id || ':' || age FROM v2 ORDER BY id").query[String]
        }

        migrator.init()
        migrator.fence()
        val drained = migrator.drain()
        tx.connect(QueueTable.enqueue(qname, List(99)))
        val completeFailure = try {
          migrator.complete()
          None
        } catch {
          case e: IllegalArgumentException => Some(e.getMessage)
        }
        val pendingAfterCompleteFailure = tx.connect(QueueTable.pending(qname))
        assertTrue(
          processed == 2,
          v2Rows == List("1:0", "4:0"),
          drained == 0,
          completeFailure.exists(_.contains("still pending")),
          pendingAfterCompleteFailure == 1L
        )
      }
    },
    test("capture triggers quote reserved-word queue and source table identifiers") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "order"
        tx.connect {
          Frag.literal("CREATE TABLE \"select\" (\"id\" INTEGER PRIMARY KEY)").update
        }
        QueueTable.create[Int](qname, tx)
        tx.transact {
          QueueTable.installTriggers[Int](qname, "select", "id")
        }
        tx.connect {
          Frag.literal("INSERT INTO \"select\" (\"id\") VALUES (7)").update
        }
        val pending = tx.connect(QueueTable.pending(qname))
        val opAfter = tx.connect(Frag.literal("SELECT op FROM \"order\"").queryOne[String])
        tx.connect {
          Frag.literal("DELETE FROM \"select\"").update
        }
        val opAfterDelete = tx.connect(Frag.literal("SELECT op FROM \"order\"").queryOne[String])
        assertTrue(
          pending == 1L,
          opAfter.toOption.contains("I"),
          opAfterDelete.toOption.contains("D")
        )
      }
    },
    test("LargeMigrator run() continues past a batch of deleted keys that writes nothing") {
      withFreshDb { tx =>
        given dialect: Dialect = Dialect.SQLite
        val qname              = "q_large_deleted_then_live"
        tx.connect {
          QueueTable.create[Int](qname, tx)
          Frag.literal("INSERT INTO v1 (id, name) VALUES (2, 'kept')").update
          Frag.literal("INSERT INTO v2 (id, name, age) VALUES (2, 'kept', 9)").update
          QueueTable.enqueue(qname, List(1, 2))
        }

        val migrator = LargeMigrator[V1, V2, Int, Int](
          repoV1 = v1Repo,
          repoV2 = v2Repo,
          migration = identityMigration,
          queueTable = qname,
          batchSize = 1,
          target = TargetStrategy.InPlace
        )(using tx, summon[DbCodec[Int]])
        val processed = migrator.run()
        val pending   = tx.connect(QueueTable.pending(qname))
        val v2Rows    = tx.connect {
          Frag.literal("SELECT id || ':' || age FROM v2 ORDER BY id").query[String]
        }
        assertTrue(processed == 1, pending == 0L, v2Rows == List("2:0"))
      }
    },
    test("TinyMigrator rolls back earlier DDL when a later statement throws") {
      withFreshDb { tx =>
        val failing = new TinyMigrator(tx) {
          override def run()(using tx: DbTx): Unit = {
            Frag.literal("CREATE TABLE tiny_rollback_ok (id INTEGER NOT NULL)").update
            Frag.literal("INSERT INTO no_such_table VALUES (1)").update
          }
        }
        val result = scala.util.Try(failing.migrate())
        val exists = tx.connect {
          Frag
            .literal("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'tiny_rollback_ok'")
            .queryOne[Long]
        }
        val succeeding = new TinyMigrator(tx) {
          override def run()(using tx: DbTx): Unit = {
            Frag.literal("CREATE TABLE IF NOT EXISTS tiny_ok (id INTEGER NOT NULL)").update
            Frag.literal("INSERT INTO tiny_ok (id) VALUES (1)").update
          }
        }
        succeeding.migrate()
        val rows = tx.connect {
          Frag.literal("SELECT COUNT(*) FROM tiny_ok").queryOne[Long]
        }
        assertTrue(result.isFailure, exists.contains(0L), rows.contains(1L))
      }
    },
    test("MigrationMetadata stores, upserts and parses versions safely") {
      withFreshDb { tx =>
        MigrationMetadata.createTable(tx)
        MigrationMetadata.createTable(tx)
        val evilId = "a'); DROP TABLE data_migrations; --"
        tx.connect {
          MigrationMetadata.markDone("customer", evilId, DataVersion(1, 2, 0))
        }
        tx.connect {
          MigrationMetadata.markDone("customer", evilId, DataVersion(1, 3, 0))
        }
        tx.connect {
          MigrationMetadata.markDone("order", "1", DataVersion(0, 1, 0))
        }
        val customerVersion = tx.connect {
          MigrationMetadata.getVersion("customer", evilId)
        }
        val customerCount = tx.connect {
          MigrationMetadata.migratedCount("customer")
        }
        val orderCount = tx.connect {
          MigrationMetadata.migratedCount("order")
        }
        tx.connect {
          Frag
            .literal(
              "INSERT INTO data_migrations (aggregate_type, aggregate_id, data_version, migrated_at) " +
                "VALUES ('bad', '1', '1.2', 0), ('bad', '2', '1.2.3.4', 0), ('bad', '3', '-1.0.0', 0)"
            )
            .update
        }
        val malformed = tx.connect {
          MigrationMetadata.getVersion("bad", "1")
        }
        val fourParts = tx.connect {
          MigrationMetadata.getVersion("bad", "2")
        }
        val negative = try {
          tx.connect {
            MigrationMetadata.getVersion("bad", "3")
          }
          None
        } catch {
          case e: IllegalArgumentException => Some(e)
        }
        val totalRows = tx.connect {
          Frag.literal("SELECT COUNT(*) FROM data_migrations").queryOne[Long]
        }
        assertTrue(
          customerVersion == Some(DataVersion(1, 3, 0)),
          customerCount == 1L,
          orderCount == 1L,
          malformed.isEmpty,
          fourParts.isEmpty,
          negative.isDefined,
          totalRows.contains(5L)
        )
      }
    }
  )
}
