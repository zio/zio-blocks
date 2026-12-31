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

package zio.blocks.schema

import scala.collection.immutable.ArraySeq
import scala.collection.mutable
import scala.reflect.ClassTag
import scala.quoted._
import zio.blocks.schema.{Term => SchemaTerm}
import zio.blocks.schema.binding._
import zio.blocks.schema.binding.RegisterOffset._
import zio.blocks.docs.Doc

/** Adds `derived` to the [[Schema]] companion. */
trait SchemaCompanionVersionSpecific {

  /**
   * Derives the schema of `A` at compile time. It supports case classes and
   * other classes whose constructor parameters are `val`s or `var`s, sealed
   * traits and sealed abstract classes with their cases, case objects, options,
   * arrays and collections, and ZIO Prelude newtypes. On Scala 3 it also
   * supports enums, union types, generic and named tuples, opaque types and
   * Neotype newtypes, and `derives Schema` calls it.
   *
   * For each field or case type it uses the implicit `Schema` in scope when
   * there is one, so an `implicit val` of type `Schema[LocalDate]` changes how
   * every `LocalDate` field is represented, in every format. An implicit codec
   * in scope, such as a `JsonCodec`, is not used. Annotations that extend
   * [[Modifier.Term]] on fields and cases, and [[Modifier.Reflect]] on the
   * type, become modifiers of the schema.
   *
   * Derivation fails to compile for a type it cannot derive (`Cannot derive
   * schema for ...`), and for a field marked `transient` or `encodeTransient`
   * that has no default value and is neither an `Option` nor a collection.
   *
   * Deriving, from inside a class, a sealed trait declared in that class whose
   * case classes sit in the trait's companion crashes the compiler. Derive the
   * trait's schema in its companion instead, or declare the model in an object.
   *
   * {{{
   * sealed trait Format
   * object Format {
   *   case object Hardcover                  extends Format
   *   final case class Ebook(sizeMb: Double) extends Format
   *   implicit val schema: Schema[Format] = Schema.derived
   * }
   *
   * final case class Book(format: Format, title: String)
   * object Book {
   *   implicit val schema: Schema[Book] = Schema.derived
   * }
   *
   * val json = Schema[Book].jsonCodec.encodeToString(Book(Format.Ebook(2.5), "Zionomicon"))
   * // {"format":{"Ebook":{"sizeMb":2.5}},"title":"Zionomicon"}
   * }}}
   *
   * @see
   *   [[https://zioblocks.com/reference/schema/schema/ Schema]]
   */
  inline def derived[A]: Schema[A] = ${ SchemaCompanionVersionSpecificImpl.derived }
}

/** The implementation of the `Schema.derived` macro. */
private object SchemaCompanionVersionSpecificImpl {

  /** Expands `Schema.derived[A]`. */
  def derived[A: Type](using Quotes): Expr[Schema[A]] = new SchemaCompanionVersionSpecificImpl().derived[A]

  private implicit val fullTermNameOrdering: Ordering[Array[String]] = new Ordering[Array[String]] {
    override def compare(x: Array[String], y: Array[String]): Int = {
      val minLen = Math.min(x.length, y.length)
      var idx    = 0
      while (idx < minLen) {
        val cmp = x(idx).compareTo(y(idx))
        if (cmp != 0) return cmp
        idx += 1
      }
      x.length.compare(y.length)
    }
  }
}

/**
 * The `Schema.derived` macro for one expansion; it caches the schemas it
 * derives for nested types.
 */
private class SchemaCompanionVersionSpecificImpl(using Quotes) {
  import quotes.reflect._
  import zio.blocks.schema.SchemaCompanionVersionSpecificImpl.fullTermNameOrdering

  private val intTpe                     = defn.IntClass.typeRef
  private val floatTpe                   = defn.FloatClass.typeRef
  private val longTpe                    = defn.LongClass.typeRef
  private val doubleTpe                  = defn.DoubleClass.typeRef
  private val booleanTpe                 = defn.BooleanClass.typeRef
  private val byteTpe                    = defn.ByteClass.typeRef
  private val charTpe                    = defn.CharClass.typeRef
  private val shortTpe                   = defn.ShortClass.typeRef
  private val unitTpe                    = defn.UnitClass.typeRef
  private val anyRefTpe                  = defn.AnyRefClass.typeRef
  private val anyTpe                     = defn.AnyClass.typeRef
  private val stringTpe                  = defn.StringClass.typeRef
  private val schemaTpe                  = Symbol.requiredClass("zio.blocks.schema.Schema").typeRef
  private val tupleTpe                   = Symbol.requiredClass("scala.Tuple").typeRef
  private val arrayClass                 = defn.ArrayClass
  private val arrayOfAnyTpe              = arrayClass.typeRef.appliedTo(anyTpe)
  private val newArray                   = Select(New(TypeIdent(arrayClass)), arrayClass.primaryConstructor)
  private val newArrayOfAny              = newArray.appliedToType(anyTpe)
  private val wildcard                   = TypeBounds(defn.NothingClass.typeRef, anyTpe)
  private val arrayOfWildcardTpe         = arrayClass.typeRef.appliedTo(wildcard)
  private val iterableOfWildcardTpe      = Symbol.requiredClass("scala.collection.Iterable").typeRef.appliedTo(wildcard)
  private val iteratorOfWildcardTpe      = Symbol.requiredClass("scala.collection.Iterator").typeRef.appliedTo(wildcard)
  private val modifierReflectTpe         = Symbol.requiredClass("zio.blocks.schema.Modifier.Reflect").typeRef
  private val modifierTermTpe            = Symbol.requiredClass("zio.blocks.schema.Modifier.Term").typeRef
  private val modifierTransientTpe       = Symbol.requiredClass("zio.blocks.schema.Modifier.transient").typeRef
  private val modifierEncodeTransientTpe = Symbol.requiredClass("zio.blocks.schema.Modifier.encodeTransient").typeRef
  private val iArrayOfAnyRefTpe          = TypeRepr.of[IArray[AnyRef]]
  private val fromIArrayMethod           = Select.unique(Ref(Symbol.requiredModule("scala.runtime.TupleXXL")), "fromIArray")
  private val asInstanceOfMethod         = anyTpe.typeSymbol.declaredMethod("asInstanceOf").head
  private val productElementMethod       = tupleTpe.typeSymbol.methodMember("productElement").head
  private lazy val toTupleMethod         = Select.unique(Ref(Symbol.requiredModule("scala.NamedTuple")), "toTuple")

  private def fail(msg: String): Nothing = CommonMacroOps.fail(msg)

  private def isEnumValue(tpe: TypeRepr): Boolean = CommonMacroOps.isEnumValue(tpe)

  private def isEnumOrModuleValue(tpe: TypeRepr): Boolean = CommonMacroOps.isEnumOrModuleValue(tpe)

  private def isSealedTraitOrAbstractClass(tpe: TypeRepr): Boolean = CommonMacroOps.isSealedTraitOrAbstractClass(tpe)

  private def isOpaque(tpe: TypeRepr): Boolean = CommonMacroOps.isOpaque(tpe)

  private def opaqueDealias(tpe: TypeRepr): TypeRepr = CommonMacroOps.opaqueDealias(tpe)

  private def isZioPreludeNewtype(tpe: TypeRepr): Boolean = CommonMacroOps.isZioPreludeNewtype(tpe)

  private def buildTypeIdForZioPreludeNewtype[T: Type](tpe: TypeRepr)(using Quotes): Expr[zio.blocks.typeid.TypeId[T]] =
    tpe match {
      // The same TypeId as TypeId.of, so a derived newtype schema and one written with Schema#transform agree.
      case TypeRef(_, "Type") => '{ zio.blocks.typeid.TypeId.of[T] }
      case _                  =>
        fail(s"Cannot build TypeId for zio-prelude newtype: ${tpe.show}. Expected TypeRef(compTpe, \"Type\").")
    }

  private def isNeotypeNewtype(tpe: TypeRepr): Boolean = tpe match {
    case TypeRef(compTpe, "Type") =>
      compTpe.baseClasses.exists { cls =>
        val fn = cls.fullName
        fn == "neotype.Newtype" || fn == "neotype.Subtype"
      }
    case _ => false
  }

  private def neotypeNewtypeDealias(tpe: TypeRepr): TypeRepr = tpe match {
    case TypeRef(compTpe, _) =>
      compTpe.baseClasses.find { cls =>
        val fn = cls.fullName
        fn == "neotype.Newtype" || fn == "neotype.Subtype"
      } match {
        case Some(cls) =>
          val bt = compTpe.baseType(cls)
          bt.typeArgs.headOption.map(_.dealias).getOrElse(cannotDealiasNeotypeNewtype(tpe))
        case _ => cannotDealiasNeotypeNewtype(tpe)
      }
    case _ => cannotDealiasNeotypeNewtype(tpe)
  }

  private def cannotDealiasNeotypeNewtype(tpe: TypeRepr): Nothing =
    fail(s"Cannot dealias neotype newtype: ${tpe.show}.")

  private def buildTypeIdForNeotypeNewtype[T: Type](tpe: TypeRepr)(using Quotes): Expr[zio.blocks.typeid.TypeId[T]] =
    tpe match {
      case TypeRef(compTpe, "Type") =>
        val companionSym = compTpe.typeSymbol
        val newtypeName  = companionSym.name.stripSuffix("$")
        val ownerExpr    = buildOwner(companionSym.owner)
        val reprExpr     = neotypeNewtypeDealias(tpe).asType match {
          case '[s] => '{ zio.blocks.typeid.TypeRepr.Ref(zio.blocks.typeid.TypeId.of[s]) }
        }
        '{ zio.blocks.typeid.TypeId.opaque[T](${ Expr(newtypeName) }, $ownerExpr, representation = $reprExpr) }
      case _ =>
        fail(s"Cannot build TypeId for neotype newtype: ${tpe.show}. Expected TypeRef(compTpe, \"Type\").")
    }

