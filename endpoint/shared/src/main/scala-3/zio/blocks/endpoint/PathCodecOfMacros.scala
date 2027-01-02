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

    def paramTypesOf(t: TypeRepr): Option[List[TypeRepr]] =
      t match {
        case _: PolyType                      => None
        case mt: MethodType if !mt.isImplicit => paramTypesOf(mt.resType).map(mt.paramTypes ::: _)
        case _                                => Some(Nil)
      }

    def explicitParams(sym: Symbol): Option[List[TypeRepr]] =
      paramTypesOf(sym.termRef.widen)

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

    /**
     * `name` differs from `sym.name` for a private case field, read through
     * `_1`.
     */
    final case class Accessor(sym: Symbol, name: String, extension: Boolean)

    /**
     * `accessors` holds one element, or all the fits when none can be
     * preferred.
     */
    final case class Candidate(x: TypeRepr, applySym: Symbol, accessors: List[Accessor])

    def isUserAccessor(sym: Symbol): Boolean =
      (sym.isDefDef || sym.isValDef) && isPublic(sym) &&
        !excludedAccessors.contains(sym.name) && !sym.name.startsWith("copy$default$")

    def isMemberAccessor(sym: Symbol, x: TypeRepr): Boolean =
      isUserAccessor(sym) && !sym.flags.is(Flags.Synthetic) && {
        val tpe = aTpe.memberType(sym)
        paramTypesOf(tpe).contains(Nil) && finalResult(tpe).widenByName =:= x
      }

    def isRestricted(sym: Symbol): Boolean =
      sym.privateWithin.isDefined || sym.protectedWithin.isDefined

    val caseFields =
      if (aSym.isClassDef && aSym.flags.is(Flags.Case)) aSym.caseFields else Nil

    /**
     * The case fields of type `x`, public or not. A field that user code may
     * not be able to select is read through its synthetic `_n`.
     */
    def caseFieldAccessors(x: TypeRepr): List[Accessor] =
      caseFields.zipWithIndex.flatMap { case (field, index) =>
        if (!(aTpe.memberType(field).widenByName =:= x)) None
        else {
          val reader =
            if (isPublic(field) && !isRestricted(field)) Some(field)
            else aSym.declaredMethods.find(_.name == s"_${index + 1}")
          reader.map(Accessor(_, field.name, extension = false))
        }
      }

    def searchAccessors(x: TypeRepr, preferredName: Option[String]): List[Accessor] = {
      val declared =
        (aSym.declaredFields ++ aSym.declaredMethods)
          .filter(sym => sym.owner == aSym && isMemberAccessor(sym, x))
      // Inherited members count only when they carry the name of the `apply` parameter.
      // Each base class is asked, because a constructor parameter of that name hides
      // the inherited member from `aSym.fieldMember`.
      val inherited =
        preferredName.filter(_ => aSym.isClassDef).toList.flatMap { name =>
          aTpe.baseClasses.tail
            .flatMap(base => base.declaredField(name) :: base.declaredMethod(name))
            .filter(sym => sym.exists && isMemberAccessor(sym, x))
        }
      // First, so that the field named like the parameter is read as `caseFieldAccessors` says.
      val namedFields = caseFieldAccessors(x).filter(a => preferredName.contains(a.name))
      val member      = namedFields ++ (declared ++ inherited).map(sym => Accessor(sym, sym.name, extension = false))
      val extension   =
        companion.declaredMethods.flatMap { sym =>
          if (!sym.isDefDef || !isUserAccessor(sym)) Nil
          else
            explicitParams(sym) match {
              case Some(List(p)) if p =:= aTpe && finalResult(sym.termRef.widen) =:= x =>
                List(Accessor(sym, sym.name, extension = true))
              case _ => Nil
            }
        }
      // `private[pkg]` and `protected[pkg]` members count only if named like the parameter.
      // A member shadows an extension method of the same name.
      val fits = (member ++ extension)
        .filter(a => preferredName.contains(a.name) || !isRestricted(a.sym))
        .distinctBy(_.name)
      val named = fits.filter(a => preferredName.contains(a.name))
      if (named.nonEmpty) named else fits
    }

    // The field of a single-field case class is always the accessor for its type.
    def accessorsFor(x: TypeRepr, preferredName: Option[String]): List[Accessor] = {
      val fields = caseFieldAccessors(x)
      if (caseFields.sizeIs == 1 && fields.nonEmpty) fields else searchAccessors(x, preferredName)
    }

    def describe(accessor: Accessor): String = {
      val kind = if (accessor.extension) "extension" else "member"
      s"$kind accessor `${accessor.name}`"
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
            val accessors = accessorsFor(x, explicitParamNames(applySym).flatMap(_.headOption))
            if (accessors.isEmpty) Nil else List(Candidate(x, applySym, accessors))
          case _ => Nil
        }
      }

    val distinctByX = candidates.foldLeft(List.empty[Candidate]) { (acc, candidate) =>
      if (acc.exists(_.x =:= candidate.x)) acc else acc :+ candidate
    }

    // A single-field case class derives through the `apply` taking its field's type, if one is usable. A
    // `private[pkg]` one is not preferred, because it may skip the validation of a public `apply`.
    val chosen = caseFields match {
      case List(field) =>
        distinctByX
          .find(c => c.x =:= aTpe.memberType(field).widenByName && !isRestricted(c.applySym))
          .fold(distinctByX)(List(_))
      case _ => distinctByX
    }

    chosen match {
      case Candidate(xTpe, applySym, List(Accessor(accessorSym, _, isExtension))) :: Nil =>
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
      case Candidate(x, applySym, accessors) :: Nil =>
        val param = explicitParamNames(applySym).flatMap(_.headOption).getOrElse("?")
        val fits  = accessors.map(describe).mkString("; ")
        report.errorAndAbort(
          s"Ambiguous PathCodecOf[${aTpe.show}] derivation: several accessors return ${x.show} and none is named " +
            s"`$param` like the `apply` parameter: $fits. Rename the accessor that returns the value given to " +
            s"`apply` to `$param`, make the other accessors private, or provide an explicit given " +
            s"PathCodecOf[${aTpe.show}]."
        )
      case multiple =>
        val fits = multiple.flatMap { candidate =>
          candidate.accessors.map(accessor => s"`apply(${candidate.x.show})` with ${describe(accessor)}")
        }
          .mkString("; ")
        report.errorAndAbort(
          s"Ambiguous PathCodecOf[${aTpe.show}] derivation: $fits. " +
            s"Provide an explicit given PathCodecOf[${aTpe.show}] to choose one."
        )
    }
  }
}
