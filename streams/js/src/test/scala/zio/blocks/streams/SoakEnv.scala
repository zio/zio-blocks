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

package zio.blocks.streams

import scala.scalajs.js

/**
 * Reads the release soak configuration from the Node.js process environment.
 *
 * Scala.js does not expose the process environment through `sys.env`, so
 * reading it there always yields the empty sentinel branch and silently skips
 * the soak. `process.env` is populated by Node.js, which inherits the
 * environment of the sbt process that launches it.
 */
private[streams] object SoakEnv {
  def get(name: String): Option[String] =
    try {
      val value = js.Dynamic.global.process.env.selectDynamic(name)
      if (js.isUndefined(value) || value == null) None else Some(value.asInstanceOf[String])
    } catch {
      case _: Throwable => None
    }
}
