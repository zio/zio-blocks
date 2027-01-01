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

import zio._
import java.sql.Connection

/**
 * A transactor whose methods return ZIO effects. `connect` and `transact` run a
 * synchronous block, as [[zio.blocks.sql.JdbcTransactor]] does, on ZIO's
 * blocking thread pool. `connectZIO` and `transactZIO` take a block that
 * returns a ZIO effect, so database work can mix with other effects; they
 * bracket the connection with `ZIO.acquireRelease` or `ZIO.acquireReleaseExit`,
 * so it is closed when the effect ends, fails or is interrupted. Each call
 * opens a new connection from the connection factory.
 *
 * {{{
 * import zio._
 * import zio.blocks.sql._
 *
 * val db = java.nio.file.Files.createTempFile("shop", ".db")
 * val tx = TransactorZIO.fromUrl("jdbc:sqlite:" + db, SqlDialect.SQLite)
 *
 * val program: Task[List[String]] = for {
 *   _     <- tx.transact {
 *              sql"CREATE TABLE customer (name TEXT)".update
 *              sql"INSERT INTO customer VALUES ('Ada'), ('Grace')".update
 *            }
 *   names <- tx.connect(sql"SELECT name FROM customer ORDER BY name".query[String])
 * } yield names
 * // program succeeds with List(Ada, Grace)
 * }}}
 *
 * @param connectionFactory
 *   opens a new JDBC connection; called once per `connect`, `transact`,
 *   `connectZIO` or `transactZIO`
 * @param dialect
 *   the [[zio.blocks.sql.SqlDialect]] that fragments are rendered for
 * @param logger
 *   receives statement events; [[zio.blocks.sql.SqlLogger.noop]] by default
 * @see
 *   [[https://zioblocks.com/reference/sql/transactor-zio/ TransactorZIO]]
 */
