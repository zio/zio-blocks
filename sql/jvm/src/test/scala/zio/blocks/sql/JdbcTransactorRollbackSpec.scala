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

object JdbcTransactorRollbackSpec extends ZIOSpecDefault {

  private type Run = (JdbcTransactor, () => Int) => Int

  private val overloads: List[(String, Run)] = List(
    "transact"                      -> ((tx, body) => tx.transact(body())),
    "transact(isolation, readOnly)" ->
      ((tx, body) => tx.transact(TransactionIsolation.ReadCommitted, true)(body()))
  )

  private def attempt(run: Run, fake: RecordingConnection, body: () => Int): Either[Throwable, Int] =
    try Right(run(new JdbcTransactor(() => fake.connection, SqlDialect.PostgreSQL), body))
    catch { case e: Throwable => Left(e) }

  private def suppressed(result: Either[Throwable, Int]): List[String] =
    result.left.toOption.toList.flatMap(_.getSuppressed.toList.map(_.getMessage))

  private def message(result: Either[Throwable, Int]): Option[String] =
    result.left.toOption.map(_.getMessage)

  private val bodyFails: () => Int       = () => throw new IllegalStateException("body failed")
  private val bodyInterrupted: () => Int = () => throw new InterruptedException("interrupted")
  private val bodySucceeds: () => Int    = () => 42

  private def cases(name: String, run: Run) = suite(name)(
    test("a failed rollback after a failed body aborts the connection and never commits it") {
      val fake   = new RecordingConnection(Set("rollback"))
      val result = attempt(run, fake, bodyFails)
      assertTrue(
        message(result) == Some("body failed"),
        suppressed(result) == List("rollback failed"),
        fake.callsFrom("rollback") == List("rollback", "abort", "close"),
        fake.returned == 0
      )
    },
    test("a failed rollback after a failed commit aborts the connection") {
      val fake   = new RecordingConnection(Set("commit", "rollback"))
      val result = attempt(run, fake, bodySucceeds)
      assertTrue(
        message(result) == Some("commit failed"),
        suppressed(result) == List("rollback failed"),
        fake.callsFrom("commit") == List("commit", "rollback", "abort", "close"),
        fake.returned == 0
      )
    },
    test("a failed rollback after an interrupted body aborts the connection") {
      val fake   = new RecordingConnection(Set("rollback"))
      val result = attempt(run, fake, bodyInterrupted)
      assertTrue(
        message(result) == Some("interrupted"),
        suppressed(result) == List("rollback failed"),
        fake.callsFrom("rollback") == List("rollback", "abort", "close")
      )
    },
    test("a failed abort is suppressed on the rollback failure and the connection is still closed") {
      val fake   = new RecordingConnection(Set("rollback", "abort"))
      val result = attempt(run, fake, bodyFails)
      assertTrue(
        message(result) == Some("body failed"),
        result.left.toOption.toList
          .flatMap(_.getSuppressed.toList)
          .flatMap(_.getSuppressed.toList)
          .map(_.getMessage) == List("abort failed"),
        fake.callsFrom("rollback") == List("rollback", "abort", "close")
      )
    },
    test("a successful rollback restores auto-commit and returns the connection to the pool") {
      val fake   = new RecordingConnection()
      val result = attempt(run, fake, bodyFails)
      assertTrue(
        message(result) == Some("body failed"),
        suppressed(result) == Nil,
        fake.callsFrom("rollback").contains("setAutoCommit(true)"),
        fake.count("abort") == 0,
        fake.returned == 1
      )
    },
    test("a successful body commits and returns the connection to the pool") {
      val fake   = new RecordingConnection()
      val result = attempt(run, fake, bodySucceeds)
      assertTrue(
        result == Right(42),
        fake.count("commit") == 1,
        fake.count("rollback") == 0,
        fake.count("abort") == 0,
        fake.returned == 1
      )
    }
  )

  def spec: Spec[TestEnvironment, Any] =
    suite("JdbcTransactorRollbackSpec")(overloads.map { case (name, run) => cases(name, run) }*)
}
