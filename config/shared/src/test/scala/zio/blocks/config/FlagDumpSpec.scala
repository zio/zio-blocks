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

package zio.blocks.config

import zio.test._
import zio.test.TestAspect

object FlagDumpSpec extends ConfigBaseSpec {

  final case class FakeSecret(value: String)

  private val customSecretReader: Flag.Reader[Secret] =
    Flag.Reader((_, raw) => Right(Secret(raw)), "CustomSecret")

  private val nonSecretNamedReader: Flag.Reader[FakeSecret] =
    Flag.Reader((_, raw) => Right(FakeSecret(raw)), "Secret")

  object PlainFlag         extends StaticFlag[String]("plain-value")
  object SecretFlag        extends StaticFlag[Secret](Secret("hunter2"))
  object SecretDynamicFlag extends DynamicFlag[Secret](Secret("fallback"), "dyn-s3cr3t-expression")
  object CustomSecretDynamicFlag
      extends DynamicFlag[Secret](Secret("fallback"), "custom-secret-expression")(using customSecretReader)
  object NonSecretNamedDynamicFlag
      extends DynamicFlag[FakeSecret](FakeSecret("fallback"), "visible-nonsecret-expression")(using
        nonSecretNamedReader
      )

  def spec = suite("FlagDumpSpec")(
    suite("Flag.dump")(
      test("returns table or empty message") {
        val dumped = Flag.dump()
        assertTrue(dumped.nonEmpty)
      },
      test("redacts secret flag values while keeping plain values") {
        val _      = (PlainFlag.value, SecretFlag.value) // force initialization
        val dumped = Flag.dump()
        assertTrue(
          dumped.contains(PlainFlag.name),
          dumped.contains("plain-value"),
          dumped.contains(SecretFlag.name),
          dumped.contains("<secret>"),
          !dumped.contains("hunter2")
        )
      },
      test("redacts dynamic secret expression in dump") {
        val _      = SecretDynamicFlag.evaluate("key")
        val dumped = Flag.dump()
        assertTrue(
          dumped.contains(SecretDynamicFlag.name),
          !dumped.contains("dyn-s3cr3t-expression")
        )
      },
      test("redacts custom secret reader expressions and update history") {
        val _       = CustomSecretDynamicFlag.evaluate("key")
        val updated = CustomSecretDynamicFlag.update("custom-secret-expression-updated")
        val history = CustomSecretDynamicFlag.updateHistory
        val dumped  = Flag.dump()
        assertTrue(
          updated == Right(()),
          dumped.contains(CustomSecretDynamicFlag.name),
          !dumped.contains("custom-secret-expression"),
          history.nonEmpty,
          history.head.oldExpression == "<secret>",
          history.head.newExpression == "<secret>"
        )
      },
      test("does not redact non-secret reader merely named Secret") {
        val _      = NonSecretNamedDynamicFlag.evaluate("key")
        val dumped = Flag.dump()
        assertTrue(
          dumped.contains(NonSecretNamedDynamicFlag.name),
          dumped.contains("visible-nonsecret-expression")
        )
      }
    ),
    suite("Flag.nearMissWarnings")(
      test("detects case-insensitive match in system properties") {
        val propName = "zio.blocks.config.test.NearMissFlag"
        System.setProperty(propName, "42")
        try {
          val warnings = Flag.nearMissWarnings("zio.blocks.config.test.nearmissflag")
          assertTrue(
            warnings.length == 1,
            warnings.head.contains("Near-miss")
          )
        } finally {
          System.clearProperty(propName)
        }
      },
      test("detects case-insensitive match in environment variables") {
        val maybeEnvVar =
          System.getenv().keySet().toArray(new Array[String](0)).find(name => name != name.toUpperCase)

        maybeEnvVar match {
          case Some(envVar) =>
            val flagName = envVar.toLowerCase.replace('_', '.')
            val warnings = Flag.nearMissWarnings(flagName)
            assertTrue(
              warnings.exists(
                _.contains(s"environment variable '$envVar' looks similar to flag '$flagName'")
              )
            )
          case None =>
            assertTrue(true)
        }
      },
      test("detects near miss in registered FlagSource") {
        FlagSource.Registry.clear()
        FlagSource.Registry.register(
          FlagSource.fromMap(Map("ZIO_BLOCKS_CONFIG_TEST_SOURCE_FLAG" -> "42"), id = "test-source")
        )
        try {
          val warnings = Flag.nearMissWarnings("zio.blocks.config.test.source.flag")
          assertTrue(
            warnings.exists(
              _.contains(
                "FlagSource 'test-source' contains key 'ZIO_BLOCKS_CONFIG_TEST_SOURCE_FLAG' similar to flag 'zio.blocks.config.test.source.flag'"
              )
            )
          )
        } finally {
          FlagSource.Registry.clear()
        }
      },
      test("returns empty when no near miss") {
        val warnings = Flag.nearMissWarnings("definitely.unique.flag.name.xyz123")
        assertTrue(warnings.isEmpty)
      },
      test("does not trigger for exact match") {
        val propName = "zio.blocks.config.test.exactFlag"
        System.setProperty(propName, "hello")
        val warnings = Flag.nearMissWarnings(propName)
        System.clearProperty(propName)
        assertTrue(warnings.isEmpty)
      }
    )
  ) @@ TestAspect.sequential
}
