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

import scala.scalajs.js
import zio.blocks.maybe.Maybe

/**
 * A [[ConfigSource]] over the process environment. A key is read from the
 * environment variable with the same name, its dots replaced by underscores and
 * in upper case: `db.host` reads `DB_HOST`. A variable set to the empty string
 * is present. `all` turns variable names back into keys in lower case with
 * every underscore replaced by a dot, so `MAX_POOL_SIZE` is listed as
 * `max.pool.size`.
 *
 * On the JVM it reads `System.getenv`. On Scala.js it reads `process.env` under
 * Node.js, and finds nothing where `process` is not defined, such as in a
 * browser.
 */
object EnvSource extends ConfigSource {

  /**
   * The id `env`.
   */
  val sourceId: String = "env"

  /**
   * Returns the environment variable for `key`, with provenance naming that
   * variable, or `Maybe.absent` when it is not set.
   */
  def get(key: String): Maybe[SourceValue[String]] = {
    val envKey = toEnvKey(key)
    val raw    = readEnv(envKey)
    Maybe.fromOption(raw.map(v => SourceValue(v, Provenance.Resolved(sourceId, envKey, Maybe.present(v)))))
  }

  /**
   * Returns the environment variables whose name is `prefix` in upper case with
   * its dots replaced by underscores, or starts with that name and an
   * underscore, under their lower-case keys with underscores replaced by dots.
   * An empty `prefix` returns every variable.
   */
  def all(prefix: String): Map[String, SourceValue[String]] = {
    val envPrefix = toEnvKey(prefix)
    val dotPrefix = if (envPrefix.isEmpty) "" else s"${envPrefix}_"
    allEnvVars().collect {
      case (k, v) if envPrefix.isEmpty || k == envPrefix || k.startsWith(dotPrefix) =>
        fromEnvKey(k) -> SourceValue(v, Provenance.Resolved(sourceId, k, Maybe.present(v)))
    }
  }

  private def toEnvKey(key: String): String =
    key.replace('.', '_').toUpperCase(java.util.Locale.ROOT)

  private def fromEnvKey(key: String): String =
    key.toLowerCase(java.util.Locale.ROOT).replace('_', '.')

  private def readEnv(key: String): Option[String] =
    try {
      val env = js.Dynamic.global.process.env
      val v   = env.selectDynamic(key)
      if (js.isUndefined(v)) None
      else Some(v.asInstanceOf[String])
    } catch {
      case _: Throwable => None
    }

  private def allEnvVars(): Map[String, String] =
    try {
      val env     = js.Dynamic.global.process.env
      val keys    = js.Object.keys(env.asInstanceOf[js.Object])
      val builder = Map.newBuilder[String, String]
      keys.foreach { k =>
        val v = env.selectDynamic(k)
        if (!js.isUndefined(v)) builder += (k -> v.asInstanceOf[String])
      }
      builder.result()
    } catch {
      case _: Throwable => Map.empty
    }
}

/**
 * A [[ConfigSource]] over JVM system properties: a key is read from the
 * property with the same name, so `http.port` reads `-Dhttp.port=9000`. On
 * Scala.js it is always empty, even for properties set with
 * `System.setProperty`.
 */
object SysPropSource extends ConfigSource {

  /**
   * The id `sysprop`.
   */
  val sourceId: String = "sysprop"

  /**
   * Returns the system property named `key`, or `Maybe.absent` when it is not
   * set.
   */
  def get(key: String): Maybe[SourceValue[String]] = Maybe.absent

  /**
   * Returns the system properties whose name is `prefix` or starts with
   * `prefix` followed by a dot. An empty `prefix` returns every property.
   */
  def all(prefix: String): Map[String, SourceValue[String]] = Map.empty
}
