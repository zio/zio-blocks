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

package zio.blocks.endpoint

import scala.quoted.*

private[endpoint] object PathCodecOfMacros {

  def derive[A: Type](using Quotes): Expr[PathCodecOf[A]] = {
    import quotes.reflect.*

    val aTpe      = TypeRepr.of[A]
    val aSym      = aTpe.typeSymbol
    val companion =
      if (aSym.companionModule.exists) aSym.companionModule
      else
        aSym.owner.declarations
          .find(sym => sym.name == aSym.name && sym.flags.is(Flags.Module))
          .getOrElse(Symbol.noSymbol)

    if (!companion.exists) {
      report.errorAndAbort(
        s"Cannot derive PathCodecOf[${aTpe.show}]: it has no companion object. " +
          s"Provide a given PathCodecOf[${aTpe.show}]."
      )
    }

    def isPublic(sym: Symbol): Boolean =
      !sym.flags.is(Flags.Private) && !sym.flags.is(Flags.Protected)

    /** All explicit parameter lists flattened, or None for a generic method. */
    def finalResult(t: TypeRepr): TypeRepr =
      t match {
        case mt: MethodType => finalResult(mt.resType)
        case pt: PolyType   => finalResult(pt.resType)
        case other          => other
      }

    def explicitParamNames(sym: Symbol): Option[List[String]] = {
      def loop(t: TypeRepr): Option[List[String]] =
        t match {
          case _: PolyType                      => None
          case mt: MethodType if !mt.isImplicit => loop(mt.resType).map(mt.paramNames ::: _)
          case _                                => Some(Nil)
        }
      loop(sym.termRef.widen)
    }

    def explicitParams(sym: Symbol): Option[List[TypeRepr]] = {
      def loop(t: TypeRepr): Option[List[TypeRepr]] =
        t match {
          case _: PolyType                      => None
          case mt: MethodType if !mt.isImplicit => loop(mt.resType).map(mt.paramTypes ::: _)
          case _                                => Some(Nil)
        }
      loop(sym.termRef.widen)
    }

    val excludedAccessors = Set(
      "apply",
      "unapply",
      "unapplySeq",
      "copy",
      "toString",
      "hashCode",
      "equals",
      "getClass",
      "canEqual",
      "productPrefix",
      "productArity",
      "productElement",
      "productElementName",
      "productElementNames",
      "productIterator"
    )

    final case class Accessor(sym: Symbol, extension: Boolean)
    final case class Candidate(x: TypeRepr, applySym: Symbol, accessor: Accessor)

    def isUserAccessor(sym: Symbol): Boolean =
      sym.isDefDef && isPublic(sym) &&
        !excludedAccessors.contains(sym.name) && !sym.name.startsWith("copy$default$")

    def accessorsFor(x: TypeRepr, preferredName: Option[String]): List[Accessor] = {
      val member =
        aSym.declaredMethods.flatMap { sym =>
          if (!isUserAccessor(sym) || sym.owner != aSym) Nil
          else
            explicitParams(sym) match {
              case Some(Nil) if finalResult(sym.termRef.widen) =:= x => List(Accessor(sym, extension = false))
              case _                                                 => Nil
            }
        }
      val extension =
        companion.declaredMethods.flatMap { sym =>
          if (!isUserAccessor(sym)) Nil
          else
            explicitParams(sym) match {
              case Some(List(p)) if p =:= aTpe && finalResult(sym.termRef.widen) =:= x =>
                List(Accessor(sym, extension = true))
              case _ => Nil
            }
        }
      (member ++ extension)
        .distinctBy(a => (a.sym.name, a.extension))
        .sortBy(a => if (preferredName.contains(a.sym.name)) 0 else 1)
    }

    def codecSearch(x: TypeRepr): Option[ImplicitSearchSuccess] = {
      val pcoType = TypeRepr.of[PathCodecOf[Any]].typeSymbol.typeRef
      Implicits.search(pcoType.appliedTo(x)) match {
        case success: ImplicitSearchSuccess => Some(success)
        case _                              => None
      }
    }

    val applyCandidates =
      companion.declaredMethods.filter { sym =>
        sym.name == "apply" && sym.isDefDef && isPublic(sym) && explicitParams(sym).exists(_.size == 1)
      }

    val candidates: List[Candidate] =
      applyCandidates.flatMap { applySym =>
        explicitParams(applySym) match {
          case Some(List(x)) if !(x =:= aTpe) && codecSearch(x).isDefined =>
            accessorsFor(x, explicitParamNames(applySym).flatMap(_.headOption)).headOption.map(accessor =>
              Candidate(x, applySym, accessor)
            )
          case _ => Nil
        }
      }

    val distinctByX = candidates.foldLeft(List.empty[Candidate]) { (acc, candidate) =>
      if (acc.exists(_.x =:= candidate.x)) acc else acc :+ candidate
    }

    distinctByX match {
      case candidate :: Nil =>
        val Candidate(xTpe, applySym, Accessor(accessorSym, isExtension)) = candidate
        xTpe.asType match {
          case '[x] =>
            val underlying =
              codecSearch(xTpe).get.tree.asExprOf[PathCodecOf[x]]
            val applyResult = finalResult(applySym.termRef.widen)

            def applyCall(value: Expr[x]): Expr[Any] =
              Apply(Select(Ref(companion), applySym), List(value.asTerm)).asExpr

            def decode(value: Expr[x]): Expr[Either[String, A]] =
              if (applyResult =:= aTpe)
                '{
                  try Right(${ applyCall(value).asExprOf[A] })
                  catch {
                    case scala.util.control.NonFatal(error) =>
                      Left(Option(error.getMessage).getOrElse(error.toString))
                  }
                }
              else if (applyResult =:= TypeRepr.of[Either[String, A]])
                applyCall(value).asExprOf[Either[String, A]]
              else if (applyResult =:= TypeRepr.of[Option[A]])
                '{ ${ applyCall(value).asExprOf[Option[A]] }.toRight("no value") }
              else
                report.errorAndAbort(
                  s"Cannot derive PathCodecOf[${aTpe.show}]: `${applySym.name}` returns " +
                    s"${applyResult.show}; expected ${aTpe.show}, Either[String, ${aTpe.show}], or Option[${aTpe.show}]."
                )

            def accessorCall(value: Expr[A]): Expr[x] =
              if (isExtension)
                Apply(Ref(accessorSym), List(value.asTerm)).asExprOf[x]
              else
                accessorSym.termRef.widen match {
                  case mt: MethodType if mt.paramTypes.isEmpty =>
                    Apply(Select(value.asTerm, accessorSym), Nil).asExprOf[x]
                  case _ =>
                    Select(value.asTerm, accessorSym).asExprOf[x]
                }

            def encode(value: Expr[A]): Expr[Either[String, x]] =
              '{ Right(${ accessorCall(value) }) }

            '{
              PathCodecOf.instance[A, x](
                ${ underlying },
                (value: x) => ${ decode('value) },
                (value: A) => ${ encode('value) }
              )
            }
        }
      case Nil =>
        val seen =
          if (applyCandidates.isEmpty)
            "no single-argument `apply` method was found"
          else
            applyCandidates.map { sym =>
              val params = explicitParams(sym).map(_.map(_.show).mkString(", ")).getOrElse("?")
              s"`apply($params)`"
            }
              .mkString(", ")
        report.errorAndAbort(
          s"Cannot derive PathCodecOf[${aTpe.show}]: $seen, or no matching accessor/PathCodecOf was found. " +
            s"Add to ${aTpe.show}'s companion a single-argument `apply` whose parameter has a PathCodecOf " +
            s"and an accessor (member or extension) returning that parameter type, or provide a given PathCodecOf[${aTpe.show}]."
        )
      case multiple =>
        val fits = multiple.map { candidate =>
          val accessor = if (candidate.accessor.extension) "extension" else "member"
          s"`apply(${candidate.x.show})` with $accessor accessor `${candidate.accessor.sym.name}`"
        }
          .mkString("; ")
        report.errorAndAbort(
          s"Ambiguous PathCodecOf[${aTpe.show}] derivation: $fits. " +
            s"Provide an explicit given PathCodecOf[${aTpe.show}] to choose one."
        )
    }
  }
}
