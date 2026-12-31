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

package zio.blocks.async.internal

import zio.blocks.async.{Async, Completer}

import scala.quoted.*

/**
 * Compile-time validation for the Scala 3 `Async.promise` context-function
 * body.
 *
 * Scala 2's `(c: Completer[A]) => ...` shape is a function value, which the
 * compiler still accepts as the body of a context function by discarding it as
 * `Unit`. The statements inside never run, so the completer is never completed
 * and the returned `Async` hangs forever. Reject that shape with a direct error
 * instead of leaving only compiler warning E190 at the call site.
 */
private[async] object AsyncPromiseMacro {

  def promiseImpl[A: Type](body: Expr[Completer[A] ?=> Unit])(using Quotes): Expr[Async[A]] = {
    import quotes.reflect.*
    rejectDiscardedFunctionBody(body.asTerm)
    '{ Async.promiseInternal[A](c => $body(using c)) }
  }

  def cancellableImpl[A: Type](body: Expr[Completer[A] ?=> (() => Unit)])(using Quotes): Expr[Async[A]] = {
    import quotes.reflect.*
    rejectDiscardedFunctionBody(body.asTerm)
    '{ Async.cancellablePromise[A](c => $body(using c)) }
  }

  private def rejectDiscardedFunctionBody(using Quotes)(term: quotes.reflect.Term): Unit = {
    import quotes.reflect.*

    def isLambdaTerm(t: Term): Boolean = t match {
      case Inlined(_, _, inner) => isLambdaTerm(inner)
      case Block(_, end)        => isLambdaTerm(end)
      case _: Closure           => true
      case Lambda(_, _)         => true
      case _                    => false
    }

    def isLambdaStatement(s: Statement): Boolean = s match {
      case t: Term => isLambdaTerm(t)
      case _       => false
    }

    def isUnitLiteral(t: Term): Boolean = t match {
      case Inlined(_, _, inner)    => isUnitLiteral(inner)
      case Block(Nil, inner)       => isUnitLiteral(inner)
      case Literal(UnitConstant()) => true
      case _                       => false
    }

    def checkContextBody(t: Term): Unit = t match {
      case Inlined(_, _, inner) => checkContextBody(inner)
      case Block(stats, expr)   =>
        expr match {
          case Closure(Ident(name), _) =>
            stats.collectFirst { case dd: DefDef if dd.name == name => dd }.foreach(_.rhs.foreach(checkBodyRhs))
          case _ => ()
        }
      case _ => ()
    }

    def checkBodyRhs(t: Term): Unit = t match {
      case Inlined(_, _, inner) => checkBodyRhs(inner)
      case Block(stats, expr)   =>
        if (stats.isEmpty) checkBodyRhs(expr)
        else if (stats.exists(isLambdaStatement) && isUnitLiteral(expr))
          report.errorAndAbort(
            "Async.promise / Async.cancellable body discards a function value `(c: Completer[A]) => ...`; " +
              "it is never executed. Write `{ c ?=> ... }`, call `succeed`/`fail` directly, or use `summon[Completer[A]]`."
          )
      case _ => ()
    }

    checkContextBody(term)
  }
}
