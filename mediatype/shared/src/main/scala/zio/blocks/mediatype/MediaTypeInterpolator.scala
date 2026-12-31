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

package zio.blocks.mediatype

import scala.quoted.*

/**
 * Provides the `mediaType` string interpolator. The package object
 * `zio.blocks.mediatype` extends this trait, so importing the package (`import
 * zio.blocks.mediatype.*`) brings the interpolator into scope.
 */
trait MediaTypeInterpolator {

  extension (inline ctx: StringContext) {

    /**
     * Returns the media type written in the literal string, such as
     * `mediaType"text/plain; charset=utf-8"`. The string is checked at compile
     * time with [[MediaType.parse]]: any invalid input, including an empty
     * string, a missing `/`, an empty main type or subtype, control characters,
     * invalid tokens, malformed parameters, or an interpolated value, makes the
     * compilation fail.
     */
    inline def mediaType(inline args: Any*): MediaType =
      ${ MediaTypeInterpolatorMacros.apply('ctx, 'args) }
  }
}

private[mediatype] object MediaTypeInterpolatorMacros {
  def apply(ctx: Expr[StringContext], args: Expr[Seq[Any]])(using Quotes): Expr[MediaType] = {
    import quotes.reflect.*

    val parts = ctx match {
      case '{ StringContext(${ Varargs(parts) }*) } =>
        parts.map {
          case Expr(s: String) => s
          case _               => report.errorAndAbort("mediaType interpolator requires literal strings only")
        }
      case _ =>
        report.errorAndAbort("mediaType interpolator requires literal strings only")
    }

    args match {
      case Varargs(Nil) => ()
      case Varargs(_)   =>
        report.errorAndAbort("mediaType interpolator does not support variable interpolation")
      case _ => ()
    }

    val mediaTypeStr = parts.mkString

    MediaType.parse(mediaTypeStr) match {
      case Left(err) => report.errorAndAbort(err)
      case Right(_)  =>
        '{
          zio.blocks.mediatype.MediaType
            .parse(${ Expr(mediaTypeStr) })
            .fold(err => throw new IllegalArgumentException(err), identity)
        }
    }
  }
}
