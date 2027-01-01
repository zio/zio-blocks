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

import _root_.zio.*
import _root_.zio.test.*

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.sql.Connection
import java.util.concurrent.CountDownLatch
import scala.collection.mutable.ListBuffer

import org.sqlite.SQLiteConnection

object TransactorZIOSpec extends ZIOSpecDefault {

  private final case class ConnectionState(
    var autoCommit: Boolean = true,
    var closed: Boolean = false,
    var commitCalls: Int = 0,
    var rollbackCalls: Int = 0,
    val autoCommitValues: ListBuffer[Boolean] = ListBuffer.empty,
    var failCommit: Boolean = false,
    var failRollback: Boolean = false,
    var isolation: Int = Connection.TRANSACTION_READ_UNCOMMITTED,
    var readOnly: Boolean = true,
    var setTransactionIsolationCalls: Int = 0,
    var setReadOnlyCalls: Int = 0,
    var failSetTransactionIsolation: Boolean = false,
    var commitStarted: CountDownLatch = null,
    var commitRelease: CountDownLatch = null,
    // Calls that change or end the connection, in order.
    val events: ListBuffer[String] = ListBuffer.empty,
    var failDisableAutoCommit: Boolean = false,
    var failClose: Boolean = false
  )

  private def connection(state: ConnectionState): Connection = {
    val handler = new InvocationHandler {
      override def invoke(proxy: Any, method: Method, args: Array[AnyRef] | Null): AnyRef = {
        method.getName match {
          case name @ ("setAutoCommit" | "setReadOnly" | "setTransactionIsolation") =>
            state.events += s"$name(${args.nn(0)})"
          case name @ ("commit" | "rollback" | "close") => state.events += name
          case _                                        => ()
        }
        method.getName match {
          case "getAutoCommit"           => java.lang.Boolean.valueOf(state.autoCommit)
          case "getTransactionIsolation" => Integer.valueOf(state.isolation)
          case "isReadOnly"              => java.lang.Boolean.valueOf(state.readOnly)
          case "setTransactionIsolation" =>
            state.setTransactionIsolationCalls += 1
            if (state.failSetTransactionIsolation) throw new java.sql.SQLException("isolation not supported")
            state.isolation = args.nn(0).asInstanceOf[java.lang.Integer].intValue()
            null
          case "setReadOnly" =>
            state.setReadOnlyCalls += 1
            state.readOnly = args.nn(0).asInstanceOf[java.lang.Boolean].booleanValue()
            null
          case "setAutoCommit" =>
            val value = args.nn(0).asInstanceOf[java.lang.Boolean].booleanValue()
            if (!value && state.failDisableAutoCommit) throw new java.sql.SQLException("setAutoCommit failed")
            state.autoCommit = value
            state.autoCommitValues += value
            null
          case "commit" =>
            state.commitCalls += 1
            if (state.commitStarted != null) {
              state.commitStarted.countDown()
              state.commitRelease.await()
            }
            if (state.failCommit) throw new java.sql.SQLException("commit failed")
            null
          case "rollback" =>
            state.rollbackCalls += 1
            if (state.failRollback) throw new java.sql.SQLException("rollback failed")
            null
          case "close" =>
            state.closed = true
            if (state.failClose) throw new java.sql.SQLException("close failed")
            null
          case "isClosed"     => java.lang.Boolean.valueOf(state.closed)
          case "unwrap"       => null
          case "isWrapperFor" => java.lang.Boolean.FALSE
          case "toString"     => "TestConnection"
          case "hashCode"     => Integer.valueOf(java.lang.System.identityHashCode(proxy.asInstanceOf[AnyRef]))
          case "equals"       => java.lang.Boolean.valueOf(proxy.asInstanceOf[AnyRef] eq args.nn(0))
          case _              => defaultValue(method.getReturnType)
        }
      }
    }

    Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[Connection]), handler).asInstanceOf[Connection]
  }

  private def defaultValue(returnType: Class[?]): AnyRef =
    if (returnType == java.lang.Boolean.TYPE) java.lang.Boolean.FALSE
    else if (returnType == java.lang.Integer.TYPE) Integer.valueOf(0)
    else if (returnType == java.lang.Long.TYPE) java.lang.Long.valueOf(0L)
    else if (returnType == java.lang.Double.TYPE) java.lang.Double.valueOf(0d)
    else if (returnType == java.lang.Float.TYPE) java.lang.Float.valueOf(0f)
    else if (returnType == java.lang.Short.TYPE) java.lang.Short.valueOf(0.toShort)
    else if (returnType == java.lang.Byte.TYPE) java.lang.Byte.valueOf(0.toByte)
    else null

  private def failedWith(exit: _root_.zio.Exit[Throwable, ?], message: String): Boolean =
    exit match {
      case _root_.zio.Exit.Failure(cause) => cause.failures.headOption.exists(_.getMessage == message)
      case _root_.zio.Exit.Success(_)     => false
    }

  private def throwables(cause: Cause[Any]): List[Throwable] =
    (cause.failures ++ cause.defects).collect { case t: Throwable => t }

  private def suppressedMessages(error: Throwable): List[String] =
    error.getSuppressed.toList.map(_.getMessage)

  private val setupFailure =
    test("transactZIO restores the settings and suppresses a close failure when setAutoCommit(false) fails") {
      val state = ConnectionState(failDisableAutoCommit = true, failClose = true)
      val tx    = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      for {
        exit <- tx.transactZIO(TransactionIsolation.Serializable, readOnly = false)(ZIO.succeed(42)).exit
      } yield assertTrue(
        failedWith(exit, "setAutoCommit failed"),
        exit.causeOption.toList.flatMap(throwables).flatMap(suppressedMessages) == List("close failed"),
        state.isolation == Connection.TRANSACTION_READ_UNCOMMITTED,
        state.readOnly,
        state.autoCommit,
        state.events.count(_ == "close") == 1
      )
    }

  private def busyTimeoutViaPragma(conn: Connection): Int = {
    val st = conn.createStatement()
    try {
      val rs = st.executeQuery("PRAGMA busy_timeout")
      try {
        rs.next()
        rs.getInt(1)
      } finally rs.close()
    } finally st.close()
  }

  private def transactionModeViaConfig(conn: Connection): String = {
    val sqliteConn = conn match {
      case sc: SQLiteConnection => sc
      case other                =>
        if (other.isWrapperFor(classOf[SQLiteConnection])) other.unwrap(classOf[SQLiteConnection])
        else throw new IllegalArgumentException("not a SQLiteConnection")
    }
    sqliteConn.getConnectionConfig.getTransactionMode.toString
  }

  private def withTempSqlite[A](f: String => Task[A]): Task[A] =
    ZIO.scoped {
      for {
        tmp <- ZIO.attempt(java.nio.file.Files.createTempFile("tzio-sec", ".db"))
        path = tmp.toAbsolutePath.toString
        res <- f(path).ensuring(ZIO.succeed {
                 try java.nio.file.Files.deleteIfExists(tmp)
                 catch { case _: Throwable => () }
                 try java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(path + "-wal"))
                 catch { case _: Throwable => () }
                 try java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(path + "-shm"))
                 catch { case _: Throwable => () }
                 try java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(path + "-journal"))
                 catch { case _: Throwable => () }
               })
      } yield res
    }

  def spec: Spec[TestEnvironment, Any] = suite("TransactorZIOSpec")(
    setupFailure,
    test("transactZIO rolls back when commit fails after a successful body") {
      val state                                               = ConnectionState(failCommit = true)
      val transactor                                          = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      val program: DbTx ?=> _root_.zio.ZIO[Any, Nothing, Int] = _root_.zio.ZIO.succeed(42)

      for {
        exit <- transactor.transactZIO(program).exit
      } yield assertTrue(
        exit.isFailure,
        state.commitCalls == 1,
        state.rollbackCalls == 1,
        state.closed,
        state.autoCommit,
        state.autoCommitValues.toList == List(false, true)
      )
    },
    test("transactZIO commits once on success without rollback") {
      val state                                               = ConnectionState()
      val transactor                                          = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      val program: DbTx ?=> _root_.zio.ZIO[Any, Nothing, Int] = _root_.zio.ZIO.succeed(42)

      for {
        value <- transactor.transactZIO(program)
      } yield assertTrue(
        value == 42,
        state.commitCalls == 1,
        state.rollbackCalls == 0,
        state.closed,
        state.autoCommit,
        state.autoCommitValues.toList == List(false, true)
      )
    },
    test("transactZIO propagates isolation setup failure and closes the connection") {
      val state                                               = ConnectionState(failSetTransactionIsolation = true)
      val transactor                                          = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      var bodyRan                                             = false
      val program: DbTx ?=> _root_.zio.ZIO[Any, Nothing, Int] = {
        bodyRan = true
        _root_.zio.ZIO.succeed(42)
      }

      for {
        exit <- transactor.transactZIO(TransactionIsolation.Serializable, readOnly = false)(program).exit
      } yield assertTrue(
        exit.isFailure,
        !bodyRan,
        state.closed,
        state.commitCalls == 0,
        state.rollbackCalls == 0,
        state.setTransactionIsolationCalls == 1,
        failedWith(exit, "isolation not supported")
      )
    },
    test("transactZIO rolls back and restores settings when the body throws while being built") {
      val state                                               = ConnectionState()
      val transactor                                          = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      val program: DbTx ?=> _root_.zio.ZIO[Any, Nothing, Int] =
        throw new IllegalStateException("thrown while building the body")

      for {
        exit <- transactor.transactZIO(program).exit
      } yield assertTrue(
        exit.isFailure,
        exit.causeOption.exists(_.isDie),
        state.commitCalls == 0,
        state.rollbackCalls == 1,
        state.closed,
        state.autoCommit,
        state.autoCommitValues.toList == List(false, true)
      )
    },
    test("transactZIO rolls back and restores settings when interrupted") {
      val state      = ConnectionState()
      val transactor = new TransactorZIO(() => connection(state), SqlDialect.SQLite)

      for {
        started <- Promise.make[Nothing, Unit]
        fiber   <- transactor.transactZIO {
                   started.succeed(()) *> ZIO.never
                 }.fork
        _ <- started.await
        _ <- fiber.interrupt
      } yield assertTrue(
        state.commitCalls == 0,
        state.rollbackCalls == 1,
        state.closed,
        state.autoCommit,
        state.autoCommitValues.toList == List(false, true)
      )
    },
    test("transactZIO rolls back when interrupted after the body succeeds while commit is running") {
      val started    = new CountDownLatch(1)
      val release    = new CountDownLatch(1)
      val state      = ConnectionState(commitStarted = started, commitRelease = release)
      val transactor = new TransactorZIO(() => connection(state), SqlDialect.SQLite)

      for {
        fiber <- transactor.transactZIO(ZIO.succeed(42)).fork
        _     <- ZIO.attemptBlocking(started.await())
        _     <- fiber.interruptFork
        _     <- ZIO.succeed(release.countDown())
        _     <- fiber.await
      } yield assertTrue(
        state.commitCalls == 1,
        state.rollbackCalls == 1,
        state.closed,
        state.autoCommit,
        state.autoCommitValues.toList == List(false, true)
      )
    },
    test("transactZIO rolls back rows when a statement throws while building the body") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val tx = TransactorZIO.fromUrl(s"jdbc:sqlite:$path", SqlDialect.SQLite)
          for {
            _ <- tx.transactZIO {
                   ZIO.attemptBlocking(sql"CREATE TABLE tx_eager (x INTEGER NOT NULL)".update)
                 }
            exit <- tx.transactZIO {
                      sql"INSERT INTO tx_eager VALUES (1)".update
                      sql"INSERT INTO tx_eager VALUES (NULL)".update
                      ZIO.unit
                    }.exit
            rows <- tx.connect(sql"SELECT x FROM tx_eager ORDER BY x".query[Int])
          } yield assertTrue(exit.isFailure, rows.isEmpty)
        }
    },
    test("transactZIO rolls back rows when interrupted") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val tx = TransactorZIO.fromUrl(s"jdbc:sqlite:$path", SqlDialect.SQLite)
          for {
            _ <- tx.transactZIO {
                   ZIO.attemptBlocking(sql"CREATE TABLE tx_interrupt (x INTEGER NOT NULL)".update)
                 }
            started <- Promise.make[Nothing, Unit]
            fiber   <- tx.transactZIO {
                       ZIO.attemptBlocking(sql"INSERT INTO tx_interrupt VALUES (1)".update) *>
                         started.succeed(()) *>
                         ZIO.never
                     }.fork
            _    <- started.await
            _    <- fiber.interrupt
            rows <- tx.connect(sql"SELECT x FROM tx_interrupt ORDER BY x".query[Int])
          } yield assertTrue(rows.isEmpty)
        }
    },
    test("connectZIO configures SQLite busy_timeout and IMMEDIATE transaction mode") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val tx = TransactorZIO.fromUrl(s"jdbc:sqlite:$path", SqlDialect.SQLite)
          tx.connectZIO {
            ZIO.attemptBlocking {
              val conn = summon[DbCon].connection match {
                case jc: JdbcConnection => jc.underlying
                case other              => throw new IllegalStateException(s"unexpected $other")
              }
              val busy = busyTimeoutViaPragma(conn)
              val mode = transactionModeViaConfig(conn)
              assertTrue(busy == 5000, mode == "IMMEDIATE")
            }
          }
        }
    },
    test("transactZIO configures SQLite busy_timeout and IMMEDIATE transaction mode") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val tx = TransactorZIO.fromUrl(s"jdbc:sqlite:$path", SqlDialect.SQLite)
          tx.transactZIO {
            ZIO.attemptBlocking {
              val conn = summon[DbTx].connection match {
                case jc: JdbcConnection => jc.underlying
                case other              => throw new IllegalStateException(s"unexpected $other")
              }
              val busy = busyTimeoutViaPragma(conn)
              val mode = transactionModeViaConfig(conn)
              assertTrue(busy == 5000, mode == "IMMEDIATE")
            }
          }
        }
    },
    test("connectZIO closes connection when the body fails") {
      val state                                               = ConnectionState()
      val transactor                                          = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      val program: DbCon ?=> _root_.zio.ZIO[Any, String, Int] = _root_.zio.ZIO.fail("boom")
      for {
        exit <- transactor.connectZIO(program).exit
      } yield assertTrue(exit.isFailure, state.closed)
    },
    test("transactZIO preserves driver isolation and readOnly defaults") {
      val state                                                          = ConnectionState()
      val conn                                                           = connection(state)
      val transactor                                                     = new TransactorZIO(() => conn, SqlDialect.SQLite)
      val program: DbTx ?=> _root_.zio.ZIO[Any, Nothing, (Int, Boolean)] =
        _root_.zio.ZIO.succeed((conn.getTransactionIsolation, conn.isReadOnly))

      for {
        result <- transactor.transactZIO(program)
      } yield assertTrue(
        result == (Connection.TRANSACTION_READ_UNCOMMITTED, true),
        state.setTransactionIsolationCalls == 0,
        state.setReadOnlyCalls == 0,
        state.commitCalls == 1,
        state.rollbackCalls == 0,
        state.closed,
        state.autoCommit,
        state.autoCommitValues.toList == List(false, true)
      )
    }
  )
}
