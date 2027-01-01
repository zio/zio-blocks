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
    // How often close() handed the connection back to its pool: an aborted
    // connection is discarded instead.
    var returned: Int = 0,
    var aborted: Boolean = false,
    var failDisableAutoCommit: Boolean = false,
    var failClose: Boolean = false
  )

  private def connection(state: ConnectionState): Connection = {
    val handler = new InvocationHandler {
      override def invoke(proxy: Any, method: Method, args: Array[AnyRef] | Null): AnyRef = {
        method.getName match {
          case name @ ("setAutoCommit" | "setReadOnly" | "setTransactionIsolation") =>
            state.events += s"$name(${args.nn(0)})"
          case name @ ("commit" | "rollback" | "abort" | "close") => state.events += name
          case _                                                  => ()
        }
        method.getName match {
          case "abort" =>
            args.nn(0).asInstanceOf[java.util.concurrent.Executor].execute(() => state.aborted = true)
            null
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
            if (!state.aborted) state.returned += 1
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

  /** What must happen to a connection whose rollback failed. */
  private def discarded(state: ConnectionState): Boolean =
    state.events.toList.dropWhile(_ != "rollback") == List("rollback", "abort", "close") && state.returned == 0

  private val failedRollback = suite("failed rollback")(
    test("after a failed body keeps the body error primary and discards the connection") {
      val state = ConnectionState(failRollback = true)
      val tx    = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      for {
        exit <- tx.transactZIO(ZIO.fail(new IllegalStateException("body failed"))).exit
      } yield assertTrue(
        exit.causeOption.map(c => c.failures.map(_.getMessage)) == Some(List("body failed")),
        exit.causeOption.map(c => c.defects) == Some(Nil),
        exit.causeOption.toList.flatMap(throwables).flatMap(suppressedMessages) == List("rollback failed"),
        state.commitCalls == 0,
        discarded(state)
      )
    },
    test("after a defect keeps the defect primary and discards the connection") {
      val state = ConnectionState(failRollback = true)
      val tx    = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      for {
        exit <- tx.transactZIO(ZIO.die(new IllegalStateException("body died"))).exit
      } yield assertTrue(
        exit.causeOption.map(c => c.defects.map(_.getMessage)) == Some(List("body died")),
        exit.causeOption.toList.flatMap(throwables).flatMap(suppressedMessages) == List("rollback failed"),
        discarded(state)
      )
    },
    test("after a typed error that is not a Throwable reports the rollback failure as a defect") {
      val state = ConnectionState(failRollback = true)
      val tx    = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      for {
        either <- tx.transactZIO(ZIO.fail("over the limit")).either
        state2  = ConnectionState(failRollback = true)
        tx2     = new TransactorZIO(() => connection(state2), SqlDialect.SQLite)
        exit   <- tx2.transactZIO(ZIO.fail("over the limit")).exit
      } yield assertTrue(
        either == Left("over the limit"),
        exit.causeOption.map(_.failures) == Some(List("over the limit")),
        exit.causeOption.map(_.defects.map(_.getMessage)) == Some(List("rollback failed")),
        discarded(state),
        discarded(state2)
      )
    },
    test("after a failed commit keeps the commit error primary and discards the connection") {
      val state = ConnectionState(failCommit = true, failRollback = true)
      val tx    = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      for {
        exit <- tx.transactZIO(ZIO.succeed(42)).exit
      } yield assertTrue(
        exit.causeOption.map(c => c.failures.map(_.getMessage)) == Some(List("commit failed")),
        exit.causeOption.toList.flatMap(throwables).flatMap(suppressedMessages) == List("rollback failed"),
        state.rollbackCalls == 1,
        discarded(state)
      )
    },
    test("after an interruption discards the connection and reports the rollback failure") {
      val state = ConnectionState(failRollback = true)
      val tx    = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      for {
        started <- Promise.make[Nothing, Unit]
        fiber   <- tx.transactZIO(started.succeed(()) *> ZIO.never).fork
        _       <- started.await
        exit    <- fiber.interrupt
      } yield assertTrue(
        exit.causeOption.exists(_.isInterrupted),
        exit.causeOption.map(_.defects.map(_.getMessage)) == Some(List("rollback failed")),
        state.commitCalls == 0,
        discarded(state)
      )
    },
    test("with an isolation level restores no setting on the discarded connection") {
      val state = ConnectionState(failRollback = true)
      val tx    = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      for {
        exit <- tx
                  .transactZIO(TransactionIsolation.Serializable, readOnly = false)(
                    ZIO.fail(new IllegalStateException("body failed"))
                  )
                  .exit
      } yield assertTrue(exit.isFailure, discarded(state))
    },
    test("in the blocking transact discards the connection") {
      val state              = ConnectionState(failRollback = true)
      val tx                 = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      val body: DbTx ?=> Int = throw new IllegalStateException("body failed")
      for {
        exit <- tx.transact(body).exit
      } yield assertTrue(
        exit.causeOption.toList.flatMap(throwables).flatMap(suppressedMessages) == List("rollback failed"),
        discarded(state)
      )
    },
    test("that succeeds restores auto-commit and returns the connection to its pool") {
      val state = ConnectionState()
      val tx    = new TransactorZIO(() => connection(state), SqlDialect.SQLite)
      for {
        either <- tx.transactZIO(ZIO.fail("over the limit")).either
      } yield assertTrue(
        either == Left("over the limit"),
        state.events.toList == List("setAutoCommit(false)", "rollback", "setAutoCommit(true)", "close"),
        state.returned == 1
      )
    }
  )

  /**
   * One pooled physical connection: `close` on the handle leaves it open, as a
   * pool does. With `failRollback`, `rollback` always fails and leaves the
   * transaction open.
   */
  private def pooled(physical: Connection, failRollback: Boolean): Connection = {
    val handler = new InvocationHandler {
      override def invoke(proxy: Any, method: Method, args: Array[AnyRef] | Null): AnyRef =
        method.getName match {
          case "close"                    => null
          case "rollback" if failRollback => throw new java.sql.SQLException("rollback failed")
          case _                          =>
            try method.invoke(physical, (if (args == null) Array.empty[AnyRef] else args.nn)*)
            catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause.nn }
        }
    }
    Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[Connection]), handler).asInstanceOf[Connection]
  }

  // sqlite-jdbc's Connection#abort does nothing, so this needs the real driver.
  private val sqliteFailedRollback =
    test("transactZIO closes a pooled SQLite connection whose rollback failed") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val url   = s"jdbc:sqlite:$path"
          val plain = TransactorZIO.fromUrl(url, SqlDialect.SQLite)
          ZIO.acquireReleaseWith(ZIO.attempt(java.sql.DriverManager.getConnection(url)))(c => ZIO.succeed(c.close())) {
            physical =>
              val tx = new TransactorZIO(() => pooled(physical, failRollback = true), SqlDialect.SQLite)
              for {
                _    <- plain.connect(sql"CREATE TABLE t (x INTEGER)".update)
                exit <- tx.transactZIO {
                          ZIO.attemptBlocking(sql"INSERT INTO t VALUES (1)".update) *>
                            ZIO.fail(new IllegalStateException("body failed"))
                        }.exit
                closed = physical.isClosed
                // What the next borrower of a connection that is still open may do.
                _    <- ZIO.attempt(physical.setAutoCommit(true)).unless(closed)
                rows <- plain.connect(sql"SELECT x FROM t".query[Int])
              } yield assertTrue(exit.isFailure, closed, rows == Nil)
          }
        }
    }

  // ON CONFLICT ROLLBACK makes SQLite end the transaction itself, so the
  // rollback that follows fails although the connection is healthy.
  private val sqliteAlreadyEnded =
    test("transactZIO keeps a pooled SQLite connection whose transaction SQLite had already ended") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val url   = s"jdbc:sqlite:$path"
          val plain = TransactorZIO.fromUrl(url, SqlDialect.SQLite)
          ZIO.acquireReleaseWith(ZIO.attempt(java.sql.DriverManager.getConnection(url)))(c => ZIO.succeed(c.close())) {
            physical =>
              val tx = new TransactorZIO(() => pooled(physical, failRollback = false), SqlDialect.SQLite)

              def signUp(email: String): Task[Int] =
                tx.transactZIO[Any, Throwable, Int](ZIO.attemptBlocking(sql"INSERT INTO signup VALUES ($email)".update))

              for {
                _          <- plain.connect(sql"CREATE TABLE signup (email TEXT UNIQUE ON CONFLICT ROLLBACK)".update)
                _          <- signUp("a")
                first      <- signUp("a").either
                errors      = first.left.toOption.toList
                closed      = physical.isClosed
                autoCommit <- ZIO.attempt(physical.getAutoCommit)
                next       <- signUp("b").either
                rows       <- plain.connect(sql"SELECT email FROM signup ORDER BY email".query[String])
              } yield assertTrue(
                errors.flatMap(suppressedMessages).size == 1,
                errors.flatMap(suppressedMessages).forall(_.contains("cannot rollback - no transaction is active")),
                !closed,
                autoCommit,
                next.left.map(_.getMessage) == Right(1),
                rows == List("a", "b")
              )
          }
        }
    }

  private val sqliteWriteAfterEnded =
    test("transactZIO writes nothing after SQLite ended the transaction and the body caught the error") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val tx = TransactorZIO.fromUrl(s"jdbc:sqlite:$path", SqlDialect.SQLite)
          for {
            _    <- tx.connect(sql"CREATE TABLE signup (email TEXT UNIQUE ON CONFLICT ROLLBACK)".update)
            _    <- tx.connect(sql"INSERT INTO signup VALUES ('a')".update)
            exit <- tx.transactZIO {
                      ZIO.attemptBlocking {
                        try { sql"INSERT INTO signup VALUES ('a')".update; () }
                        catch { case _: java.sql.SQLException => () }
                        sql"INSERT INTO signup VALUES ('c')".update
                      }
                    }.exit
            rows <- tx.connect(sql"SELECT email FROM signup ORDER BY email".query[String])
          } yield assertTrue(exit.isFailure, rows == List("a"))
        }
    }

  // A real connection on which ROLLBACK TO SAVEPOINT fails.
  private def failingRollbackTo(physical: Connection): Connection = {
    def proxy[A](iface: Class[A], target: AnyRef)(f: (Method, AnyRef) => AnyRef): A = {
      val handler = new InvocationHandler {
        override def invoke(p: Any, method: Method, args: Array[AnyRef] | Null): AnyRef = {
          val actualArgs = if (args == null) Array.empty[AnyRef] else args.nn
          if (method.getName == "execute" && actualArgs.head.toString.startsWith("ROLLBACK TO"))
            throw new java.sql.SQLException("rollback to savepoint failed")
          try f(method, method.invoke(target, actualArgs*))
          catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause.nn }
        }
      }
      Proxy.newProxyInstance(getClass.getClassLoader, Array[Class[?]](iface), handler).asInstanceOf[A]
    }
    proxy(classOf[Connection], physical) { (method, result) =>
      if (method.getName == "createStatement") proxy(classOf[java.sql.Statement], result)((_, r) => r)
      else result
    }
  }

  private val sqliteFailedRollbackTo =
    test("transactZIO rolls back when a nested ROLLBACK TO SAVEPOINT failed") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val url   = s"jdbc:sqlite:$path"
          val plain = TransactorZIO.fromUrl(url, SqlDialect.SQLite)
          val tx    = new TransactorZIO(
            () => failingRollbackTo(java.sql.DriverManager.getConnection(url)),
            SqlDialect.SQLite
          )
          for {
            _    <- plain.connect(sql"CREATE TABLE t (x INTEGER)".update)
            exit <- tx.transactZIO {
                      ZIO.attemptBlocking {
                        sql"INSERT INTO t VALUES (1)".update
                        try
                          summon[DbTx].transact {
                            sql"INSERT INTO t VALUES (2)".update
                            throw new IllegalStateException("nested failed")
                          }
                        catch { case _: IllegalStateException => () }
                      }
                    }.exit
            rows <- plain.connect(sql"SELECT x FROM t".query[Int])
          } yield assertTrue(exit.isFailure, rows == Nil)
        }
    }

  // A body that turns auto-commit on leaves no transaction to roll back.
  private def sqliteAutoCommitTurnedOn(fail: Boolean) =
    test(s"transactZIO leaves no transaction open after auto-commit was turned on (body fails: $fail)") {
      ZIO.attempt(Class.forName("org.sqlite.JDBC")) *>
        withTempSqlite { path =>
          val url   = s"jdbc:sqlite:$path"
          val plain = TransactorZIO.fromUrl(url, SqlDialect.SQLite)
          ZIO.acquireReleaseWith(ZIO.attempt(java.sql.DriverManager.getConnection(url)))(c => ZIO.succeed(c.close())) {
            physical =>
              val tx = new TransactorZIO(() => pooled(physical, failRollback = false), SqlDialect.SQLite)
              for {
                _    <- plain.connect(sql"CREATE TABLE t (x INTEGER)".update)
                exit <- tx.transactZIO {
                          ZIO.attemptBlocking {
                            summon[DbTx].connection.setAutoCommit(true)
                            sql"INSERT INTO t VALUES (1)".update
                          } *> ZIO.when(fail)(ZIO.fail(new IllegalStateException("body failed")))
                        }.exit
                closed = physical.isClosed
                _     <- tx.connect(sql"INSERT INTO t VALUES (2)".update)
                rows  <- plain.connect(sql"SELECT x FROM t".query[Int])
              } yield assertTrue(exit.isFailure, !closed, rows == List(1, 2))
          }
        }
    }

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
    failedRollback,
    sqliteFailedRollback,
    sqliteAlreadyEnded,
    sqliteFailedRollbackTo,
    sqliteWriteAfterEnded,
    sqliteAutoCommitTurnedOn(fail = true),
    sqliteAutoCommitTurnedOn(fail = false),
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
