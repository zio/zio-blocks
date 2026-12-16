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

package zio.http.datastar

import zio.blocks.html._

/**
 * A typed client-side Datastar expression addressing exactly one signal.
 *
 * Created via [[Signal.toggle]] (boolean signals) or [[Signal.set]] (any
 * `Schema` type). Renders direct signal assignment (`$path = <value>`,
 * `$path = !$path`), which targets the single named signal slot — including
 * deterministic component bound paths (`_c_<tag>_<key>.<local>`) — with no
 * browser namespace discovery and no broadcast to sibling instances.
 *
 * Unlike [[SignalUpdate]] (server patch data produced by `Signal.:=`), a
 * `ClientOperation` is evaluated in the browser. Use it in any Datastar
 * expression position (`dataOn`, `dataShow`, `dataText`, ...) through the
 * [[ToJs]]/`ToDatastarExpr` instances; combine sequential operations with
 * [[and]].
 *
 * {{{
 * // no-check: Scala 3.10 users can't summon ToDatastarExpr (a known bug)
 * import zio.blocks.html._
 *
 * val open = Signal[Boolean]("open")
 * div(dataOn.click := open.toggle, dataShow := open)
 *
 * val query = Signal[String]("query")
 * div(dataOn.click := query.set("reset"))
 * }}}
 */
final class ClientOperation private[datastar] (val expression: String) {

  /**
   * Sequences two operations into one expression, applied left to right.
   */
  def and(other: ClientOperation): ClientOperation =
    new ClientOperation(expression + "; " + other.expression)

  override def toString: String = expression
}

object ClientOperation {

  implicit val clientOperationToJs: ToJs[ClientOperation] = new ToJs[ClientOperation] {
    def toJs(op: ClientOperation): String = op.expression
  }
}

/**
 * A typed core-only form submit operation for one component instance scope.
 *
 * Created via [[ComponentScope.submit]] with an endpoint path and the bound
 * input signals the submit carries. Renders the core
 * `@post('<path>', {filterSignals: ...})` expression, so it is usable directly
 * in `dataOn.submit` positions through the [[ToJs]]/`ToDatastarExpr` instances;
 * [[inputs]] records the declared projection (bound signal names) for the
 * endpoint to decode into a validated typed request (see [[Submission]]).
 *
 * The rendered include filter names exactly the declared inputs. Datastar's
 * fetch default excludes underscore-rooted signals (`exclude: /(^|\.)_/`),
 * which would strip component bound paths (`_c_...`) from the request body; the
 * rendered `exclude: '(?!)'` lifts that default so precisely the declared
 * projection is sent — and nothing else. Both patterns render as strings (which
 * Datastar accepts wherever a regex is expected): regex literals in
 * action-argument position fail to compile in Datastar core
 * (`GenerateExpression` / `Invalid regular expression: missing /`), while the
 * string form evaluates and filters correctly. No Rocket behavior is involved.
 *
 * The path is validated at construction: it must be non-empty and must not
 * contain quotes, backslashes, or line breaks that could break out of the
 * expression string. Input names are likewise guarded to `[A-Za-z0-9_.]` (the
 * validated signal-name alphabet) and regex-escaped, so neither can break out
 * of the expression.
 *
 * {{{
 * // no-check: Scala 3.10 users can't summon ToDatastarExpr (a known bug)
 * import zio.blocks.html._
 *
 * object ReplyForm extends Component[Unit]("reply-form") {
 *   val text = Signal.local[String]("text", "")
 *
 *   def view(props: Unit)(implicit scope: Scope): Dom =
 *     form(
 *       dataOn.submit := scope.submit("/replies/save", text),
 *       textarea(dataBind(text)),
 *       button(`type` := "submit", "Save")
 *     )
 * }
 * }}}
 */
final class SubmitOperation private[datastar] (
  val path: String,
  val inputs: List[String],
  val expression: String
) {

  override def toString: String = expression
}

object SubmitOperation {

  implicit val submitOperationToJs: ToJs[SubmitOperation] = new ToJs[SubmitOperation] {
    def toJs(op: SubmitOperation): String = op.expression
  }

  private[datastar] def apply(path: String, inputs: List[String]): SubmitOperation = {
    if (path == null || path.isEmpty)
      throw new IllegalArgumentException("Invalid submit path ''. Submit paths must be non-empty.")
    if (path.exists(c => c == '\'' || c == '\\' || c == '\r' || c == '\n'))
      throw new IllegalArgumentException(
        s"Invalid submit path '$path'. Submit paths must not contain quotes, backslashes, or line breaks."
      )
    inputs.foreach { name =>
      if (name == null || name.isEmpty || !name.forall(isFilterNameChar))
        throw new IllegalArgumentException(
          s"Invalid submit input '$name'. Submit inputs must be non-empty signal names over [A-Za-z0-9_.]."
        )
    }
    val include    = inputs.map(escapeRegex).mkString("^(", "|", ")$")
    val expression =
      "@post('" + path + "', {filterSignals: {include: '" + include + "', exclude: '(?!)'}})"
    new SubmitOperation(path, inputs, expression)
  }

  private def isFilterNameChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || (c == '_') || (c == '.')

  /**
   * Escapes a signal name for the single-quoted include pattern. `.` becomes
   * `\\.` in the rendered attribute (a string escape for a regex escaped dot,
   * so the pattern matches only a literal dot); any other metacharacter is
   * backslash-escaped defensively, though validated names never contain one.
   */
  private def escapeRegex(name: String): String = {
    val sb = new java.lang.StringBuilder(name.length + 8)
    var i  = 0
    while (i < name.length) {
      val c = name.charAt(i)
      if (c == '.') sb.append('\\')
      if (!isFilterNameChar(c) || c == '.') sb.append('\\')
      sb.append(c)
      i += 1
    }
    sb.toString
  }
}
