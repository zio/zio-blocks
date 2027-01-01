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
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, DriverManager, SQLException}

/**
 * A failed rollback on real sqlite-jdbc connections, whose `Connection#abort`
 * does nothing.
 */
object SqliteFailedRollbackSpec extends ZIOSpecDefault {
  private val _ = Class.forName("org.sqlite.JDBC")

  /**
   * One pooled physical connection: `close` on the handle leaves it open, as a
   * pool does. With `failRollback`, `rollback` always fails and leaves the
   * transaction open.
   */
  private def pooled(physical: Connection, failRollback: Boolean = true): Connection = {
    val handler = new InvocationHandler {
      def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef = method.getName match {
        case "close"                    => null
        case "rollback" if failRollback => throw new SQLException("rollback failed")
        case _                          =>
          try method.invoke(physical, (if (args == null) Array.empty[AnyRef] else args)*)
          catch { case e: InvocationTargetException => throw e.getCause }
      }
    }
    Proxy
      .newProxyInstance(getClass.getClassLoader, Array(classOf[Connection]), handler)
      .asInstanceOf[Connection]
  }

  private def rows(url: String): List[Int] =
    JdbcTransactor.fromUrl(url, SqlDialect.SQLite).connect(sql"SELECT x FROM t".query[Int])

  private def check(run: JdbcTransactor => Unit) = {
    val file = java.nio.file.Files.createTempFile("failed-rollback", ".db")
    val url  = "jdbc:sqlite:" + file
    JdbcTransactor.fromUrl(url, SqlDialect.SQLite).connect(sql"CREATE TABLE t (x INTEGER)".update)
    val physical = DriverManager.getConnection(url)
    try {
      val error =
        try {
          run(new JdbcTransactor(() => pooled(physical), SqlDialect.SQLite))
          None
        } catch { case e: IllegalStateException => Some(e) }
      val closed = physical.isClosed
      // What the next borrower of a connection that is still open may do.
      if (!closed) physical.setAutoCommit(true)
      // Read before the file is deleted: assertTrue evaluates its arguments late.
      val persisted  = rows(url)
      val suppressed = error.map(_.getSuppressed.toList.map(_.getMessage))
      assertTrue(
        suppressed == Some(List("rollback failed")),
        closed,
        persisted == Nil
      )
    } finally {
      physical.close()
      java.nio.file.Files.deleteIfExists(file)
      ()
    }
  }

  private def signUp(email: String)(using DbTx): Int =
    sql"INSERT INTO signup VALUES ($email)".update

  private val alreadyEnded = "cannot rollback - no transaction is active"

  /**
   * `ON CONFLICT ROLLBACK` makes SQLite end the transaction itself, so the
   * rollback that follows fails although nothing is open and the connection is
   * healthy.
   */
  private def checkAlreadyEnded(run: (JdbcTransactor, DbTx ?=> Unit) => Unit, body: DbTx ?=> Unit) = {
    val file = java.nio.file.Files.createTempFile("ended-transaction", ".db")
    val url  = "jdbc:sqlite:" + file
    JdbcTransactor
      .fromUrl(url, SqlDialect.SQLite)
      .connect(sql"CREATE TABLE signup (email TEXT UNIQUE ON CONFLICT ROLLBACK)".update)
    val physical = DriverManager.getConnection(url)
    try {
      val tx = new JdbcTransactor(() => pooled(physical, failRollback = false), SqlDialect.SQLite)
      tx.transact { signUp("a"); () }
      val error =
        try {
          run(tx, body)
          None
        } catch { case e: SQLException => Some(e) }
      val closed     = physical.isClosed
      val autoCommit = !closed && physical.getAutoCommit
      val next       = scala.util.Try(tx.transact(signUp("b"))).toEither.left.map(_.getMessage)
      val rows       = JdbcTransactor
        .fromUrl(url, SqlDialect.SQLite)
        .connect(sql"SELECT email FROM signup ORDER BY email".query[String])
      val suppressed = error.toList.flatMap(_.getSuppressed.toList.map(_.getMessage))
      assertTrue(
        error.isDefined,
        suppressed.size == 1,
        suppressed.forall(_.contains(alreadyEnded)),
        !closed,
        autoCommit,
        next == Right(1),
        rows == List("a", "b")
      )
    } finally {
      physical.close()
      java.nio.file.Files.deleteIfExists(file)
      ()
    }
  }

  private val duplicate: DbTx ?=> Unit = { signUp("a"); () }