class TransactorZIO(
  connectionFactory: () => Connection,
  val dialect: SqlDialect,
  val logger: SqlLogger = SqlLogger.noop
) {

  /** Runs the synchronous `connect` and `transact`. */
  private val underlying = new JdbcTransactor(connectionFactory, dialect, logger)

  /**
   * Returns an effect that opens a connection, runs `f` with it as the given
   * [[zio.blocks.sql.DbCon]] on the blocking thread pool, and closes it; a
   * throw from `f` becomes the effect's failure. It runs through
   * [[zio.blocks.sql.JdbcTransactor]], so SQLite connections get its busy
   * timeout and `IMMEDIATE` transactions.
   *
   * {{{
   * import zio._
   * import zio.blocks.sql._
   *
   * val tx = TransactorZIO.fromUrl("jdbc:sqlite::memory:", SqlDialect.SQLite)
   *
   * val total: Task[Int] = tx.connect {
   *   sql"CREATE TABLE refund (amount INTEGER)".update
   *   sql"INSERT INTO refund VALUES (15), (5)".update
   *   sql"SELECT sum(amount) FROM refund".queryOne[Int].getOrElse(0)
   * }
   * // total succeeds with 20
   * }}}
   */
  def connect[A](f: DbCon ?=> A): Task[A] =
    ZIO.attemptBlocking(underlying.connect(f))

  /**
   * Returns an effect that runs `f` in a transaction on the blocking thread
   * pool, through `JdbcTransactor#transact`: auto-commit off, commit when `f`
   * returns, roll back when it throws, and the exception becomes the effect's
   * failure. The driver's isolation level and read-only flag are left as they
   * are.
   *
   * {{{
   * import zio._
   * import zio.blocks.sql._
   *
   * val db = java.nio.file.Files.createTempFile("shipping", ".db")
   * val tx = TransactorZIO.fromUrl("jdbc:sqlite:" + db, SqlDialect.SQLite)
   *
   * val program = for {
   *   _      <- tx.connect(sql"CREATE TABLE shipment (id INTEGER)".update)
   *   failed <- tx.transact {
   *               sql"INSERT INTO shipment VALUES (1)".update
   *               throw new IllegalStateException("carrier unavailable")
   *             }.either
   *   count  <- tx.connect(sql"SELECT count(*) FROM shipment".queryOne[Int].getOrElse(0))
   * } yield (failed, count)
   * // program succeeds with (Left(java.lang.IllegalStateException: carrier unavailable),0)
   * }}}
   */
  def transact[A](f: DbTx ?=> A): Task[A] =
    ZIO.attemptBlocking(underlying.transact(f))

  /**
   * Like `transact(f)`, with the isolation level and read-only flag set for the
   * transaction and restored afterwards, as
   * `JdbcTransactor#transact(isolation, readOnly)` does. A failure to set the
   * read-only flag is ignored.
   */
  def transact[A](isolation: TransactionIsolation, readOnly: Boolean)(f: DbTx ?=> A): Task[A] =
    ZIO.attemptBlocking(underlying.transact(isolation, readOnly)(f))

  /**
   * Returns an effect that opens a connection with `ZIO.acquireRelease`, runs
   * the effect `f` builds with the connection as the given
   * [[zio.blocks.sql.DbCon]], and closes the connection when that effect ends,
   * fails or is interrupted. Only opening and closing run on the blocking pool:
   * wrap each statement in `ZIO.attemptBlocking`.
   *
   * {{{
   * import zio._
   * import zio.blocks.sql._
   *
   * val tx = TransactorZIO.fromUrl("jdbc:sqlite::memory:", SqlDialect.SQLite)
   *
   * val program: ZIO[Any, Throwable, Int] = tx.connectZIO {
   *   for {
   *     _ <- ZIO.attemptBlocking(sql"CREATE TABLE visit (page TEXT)".update)
   *     _ <- ZIO.attemptBlocking(sql"INSERT INTO visit VALUES ('/'), ('/cart')".update)
   *     n <- ZIO.attemptBlocking(sql"SELECT count(*) FROM visit".queryOne[Int].getOrElse(0))
   *   } yield n
   * }
   * // program succeeds with 2
   * }}}
   *
   * On SQLite, the connection gets the same busy timeout and `IMMEDIATE`
   * transaction mode as `connect`.
   */
  def connectZIO[R, E, A](f: DbCon ?=> ZIO[R, E, A]): ZIO[R, E | Throwable, A] =
    ZIO.scoped[R] {
      ZIO
        .acquireRelease(ZIO.attemptBlocking(JdbcTransactor.openConnection(connectionFactory, dialect))) { dbConn =>
          ZIO.attemptBlocking(dbConn.close()).ignore
        }
        .flatMap { dbConn =>
          val con = new DbCon {
            val connection: DbConnection = dbConn
            val dialect: SqlDialect      = TransactorZIO.this.dialect
            val logger: SqlLogger        = TransactorZIO.this.logger
          }
          f(using con)
        }
    }

  /**
   * Returns an effect that opens a connection with `ZIO.acquireReleaseExit`,
   * turns auto-commit off, runs the effect `f` builds with the connection as
   * the given [[zio.blocks.sql.DbTx]], and commits when that effect succeeds.
   * It rolls back before restoring auto-commit and closing the connection when
   * the body fails, dies, throws while being built or is interrupted. The
   * driver's isolation level and read-only flag are left as they are. Wrap each
   * statement in `ZIO.attemptBlocking`.
   *
   * {{{
   * import zio._
   * import zio.blocks.sql._
   *
   * val db = java.nio.file.Files.createTempFile("payments", ".db")
   * val tx = TransactorZIO.fromUrl("jdbc:sqlite:" + db, SqlDialect.SQLite)
   *
   * def charge(amount: Int): ZIO[Any, Throwable | String, Int] =
   *   tx.transactZIO {
   *     for {
   *       _ <- ZIO.attemptBlocking(sql"INSERT INTO payment VALUES (\$amount)".update)
   *       _ <- ZIO.when(amount > 100)(ZIO.fail("over the limit"))
   *     } yield amount
   *   }
   *
   * val program = for {
   *   _       <- tx.connect(sql"CREATE TABLE payment (amount INTEGER)".update)
   *   small   <- charge(40).either
   *   large   <- charge(500).either
   *   amounts <- tx.connect(sql"SELECT amount FROM payment".query[Int])
   * } yield (small, large, amounts)
   * // program succeeds with (Right(40),Left(over the limit),List(40))
   * }}}
   *
   * On SQLite, the connection gets the same 5-second busy timeout and
   * `IMMEDIATE` transaction mode as `transact`.
   *
   * The body is evaluated lazily, and the transaction is rolled back before
   * auto-commit is restored when `f` throws while building its effect, fails,
   * dies, or is interrupted (for example by `timeout`), and when the commit
   * fails.
   *
   * A failed rollback is handled as in
   * `JdbcTransactor#transact(isolation, readOnly)`: the original error stays
   * the effect's error and, if it is a `Throwable`, gets the rollback failure
   * as suppressed. If the connection had to be discarded and there is no such
   * error (a typed error that is not a `Throwable`, or an interruption), the
   * rollback failure is added to the effect's cause as a defect instead.
   */
  def transactZIO[R, E, A](f: DbTx ?=> ZIO[R, E, A]): ZIO[R, E | Throwable, A] =
    transactZIOInternal(None, None)(f)

  /**
   * Like `transactZIO(f)`, with the isolation level and read-only flag set for
   * the transaction and the previous values restored afterwards. A failure to
   * set the isolation level fails the effect before `f` runs, and closes the
   * connection; a failure to set the read-only flag is ignored.
   */
  def transactZIO[R, E, A](isolation: TransactionIsolation, readOnly: Boolean)(
    f: DbTx ?=> ZIO[R, E, A]
  ): ZIO[R, E | Throwable, A] =
    transactZIOInternal(Some(isolation), Some(readOnly))(f)

  /** Both `transactZIO` overloads; `None` leaves that setting alone. */
  private def transactZIOInternal[R, E, A](
    isolation: Option[TransactionIsolation],
    readOnly: Option[Boolean]
  )(f: DbTx ?=> ZIO[R, E, A]): ZIO[R, E | Throwable, A] =
    ZIO.scoped[R] {
      ZIO
        .acquireReleaseExit(ZIO.attemptBlocking {
          val dbConn = JdbcTransactor.openConnection(connectionFactory, dialect)
          val conn   = dbConn.underlying
          try {
            val prevAutoCommit = conn.getAutoCommit
            val prevIsolation  = isolation.map(_ => conn.getTransactionIsolation)
            val prevReadOnly   = readOnly.map(_ =>
              try conn.isReadOnly
              catch { case _: Throwable => false }
            )
            // Fail fast: isolation failures must propagate (do not swallow).
            isolation.foreach(iso => conn.setTransactionIsolation(iso.jdbcLevel))
            // Intentionally swallow readOnly failures: SQLite (and some other
            // drivers) throw on setReadOnly even though transactions still work;
            // keep best-effort semantics for this flag only, as in JdbcTransactor.
            readOnly.foreach(ro =>
              try conn.setReadOnly(ro)
              catch { case _: Throwable => () }
            )
            // Fail fast: if autoCommit cannot be disabled, do not run the body
            // outside a transaction.
            try conn.setAutoCommit(false)
            catch {
              case e: Throwable =>
                restoreSettings(conn, prevAutoCommit, prevIsolation, prevReadOnly)
                throw e
            }
            dbConn.detectEndedTransaction = dialect == SqlDialect.SQLite
            (
              conn,
              dbConn,
              prevAutoCommit,
              prevIsolation,
              prevReadOnly,
              new java.util.concurrent.atomic.AtomicBoolean(false)
            )
          } catch {
            case e: Throwable =>
              // Setup failed before the acquire completed, so the release
              // finalizer is not registered; close the connection here.
              try conn.close()
              catch { case ce: Throwable => if (ce ne e) e.addSuppressed(ce) }
              throw e
          }
        }) { case ((conn, dbConn, prevAutoCommit, prevIsolation, prevReadOnly, committed), exit) =>
          ZIO
            .blocking(ZIO.succeed {
              // Anything uncommitted is rolled back before auto-commit is
              // restored, since changing auto-commit commits an open
              // transaction. A discarded connection is only closed.
              val failedRollback =
                if (committed.get()) None else JdbcTransactor.rollbackOrAbort(conn)
              if (!failedRollback.exists(_.discarded))
                restoreSettings(conn, prevAutoCommit, prevIsolation, prevReadOnly)
              try dbConn.close()
              catch { case _: Throwable => () }
              failedRollback
            })
            .flatMap {
              case Some(failed) => reportRollbackFailure(exit, failed)
              case None         => ZIO.unit
            }
        }
        .flatMap { case (_, dbConn, _, _, _, committed) =>
          val tx = new DbTx {
            val connection: DbConnection                = dbConn
            val dialect: SqlDialect                     = TransactorZIO.this.dialect
            val logger: SqlLogger                       = TransactorZIO.this.logger
            override var currentDepth: Int              = 0
            override def savepoint(name: String): Unit  = dbConn.savepoint(name)
            override def release(name: String): Unit    = dbConn.release(name)
            override def rollbackTo(name: String): Unit = dbConn.rollbackTo(name)
          }
          ZIO.suspendSucceed(f(using tx)).flatMap { value =>
            // A failed commit leaves `committed` unset, so release rolls back.
            ZIO
              .attemptBlocking(dbConn.commit())
              .as(value)
              .flatMap(value => ZIO.succeed(committed.set(true)).as(value))
          }
        }
    }

  /** Restores what `transactZIO` changed, ignoring failures. */
  private def restoreSettings(
    conn: Connection,
    autoCommit: Boolean,
    isolation: Option[Int],
    readOnly: Option[Boolean]
  ): Unit = {
    readOnly.foreach(ro =>
      try conn.setReadOnly(ro)
      catch { case _: Throwable => () }
    )
    isolation.foreach(iso =>
      try conn.setTransactionIsolation(iso)
      catch { case _: Throwable => () }
    )
    try conn.setAutoCommit(autoCommit)
    catch { case _: Throwable => () }
  }

  /**
   * Attaches a failed rollback to the effect's errors, as `transactZIO`
   * documents.
   */
  private def reportRollbackFailure(exit: Exit[Any, Any], failed: JdbcTransactor.FailedRollback): UIO[Unit] =
    ZIO.suspendSucceed {
      val originals = exit match {
        case Exit.Failure(cause) => (cause.failures ++ cause.defects).collect { case t: Throwable => t }
        case Exit.Success(_)     => Nil
      }
      if (originals.isEmpty && failed.discarded) ZIO.die(failed.error)
      else ZIO.succeed(originals.foreach(e => if (e ne failed.error) e.addSuppressed(failed.error)))
    }
}

