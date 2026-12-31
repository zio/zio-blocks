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

package zio.blocks.config.yaml

import scala.util.control.NonFatal
import zio.blocks.config.{ConfigError, ConfigSource}
import zio.blocks.schema.yaml.{Yaml, YamlReader}

/**
 * Reads YAML text into a [[zio.blocks.config.ConfigSource]] keyed by
 * dot-separated paths: nested mappings join their keys with dots, and sequence
 * elements get indexes (`replicas.0`). `ConfigSource.fromYaml` from
 * `zio.blocks.config.yaml._` calls it.
 *
 * {{{
 * import zio.blocks.config._
 * import zio.blocks.config.yaml._
 *
 * val text =
 *   """server:
 *     |  host: 0.0.0.0
 *     |  port: 8080
 *     |replicas:
 *     |  - db-1
 *     |  - db-2
 *     |""".stripMargin
 * val source = ConfigSource.fromYaml(text, "app.yaml")
 * val keys   = source.map(_.all("").keySet.toList.sorted)
 * // Right(List(replicas.0, replicas.1, server.host, server.port))
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/config/formats/ File Formats]]
 */
object YamlConfigSource {

  private[yaml] val MaxNestingDepth: Int = 128

  /**
   * Parses `yaml` and returns its values as a source. A value that is `null`,
   * `~` or missing (`key:` with nothing after it) is left out, as is a mapping
   * key that is not a scalar; a quoted empty string is kept. A document nested
   * deeper than `maxNestingDepth` levels (128 by default, matching the
   * `schema-yaml` reader's depth limit) is rejected with a
   * [[zio.blocks.config.ConfigError.ParseError]].
   *
   * A document whose top level is a single scalar gives a source with no keys,
   * a known bug. A [[zio.blocks.config.ConfigError.ParseError]] with an empty
   * path, and no cause, is returned when the parser throws (for example on an
   * unterminated quote or flow collection, an unsupported anchor or tag, or
   * unparseable trailing content) or nesting exceeds the limit.
   *
   * @param yaml
   *   the YAML content as a string
   * @param sourceId
   *   a unique identifier for this source (default: "yaml:string")
   * @return
   *   a `ParseError` if the YAML reader throws or nesting is too deep, or the
   *   source
   */
  def fromString(yaml: String, sourceId: String = "yaml:string"): Either[ConfigError, ConfigSource] =
    fromString(yaml, sourceId, MaxNestingDepth)

  /**
   * Like `fromString`, with `maxNestingDepth` as the maximum number of nested
   * mappings and sequences. A value of 0 or less is a
   * [[ConfigError.ParseError]].
   */
  def fromString(yaml: String, sourceId: String, maxNestingDepth: Int): Either[ConfigError, ConfigSource] =
    if (maxNestingDepth <= 0)
      Left(ConfigError.ParseError("", sourceId, s"positive maxNestingDepth (got $maxNestingDepth)"))
    else
      try {
        val parsed = YamlReader.read(yaml)
        flatten(parsed, maxNestingDepth) match {
          case Right(flatMap) => Right(ConfigSource.MapSource(flatMap, sourceId))
          case Left(_)        =>
            Left(ConfigError.ParseError("", sourceId, s"valid YAML within nesting depth $maxNestingDepth"))
        }
      } catch {
        case _: StackOverflowError =>
          Left(ConfigError.ParseError("", sourceId, s"valid YAML within nesting depth $maxNestingDepth"))
        case NonFatal(_) =>
          Left(ConfigError.ParseError("", sourceId, "valid YAML"))
      }

  /**
   * Flattens a YAML AST into a Map[String, String] with dot-separated keys.
   *
   *   - Mappings are recursively flattened with dot-separated keys
   *   - Sequences use indexed keys (e.g., "items.0", "items.1")
   *   - Scalars under a key are stored as strings; a top-level scalar is
   *     dropped
   *   - Null values are skipped
   */
  private def flatten(yaml: Yaml, maxNestingDepth: Int): Either[Unit, Map[String, String]] = {
    val builder = scala.collection.mutable.Map.empty[String, String]

    def loop(value: Yaml, prefix: String, depth: Int): Boolean =
      if (depth > maxNestingDepth) false
      else
        value match {
          case Yaml.Mapping(entries) =>
            var idx = 0
            var ok  = true
            val len = entries.length
            while (idx < len && ok) {
              val (keyYaml, valueYaml) = entries(idx)
              keyYaml match {
                case Yaml.Scalar(key, _) =>
                  val newPrefix = if (prefix.isEmpty) key else s"$prefix.$key"
                  ok = loop(valueYaml, newPrefix, depth + 1)
                case _ => // Skip non-scalar keys
              }
              idx += 1
            }
            ok

          case Yaml.Sequence(elements) =>
            var idx = 0
            var ok  = true
            val len = elements.length
            while (idx < len && ok) {
              val newPrefix = if (prefix.isEmpty) idx.toString else s"$prefix.$idx"
              ok = loop(elements(idx), newPrefix, depth + 1)
              idx += 1
            }
            ok

          case Yaml.Scalar(value, _) =>
            if (prefix.nonEmpty) builder(prefix) = value
            true

          case Yaml.NullValue =>
            true
        }

    if (loop(yaml, "", 0)) Right(builder.toMap) else Left(())
  }
}
