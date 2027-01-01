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

object JdbcTransactorSetupSpec extends ZIOSpecDefault {

  private def run(fake: RecordingConnection): (Either[Throwable, Int], Boolean) = {
    var bodyRan = false
    val tx      = new JdbcTransactor(() => fake.connection, SqlDialect.PostgreSQL)
    val result  =
      try
        Right(tx.transact(TransactionIsolation.ReadCommitted, true) {
          bodyRan = true
          42
        })
      catch { case e: Throwable => Left(e) }
    (result, bodyRan)
  }

  private def failingSetup(step: String) =
    test(s"a failing $step returns the connection to the pool exactly once") {
      val fake              = new RecordingConnection(Set(step))
      val (result, bodyRan) = run(fake)
      assertTrue(
        result.left.map(_.getMessage) == Left(s"$step failed"),
        !bodyRan,
        fake.count("close") == 1,
        fake.returned == 1
      )
    }

  def spec: Spec[TestEnvironment, Any] = suite("JdbcTransactorSetupSpec")(
    failingSetup("getAutoCommit"),
    failingSetup("getTransactionIsolation"),
    failingSetup("setTransactionIsolation(2)"),
    failingSetup("setAutoCommit(false)"),
    test("a close failure after a failing setup step is suppressed on the setup error") {
      val fake        = new RecordingConnection(Set("getTransactionIsolation", "close"))
      val (result, _) = run(fake)
      assertTrue(
        result.left.map(_.getMessage) == Left("getTransactionIsolation failed"),
        result.left.map(_.getSuppressed.toList.map(_.getMessage)) == Left(List("close failed"))
      )
    },
    test("a successful transaction commits, restores the settings and returns the connection once") {
      val fake              = new RecordingConnection()
      val (result, bodyRan) = run(fake)
      assertTrue(
        result == Right(42),
        bodyRan,
        fake.calls.toList == List(
          "getAutoCommit",
          "getTransactionIsolation",
          "isReadOnly",
          "setTransactionIsolation(2)",
          "setReadOnly(true)",
          "setAutoCommit(false)",
          "commit",
          "setReadOnly(false)",
          "setTransactionIsolation(8)",
          "setAutoCommit(true)",
          "close"
        ),
        fake.returned == 1
      )
    }
  )
}
