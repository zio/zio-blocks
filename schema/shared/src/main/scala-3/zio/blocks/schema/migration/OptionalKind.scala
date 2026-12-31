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

package zio.blocks.schema.migration

/**
 * Describes the runtime representation of the optional wrapper handled by
 * [[MigrationAction.MandateField]] and [[MigrationAction.OptionalizeField]].
 *
 * Both wrappers are schema variants whose present case holds a record with a
 * single `value` field:
 *   - `Option[A]`: `Some` / `None`
 *   - `Maybe[A]`: `Present` / `Absent`
 */
sealed trait OptionalKind extends Product with Serializable {

  /** The variant case name that carries a present value. */
  def presentCaseName: String

  /** The variant case name that represents absence. */
  def absentCaseName: String
}

object OptionalKind {

  /** `scala.Option[A]` — `Some` / `None`. */
  case object Option extends OptionalKind {
    val presentCaseName: String = "Some"
    val absentCaseName: String  = "None"
  }

  /** `zio.blocks.maybe.Maybe[A]` — `Present` / `Absent`. */
  case object Maybe extends OptionalKind {
    val presentCaseName: String = "Present"
    val absentCaseName: String  = "Absent"
  }
}
