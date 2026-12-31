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
import zio.blocks.schema.*
import zio.blocks.maybe.Maybe
import java.sql.DriverManager

object TransactorSpec extends ZIOSpecDefault {
  private val _ = Class.forName("org.sqlite.JDBC")

  case class User(id: Int, name: String, email: String)
  object User {
    implicit val schema: Schema[User] = Schema.derived
  }

  case class AllTypes(
    intVal: Int,
    longVal: Long,
    doubleVal: Double,
    floatVal: Float,
    boolVal: Boolean,
    strVal: String,
    shortVal: Short,
    byteVal: Byte
  )
  object AllTypes {
    implicit val schema: Schema[AllTypes] = Schema.derived
  }

  case class WithOption(id: Int, nickname: Option[String])
  object WithOption {
    implicit val schema: Schema[WithOption] = Schema.derived
  }

  private val transactor = JdbcTransactor.fromUrl("jdbc:sqlite::memory:", SqlDialect.SQLite)

  private given DbCodec[User]       = User.schema.deriving(DbCodecDeriver).derive
  private given DbCodec[AllTypes]   = AllTypes.schema.deriving(DbCodecDeriver).derive
  private given DbCodec[WithOption] = WithOption.schema.deriving(DbCodecDeriver).derive

  private given derivedIntCodec: DbCodec[Int] = implicitly[Schema[Int]].deriving(DbCodecDeriver).derive
  private given DbCodec[String]               = implicitly[Schema[String]].deriving(DbCodecDeriver).derive
  private given DbCodec[Long]                 = implicitly[Schema[Long]].deriving(DbCodecDeriver).derive
  private given DbCodec[Double]               = implicitly[Schema[Double]].deriving(DbCodecDeriver).derive
  private given DbCodec[Boolean]              =
    implicitly[Schema[Boolean]].deriving(DbCodecDeriver).derive

  private def sharedConnTransactor(): (JdbcTransactor, java.sql.Connection) = {
    val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
    val tx   = new JdbcTransactor(() => conn, SqlDialect.SQLite) {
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
        val dbConn = new JdbcConnection(conn)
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
            conn.rollback()
            throw e
        } finally conn.setAutoCommit(true)
      }

