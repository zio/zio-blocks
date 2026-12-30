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

/** Validates and quotes SQL identifiers for generated statements. */
private[blocks] object SqlIdentifier {
  private val Identifier = raw"[A-Za-z_][A-Za-z0-9_]*".r

  /**
   * Returns `value` when it is ASCII letters, digits and underscores, starting
   * with a letter or underscore; otherwise throws an `IllegalArgumentException`
   * naming `kind` (such as `column` or `savepoint`).
   */
  def validate(kind: String, value: String): String =
    value match {
      case Identifier() => value
      case _            =>
        throw new IllegalArgumentException(
          s"Invalid SQL $kind identifier '$value'. Only ASCII letters, digits, and underscores are supported, and the first character must be a letter or underscore."
        )
    }

  /** Returns a validated identifier wrapped in double quotes for SQL output. */
  def quote(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""

  private val SqlTypePattern =
    raw"""[A-Za-z_][A-Za-z0-9_]*(?:[ \t]+[A-Za-z_][A-Za-z0-9_]*)*(?:\([ \t]*[A-Za-z0-9_]+(?:[ \t]*,[ \t]*[A-Za-z0-9_]+)*[ \t]*\))?(?:[ \t]+[A-Za-z_][A-Za-z0-9_]*)*(?:\[\])?""".r

  private val DisallowedSqlTypeWords = Set(
    "DEFAULT",
    "CHECK",
    "COLLATE",
    "REFERENCES",
    "PRIMARY",
    "UNIQUE",
    "FOREIGN",
    "CONSTRAINT",
    "GENERATED",
    "NOT",
    "AS",
    "ON",
    "UPDATE",
    "DELETE",
    "CASCADE",
    "RESTRICT",
    "SET",
    "USING",
    "AUTOINCREMENT",
    "TRUE",
    "FALSE"
  )

  /**
   * Returns `value` trimmed when it is a SQL type name with optional multi-word
   * type name, numeric/name precision and `[]` array suffix, and contains no
   * column or table constraint keywords; otherwise throws an
   * `IllegalArgumentException` naming `kind` (such as `column type`).
   */
  def validateSqlType(kind: String, value: String): String = {
    val trimmed = if (value == null) "" else value.trim
    val matches = trimmed.nonEmpty && SqlTypePattern.matches(trimmed)
    val words   = trimmed.split("[^A-Za-z0-9_]+").filter(_.nonEmpty).map(_.toUpperCase)
    if (matches && !words.exists(DisallowedSqlTypeWords.contains)) trimmed
    else
      throw new IllegalArgumentException(
        s"Invalid SQL $kind '$value'. Expected a SQL type name with optional precision/scale and [] array suffix, without constraints or SQL clauses."
      )
  }
}
