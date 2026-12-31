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

import java.time.Month
import java.util.Locale
import scala.concurrent.duration._
import zio.blocks.maybe.Maybe
import zio.blocks.schema.Schema
import zio.test._

object ConfigLocaleSpec extends ConfigBaseSpec {

  final case class MonthConfig(month: Month)
  object MonthConfig {
    implicit val schema: Schema[MonthConfig] = Schema.derived
  }

  def spec = suite("ConfigLocaleSpec")(
    test("case-insensitive mapping, parsing and redaction ignore the default locale") {
      val previous = Locale.getDefault
      val observed =
        try {
          Locale.setDefault(Locale.forLanguageTag("tr-TR"))
          val badKey  = ConfigError.InvalidValue("API_KEY", "top-secret-value", "Int", "src")
          val flagErr = FlagException.FlagValueParseException("API_KEY", "top-secret-value", "Int")
          val prov    = Provenance.Resolved("env", "API_KEY", Maybe.present("top-secret-value"))
          val mapped  = ConfigSource
            .fromMap(Map("API_KEY" -> "mapped-value"), "src")
            .keyFormat(KeyFormat.UpperSnakeCase)
            .get("apiKey")
          val duration = Flag.Reader.durationReader.parse("timeout", "10MIN")
          val boolean  = Flag.Reader.booleanReader.parse("enabled", "TRUE")
          val month    = Config.load[MonthConfig](ConfigSource.fromMap(Map("month" -> "april"), "src"))
          (
            badKey.message,
            badKey.toString,
            flagErr.getMessage,
            flagErr.toString,
            prov.toString,
            mapped,
            duration,
            boolean,
            month
          )
        } finally Locale.setDefault(previous)

      assertTrue(
        observed._1.contains("<secret>"),
        !observed._1.contains("top-secret-value"),
        !observed._2.contains("top-secret-value"),
        observed._3.contains("<secret>"),
        !observed._3.contains("top-secret-value"),
        !observed._4.contains("top-secret-value"),
        !observed._5.contains("top-secret-value"),
        observed._6.map(_.value) == Maybe.present("mapped-value"),
        observed._7 == Right(new FiniteDuration(10, MINUTES)),
        observed._8 == Right(true),
        observed._9 == Right(MonthConfig(Month.APRIL))
      )
    }
  ) @@ TestAspect.sequential
}