  // The body handles the violation, so the commit is what fails first.
  private val duplicateCaught: DbTx ?=> Unit =
    try { signUp("a"); () }
    catch { case _: SQLException => () }

  /**
   * A block that turns auto-commit on leaves no transaction to roll back. The
   * connection must go back to its pool without one, or later writes are lost.
   */
  private def checkAutoCommitTurnedOn(run: (JdbcTransactor, DbTx ?=> Unit) => Unit, fail: Boolean) = {
    val file = java.nio.file.Files.createTempFile("auto-commit", ".db")
    val url  = "jdbc:sqlite:" + file
    JdbcTransactor.fromUrl(url, SqlDialect.SQLite).connect(sql"CREATE TABLE t (x INTEGER)".update)
    val physical = DriverManager.getConnection(url)
    try {
      val tx     = new JdbcTransactor(() => pooled(physical, failRollback = false), SqlDialect.SQLite)
      val failed = scala.util.Try {
        run(
          tx, {
            summon[DbTx].connection.setAutoCommit(true)
            sql"INSERT INTO t VALUES (1)".update
            if (fail) throw new IllegalStateException("body failed")
          }
        )
      }.isFailure
      val closed = physical.isClosed
      tx.connect(sql"INSERT INTO t VALUES (2)".update)
      val persisted = rows(url)
      assertTrue(failed, !closed, persisted == List(1, 2))
    } finally {
      physical.close()
      java.nio.file.Files.deleteIfExists(file)
      ()
    }
  }

  /** A block catches a duplicate sign-up and goes on writing. */
  private def checkWriteAfterDuplicate(unique: String, succeeds: Boolean, expected: List[String]) = {
    val file = java.nio.file.Files.createTempFile("write-after-duplicate", ".db")
    val xa   = JdbcTransactor.fromUrl("jdbc:sqlite:" + file, SqlDialect.SQLite)
    try {
      xa.connect(Frag.literal(s"CREATE TABLE signup (email TEXT $unique)").update)
      xa.transact { signUp("a"); () }
      val result = scala.util.Try {
        xa.transact {
          signUp("b")
          duplicateCaught
          signUp("c")
        }
      }
      val rows = xa.connect(sql"SELECT email FROM signup ORDER BY email".query[String])
      assertTrue(result.isSuccess == succeeds, rows == expected)
    } finally {
      java.nio.file.Files.deleteIfExists(file)
      ()
    }
  }

  private def insertThenFail()(using DbTx): Unit = {
    sql"INSERT INTO t VALUES (1)".update
    throw new IllegalStateException("body failed")
  }

  def spec: Spec[TestEnvironment, Any] = suite("SqliteFailedRollbackSpec")(
    test("transact closes the physical connection, so the transaction cannot be committed") {
      check(_.transact(insertThenFail()))
    },
    test("transact(isolation, readOnly) closes the physical connection") {
      check(_.transact(TransactionIsolation.Serializable, false)(insertThenFail()))
    },
    test("transact keeps a connection whose transaction SQLite had already ended") {
      checkAlreadyEnded((tx, body) => tx.transact(body), duplicate)
    },
    test("transact(isolation, readOnly) keeps a connection whose transaction SQLite had already ended") {
      checkAlreadyEnded((tx, body) => tx.transact(TransactionIsolation.Serializable, false)(body), duplicate)
    },
    test("transact keeps the connection when the commit and the rollback find no transaction") {
      checkAlreadyEnded((tx, body) => tx.transact(body), duplicateCaught)
    },
    test("transact writes nothing after SQLite ended the transaction and the block caught the error") {
      checkWriteAfterDuplicate("UNIQUE ON CONFLICT ROLLBACK", succeeds = false, List("a"))
    },
    test("transact goes on after a caught error that left the transaction open") {
      checkWriteAfterDuplicate("UNIQUE", succeeds = true, List("a", "b", "c"))
    },
    test("transact leaves no transaction open when a block that turned auto-commit on throws") {
      checkAutoCommitTurnedOn((tx, body) => tx.transact(body), fail = true)
    },
    test("transact leaves no transaction open when a block that turned auto-commit on returns") {
      checkAutoCommitTurnedOn((tx, body) => tx.transact(body), fail = false)
    },
    test("transact(isolation, readOnly) leaves no transaction open after auto-commit was turned on") {
      checkAutoCommitTurnedOn(
        (tx, body) => tx.transact(TransactionIsolation.Serializable, false)(body),
        fail = true
      )
    }
  )
}
