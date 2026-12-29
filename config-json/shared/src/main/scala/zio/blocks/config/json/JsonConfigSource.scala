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

package zio.blocks.config.json

import zio.blocks.config.{ConfigError, ConfigSource}
import zio.blocks.schema.json.Json

private[json] object JsonConfigSource {

  private[json] val MaxNestingDepth: Int = 256

  /**
   * Creates a ConfigSource from a JSON string.
   *
   * Parses the JSON string and flattens it into a map with dot-separated keys.
   * Objects are recursively flattened with keys joined by dots. Arrays are
   * indexed with numeric keys (e.g., "array.0", "array.1"). A document nested
   * deeper than `MaxNestingDepth` levels (256) is rejected with a
   * [[ConfigError.ParseError]].
   *
   * @param json
   *   The JSON string to parse
   * @param sourceId
   *   A unique identifier for this source (default: "json:string")
   * @return
   *   Either a ConfigError if parsing fails, or a ConfigSource
   */
  def fromString(json: String, sourceId: String = "json:string"): Either[ConfigError, ConfigSource] =
    fromString(json, sourceId, MaxNestingDepth)

  /**
   * Like `fromString`, with `maxNestingDepth` as the maximum number of nested
   * objects and arrays. A value of 0 or less is a [[ConfigError.ParseError]].
   */
  def fromString(json: String, sourceId: String, maxNestingDepth: Int): Either[ConfigError, ConfigSource] =
    if (maxNestingDepth <= 0)
      Left(ConfigError.ParseError("", sourceId, s"positive maxNestingDepth (got $maxNestingDepth)"))
    else
      Json.parse(json) match {
        case Right(jsonValue) =>
          flatten(jsonValue, maxNestingDepth) match {
            case Right(flatMap) => Right(ConfigSource.fromMap(flatMap, sourceId))
            case Left(_)        =>
              Left(
                ConfigError.ParseError("", sourceId, s"valid JSON within nesting depth $maxNestingDepth")
              )
          }
        case Left(_) =>
          Left(ConfigError.ParseError("", sourceId, "valid JSON"))
      }

  /**
   * Flattens a JSON value into a map with dot-separated keys.
   *
   * @param json
   *   The JSON value to flatten
   * @return
   *   The flattened map, or `Left(())` when nesting exceeds `MaxNestingDepth`
   */
  private def flatten(json: Json, maxNestingDepth: Int): Either[Unit, Map[String, String]] = {
    val builder = scala.collection.mutable.Map.empty[String, String]

    def loop(value: Json, prefix: String, depth: Int): Boolean =
      if (depth > maxNestingDepth) false
      else
        value match {
          case obj: Json.Object =>
            val fields = obj.fields
            val len    = fields.length
            var idx    = 0
            var ok     = true
            while (idx < len && ok) {
              val (key, child) = fields(idx)
              val newKey       = if (prefix.isEmpty) key else s"$prefix.$key"
              ok = loop(child, newKey, depth + 1)
              idx += 1
            }
            ok

          case arr: Json.Array =>
            val elements = arr.elements
            val len      = elements.length
            var idx      = 0
            var ok       = true
            while (idx < len && ok) {
              val newKey = if (prefix.isEmpty) idx.toString else s"$prefix.$idx"
              ok = loop(elements(idx), newKey, depth + 1)
              idx += 1
            }
            ok

          case str: Json.String =>
            builder(prefix) = str.value
            true

          case num: Json.Number =>
            builder(prefix) = num.value.toString
            true

          case bool: Json.Boolean =>
            builder(prefix) = bool.value.toString
            true

          case Json.Null => true
        }

    if (loop(json, "", 0)) Right(builder.toMap) else Left(())
  }
}