/** Constructors for [[TransactorZIO]]. */
object TransactorZIO {

  /**
   * Returns a transactor that opens each connection with
   * `DriverManager.getConnection(url)`, with no pooling. Unlike
   * `JdbcTransactor.fromUrl`, it passes no SQLite driver properties on the URL;
   * SQLite connections are still configured by `connect`/`transact` and by
   * `connectZIO`/`transactZIO`.
   */
  def fromUrl(url: String, dialect: SqlDialect): TransactorZIO =
    new TransactorZIO(() => java.sql.DriverManager.getConnection(url), dialect)

  /**
   * Returns a transactor that opens each connection with
   * `DriverManager.getConnection(url, user, password)`, with no pooling.
   */
  def fromUrl(
    url: String,
    user: String,
    password: String,
    dialect: SqlDialect
  ): TransactorZIO =
    new TransactorZIO(() => java.sql.DriverManager.getConnection(url, user, password), dialect)

  /**
   * Returns a transactor that takes each connection from `dataSource`, so a
   * pooling `DataSource` decides how connections are reused.
   */
  def fromDataSource(dataSource: javax.sql.DataSource, dialect: SqlDialect): TransactorZIO =
    new TransactorZIO(() => dataSource.getConnection, dialect)

  /**
   * Returns a layer that provides `fromUrl(url, dialect)`. For credentials or a
   * `DataSource`, wrap the transactor in `ZLayer.succeed` instead.
   *
   * {{{
   * import zio._
   * import zio.blocks.sql._
   *
   * val program: ZIO[TransactorZIO, Throwable, Int] =
   *   ZIO.serviceWithZIO[TransactorZIO](_.connect(sql"SELECT 6 * 7".queryOne[Int].getOrElse(0)))
   *
   * val runnable = program.provide(TransactorZIO.layer("jdbc:sqlite::memory:", SqlDialect.SQLite))
   * // runnable succeeds with 42
   * }}}
   */
  def layer(url: String, dialect: SqlDialect): ZLayer[Any, Nothing, TransactorZIO] =
    ZLayer.succeed(fromUrl(url, dialect))
}