      override def transact[A](isolation: TransactionIsolation, readOnly: Boolean)(f: DbTx ?=> A): A =
        transact(f)
    }
    (tx, conn)
  }

  private class RecordingLogger extends SqlLogger {
    val successes                                      = scala.collection.mutable.ListBuffer.empty[SqlLogger.SuccessEvent]
    val errors                                         = scala.collection.mutable.ListBuffer.empty[SqlLogger.ErrorEvent]
    def onSuccess(event: SqlLogger.SuccessEvent): Unit = successes += event
    def onError(event: SqlLogger.ErrorEvent): Unit     = errors += event
  }

  private def loggedCon[A](conn: java.sql.Connection, log: SqlLogger)(f: DbCon ?=> A): A = {
    given con: DbCon = new DbCon {
      val connection: DbConnection = new JdbcConnection(conn)
      val dialect: SqlDialect      = SqlDialect.SQLite
      val logger: SqlLogger        = log
    }
    f
  }

  // SQLite drivers coerce bad numeric text instead of throwing, so decode
  // failures are simulated with a wrapper that fails after delegating.
  private def failingCodec[A](inner: DbCodec[A]): DbCodec[A] = new DbCodec[A] {
    val columns: IndexedSeq[String]                                            = inner.columns
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A = {
      val _ = inner.readValue(reader, columnLabels); throw new IllegalStateException("decode boom")
    }
    override def readValue(reader: DbResultReader, startIndex: Int): A = {
      val _ = inner.readValue(reader, startIndex); throw new IllegalStateException("decode boom")
    }
    def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit =
      inner.writeValue(writer, startIndex, value)
    def toDbValues(value: A): IndexedSeq[DbValue] = inner.toDbValues(value)
  }

  def spec: Spec[TestEnvironment, Any] = suite("TransactorSpec")(
    test("connect executes queries") {
      transactor.connect {
        Frag.literal("CREATE TABLE IF NOT EXISTS test_connect (id INTEGER NOT NULL)").update
        sql"INSERT INTO test_connect (id) VALUES (${DbValue.DbInt(1)})".update
        val ids = sql"SELECT id FROM test_connect".query[Int]
        assertTrue(ids == List(1))
      }
    },
    test("INSERT and SELECT roundtrip") {
      transactor.connect {
        Frag
          .literal(
            "CREATE TABLE IF NOT EXISTS users (id INTEGER NOT NULL, name TEXT NOT NULL, email TEXT NOT NULL)"
          )
          .update
        sql"INSERT INTO users (id, name, email) VALUES (${DbValue.DbInt(1)}, ${DbValue.DbString("Alice")}, ${DbValue.DbString("alice@example.com")})".update
        sql"INSERT INTO users (id, name, email) VALUES (${DbValue.DbInt(2)}, ${DbValue.DbString("Bob")}, ${DbValue.DbString("bob@example.com")})".update
        val users = sql"SELECT id, name, email FROM users ORDER BY id".query[User]
        assertTrue(
          users.length == 2,
          users.head.id == 1,
          users.head.name == "Alice",
          users.head.email == "alice@example.com",
          users(1).name == "Bob"
        )
      }
    },
    test("record decoding uses column labels instead of select order") {
      transactor.connect {
        Frag
          .literal(
            "CREATE TABLE IF NOT EXISTS users_by_label (id INTEGER NOT NULL, name TEXT NOT NULL, email TEXT NOT NULL)"
          )
          .update
        sql"INSERT INTO users_by_label (id, name, email) VALUES (${DbValue.DbInt(1)}, ${DbValue.DbString("Alice")}, ${DbValue.DbString("alice@example.com")})".update
        val users = Frag
          .literal(
            "SELECT email AS email, id AS id, name AS name FROM users_by_label"
          )
          .query[User]
        assertTrue(
          users == List(User(1, "Alice", "alice@example.com"))
        )
      }
    },
    test("queryOne returns first result") {
      transactor.connect {
        Frag
          .literal(
            "CREATE TABLE IF NOT EXISTS query_one_test (id INTEGER NOT NULL, val TEXT NOT NULL)"
          )
          .update
        sql"INSERT INTO query_one_test (id, val) VALUES (${DbValue.DbInt(1)}, ${DbValue.DbString("first")})".update
        sql"INSERT INTO query_one_test (id, val) VALUES (${DbValue.DbInt(2)}, ${DbValue.DbString("second")})".update
        val result = sql"SELECT val FROM query_one_test WHERE id = ${DbValue.DbInt(1)}".queryOne[String]
        assertTrue(result == Maybe("first"))
      }
    },
    test("empty result returns empty List") {
      transactor.connect {
        Frag.literal("CREATE TABLE IF NOT EXISTS empty_test (id INTEGER NOT NULL)").update
        val result = sql"SELECT id FROM empty_test".query[Int]
        assertTrue(result.isEmpty)
      }
    },
    test("queryOne on empty result returns None") {
      transactor.connect {
        Frag.literal("CREATE TABLE IF NOT EXISTS empty_one_test (id INTEGER NOT NULL)").update
        val result = sql"SELECT id FROM empty_one_test".queryOne[Int]
        assertTrue(result.isEmpty)
      }
    },
    test("transaction commits on success") {
      val (tx, conn) = sharedConnTransactor()
      try {
        tx.connect {
          Frag.literal("CREATE TABLE tx_commit (id INTEGER NOT NULL, name TEXT NOT NULL)").update
        }
        tx.transact {
          sql"INSERT INTO tx_commit (id, name) VALUES (${DbValue.DbInt(1)}, ${DbValue.DbString("committed")})".update
        }
        tx.connect {
          val rows = sql"SELECT name FROM tx_commit".query[String]
          assertTrue(rows == List("committed"))
        }
      } finally conn.close()
    },
    test("transaction rolls back on exception") {
      val (tx, conn) = sharedConnTransactor()
      try {
        tx.connect {
          Frag.literal("CREATE TABLE tx_rollback (id INTEGER NOT NULL, name TEXT NOT NULL)").update
          sql"INSERT INTO tx_rollback (id, name) VALUES (${DbValue.DbInt(0)}, ${DbValue.DbString("before")})".update
        }
        try {
          tx.transact {
            sql"INSERT INTO tx_rollback (id, name) VALUES (${DbValue.DbInt(1)}, ${DbValue.DbString("should_rollback")})".update
            throw new RuntimeException("forced error")
          }
        } catch {
          case _: RuntimeException => ()
        }
        tx.connect {
          val rows = sql"SELECT name FROM tx_rollback WHERE id = ${DbValue.DbInt(1)}".query[String]
          assertTrue(rows.isEmpty)
        }
      } finally conn.close()
    },
    test("update returns affected row count") {
      transactor.connect {
        Frag.literal("CREATE TABLE IF NOT EXISTS count_test (id INTEGER NOT NULL)").update
        sql"INSERT INTO count_test (id) VALUES (${DbValue.DbInt(1)})".update
        sql"INSERT INTO count_test (id) VALUES (${DbValue.DbInt(2)})".update
        val deleted = Frag.literal("DELETE FROM count_test").update
        assertTrue(deleted == 2)
      }
    },
    suite("type roundtrip tests")(
      test("Long roundtrip") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_long (v INTEGER NOT NULL)").update
          sql"INSERT INTO rt_long (v) VALUES (${DbValue.DbLong(9876543210L)})".update
          val result = sql"SELECT v FROM rt_long".query[Long]
          assertTrue(result == List(9876543210L))
        }
      },
      test("Double roundtrip") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_double (v REAL NOT NULL)").update
          sql"INSERT INTO rt_double (v) VALUES (${DbValue.DbDouble(3.14159)})".update
          val result = sql"SELECT v FROM rt_double".query[Double]
          assertTrue(result == List(3.14159))
        }
      },
      test("Boolean roundtrip") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_bool (v INTEGER NOT NULL)").update
          sql"INSERT INTO rt_bool (v) VALUES (${DbValue.DbBoolean(true)})".update
          sql"INSERT INTO rt_bool (v) VALUES (${DbValue.DbBoolean(false)})".update
          val result = sql"SELECT v FROM rt_bool ORDER BY v".query[Boolean]
          assertTrue(result == List(false, true))
        }
      },
      test("all primitive types roundtrip") {
        transactor.connect {
          Frag
            .literal(
              "CREATE TABLE rt_all (" +
                "int_val INTEGER NOT NULL, " +
                "long_val INTEGER NOT NULL, " +
                "double_val REAL NOT NULL, " +
                "float_val REAL NOT NULL, " +
                "bool_val INTEGER NOT NULL, " +
                "str_val TEXT NOT NULL, " +
                "short_val INTEGER NOT NULL, " +
                "byte_val INTEGER NOT NULL)"
            )
            .update
          sql"INSERT INTO rt_all VALUES (${DbValue.DbInt(42)}, ${DbValue.DbLong(123456789L)}, ${DbValue.DbDouble(2.718)}, ${DbValue.DbFloat(1.5f)}, ${DbValue.DbBoolean(true)}, ${DbValue.DbString("test")}, ${DbValue.DbShort(100.toShort)}, ${DbValue.DbByte(7.toByte)})".update
          val result = sql"SELECT * FROM rt_all".query[AllTypes]
          assertTrue(
            result.length == 1,
            result.head.intVal == 42,
            result.head.longVal == 123456789L,
            result.head.doubleVal == 2.718,
            result.head.floatVal == 1.5f,
            result.head.boolVal == true,
            result.head.strVal == "test",
            result.head.shortVal == 100.toShort,
            result.head.byteVal == 7.toByte
          )
        }
      },
      test("DbNull writeParams via Option None roundtrip") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_null (id INTEGER NOT NULL, nick TEXT)").update
          sql"INSERT INTO rt_null (id, nick) VALUES (${DbValue.DbInt(1)}, ${DbValue.DbString("present")})".update
          sql"INSERT INTO rt_null (id, nick) VALUES (${DbValue.DbInt(2)}, ${DbValue.DbNull})".update
          val results = sql"SELECT id, nick FROM rt_null ORDER BY id".query[WithOption]
          assertTrue(
            results.length == 2,
            results(0) == WithOption(1, Some("present")),
            results(1) == WithOption(2, None)
          )
        }
      },
      test("multiple rows insert and select") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_multi (id INTEGER NOT NULL, name TEXT NOT NULL, email TEXT NOT NULL)").update
          sql"INSERT INTO rt_multi VALUES (${DbValue.DbInt(1)}, ${DbValue.DbString("a")}, ${DbValue.DbString("a@test.com")})".update
          sql"INSERT INTO rt_multi VALUES (${DbValue.DbInt(2)}, ${DbValue.DbString("b")}, ${DbValue.DbString("b@test.com")})".update
          sql"INSERT INTO rt_multi VALUES (${DbValue.DbInt(3)}, ${DbValue.DbString("c")}, ${DbValue.DbString("c@test.com")})".update
          val results = sql"SELECT id, name, email FROM rt_multi ORDER BY id".query[User]
          assertTrue(
            results.length == 3,
            results(0) == User(1, "a", "a@test.com"),
            results(1) == User(2, "b", "b@test.com"),
            results(2) == User(3, "c", "c@test.com")
          )
        }
      },
      test("queryOne returns None for non-existing row") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_qone (id INTEGER NOT NULL)").update
          sql"INSERT INTO rt_qone VALUES (${DbValue.DbInt(1)})".update
          val existing    = sql"SELECT id FROM rt_qone WHERE id = ${DbValue.DbInt(1)}".queryOne[Int]
          val nonExisting = sql"SELECT id FROM rt_qone WHERE id = ${DbValue.DbInt(999)}".queryOne[Int]
          assertTrue(
            existing == Maybe(1),
            nonExisting.isEmpty
          )
        }
      },
      test("BigDecimal writeParams") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_bigdec (v TEXT NOT NULL)").update
          sql"INSERT INTO rt_bigdec (v) VALUES (${DbValue.DbBigDecimal(BigDecimal("123.456"))})".update
          val ps = summon[DbCon].connection.prepareStatement("SELECT v FROM rt_bigdec")
          try {
            val rs = ps.executeQuery()
            try {
              rs.next()
              val str = rs.reader.getString(1)
              assertTrue(str == "123.456")
            } finally rs.close()
          } finally ps.close()
        }
      },
      test("Short and Byte writeParams") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_small (s INTEGER NOT NULL, b INTEGER NOT NULL)").update
          sql"INSERT INTO rt_small VALUES (${DbValue.DbShort(32000.toShort)}, ${DbValue.DbByte(127.toByte)})".update
          val ps = summon[DbCon].connection.prepareStatement("SELECT s, b FROM rt_small")
          try {
            val rs = ps.executeQuery()
            try {
              rs.next()
              val reader = rs.reader
              val s      = reader.getShort(1)
              val b      = reader.getByte(2)
              assertTrue(s == 32000.toShort, b == 127.toByte)
            } finally rs.close()
          } finally ps.close()
        }
      },
      test("Float writeParams and read") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_float (v REAL NOT NULL)").update
          sql"INSERT INTO rt_float (v) VALUES (${DbValue.DbFloat(2.5f)})".update
          val ps = summon[DbCon].connection.prepareStatement("SELECT v FROM rt_float")
          try {
            val rs = ps.executeQuery()
            try {
              rs.next()
              val v = rs.reader.getFloat(1)
              assertTrue(v == 2.5f)
            } finally rs.close()
          } finally ps.close()
        }
      },
      test("Char roundtrip via DbChar") {
        transactor.connect {
          Frag.literal("CREATE TABLE rt_char (v TEXT NOT NULL)").update
          sql"INSERT INTO rt_char (v) VALUES (${DbValue.DbChar('X')})".update
          val result = sql"SELECT v FROM rt_char".query[String]
          assertTrue(result == List("X"))
        }
      },
      test("UUID roundtrip via TEXT") {
        transactor.connect {
          val uuid = java.util.UUID.fromString("550e8400-e29b-41d4-a716-446655440000")
          Frag.literal("CREATE TABLE rt_uuid (v TEXT NOT NULL)").update
          sql"INSERT INTO rt_uuid (v) VALUES (${DbValue.DbUUID(uuid)})".update
          val ps = summon[DbCon].connection.prepareStatement("SELECT v FROM rt_uuid")
          try {
            val rs = ps.executeQuery()
            try {
              rs.next()
              val v = rs.reader.getUUID(1)
              assertTrue(v == uuid)
            } finally rs.close()
          } finally ps.close()
        }
      },
      test("Duration roundtrip via TEXT") {
        transactor.connect {
          val dur = java.time.Duration.ofHours(2).plusMinutes(30)
          Frag.literal("CREATE TABLE rt_dur (v TEXT NOT NULL)").update
          sql"INSERT INTO rt_dur (v) VALUES (${DbValue.DbDuration(dur)})".update
          val ps = summon[DbCon].connection.prepareStatement("SELECT v FROM rt_dur")
          try {
            val rs = ps.executeQuery()
            try {
              rs.next()
              val v = rs.reader.getDuration(1)
              assertTrue(v == dur)
            } finally rs.close()
          } finally ps.close()
        }
      },
      test("Instant writeParams via setTimestamp") {
        transactor.connect {
          val instant = java.time.Instant.parse("2024-06-15T10:30:00Z")
          Frag.literal("CREATE TABLE rt_inst (v TEXT NOT NULL)").update
          sql"INSERT INTO rt_inst (v) VALUES (${DbValue.DbInstant(instant)})".update
          val ps = summon[DbCon].connection.prepareStatement("SELECT v FROM rt_inst")
          try {
            val rs = ps.executeQuery()
            try {
              rs.next()
              val v = rs.reader.getString(1)
              assertTrue(v != null && v.nonEmpty)
            } finally rs.close()
          } finally ps.close()
        }
      },
      test("Bytes roundtrip") {
        transactor.connect {
          val bytes = Array[Byte](10, 20, 30, 40, 50)
          Frag.literal("CREATE TABLE rt_bytes (v BLOB NOT NULL)").update
          sql"INSERT INTO rt_bytes (v) VALUES (${DbValue.DbBytes(bytes)})".update
          val ps = summon[DbCon].connection.prepareStatement("SELECT v FROM rt_bytes")
          try {
            val rs = ps.executeQuery()
            try {
              rs.next()
              val read = rs.reader.getBytes(1)
              assertTrue(read.sameElements(bytes))
            } finally rs.close()
          } finally ps.close()
        }
      }
    ),
    suite("Frag extension methods")(
      test("frag.query returns decoded rows") {
        transactor.connect {
          Frag.literal("CREATE TABLE ext_query (id INTEGER NOT NULL, name TEXT NOT NULL)").update
          sql"INSERT INTO ext_query VALUES (${DbValue.DbInt(1)}, ${DbValue.DbString("a")})".update
          sql"INSERT INTO ext_query VALUES (${DbValue.DbInt(2)}, ${DbValue.DbString("b")})".update
          val viaExt = sql"SELECT id FROM ext_query ORDER BY id".query[Int]
          assertTrue(viaExt == List(1, 2))
        }
      },
      test("frag.queryOne returns Some for match, None for no match") {
        transactor.connect {
          Frag.literal("CREATE TABLE ext_qone (id INTEGER NOT NULL)").update
          sql"INSERT INTO ext_qone VALUES (${DbValue.DbInt(42)})".update
          val found    = sql"SELECT id FROM ext_qone WHERE id = ${DbValue.DbInt(42)}".queryOne[Int]
          val notFound = sql"SELECT id FROM ext_qone WHERE id = ${DbValue.DbInt(999)}".queryOne[Int]
          assertTrue(found == Maybe(42), notFound.isEmpty)
        }
      },
      test("frag.queryLimit returns at most N rows") {
        transactor.connect {
          Frag.literal("CREATE TABLE ext_qlimit (id INTEGER NOT NULL)").update
          sql"INSERT INTO ext_qlimit VALUES (${DbValue.DbInt(1)})".update
          sql"INSERT INTO ext_qlimit VALUES (${DbValue.DbInt(2)})".update
          sql"INSERT INTO ext_qlimit VALUES (${DbValue.DbInt(3)})".update
          sql"INSERT INTO ext_qlimit VALUES (${DbValue.DbInt(4)})".update
          sql"INSERT INTO ext_qlimit VALUES (${DbValue.DbInt(5)})".update
          val limited = sql"SELECT id FROM ext_qlimit ORDER BY id".queryLimit[Int](2)
          val all     = sql"SELECT id FROM ext_qlimit ORDER BY id".query[Int]
          assertTrue(limited == List(1, 2), all.length == 5)
        }
      },
      test("frag.queryLimit with limit larger than result set returns all") {
        transactor.connect {
          Frag.literal("CREATE TABLE ext_qlimit2 (id INTEGER NOT NULL)").update
          sql"INSERT INTO ext_qlimit2 VALUES (${DbValue.DbInt(1)})".update
          sql"INSERT INTO ext_qlimit2 VALUES (${DbValue.DbInt(2)})".update
          val result = sql"SELECT id FROM ext_qlimit2 ORDER BY id".queryLimit[Int](100)
          assertTrue(result == List(1, 2))
        }
      },
      test("frag.update returns affected row count") {
        transactor.connect {
          Frag.literal("CREATE TABLE ext_upd (id INTEGER NOT NULL)").update
          sql"INSERT INTO ext_upd VALUES (${DbValue.DbInt(1)})".update
          sql"INSERT INTO ext_upd VALUES (${DbValue.DbInt(2)})".update
          val count = Frag.literal("DELETE FROM ext_upd").update
          assertTrue(count == 2)
        }
      },
      test("frag.queryLimit stops early") {
        transactor.connect {
          Frag.literal("CREATE TABLE qlimit_ops (id INTEGER NOT NULL)").update
          sql"INSERT INTO qlimit_ops VALUES (${DbValue.DbInt(1)})".update
          sql"INSERT INTO qlimit_ops VALUES (${DbValue.DbInt(2)})".update
          sql"INSERT INTO qlimit_ops VALUES (${DbValue.DbInt(3)})".update
          val result = sql"SELECT id FROM qlimit_ops ORDER BY id".queryLimit[Int](2)
          assertTrue(result == List(1, 2))
        }
      },
      test("frag.queryLimit with zero returns empty") {
        transactor.connect {
          Frag.literal("CREATE TABLE qlimit_zero (id INTEGER NOT NULL)").update
          sql"INSERT INTO qlimit_zero VALUES (${DbValue.DbInt(1)})".update
          val result = sql"SELECT id FROM qlimit_zero".queryLimit[Int](0)
          assertTrue(result.isEmpty)
        }
      },
      test("frag.queryChunked streams rows as chunks") {
        transactor.connect {
          Frag.literal("CREATE TABLE stream_chunked (id INTEGER NOT NULL)").update
          (1 to 10).foreach(i => sql"INSERT INTO stream_chunked VALUES (${DbValue.DbInt(i)})".update)
          val chunks = sql"SELECT id FROM stream_chunked ORDER BY id".queryChunked[Int](3).runCollect
          assertTrue(
            chunks.isRight,
            chunks.toOption.get.length == 4,
            chunks.toOption.get.map(_.toList) == List(List(1, 2, 3), List(4, 5, 6), List(7, 8, 9), List(10))
          )
        }
      },
      test("frag.queryChunked with chunk size >= row count returns single chunk") {
        transactor.connect {
          Frag.literal("CREATE TABLE stream_single (id INTEGER NOT NULL)").update
          sql"INSERT INTO stream_single VALUES (${DbValue.DbInt(1)})".update
          sql"INSERT INTO stream_single VALUES (${DbValue.DbInt(2)})".update
          val chunks = sql"SELECT id FROM stream_single ORDER BY id".queryChunked[Int](10).runCollect
          assertTrue(
            chunks.toOption.get.length == 1,
            chunks.toOption.get.head.toList == List(1, 2)
          )
        }
      },
      test("frag.queryChunked on empty result emits no chunks") {
        transactor.connect {
          Frag.literal("CREATE TABLE stream_empty (id INTEGER NOT NULL)").update
          val chunks = sql"SELECT id FROM stream_empty".queryChunked[Int](4).runCollect
          assertTrue(chunks.isRight, chunks.toOption.get.isEmpty)
        }
      },
      test("frag.queryChunked streaming is equivalent to query") {
        transactor.connect {
          Frag
            .literal("CREATE TABLE stream_equiv (id INTEGER NOT NULL, name TEXT NOT NULL, email TEXT NOT NULL)")
            .update
          (1 to 7).foreach { i =>
            sql"INSERT INTO stream_equiv VALUES (${DbValue.DbInt(i)}, ${DbValue.DbString(s"u$i")}, ${DbValue.DbString(s"u$i@example.com")})".update
          }
          val streamed     = sql"SELECT id, name, email FROM stream_equiv ORDER BY id".queryChunked[User](2).runCollect
          val materialized = sql"SELECT id, name, email FROM stream_equiv ORDER BY id".query[User]
          assertTrue(
            streamed.isRight,
            streamed.toOption.get.flatMap(_.toList) == materialized
          )
        }
      },
      test("frag.queryStream uses default chunk size and covers all rows") {
        transactor.connect {
          Frag.literal("CREATE TABLE stream_default (id INTEGER NOT NULL)").update
          (1 to 200).foreach(i => sql"INSERT INTO stream_default VALUES (${DbValue.DbInt(i)})".update)
          val chunks = sql"SELECT id FROM stream_default ORDER BY id".queryStream[Int].runCollect
          val all    = sql"SELECT id FROM stream_default ORDER BY id".query[Int]
          assertTrue(chunks.isRight, chunks.toOption.get.flatMap(_.toList) == all)
        }
      },
      test("frag.queryChunked surfaces acquisition failure as Left with exactly one error log") {
        val (tx, conn) = sharedConnTransactor()
        val logger     = new RecordingLogger
        val result     = loggedCon(conn, logger) {
          sql"SELECT id FROM no_such_table_stream".queryChunked[Int](2).runCollect
        }
        assertTrue(
          result.isLeft,
          logger.errors.size == 1,
          logger.successes.isEmpty
        )
      },
      test("frag.queryChunked surfaces row decode failure as Left with exactly one error log") {
        val (tx, conn) = sharedConnTransactor()
        tx.connect {
          Frag.literal("CREATE TABLE stream_badtype (id INTEGER NOT NULL)").update
          sql"INSERT INTO stream_badtype VALUES (${DbValue.DbInt(1)})".update
          ()
        }
        val logger         = new RecordingLogger
        given DbCodec[Int] = failingCodec(derivedIntCodec)
        val result         = loggedCon(conn, logger) {
          sql"SELECT id FROM stream_badtype".queryChunked[Int](1).runCollect
        }
        assertTrue(
          result.isLeft,
          logger.errors.size == 1,
          logger.successes.isEmpty
        )
      },
      test("frag.queryChunked surfaces result-set column mismatch as Left with exactly one error log") {
        val (tx, conn) = sharedConnTransactor()
        try {
          tx.connect {
            Frag.literal("CREATE TABLE stream_short_cols (id INTEGER NOT NULL)").update
            sql"INSERT INTO stream_short_cols VALUES (${DbValue.DbInt(1)})".update
            ()
          }
          val logger = new RecordingLogger
          val result = loggedCon(conn, logger) {
            sql"SELECT id FROM stream_short_cols".queryChunked[User](1).runCollect
          }
          assertTrue(
            result.isLeft,
            logger.errors.size == 1,
            logger.successes.isEmpty,
            logger.errors.head.sql == "SELECT id FROM stream_short_cols"
          )
        } finally conn.close()
      },
      test("frag.queryChunked emits exactly one success log with the decoded row count") {
        val (tx, conn) = sharedConnTransactor()
        tx.connect {
          Frag.literal("CREATE TABLE stream_logged (id INTEGER NOT NULL)").update
          (1 to 5).foreach(i => sql"INSERT INTO stream_logged VALUES (${DbValue.DbInt(i)})".update)
          ()
        }
        val logger = new RecordingLogger
        val result = loggedCon(conn, logger) {
          sql"SELECT id FROM stream_logged ORDER BY id".queryChunked[Int](3).runCollect
        }
        assertTrue(
          result.isRight,
          result.toOption.get.flatMap(_.toList).size == 5,
          logger.successes.size == 1,
          logger.successes.head.rowCount == 5,
          logger.errors.isEmpty
        )
      }
    )
  )
}
