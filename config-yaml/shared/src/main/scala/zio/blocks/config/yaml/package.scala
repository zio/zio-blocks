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

/**
 * Reads YAML configuration: `import zio.blocks.config.yaml._` adds
 * `ConfigSource.fromYaml`.
 */
package object yaml {

  /** The `ConfigSource.fromYaml` constructor. */
  implicit final class ConfigSourceYamlSyntax(private val companion: ConfigSource.type) extends AnyVal {

    /** Same as [[YamlConfigSource.fromString]]. */
    def fromYaml(yaml: String, sourceId: String = "yaml:string"): Either[ConfigError, ConfigSource] =
      YamlConfigSource.fromString(yaml, sourceId)

    /** Like `fromYaml` with an explicit maximum nesting depth. */
    def fromYaml(yaml: String, sourceId: String, maxNestingDepth: Int): Either[ConfigError, ConfigSource] =
      YamlConfigSource.fromString(yaml, sourceId, maxNestingDepth)
  }
}