  private def buildOwner(sym: Symbol)(using Quotes): Expr[zio.blocks.typeid.Owner] = {
    def loop(s: Symbol, acc: List[Expr[zio.blocks.typeid.Owner.Segment]]): List[Expr[zio.blocks.typeid.Owner.Segment]] =
      if (s.isNoSymbol || s == defn.RootPackage || s == defn.RootClass || s == defn.EmptyPackageClass) {
        acc
      } else if (s.isPackageDef) {
        loop(s.owner, '{ zio.blocks.typeid.Owner.Package(${ Expr(s.name) }) } :: acc)
      } else if (s.isClassDef && s.flags.is(Flags.Module)) {
        loop(s.owner, '{ zio.blocks.typeid.Owner.Term(${ Expr(s.name.stripSuffix("$")) }) } :: acc)
      } else if (s.isClassDef) {
        loop(s.owner, '{ zio.blocks.typeid.Owner.Type(${ Expr(s.name) }) } :: acc)
      } else {
        loop(s.owner, acc)
      }

    val segments = loop(sym, Nil)
    '{ zio.blocks.typeid.Owner(${ Expr.ofList(segments) }) }
  }

  private def zioPreludeNewtypeDealias(tpe: TypeRepr): TypeRepr = CommonMacroOps.zioPreludeNewtypeDealias(tpe)

  private def isTypeRef(tpe: TypeRepr): Boolean = CommonMacroOps.isTypeRef(tpe)

  private def typeRefDealias(tpe: TypeRepr): TypeRepr = CommonMacroOps.typeRefDealias(tpe)

  private def dealiasOnDemand(tpe: TypeRepr): TypeRepr = CommonMacroOps.dealiasOnDemand(tpe)

  private def isUnion(tpe: TypeRepr): Boolean = CommonMacroOps.isUnion(tpe)

  private def allUnionTypes(tpe: TypeRepr): List[TypeRepr] = CommonMacroOps.allUnionTypes(tpe)

  private def isNonAbstractScalaClass(tpe: TypeRepr): Boolean = CommonMacroOps.isNonAbstractScalaClass(tpe)

  private def isOpaqueOrNewtype(tpe: TypeRepr): Boolean =
    isOpaque(tpe) || isZioPreludeNewtype(tpe) || isNeotypeNewtype(tpe)

  private def isConcreteType(tpe: TypeRepr): Boolean = tpe.dealias match {
    case TypeBounds(_, _)         => false
    case AppliedType(tycon, args) =>
      isConcreteType(tycon) && args.forall(arg => isConcreteType(arg))
    case tr: TypeRef =>
      val sym = tr.typeSymbol
      sym != Symbol.noSymbol &&
      !sym.isTypeParam &&
      !sym.flags.is(Flags.Deferred) &&
      !sym.flags.is(Flags.Opaque)
    case _ => false
  }

  private def isExactImmutableList(tpe: TypeRepr): Boolean = tpe match {
    case AppliedType(tycon, _ :: Nil) =>
      tycon.dealias.typeSymbol.fullName == "scala.collection.immutable.List"
    case _ => false
  }

  private def isCaseClassRef(tpe: TypeRepr): Boolean =
    !isOption(tpe) && !(tpe <:< TypeRepr.of[AnyVal]) && tpe.classSymbol.exists { sym =>
      val flags = sym.flags
      flags.is(Flags.Case) &&
      !flags.is(Flags.Abstract) &&
      !flags.is(Flags.Trait) &&
      !flags.is(Flags.JavaDefined) &&
      !flags.is(Flags.Module) &&
      !flags.is(Flags.Enum) &&
      !sym.fullName.startsWith("scala.")
    }

  private def directFieldTag(fTpe: TypeRepr): Option[Int] = {
    val t = fTpe.dealias
    if (!isConcreteType(t) || isOpaqueOrNewtype(t)) None
    else if (t =:= intTpe) Some(1)
    else if (t =:= longTpe) Some(2)
    else if (t =:= floatTpe) Some(3)
    else if (t =:= doubleTpe) Some(4)
    else if (t =:= booleanTpe) Some(5)
    else if (t =:= byteTpe) Some(6)
    else if (t =:= charTpe) Some(7)
    else if (t =:= shortTpe) Some(8)
    else if (t =:= stringTpe) Some(9)
    else if (t =:= unitTpe) None
    else if (isExactImmutableList(t)) Some(10)
    else if (isCaseClassRef(t)) Some(0)
    else None
  }

  // === Structural Type Support (JVM only) ===

  private def isStructuralType(tpe: TypeRepr): Boolean = tpe.dealias match {
    case Refinement(_, _, _)            => true
    case t if t =:= TypeRepr.of[AnyRef] => true
    case _                              => false
  }

  private def getStructuralMembers(tpe: TypeRepr): List[(String, TypeRepr)] = {
    def collectMembers(t: TypeRepr): List[(String, TypeRepr)] = t match {
      case Refinement(parent, name, info) =>
        val memberType = info match {
          case MethodType(_, _, returnType) => returnType
          case ByNameType(underlying)       => underlying
          case other                        => other
        }
        (name, memberType) :: collectMembers(parent)
      case _ => Nil
    }
    collectMembers(tpe.dealias).reverse
  }

  private def structuralFieldOffset(tpe: TypeRepr): RegisterOffset = {
    val dealiased = tpe.dealias
    if (dealiased <:< intTpe) RegisterOffset(ints = 1)
    else if (dealiased <:< floatTpe) RegisterOffset(floats = 1)
    else if (dealiased <:< longTpe) RegisterOffset(longs = 1)
    else if (dealiased <:< doubleTpe) RegisterOffset(doubles = 1)
    else if (dealiased <:< booleanTpe) RegisterOffset(booleans = 1)
    else if (dealiased <:< byteTpe) RegisterOffset(bytes = 1)
    else if (dealiased <:< charTpe) RegisterOffset(chars = 1)
    else if (dealiased <:< shortTpe) RegisterOffset(shorts = 1)
    else if (dealiased <:< unitTpe) RegisterOffset.Zero
    else RegisterOffset(objects = 1)
  }

  private class StructuralFieldInfo(val name: String, val tpe: TypeRepr, val offset: RegisterOffset)

  private def typeArgs(tpe: TypeRepr): List[TypeRepr] = CommonMacroOps.typeArgs(tpe)

  private def isGenericTuple(tpe: TypeRepr): Boolean = CommonMacroOps.isGenericTuple(tpe)

  private val genericTupleTypeArgsCache = new mutable.HashMap[TypeRepr, List[TypeRepr]]

  private def genericTupleTypeArgs(tpe: TypeRepr): List[TypeRepr] =
    genericTupleTypeArgsCache.getOrElseUpdate(tpe, CommonMacroOps.genericTupleTypeArgs(tpe))

  private def normalizeGenericTuple(tpe: TypeRepr): TypeRepr =
    CommonMacroOps.normalizeGenericTuple(genericTupleTypeArgs(tpe))

  private def isNamedTuple(tpe: TypeRepr): Boolean = CommonMacroOps.isNamedTuple(tpe)

  private def isJavaTime(tpe: TypeRepr): Boolean = tpe.typeSymbol.fullName.startsWith("java.time.") &&
    (tpe <:< TypeRepr.of[java.time.temporal.Temporal] || tpe <:< TypeRepr.of[java.time.temporal.TemporalAmount])

  private def isIArray(tpe: TypeRepr): Boolean = tpe.typeSymbol.fullName == "scala.IArray$package$.IArray"

  private def isOption(tpe: TypeRepr): Boolean = tpe <:< TypeRepr.of[Option[?]]

  private def isCollection(tpe: TypeRepr): Boolean =
    tpe <:< iterableOfWildcardTpe || tpe <:< iteratorOfWildcardTpe || tpe <:< arrayOfWildcardTpe || isIArray(tpe)

  private def directSubTypes(tpe: TypeRepr): List[TypeRepr] = CommonMacroOps.directSubTypes(tpe)

  private val isNonRecursiveCache = new mutable.HashMap[TypeRepr, Boolean]

  private def isNonRecursive(tpe: TypeRepr, nestedTpes: List[TypeRepr] = Nil): Boolean = isNonRecursiveCache
    .getOrElseUpdate(
      tpe,
      tpe <:< intTpe || tpe <:< floatTpe || tpe <:< longTpe || tpe <:< doubleTpe || tpe <:< booleanTpe ||
        tpe <:< byteTpe || tpe <:< charTpe || tpe <:< shortTpe || tpe <:< unitTpe ||
        tpe <:< stringTpe || tpe <:< TypeRepr.of[BigDecimal] || tpe <:< TypeRepr.of[BigInt] || isJavaTime(tpe) ||
        tpe <:< TypeRepr.of[java.util.Currency] || tpe <:< TypeRepr.of[java.util.UUID] || isEnumOrModuleValue(tpe) ||
        tpe <:< TypeRepr.of[DynamicValue] || !nestedTpes.contains(tpe) && {
          val nestedTpes_ = tpe :: nestedTpes
          if (isOption(tpe) || tpe <:< TypeRepr.of[Either[?, ?]] || isCollection(tpe)) {
            typeArgs(tpe).forall(isNonRecursive(_, nestedTpes_))
          } else if (isGenericTuple(tpe)) {
            genericTupleTypeArgs(tpe).forall(isNonRecursive(_, nestedTpes_))
          } else if (isSealedTraitOrAbstractClass(tpe)) directSubTypes(tpe).forall(isNonRecursive(_, nestedTpes_))
          else if (isUnion(tpe)) allUnionTypes(tpe).forall(isNonRecursive(_, nestedTpes_))
          else if (isNamedTuple(tpe)) isNonRecursive(typeArgs(tpe).last, nestedTpes_)
          else if (isNonAbstractScalaClass(tpe)) {
            val (tpeTypeArgs, tpeTypeParams, tpeParams) = tpe.classSymbol.get.primaryConstructor.paramSymss match {
              case tps :: ps if tps.exists(_.isTypeParam) => (typeArgs(tpe), tps, ps)
              case ps                                     => (Nil, Nil, ps)
            }
            tpeParams.forall(_.forall { symbol =>
              var fTpe = tpe.memberType(symbol).dealias
              if (tpeTypeArgs ne Nil) fTpe = fTpe.substituteTypes(tpeTypeParams, tpeTypeArgs)
              isNonRecursive(fTpe, nestedTpes_)
            })
          } else if (isOpaque(tpe)) {
            isNonRecursive(opaqueDealias(tpe), nestedTpes_)
          } else if (isZioPreludeNewtype(tpe)) {
            isNonRecursive(zioPreludeNewtypeDealias(tpe), nestedTpes_)
          } else if (isNeotypeNewtype(tpe)) {
            isNonRecursive(neotypeNewtypeDealias(tpe), nestedTpes_)
          } else if (isTypeRef(tpe)) {
            isNonRecursive(typeRefDealias(tpe), nestedTpes_)
          } else false
        }
    )

  private val fullTermNameCache = new mutable.HashMap[TypeRepr, Array[String]]

  private def toFullTermName(tpe: TypeRepr): Array[String] = {
    def calculate(tpe: TypeRepr): Array[String] =
      if (tpe =:= TypeRepr.of[java.lang.String]) Array("java", "lang", "String")
      else {
        var packages: List[String] = Nil
        var values: List[String]   = Nil
        var name: String           = null
        val isUnionTpe             = isUnion(tpe)
        if (isUnionTpe) name = "|"
        else {
          val tpeTypeSymbol = tpe.typeSymbol
          name = tpeTypeSymbol.name
          if (isEnumValue(tpe)) {
            values = name :: values
            name = tpe.termSymbol.name
          } else if (tpeTypeSymbol.flags.is(Flags.Module)) name = name.substring(0, name.length - 1)
          var owner = tpeTypeSymbol.owner
          while (owner != defn.RootClass) {
            val ownerName = owner.name
            if (owner.flags.is(Flags.Package)) packages = ownerName :: packages
            else if (owner.flags.is(Flags.Module)) values = ownerName.substring(0, ownerName.length - 1) :: values
            else values = ownerName :: values
            owner = owner.owner
          }
        }
        val result = new Array[String](packages.size + values.size + 1)
        var idx    = 0
        packages.foreach { p =>
          result(idx) = p
          idx += 1
        }
        values.foreach { v =>
          result(idx) = v
          idx += 1
        }
        result(idx) = name
        result
      }

    fullTermNameCache.getOrElseUpdate(
      tpe,
      calculate(tpe match {
        case TypeRef(compTpe, "Type") => compTpe
        case _                        => tpe
      })
    )
  }

  private def doc(tpe: TypeRepr)(using Quotes): Expr[Doc] = {
    if (isEnumValue(tpe)) tpe.termSymbol
    else tpe.typeSymbol
  }.docstring
    .fold('{ Doc.empty })(s =>
      '{
        Doc(
          zio.blocks.chunk.Chunk
            .single(zio.blocks.docs.Paragraph(zio.blocks.chunk.Chunk.single(zio.blocks.docs.Inline.Text(${ Expr(s) }))))
        )
      }
    )
    .asInstanceOf[Expr[Doc]]

  private def modifiers(tpe: TypeRepr)(using Quotes): Expr[Seq[Modifier.Reflect]] = {
    var modifiers: List[Expr[Modifier.Reflect]] = Nil
    {
      if (isEnumValue(tpe)) tpe.termSymbol
      else tpe.typeSymbol
    }.annotations.foreach { annotation =>
      if (annotation.tpe <:< modifierReflectTpe) {
        modifiers = annotation.asExpr.asInstanceOf[Expr[Modifier.Reflect]] :: modifiers
      }
    }
    if (modifiers eq Nil) '{ Nil } else Varargs(modifiers)
  }

  private def summonClassTag[T: Type](using Quotes): Expr[ClassTag[T]] =
    Expr.summon[ClassTag[T]].getOrElse(fail(s"No ClassTag available for ${TypeRepr.of[T].show}"))

  private val schemaRefs = new mutable.HashMap[TypeRepr, Expr[Schema[?]]]
  private val schemaDefs = new mutable.ListBuffer[ValDef]

  private def findImplicitOrDeriveSchema[T: Type](tpe: TypeRepr): Expr[Schema[T]] = schemaRefs
    .getOrElse(
      tpe, {
        val schemaTpeApplied = schemaTpe.appliedTo(tpe)
        Implicits.search(schemaTpeApplied) match {
          case v: ImplicitSearchSuccess => v.tree.asExpr.asInstanceOf[Expr[Schema[?]]]
          case _                        =>
            val name  = s"s${schemaRefs.size}"
            val flags =
              if (isNonRecursive(tpe)) Flags.Implicit
              else Flags.Implicit | Flags.Lazy
            val symbol = Symbol.newVal(Symbol.spliceOwner, name, schemaTpeApplied, flags, Symbol.noSymbol)
            val ref    = Ref(symbol).asExpr.asInstanceOf[Expr[Schema[?]]]
            // adding the schema reference before its derivation to avoid an endless loop on recursive data structures
            schemaRefs.update(tpe, ref)
            implicit val quotes: Quotes = symbol.asQuotes
            val schema                  = deriveSchema(tpe)
            schemaDefs.addOne(ValDef(symbol, new Some(schema.asTerm)))
            ref
        }
      }
    )
    .asInstanceOf[Expr[Schema[T]]]

  private class FieldInfo(
    val name: String,
    val tpe: TypeRepr,
    val defaultValue: Option[Term],
    val getter: Symbol,
    val usedRegisters: RegisterOffset,
    val modifiers: List[Term]
  )

  private final case class DirectField(name: String, tag: Int, getter: Symbol)

  private abstract class TypeInfo[T: Type] {
    def tpeTypeArgs: List[TypeRepr]

    def usedRegisters: Expr[RegisterOffset]

    def fields[S: Type](nameOverrides: Array[String])(using Quotes): Expr[Seq[SchemaTerm[Binding, S, ?]]]

    def constructor(in: Expr[Registers], offset: Expr[RegisterOffset])(using Quotes): Expr[T]

    def deconstructor(out: Expr[Registers], offset: Expr[RegisterOffset], in: Expr[T])(using Quotes): Term

    def fieldOffset(fTpe: TypeRepr): RegisterOffset = {
      val sTpe = dealiasOnDemand(fTpe)
      if (sTpe <:< intTpe) RegisterOffset(ints = 1)
      else if (sTpe <:< floatTpe) RegisterOffset(floats = 1)
      else if (sTpe <:< longTpe) RegisterOffset(longs = 1)
      else if (sTpe <:< doubleTpe) RegisterOffset(doubles = 1)
      else if (sTpe <:< booleanTpe) RegisterOffset(booleans = 1)
      else if (sTpe <:< byteTpe) RegisterOffset(bytes = 1)
      else if (sTpe <:< charTpe) RegisterOffset(chars = 1)
      else if (sTpe <:< shortTpe) RegisterOffset(shorts = 1)
      else if (sTpe <:< unitTpe) RegisterOffset.Zero
      else RegisterOffset(objects = 1)
    }

    def fieldConstructor(in: Expr[Registers], offset: Expr[RegisterOffset], fieldInfo: FieldInfo)(using
      Quotes
    ): Term = {
      val fTpe          = fieldInfo.tpe
      val usedRegisters = Expr(fieldInfo.usedRegisters)
      if (fTpe =:= intTpe) '{ $in.getInt($offset + $usedRegisters) }
      else if (fTpe =:= floatTpe) '{ $in.getFloat($offset + $usedRegisters) }
      else if (fTpe =:= longTpe) '{ $in.getLong($offset + $usedRegisters) }
      else if (fTpe =:= doubleTpe) '{ $in.getDouble($offset + $usedRegisters) }
      else if (fTpe =:= booleanTpe) '{ $in.getBoolean($offset + $usedRegisters) }
      else if (fTpe =:= byteTpe) '{ $in.getByte($offset + $usedRegisters) }
      else if (fTpe =:= charTpe) '{ $in.getChar($offset + $usedRegisters) }
      else if (fTpe =:= shortTpe) '{ $in.getShort($offset + $usedRegisters) }
      else if (fTpe =:= unitTpe) '{ () }
      else {
        fTpe.asType match {
          case '[ft] =>
            val sTpe = dealiasOnDemand(fTpe)
            if (sTpe <:< intTpe) '{ $in.getInt($offset + $usedRegisters).asInstanceOf[ft] }
            else if (sTpe <:< floatTpe) '{ $in.getFloat($offset + $usedRegisters).asInstanceOf[ft] }
            else if (sTpe <:< longTpe) '{ $in.getLong($offset + $usedRegisters).asInstanceOf[ft] }
            else if (sTpe <:< doubleTpe) '{ $in.getDouble($offset + $usedRegisters).asInstanceOf[ft] }
            else if (sTpe <:< booleanTpe) '{ $in.getBoolean($offset + $usedRegisters).asInstanceOf[ft] }
            else if (sTpe <:< byteTpe) '{ $in.getByte($offset + $usedRegisters).asInstanceOf[ft] }
            else if (sTpe <:< charTpe) '{ $in.getChar($offset + $usedRegisters).asInstanceOf[ft] }
            else if (sTpe <:< shortTpe) '{ $in.getShort($offset + $usedRegisters).asInstanceOf[ft] }
            else if (sTpe <:< unitTpe) '{ ().asInstanceOf[ft] }
            else '{ $in.getObject($offset + $usedRegisters).asInstanceOf[ft] }
        }
      }
    }.asTerm

    def toBlock(terms: List[Term]): Term = {
      val size = terms.size
      if (size > 1) Block(terms.init, terms.last)
      else if (size > 0) terms.head
      else Literal(UnitConstant())
    }
  }

  private class ClassInfo[T: Type](tpe: TypeRepr) extends TypeInfo {
    private val tpeClassSymbol     = tpe.classSymbol.get
    private val primaryConstructor = tpeClassSymbol.primaryConstructor
    // caching of expensive calls of field and method member gathering
    private var fieldMembers: List[Symbol]                                   = null
    private var methodMembers: List[Symbol]                                  = null
    private var companionRefAndClass: (Ref, Symbol)                          = null
    val tpeTypeArgs: List[TypeRepr]                                          = typeArgs(tpe)
    private val (tpeTypeParams: List[Symbol], tpeParams: List[List[Symbol]]) =
      primaryConstructor.paramSymss match {
        case tps :: ps if tps.exists(_.isTypeParam) => (tps, ps)
        case ps                                     => (Nil, ps)
      }
    val (fieldInfos: List[List[FieldInfo]], usedRegisters: Expr[RegisterOffset]) = {
      val caseFields    = tpeClassSymbol.caseFields
      var usedRegisters = RegisterOffset.Zero
      var idx           = 0
      (
        tpeParams.map(_.map { symbol =>
          idx += 1
          var fTpe = tpe.memberType(symbol).dealias
          if (tpeTypeArgs ne Nil) fTpe = fTpe.substituteTypes(tpeTypeParams, tpeTypeArgs)
          val name   = symbol.name
          val getter = caseFields
            .find(_.name == name)
            .orElse {
              if (fieldMembers eq null) fieldMembers = tpeClassSymbol.fieldMembers
              fieldMembers.find(_.name == name)
            }
            .orElse {
              if (methodMembers eq null) methodMembers = tpeClassSymbol.methodMembers
              methodMembers.find(member => member.name == name && member.flags.is(Flags.FieldAccessor))
            }
            .getOrElse(Symbol.noSymbol)
          if (!getter.exists || getter.flags.is(Flags.PrivateLocal)) fail {
            s"Field or getter '$name' of '${tpe.show}' should be defined as 'val' or 'var' in the primary constructor."
          }
          var modifiers: List[Term] = Nil
          getter.annotations.foreach { annotation =>
            val aTpe = annotation.tpe
            if (aTpe <:< modifierTermTpe) modifiers = annotation :: modifiers
          }
          val defaultValue = if (symbol.flags.is(Flags.HasDefault)) {
            if (companionRefAndClass eq null) {
              val tpeTypeSymbol = tpe.typeSymbol
              companionRefAndClass = (Ref(tpeTypeSymbol.companionModule), tpeTypeSymbol.companionClass)
            }
            val dvMethod        = companionRefAndClass._2.declaredMethod("$lessinit$greater$default$" + idx).head
            val dvSelectNoTypes = Select(companionRefAndClass._1, dvMethod)
            new Some(dvMethod.paramSymss match {
              case Nil                                          => dvSelectNoTypes
              case List(params) if params.exists(_.isTypeParam) => dvSelectNoTypes.appliedToTypes(tpeTypeArgs)
              case _                                            =>
                fail {
                  s"Default values of non-first parameter lists are not supported for '$symbol' in class '${tpe.show}'."
                }
            })
          } else {
            if (
              modifiers.exists(m => m.tpe <:< modifierTransientTpe || m.tpe <:< modifierEncodeTransientTpe) &&
              !isOption(fTpe) &&
              !isCollection(fTpe)
            ) {
              fail(s"Missing default value for transient or encodeTransient field '$name' in '${tpe.show}'")
            }
            None
          }
          val fieldInfo = new FieldInfo(name, fTpe, defaultValue, getter, usedRegisters, modifiers)
          usedRegisters = RegisterOffset.add(usedRegisters, fieldOffset(fTpe))
          fieldInfo
        }),
        Expr(usedRegisters)
      )
    }

    def directFields: Option[List[DirectField]] = {
      val flags = tpeClassSymbol.flags
      if (
        !flags.is(Flags.Case) ||
        flags.is(Flags.Abstract) ||
        flags.is(Flags.Trait) ||
        flags.is(Flags.JavaDefined) ||
        flags.is(Flags.Module) ||
        flags.is(Flags.Enum) ||
        tpeClassSymbol.fullName.startsWith("scala.")
      ) None
      else
        fieldInfos match {
          case List(infos) if infos.nonEmpty && infos.lengthCompare(32) <= 0 =>
            if (
              isOpaqueOrNewtype(tpe) ||
              isOption(tpe) ||
              (tpe <:< TypeRepr.of[AnyVal]) ||
              !isConcreteType(tpe)
            ) None
            else {
              val len    = infos.length
              val result = new mutable.ListBuffer[DirectField]
              var idx    = 0
              var ok     = true
              while (ok && idx < len) {
                val fi         = infos(idx)
                val fieldFlags = fi.getter.flags
                if (
                  fi.defaultValue.nonEmpty ||
                  fi.modifiers.nonEmpty ||
                  fieldFlags.is(Flags.Private) ||
                  fieldFlags.is(Flags.Protected) ||
                  fieldFlags.is(Flags.PrivateLocal) ||
                  fieldFlags.is(Flags.Mutable)
                ) ok = false
                else
                  directFieldTag(fi.tpe) match {
                    case Some(tag) => result.addOne(DirectField(fi.name, tag, fi.getter))
                    case None      => ok = false
                  }
                idx += 1
              }
              if (ok) Some(result.toList) else None
            }
          case _ => None
        }
    }

    def fields[S: Type](nameOverrides: Array[String])(using Quotes): Expr[Seq[SchemaTerm[Binding, S, ?]]] = {
      var idx = -1
      Varargs(fieldInfos.flatMap(_.map { fieldInfo =>
        val fTpe = fieldInfo.tpe
        fTpe.asType match {
          case '[ft] =>
            idx += 1
            val schema   = findImplicitOrDeriveSchema[ft](fTpe)
            val isNonRec = isNonRecursive(fTpe)
            val name     = Expr {
              if (idx < nameOverrides.length) nameOverrides(idx)
              else fieldInfo.name
            }
            val modifiers = fieldInfo.modifiers
            lazy val ms   = Varargs(modifiers.map(_.asExpr.asInstanceOf[Expr[Modifier.Term]]))
            fieldInfo.defaultValue match {
              case Some(dvSelect) =>
                val dv = dvSelect.asExpr.asInstanceOf[Expr[ft]]
                if (modifiers eq Nil) {
                  '{ new Reflect.Deferred(() => $schema.reflect).defaultValue($dv).asTerm[S]($name) }
                } else {
                  '{
                    new Reflect.Deferred(() => $schema.reflect)
                      .defaultValue($dv)
                      .asTerm[S]($name)
                      .copy(modifiers = $ms)
                  }
                }
              case _ =>
                if (modifiers eq Nil) {
                  if (isNonRec) '{ $schema.reflect.asTerm[S]($name) }
                  else '{ new Reflect.Deferred(() => $schema.reflect).asTerm[S]($name) }
                } else {
                  if (isNonRec) '{ $schema.reflect.asTerm[S]($name).copy(modifiers = $ms) }
                  else '{ new Reflect.Deferred(() => $schema.reflect).asTerm[S]($name).copy(modifiers = $ms) }
                }
            }
        }
      }))
    }

    def constructor(in: Expr[Registers], offset: Expr[RegisterOffset])(using Quotes): Expr[T] = {
      val constructor    = Select(New(Inferred(tpe)), primaryConstructor).appliedToTypes(tpeTypeArgs)
      val constructorTpe = tpe.memberType(primaryConstructor).widen
      val argss          = fieldInfos.zip(tpeParams).map { case (fis, params) =>
        fis.zip(params).map { case (fi, paramSym) =>
          val arg = fieldConstructor(in, offset, fi)
          constructorTpe.memberType(paramSym) match {
            case AnnotatedType(_, annot) if annot.tpe.typeSymbol == defn.RepeatedAnnot =>
              Typed(arg, Inferred(defn.RepeatedParamClass.typeRef.appliedTo(fi.tpe.typeArgs.head)))
            case _ => arg
          }
        }
      }
      argss.tail.foldLeft(Apply(constructor, argss.head))(Apply(_, _)).asExpr.asInstanceOf[Expr[T]]
    }

    def deconstructor(out: Expr[Registers], offset: Expr[RegisterOffset], in: Expr[T])(using Quotes): Term =
      toBlock(fieldInfos.flatMap(_.map { fieldInfo =>
        val fTpe          = fieldInfo.tpe
        val getter        = Select(in.asTerm, fieldInfo.getter).asExpr
        val usedRegisters = Expr(fieldInfo.usedRegisters)
        {
          if (fTpe <:< intTpe) '{ $out.setInt($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[Int]] }) }
          else if (fTpe <:< floatTpe) {
            '{ $out.setFloat($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[Float]] }) }
          } else if (fTpe <:< longTpe) {
            '{ $out.setLong($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[Long]] }) }
          } else if (fTpe <:< doubleTpe) {
            '{ $out.setDouble($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[Double]] }) }
          } else if (fTpe <:< booleanTpe) {
            '{ $out.setBoolean($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[Boolean]] }) }
          } else if (fTpe <:< byteTpe) {
            '{ $out.setByte($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[Byte]] }) }
          } else if (fTpe <:< charTpe) {
            '{ $out.setChar($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[Char]] }) }
          } else if (fTpe <:< shortTpe) {
            '{ $out.setShort($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[Short]] }) }
          } else if (fTpe <:< unitTpe) '{ () }
          else if (fTpe <:< anyRefTpe) {
            '{ $out.setObject($offset + $usedRegisters, ${ getter.asInstanceOf[Expr[AnyRef]] }) }
          } else {
            val sTpe = dealiasOnDemand(fTpe)
            if (sTpe <:< intTpe) '{ $out.setInt($offset + $usedRegisters, $getter.asInstanceOf[Int]) }
            else if (sTpe <:< floatTpe) '{ $out.setFloat($offset + $usedRegisters, $getter.asInstanceOf[Float]) }
            else if (sTpe <:< longTpe) '{ $out.setLong($offset + $usedRegisters, $getter.asInstanceOf[Long]) }
            else if (sTpe <:< doubleTpe) {
              '{ $out.setDouble($offset + $usedRegisters, $getter.asInstanceOf[Double]) }
            } else if (sTpe <:< booleanTpe) {
              '{ $out.setBoolean($offset + $usedRegisters, $getter.asInstanceOf[Boolean]) }
            } else if (sTpe <:< byteTpe) '{ $out.setByte($offset + $usedRegisters, $getter.asInstanceOf[Byte]) }
            else if (sTpe <:< charTpe) '{ $out.setChar($offset + $usedRegisters, $getter.asInstanceOf[Char]) }
            else if (sTpe <:< shortTpe) '{ $out.setShort($offset + $usedRegisters, $getter.asInstanceOf[Short]) }
            else if (sTpe <:< unitTpe) '{ () }
            else '{ $out.setObject($offset + $usedRegisters, $getter.asInstanceOf[AnyRef]) }
          }
        }.asTerm
      }))
  }

  private class GenericTupleInfo[T: Type](tpe: TypeRepr) extends TypeInfo {
    val tpeTypeArgs: List[TypeRepr]                                        = genericTupleTypeArgs(tpe)
    val (fieldInfos: List[FieldInfo], usedRegisters: Expr[RegisterOffset]) = {
      var usedRegisters = RegisterOffset.Zero
      (
        tpeTypeArgs.map {
          var idx = 0
          fTpe =>
            idx += 1
            val fieldInfo = new FieldInfo(s"_$idx", fTpe, None, Symbol.noSymbol, usedRegisters, Nil)
            usedRegisters = RegisterOffset.add(usedRegisters, fieldOffset(fTpe))
            fieldInfo
        },
        Expr(usedRegisters)
      )
    }

    def fields[S: Type](nameOverrides: Array[String])(using Quotes): Expr[Seq[SchemaTerm[Binding, S, ?]]] =
      Varargs(fieldInfos.map {
        var idx = -1
        fieldInfo =>
          idx += 1
          val fTpe = fieldInfo.tpe
          fTpe.asType match {
            case '[ft] =>
              val schema = findImplicitOrDeriveSchema[ft](fTpe)
              val name   = Expr {
                if (idx < nameOverrides.length) nameOverrides(idx)
                else fieldInfo.name
              }
              if (isNonRecursive(fTpe)) '{ $schema.reflect.asTerm[S]($name) }
              else '{ new Reflect.Deferred(() => $schema.reflect).asTerm[S]($name) }
          }
      })

    def constructor(in: Expr[Registers], offset: Expr[RegisterOffset])(using Quotes): Expr[T] =
      (if (fieldInfos eq Nil) Expr(EmptyTuple)
       else {
         val symbol      = Symbol.newVal(Symbol.spliceOwner, "xs", arrayOfAnyTpe, Flags.EmptyFlags, Symbol.noSymbol)
         val ref         = Ref(symbol)
         val update      = Select(ref, defn.Array_update)
         val assignments = fieldInfos.map {
           var idx = -1
           fieldInfo =>
             idx += 1
             Apply(update, List(Literal(IntConstant(idx)), fieldConstructor(in, offset, fieldInfo)))
         }
         val valDef   = ValDef(symbol, new Some(Apply(newArrayOfAny, List(Literal(IntConstant(fieldInfos.size))))))
         val block    = Block(valDef :: assignments, ref)
         val typeCast = Select(block, asInstanceOfMethod).appliedToType(iArrayOfAnyRefTpe)
         Select(Apply(fromIArrayMethod, List(typeCast)), asInstanceOfMethod).appliedToType(tpe).asExpr
       }).asInstanceOf[Expr[T]]

    def deconstructor(out: Expr[Registers], offset: Expr[RegisterOffset], in: Expr[T])(using Quotes): Term =
      toBlock(fieldInfos.map {
        val productElement = Select(in.asTerm, productElementMethod)
        var idx            = -1
        fieldInfo =>
          idx += 1
          val fTpe          = fieldInfo.tpe
          val sTpe          = dealiasOnDemand(fTpe)
          val getter        = productElement.appliedTo(Literal(IntConstant(idx))).asExpr
          val usedRegisters = Expr(fieldInfo.usedRegisters)
          {
            if (sTpe <:< intTpe) '{ $out.setInt($offset + $usedRegisters, $getter.asInstanceOf[Int]) }
            else if (sTpe <:< floatTpe) '{ $out.setFloat($offset + $usedRegisters, $getter.asInstanceOf[Float]) }
            else if (sTpe <:< longTpe) '{ $out.setLong($offset + $usedRegisters, $getter.asInstanceOf[Long]) }
            else if (sTpe <:< doubleTpe) '{ $out.setDouble($offset + $usedRegisters, $getter.asInstanceOf[Double]) }
            else if (sTpe <:< booleanTpe) {
              '{ $out.setBoolean($offset + $usedRegisters, $getter.asInstanceOf[Boolean]) }
            } else if (sTpe <:< byteTpe) '{ $out.setByte($offset + $usedRegisters, $getter.asInstanceOf[Byte]) }
            else if (sTpe <:< charTpe) '{ $out.setChar($offset + $usedRegisters, $getter.asInstanceOf[Char]) }
            else if (sTpe <:< shortTpe) '{ $out.setShort($offset + $usedRegisters, $getter.asInstanceOf[Short]) }
            else if (sTpe <:< unitTpe) '{ () }
            else '{ $out.setObject($offset + $usedRegisters, $getter.asInstanceOf[AnyRef]) }
          }.asTerm
      })
  }

  private def deriveSchema[T: Type](tpe: TypeRepr)(using Quotes): Expr[Schema[T]] = {
    if (isEnumOrModuleValue(tpe)) {
      deriveSchemaForEnumOrModuleValue(tpe)
    } else if (isCollection(tpe)) {
      if (tpe <:< arrayOfWildcardTpe) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema          = findImplicitOrDeriveSchema[et](eTpe)
            val classTag        = summonClassTag[et]
            val baseArrayTypeId = '{ zio.blocks.typeid.TypeId.of[Array[Any]] }
            '{
              implicit val elemClassTag: ClassTag[et] = $classTag
              val elementReflect                      = $schema.reflect
              val baseTypeId                          = $baseArrayTypeId
              val seqTypeId                           = zio.blocks.typeid.TypeId.applied[Array[et]](
                baseTypeId,
                zio.blocks.typeid.TypeRepr.Ref(elementReflect.typeId)
              )
              new Schema(
                reflect = new Reflect.Sequence(
                  element = elementReflect,
                  typeId = seqTypeId,
                  seqBinding = new Binding.Seq(
                    constructor = new SeqConstructor.PrimitiveArraySeqConstructor[Array] {
                      override def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] =
                        new SeqConstructor.ArrayBuilder(
                          new Array[et](Math.max(sizeHint, 1)).asInstanceOf[Array[A]],
                          0,
                          ct
                        )

                      override def add[A](builder: Builder[A], a: A): Unit = {
                        var buf = builder.buffer
                        val idx = builder.size
                        if (buf.length == idx) {
                          val xs     = buf.asInstanceOf[Array[et]]
                          val newLen = idx << 1
                          buf = ${ genArraysCopyOf[et](eTpe, 'xs, 'newLen) }.asInstanceOf[Array[A]]
                          builder.buffer = buf
                        }
                        buf(idx) = a
                        builder.size = idx + 1
                      }

                      def result[A](builder: Builder[A]): Array[A] = {
                        val buf  = builder.buffer
                        val size = builder.size
                        if (buf.length == size) buf
                        else {
                          val xs = buf.asInstanceOf[Array[et]]
                          ${ genArraysCopyOf[et](eTpe, 'xs, 'size) }.asInstanceOf[Array[A]]
                        }
                      }

                      def empty[A](implicit ct: ClassTag[A]): Array[A] = Array.empty[et].asInstanceOf[Array[A]]
                    },
                    deconstructor = SeqDeconstructor.arrayDeconstructor
                  )
                )
              )
            }
        }
      } else if (isIArray(tpe)) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema           = findImplicitOrDeriveSchema[et](eTpe)
            val classTag         = summonClassTag[et]
            val baseIArrayTypeId = '{ zio.blocks.typeid.TypeId.of[IArray[Any]] }
            '{
              implicit val elemClassTag: ClassTag[et] = $classTag
              val elementReflect                      = $schema.reflect
              val baseTypeId                          = $baseIArrayTypeId
              val seqTypeId                           = zio.blocks.typeid.TypeId.applied[IArray[et]](
                baseTypeId,
                zio.blocks.typeid.TypeRepr.Ref(elementReflect.typeId)
              )
              new Schema(
                reflect = new Reflect.Sequence(
                  element = elementReflect,
                  typeId = seqTypeId,
                  seqBinding = new Binding.Seq(
                    constructor = new SeqConstructor.PrimitiveArraySeqConstructor[IArray] {
                      override def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] =
                        new SeqConstructor.ArrayBuilder(
                          new Array[et](Math.max(sizeHint, 1)).asInstanceOf[Array[A]],
                          0,
                          ct
                        )

                      override def add[A](builder: Builder[A], a: A): Unit = {
                        var buf = builder.buffer
                        val idx = builder.size
                        if (buf.length == idx) {
                          val xs     = buf.asInstanceOf[Array[et]]
                          val newLen = idx << 1
                          buf = ${ genArraysCopyOf[et](eTpe, 'xs, 'newLen) }.asInstanceOf[Array[A]]
                          builder.buffer = buf
                        }
                        buf(idx) = a
                        builder.size = idx + 1
                      }

                      def result[A](builder: Builder[A]): IArray[A] = IArray.unsafeFromArray {
                        val buf  = builder.buffer
                        val size = builder.size
                        if (buf.length == size) buf
                        else {
                          val xs = buf.asInstanceOf[Array[et]]
                          ${ genArraysCopyOf[et](eTpe, 'xs, 'size) }.asInstanceOf[Array[A]]
                        }
                      }

                      def empty[A](implicit ct: ClassTag[A]): IArray[A] =
                        IArray.unsafeFromArray(Array.empty[et]).asInstanceOf[IArray[A]]
                    },
                    deconstructor = SeqDeconstructor.iArrayDeconstructor
                  )
                )
              )
            }
        }
      } else if (tpe <:< TypeRepr.of[ArraySeq[?]]) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema             = findImplicitOrDeriveSchema[et](eTpe)
            val classTag           = summonClassTag[et]
            val baseArraySeqTypeId = '{ zio.blocks.typeid.TypeId.of[ArraySeq[Any]] }
            '{
              implicit val elemClassTag: ClassTag[et] = $classTag
              val elementReflect                      = $schema.reflect
              val baseTypeId                          = $baseArraySeqTypeId
              val seqTypeId                           = zio.blocks.typeid.TypeId.applied[ArraySeq[et]](
                baseTypeId,
                zio.blocks.typeid.TypeRepr.Ref(elementReflect.typeId)
              )
              new Schema(
                reflect = new Reflect.Sequence(
                  element = elementReflect,
                  typeId = seqTypeId,
                  seqBinding = new Binding.Seq(
                    constructor = new SeqConstructor.PrimitiveArraySeqConstructor[ArraySeq] {
                      override def newBuilder[A](sizeHint: Int)(implicit ct: ClassTag[A]): Builder[A] =
                        new SeqConstructor.ArrayBuilder(
                          new Array[et](Math.max(sizeHint, 1)).asInstanceOf[Array[A]],
                          0,
                          ct
                        )

                      override def add[A](builder: Builder[A], a: A): Unit = {
                        var buf = builder.buffer
                        val idx = builder.size
                        if (buf.length == idx) {
                          val xs     = buf.asInstanceOf[Array[et]]
                          val newLen = idx << 1
                          buf = ${ genArraysCopyOf[et](eTpe, 'xs, 'newLen) }.asInstanceOf[Array[A]]
                          builder.buffer = buf
                        }
                        buf(idx) = a
                        builder.size = idx + 1
                      }

                      def result[A](builder: Builder[A]): ArraySeq[A] = ArraySeq.unsafeWrapArray {
                        val buf  = builder.buffer
                        val size = builder.size
                        if (buf.length == size) buf
                        else {
                          val xs = buf.asInstanceOf[Array[et]]
                          ${ genArraysCopyOf[et](eTpe, 'xs, 'size) }.asInstanceOf[Array[A]]
                        }
                      }

                      def empty[A](implicit ct: ClassTag[A]): ArraySeq[A] = ArraySeq.empty[et].asInstanceOf[ArraySeq[A]]
                    },
                    deconstructor = SeqDeconstructor.arraySeqDeconstructor
                  )
                )
              )
            }
        }
      } else if (tpe <:< TypeRepr.of[List[?]]) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema = findImplicitOrDeriveSchema[et](eTpe)
            '{ Schema.list($schema) }
        }
      } else if (tpe <:< TypeRepr.of[Map[?, ?]]) {
        val tpeTypeArgs = typeArgs(tpe)
        val kTpe        = tpeTypeArgs.head
        val vTpe        = tpeTypeArgs.last
        kTpe.asType match {
          case '[kt] =>
            vTpe.asType match {
              case '[vt] =>
                val kSchema = findImplicitOrDeriveSchema[kt](kTpe)
                val vSchema = findImplicitOrDeriveSchema[vt](vTpe)
                '{ Schema.map($kSchema, $vSchema) }
            }
        }
      } else if (tpe <:< TypeRepr.of[Set[?]]) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema = findImplicitOrDeriveSchema[et](eTpe)
            '{ Schema.set($schema) }
        }
      } else if (tpe <:< TypeRepr.of[Vector[?]]) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema = findImplicitOrDeriveSchema[et](eTpe)
            '{ Schema.vector($schema) }
        }
      } else if (tpe <:< TypeRepr.of[zio.blocks.chunk.Chunk[?]]) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema = findImplicitOrDeriveSchema[et](eTpe)
            '{ Schema.chunk($schema) }
        }
      } else if (tpe <:< TypeRepr.of[IndexedSeq[?]]) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema = findImplicitOrDeriveSchema[et](eTpe)
            '{ Schema.indexedSeq($schema) }
        }
      } else if (tpe <:< TypeRepr.of[Seq[?]]) {
        val eTpe = typeArgs(tpe).head
        eTpe.asType match {
          case '[et] =>
            val schema = findImplicitOrDeriveSchema[et](eTpe)
            '{ Schema.seq($schema) }
        }
      } else cannotDeriveSchema(tpe)
    } else if (isGenericTuple(tpe)) {
      val tTpe = normalizeGenericTuple(tpe)
      tTpe.asType match {
        case '[tt] =>
          val typeInfo =
            if (isGenericTuple(tTpe)) new GenericTupleInfo[tt](tTpe)
            else new ClassInfo[tt](tTpe)
          val fields = typeInfo.fields[tt](Array.empty[String])
          '{
            new Schema(
              reflect = new Reflect.Record[Binding, tt](
                fields = Vector($fields*),
                typeId = zio.blocks.typeid.TypeId.of[tt],
                recordBinding = new Binding.Record(
                  constructor = new Constructor[tt] {
                    def usedRegisters: RegisterOffset = ${ typeInfo.usedRegisters }

                    def construct(in: Registers, offset: RegisterOffset): tt = ${
                      typeInfo.constructor('in, 'offset)
                    }
                  },
                  deconstructor = new Deconstructor[tt] {
                    def usedRegisters: RegisterOffset = ${ typeInfo.usedRegisters }

                    def deconstruct(out: Registers, offset: RegisterOffset, in: tt): Unit = ${
                      typeInfo.deconstructor('out, 'offset, 'in).asExpr
                    }
                  }
                )
              )
            )
          }
      }
    } else if (isOption(tpe)) {
      if (tpe <:< TypeRepr.of[None.type]) deriveSchemaForEnumOrModuleValue(tpe)
      else if (tpe <:< TypeRepr.of[Some[?]]) deriveSchemaForNonAbstractScalaClass(tpe)
      else {
        val vTpe = typeArgs(tpe).head
        if (vTpe =:= intTpe) '{ Schema.optionInt }
        else if (vTpe =:= floatTpe) '{ Schema.optionFloat }
        else if (vTpe =:= longTpe) '{ Schema.optionLong }
        else if (vTpe =:= doubleTpe) '{ Schema.optionDouble }
        else if (vTpe =:= booleanTpe) '{ Schema.optionBoolean }
        else if (vTpe =:= byteTpe) '{ Schema.optionByte }
        else if (vTpe =:= charTpe) '{ Schema.optionChar }
        else if (vTpe =:= shortTpe) '{ Schema.optionShort }
        else if (vTpe =:= unitTpe) '{ Schema.optionUnit }
        else if (vTpe <:< anyRefTpe && !isOpaque(vTpe) && !isZioPreludeNewtype(vTpe) && !isNeotypeNewtype(vTpe)) {
          vTpe.asType match {
            case '[vt] =>
              val schema = findImplicitOrDeriveSchema[vt](vTpe)
              '{ Schema.option($schema.asInstanceOf[Schema[vt & AnyRef]]) }
          }
        } else deriveSchemaForSealedTraitOrAbstractClassOrUnion(tpe)
      }
    } else if (isSealedTraitOrAbstractClass(tpe) || isUnion(tpe)) {
      deriveSchemaForSealedTraitOrAbstractClassOrUnion(tpe)
    } else if (isNamedTuple(tpe)) {
      val tpeTypeArgs = typeArgs(tpe)
      val nTpe        = tpeTypeArgs.head
      var tTpe        = tpeTypeArgs.last
      val nTypeArgs   =
        if (isGenericTuple(nTpe)) genericTupleTypeArgs(nTpe)
        else typeArgs(nTpe)
      val nameOverrides = new Array[String](nTypeArgs.size)
      var idx           = -1
      nTypeArgs.foreach { case ConstantType(StringConstant(str)) =>
        idx += 1
        nameOverrides(idx) = str
      }
      if (isGenericTuple(tTpe)) tTpe = normalizeGenericTuple(tTpe)
      tTpe.asType match {
        case '[tt] =>
          val typeInfo =
            if (isGenericTuple(tTpe)) new GenericTupleInfo[tt](tTpe)
            else new ClassInfo[tt](tTpe)
          val fields = typeInfo.fields[T](nameOverrides)
          '{
            new Schema(
              reflect = new Reflect.Record[Binding, T](
                fields = Vector($fields*),
                typeId = zio.blocks.typeid.TypeId.of[T],
                recordBinding = new Binding.Record(
                  constructor = new Constructor {
                    def usedRegisters: RegisterOffset = ${ typeInfo.usedRegisters }

                    def construct(in: Registers, offset: RegisterOffset): T = ${
                      typeInfo.constructor('in, 'offset).asInstanceOf[Expr[T]]
                    }
                  },
                  deconstructor = new Deconstructor {
                    def usedRegisters: RegisterOffset = ${ typeInfo.usedRegisters }

                    def deconstruct(out: Registers, offset: RegisterOffset, in: T): Unit = ${
                      val value  = Apply(toTupleMethod.appliedToTypes(tpe.typeArgs), List('in.asTerm))
                      val symbol = Symbol.newVal(Symbol.spliceOwner, "t", tTpe, Flags.EmptyFlags, Symbol.noSymbol)
                      val valDef = ValDef(symbol, new Some(value))
                      val expr   = Ref(symbol).asExpr.asInstanceOf[Expr[tt]]
                      Block(List(valDef), typeInfo.deconstructor('out, 'offset, expr)).asExpr
                    }
                  }
                )
              )
            )
          }
      }
    } else if (isStructuralType(tpe)) {
      deriveSchemaForStructuralType(tpe)
    } else if (isNonAbstractScalaClass(tpe)) {
      deriveSchemaForNonAbstractScalaClass(tpe)
    } else if (isZioPreludeNewtype(tpe)) {
      val sTpe       = zioPreludeNewtypeDealias(tpe)
      val newtypeIdT = buildTypeIdForZioPreludeNewtype[T](tpe)
      sTpe.asType match {
        case '[s] =>
          val schema     = findImplicitOrDeriveSchema[s](sTpe)
          val newtypeIdS = '{ $newtypeIdT.asInstanceOf[zio.blocks.typeid.TypeId[s]] }
          '{ new Schema($schema.reflect.typeId($newtypeIdS)).asInstanceOf[Schema[T]] }
      }
    } else if (isNeotypeNewtype(tpe)) {
      val sTpe       = neotypeNewtypeDealias(tpe)
      val newtypeIdT = buildTypeIdForNeotypeNewtype[T](tpe)
      sTpe.asType match {
        case '[s] =>
          val schema     = findImplicitOrDeriveSchema[s](sTpe)
          val newtypeIdS = '{ $newtypeIdT.asInstanceOf[zio.blocks.typeid.TypeId[s]] }
          '{ new Schema($schema.reflect.typeId($newtypeIdS)).asInstanceOf[Schema[T]] }
      }
    } else if (isOpaque(tpe)) {
      val sTpe = opaqueDealias(tpe)
      sTpe.asType match {
        case '[s] =>
          val schema    = findImplicitOrDeriveSchema[s](sTpe)
          val opaqueIdT = '{ zio.blocks.typeid.TypeId.of[T] }
          val opaqueIdS = '{ $opaqueIdT.asInstanceOf[zio.blocks.typeid.TypeId[s]] }
          '{ new Schema($schema.reflect.typeId($opaqueIdS)).asInstanceOf[Schema[T]] }
      }
    } else if (isTypeRef(tpe)) {
      val sTpe = typeRefDealias(tpe)
      sTpe.asType match {
        case '[s] =>
          val schema  = findImplicitOrDeriveSchema[s](sTpe)
          val aliasId = '{ zio.blocks.typeid.TypeId.of[T].asInstanceOf[zio.blocks.typeid.TypeId[s]] }
          '{ new Schema($schema.reflect.typeId($aliasId)).asInstanceOf[Schema[T]] }
      }
    } else cannotDeriveSchema(tpe)
  }.asInstanceOf[Expr[Schema[T]]]

  private def deriveSchemaForEnumOrModuleValue[T: Type](tpe: TypeRepr)(using Quotes): Expr[Schema[T]] =
    '{
      new Schema(
        reflect = new Reflect.Record[Binding, T](
          fields = Vector.empty,
          typeId = zio.blocks.typeid.TypeId.of[T],
          recordBinding = new Binding.Record(
            constructor = new ConstantConstructor(${
              Ref(
                if (isEnumValue(tpe)) tpe.termSymbol
                else tpe.typeSymbol.companionModule
              ).asExpr.asInstanceOf[Expr[T]]
            }),
            deconstructor = new ConstantDeconstructor
          ),
          doc = ${ doc(tpe) },
          modifiers = ${ modifiers(tpe) }
        )
      )
    }

  private def deriveSchemaForNonAbstractScalaClass[T: Type](tpe: TypeRepr)(using Quotes): Expr[Schema[T]] = {
    val classInfo     = new ClassInfo[T](tpe)
    val fields        = classInfo.fields(Array.empty[String])
    val deconstructor = classInfo.directFields match {
      case Some(directFields) => genDirectDeconstructor[T](classInfo, directFields)
      case None               =>
        '{
          new Deconstructor[T] {
            def usedRegisters: RegisterOffset = ${ classInfo.usedRegisters }

            def deconstruct(out: Registers, offset: RegisterOffset, in: T): Unit = ${
              classInfo.deconstructor('out, 'offset, 'in).asExpr
            }
          }
        }
    }
    '{
      new Schema(
        reflect = new Reflect.Record[Binding, T](
          fields = Vector($fields*),
          typeId = zio.blocks.typeid.TypeId.of[T],
          recordBinding = new Binding.Record(
            constructor = new Constructor {
              def usedRegisters: RegisterOffset = ${ classInfo.usedRegisters }

              def construct(in: Registers, offset: RegisterOffset): T = ${
                classInfo.constructor('in, 'offset)
              }
            },
            deconstructor = $deconstructor
          ),
          doc = ${ doc(tpe) },
          modifiers = ${ modifiers(tpe) }
        )
      )
    }
  }

  private def genDirectDeconstructor[T: Type](
    classInfo: ClassInfo[T],
    directFields: List[DirectField]
  )(using Quotes): Expr[Deconstructor[T]] = {
    val deconstructorExpr: Expr[Deconstructor[T]] = '{
      (new Deconstructor[T] with zio.blocks.schema.binding.internal.DirectFields[T] {
        def usedRegisters: RegisterOffset = ${ classInfo.usedRegisters }

        def deconstruct(out: Registers, offset: RegisterOffset, in: T): Unit = ${
          classInfo.deconstructor('out, 'offset, 'in).asExpr
        }

        def matches(count: Int, check: (Int, String, Int) => Boolean): Boolean = ${
          var result: Expr[Boolean] = '{ count == ${ Expr(directFields.length) } }
          directFields.zipWithIndex.foreach { case (field, idx) =>
            val idxExpr   = Expr(idx)
            val nameExpr  = Expr(field.name)
            val tagExpr   = Expr(field.tag)
            val fieldExpr = '{ check($idxExpr, $nameExpr, $tagExpr) }
            result = '{ $result && $fieldExpr }
          }
          result
        }

        def writeFields[Out](
          in: T,
          out: Out,
          sink: zio.blocks.schema.binding.internal.DirectFields.Sink[Out]
        ): Unit = ${
          val inExpr     = 'in
          val statements = directFields.zipWithIndex.map { case (field, idx) =>
            val fieldExpr = Select(inExpr.asTerm, field.getter).asExpr
            val nameExpr  = Expr(field.name)
            field.tag match {
              case 1 =>
                '{ sink.writeInt(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[Int]] }) }
              case 2 =>
                '{ sink.writeLong(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[Long]] }) }
              case 3 =>
                '{ sink.writeFloat(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[Float]] }) }
              case 4 =>
                '{ sink.writeDouble(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[Double]] }) }
              case 5 =>
                '{ sink.writeBoolean(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[Boolean]] }) }
              case 6 =>
                '{ sink.writeByte(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[Byte]] }) }
              case 7 =>
                '{ sink.writeChar(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[Char]] }) }
              case 8 =>
                '{ sink.writeShort(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[Short]] }) }
              case 9 =>
                '{ sink.writeString(out, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[String]] }) }
              case _ =>
                val idxExpr = Expr(idx)
                '{ sink.writeObject(out, $idxExpr, $nameExpr, ${ fieldExpr.asInstanceOf[Expr[AnyRef]] }) }
            }
          }
          if (statements.isEmpty) '{ () }
          else if (statements.size == 1) statements.head
          else Expr.block(statements.init, statements.last)
        }
      }): Deconstructor[T]
    }
    deconstructorExpr
  }

  private def deriveSchemaForStructuralType[T: Type](tpe: TypeRepr)(using Quotes): Expr[Schema[T]] = {
    if (!Platform.supportsReflection) {
      fail(
        s"""Cannot derive Schema for structural type '${tpe.show}' on ${Platform.name}.
           |
           |Structural types require reflection which is only available on JVM.
           |
           |Consider using a case class instead.""".stripMargin
      )
    }

    val members = getStructuralMembers(tpe)

    if (members.isEmpty) {
      '{
        new Schema(
          reflect = new Reflect.Record[Binding, T](
            fields = Vector.empty,
            typeId = zio.blocks.typeid.TypeId.of[T],
            recordBinding = new Binding.Record(
              constructor = new Constructor {
                def usedRegisters: RegisterOffset                           = RegisterOffset.Zero
                def construct(in: Registers, baseOffset: RegisterOffset): T = {
                  val emptyInstance = new Object {}
                  emptyInstance.asInstanceOf[T]
                }
              },
              deconstructor = new Deconstructor {
                def usedRegisters: RegisterOffset                                        = RegisterOffset.Zero
                def deconstruct(out: Registers, baseOffset: RegisterOffset, in: T): Unit = ()
              }
            )
          )
        )
      }
    } else {
      deriveSchemaForPureStructuralType[T](members)
    }
  }

  private def deriveSchemaForPureStructuralType[T: Type](members: List[(String, TypeRepr)])(using
    Quotes
  ): Expr[Schema[T]] = {

    var currentOffset                                           = RegisterOffset.Zero
    val fieldInfos: List[(StructuralFieldInfo, RegisterOffset)] = members.map { case (name, memberTpe) =>
      val offset     = structuralFieldOffset(memberTpe)
      val baseOffset = currentOffset
      currentOffset = currentOffset + offset
      (new StructuralFieldInfo(name, memberTpe, offset), baseOffset)
    }

    val totalRegisters     = currentOffset
    val totalRegistersExpr = '{
      RegisterOffset(
        objects = ${ Expr(RegisterOffset.getObjects(totalRegisters)) },
        bytes = ${ Expr(RegisterOffset.getBytes(totalRegisters)) }
      )
    }

    val fieldTerms = Varargs(fieldInfos.map { case (fi, _) =>
      fi.tpe.asType match {
        case '[ft] =>
          val fieldName   = Expr(fi.name)
          val fieldSchema = findImplicitOrDeriveSchema[ft](fi.tpe)
          '{ $fieldSchema.reflect.asTerm[T]($fieldName).asInstanceOf[SchemaTerm[Binding, T, ?]] }
      }
    })

    val fieldInfoForRuntime: List[(String, Int, Int, Int)] = fieldInfos.map { case (fi, baseOffset) =>
      val typeIndicator =
        if (fi.tpe.dealias <:< intTpe) 1
        else if (fi.tpe.dealias <:< longTpe) 2
        else if (fi.tpe.dealias <:< floatTpe) 3
        else if (fi.tpe.dealias <:< doubleTpe) 4
        else if (fi.tpe.dealias <:< booleanTpe) 5
        else if (fi.tpe.dealias <:< byteTpe) 6
        else if (fi.tpe.dealias <:< charTpe) 7
        else if (fi.tpe.dealias <:< shortTpe) 8
        else 0
      (fi.name, typeIndicator, RegisterOffset.getBytes(baseOffset), RegisterOffset.getObjects(baseOffset))
    }

    val fieldNamesExpr   = Expr(fieldInfoForRuntime.map(_._1).toArray)
    val fieldTypesExpr   = Expr(fieldInfoForRuntime.map(_._2).toArray)
    val fieldBytesExpr   = Expr(fieldInfoForRuntime.map(_._3).toArray)
    val fieldObjectsExpr = Expr(fieldInfoForRuntime.map(_._4).toArray)

    '{
      val _fieldNames: Array[String] = $fieldNamesExpr
      val _fieldTypes: Array[Int]    = $fieldTypesExpr
      val _fieldBytes: Array[Int]    = $fieldBytesExpr
      val _fieldObjects: Array[Int]  = $fieldObjectsExpr

      new Schema(
        reflect = new Reflect.Record[Binding, T](
          fields = Vector($fieldTerms*),
          typeId = zio.blocks.typeid.TypeId.of[T],
          recordBinding = new Binding.Record(
            constructor = new Constructor {
              def usedRegisters: RegisterOffset = $totalRegistersExpr

              def construct(in: Registers, baseOffset: RegisterOffset): T = {
                val values = new scala.collection.mutable.HashMap[String, Any]()
                var idx    = 0
                val len    = _fieldNames.length
                while (idx < len) {
                  val fieldOffset = RegisterOffset(objects = _fieldObjects(idx), bytes = _fieldBytes(idx))
                  val value: Any  = _fieldTypes(idx) match {
                    case 1 => in.getInt(baseOffset + fieldOffset)
                    case 2 => in.getLong(baseOffset + fieldOffset)
                    case 3 => in.getFloat(baseOffset + fieldOffset)
                    case 4 => in.getDouble(baseOffset + fieldOffset)
                    case 5 => in.getBoolean(baseOffset + fieldOffset)
                    case 6 => in.getByte(baseOffset + fieldOffset)
                    case 7 => in.getChar(baseOffset + fieldOffset)
                    case 8 => in.getShort(baseOffset + fieldOffset)
                    case _ => in.getObject(baseOffset + fieldOffset)
                  }
                  values.put(_fieldNames(idx), value)
                  idx += 1
                }
                (new scala.Selectable {
                  private val fields = values.toMap
                  @scala.annotation.unused
                  def selectDynamic(name: String): Any = fields(name)
                }).asInstanceOf[T]
              }
            },
            deconstructor = new Deconstructor {
              def usedRegisters: RegisterOffset = $totalRegistersExpr

              def deconstruct(out: Registers, baseOffset: RegisterOffset, in: T): Unit = {
                var idx = 0
                val len = _fieldNames.length
                while (idx < len) {
                  val method      = in.getClass.getMethod(_fieldNames(idx))
                  val value       = method.invoke(in)
                  val fieldOffset = RegisterOffset(objects = _fieldObjects(idx), bytes = _fieldBytes(idx))
                  _fieldTypes(idx) match {
                    case 1 => out.setInt(baseOffset + fieldOffset, value.asInstanceOf[java.lang.Integer].intValue)
                    case 2 => out.setLong(baseOffset + fieldOffset, value.asInstanceOf[java.lang.Long].longValue)
                    case 3 => out.setFloat(baseOffset + fieldOffset, value.asInstanceOf[java.lang.Float].floatValue)
                    case 4 =>
                      out.setDouble(baseOffset + fieldOffset, value.asInstanceOf[java.lang.Double].doubleValue)
                    case 5 =>
                      out.setBoolean(baseOffset + fieldOffset, value.asInstanceOf[java.lang.Boolean].booleanValue)
                    case 6 => out.setByte(baseOffset + fieldOffset, value.asInstanceOf[java.lang.Byte].byteValue)
                    case 7 =>
                      out.setChar(baseOffset + fieldOffset, value.asInstanceOf[java.lang.Character].charValue)
                    case 8 => out.setShort(baseOffset + fieldOffset, value.asInstanceOf[java.lang.Short].shortValue)
                    case _ => out.setObject(baseOffset + fieldOffset, value.asInstanceOf[AnyRef])
                  }
                  idx += 1
                }
              }
            }
          )
        )
      )
    }
  }

  private def deriveSchemaForSealedTraitOrAbstractClassOrUnion[T: Type](
    tpe: TypeRepr
  )(using Quotes): Expr[Schema[T]] = {
    val subtypes =
      if (isUnion(tpe)) allUnionTypes(tpe)
      else directSubTypes(tpe)
    if (subtypes.isEmpty) fail(s"Cannot find sub-types for ADT base '${tpe.show}'.")
    val fullTermNames         = subtypes.map(toFullTermName)
    val maxCommonPrefixLength = {
      val minFullTermName = fullTermNames.min
      val maxFullTermName = fullTermNames.max
      val minLength       = Math.min(minFullTermName.length, maxFullTermName.length) - 1
      var idx             = 0
      while (idx < minLength && minFullTermName(idx).equals(maxFullTermName(idx))) idx += 1
      idx
    }
    val cases = Varargs(subtypes.zip(fullTermNames).map { case (sTpe, fullName) =>
      sTpe.asType match {
        case '[st] =>
          var modifiers: List[Term] = Nil
          sTpe.typeSymbol.annotations.foreach { annotation =>
            val aTpe = annotation.tpe
            if (aTpe <:< modifierTermTpe) modifiers = annotation :: modifiers
          }
          val caseName = Expr(toShortTermName(fullName, maxCommonPrefixLength))
          val schema   = findImplicitOrDeriveSchema[st](sTpe)
          (if (modifiers eq Nil) {
             '{ $schema.reflect.asTerm[T]($caseName) }
           } else {
             val ms = Varargs(modifiers.map(_.asExpr.asInstanceOf[Expr[Modifier.Term]]))
             '{ $schema.reflect.asTerm[T]($caseName).copy(modifiers = $ms) }
           }).asInstanceOf[Expr[SchemaTerm[Binding, T, ? <: T]]]
      }
    })
    val matcherCases = Varargs(subtypes.map { sTpe =>
      sTpe.asType match {
        case '[st] =>
          '{
            new Matcher[st] {
              def downcastOrNull(a: Any): st = (a: @scala.unchecked) match {
                case x: st => x
                case _     => null.asInstanceOf[st]
              }
            }
          }.asInstanceOf[Expr[Matcher[? <: T]]]
      }
    })
    '{
      new Schema(
        reflect = new Reflect.Variant[Binding, T](
          cases = Vector($cases*),
          typeId = zio.blocks.typeid.TypeId.of[T],
          variantBinding = new Binding.Variant(
            discriminator = new Discriminator {
              def discriminate(a: T): Int = ${
                val v = 'a
                Match(
                  '{ $v: @scala.unchecked }.asTerm,
                  subtypes.map {
                    var idx = -1
                    sTpe =>
                      idx += 1
                      CaseDef(Typed(Wildcard(), Inferred(sTpe)), None, Literal(IntConstant(idx)))
                  }
                ).asExpr.asInstanceOf[Expr[Int]]
              }
            },
            matchers = Matchers($matcherCases*)
          ),
          doc = ${ doc(tpe) },
          modifiers = ${ modifiers(tpe) }
        )
      )
    }
  }

  private def genArraysCopyOf[T: Type](tpe: TypeRepr, x: Expr[Array[T]], newLen: Expr[Int])(using
    Quotes
  ): Expr[Array[T]] = {
    if (tpe =:= booleanTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[Boolean]]] }, $newLen) }
    else if (tpe =:= byteTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[Byte]]] }, $newLen) }
    else if (tpe =:= shortTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[Short]]] }, $newLen) }
    else if (tpe =:= intTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[Int]]] }, $newLen) }
    else if (tpe =:= longTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[Long]]] }, $newLen) }
    else if (tpe =:= floatTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[Float]]] }, $newLen) }
    else if (tpe =:= doubleTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[Double]]] }, $newLen) }
    else if (tpe =:= charTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[Char]]] }, $newLen) }
    else if (tpe <:< anyRefTpe) '{ java.util.Arrays.copyOf(${ x.asInstanceOf[Expr[Array[AnyRef & T]]] }, $newLen) }
    else
      '{
        val x1 = ${ genNewArray[T](newLen) }
        java.lang.System.arraycopy($x, 0, x1, 0, $newLen)
        x1
      }
  }.asInstanceOf[Expr[Array[T]]]

  private def genNewArray[T: Type](size: Expr[Int]): Expr[Array[T]] =
    Apply(TypeApply(newArray, List(TypeTree.of[T])), List(size.asTerm)).asExpr.asInstanceOf[Expr[Array[T]]]

  private def toShortTermName(fullName: Array[String], from: Int): String = {
    val str = new java.lang.StringBuilder
    var idx = from
    while (idx < fullName.length) {
      if (idx != from) str.append('.')
      str.append(fullName(idx))
      idx += 1
    }
    str.toString
  }

  private def cannotDeriveSchema(tpe: TypeRepr): Nothing = fail(s"Cannot derive schema for '${tpe.show}'.")

  /**
   * Builds the schema expression for `A`, with the schemas of nested types as
   * local `val`s.
   */
  def derived[A: Type]: Expr[Schema[A]] = {
    val aTpe        = TypeRepr.of[A]
    val schema      = deriveSchema[A](aTpe)
    val schemaBlock = Block(schemaDefs.toList, schema.asTerm).asExpr.asInstanceOf[Expr[Schema[A]]]
    // report.info(s"Generated schema:\n${schemaBlock.show}", Position.ofMacroExpansion)
    schemaBlock
  }
}
