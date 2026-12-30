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

package zio.blocks.scope

import zio.blocks.context.Context
import zio.blocks.typeid.IsNominalType
import zio.blocks.scope.internal.MacroCore
import zio.blocks.scope.internal.WireCodeGen
import scala.compiletime.summonInline
import scala.quoted.*

/**
 * Macro implementations for Resource.from[T] derivation.
 *
 * The macro builds one resource per type in the graph, which preserves the
 * sharing semantics:
 *   - Wire.shared → Resource.Shared, wrapping the whole construction of the
 *     type, dependencies included → one instance, ref-counted
 *   - Wire.unique → Resource.Unique, chained to its dependencies with flatMap →
 *     a fresh instance per dependent
 *
 * Auto-created types call their constructor directly; explicit wires are called
 * with a `Context` that holds their dependencies.
 */
private[scope] object ResourceMacros {

  // ─────────────────────────────────────────────────────────────────────────
  // Resource.from[T] - no arguments version (zero dependencies)
  // ─────────────────────────────────────────────────────────────────────────

  def deriveResourceImpl[T: Type](using Quotes): Expr[Resource[T]] = {
    import quotes.reflect.*

    val tpe = TypeRepr.of[T]
    val sym = tpe.typeSymbol

    if (!sym.isClassDef || sym.flags.is(Flags.Trait) || sym.flags.is(Flags.Abstract)) {
      MacroCore.abortNotAClass(tpe.show)
    }

    val ctor = sym.primaryConstructor
    if (ctor == Symbol.noSymbol) {
      MacroCore.abortNoPrimaryCtor(tpe.show)
    }

    val paramLists = ctor.paramSymss

    // Pre-compute which params are Finalizer/Scope type (before entering splice)
    val finalizerParamFlags: List[List[Boolean]] = paramLists.map { params =>
      params.map { param =>
        val paramType = tpe.memberType(param)
        MacroCore.isFinalizerType(paramType)
      }
    }

    // Check for Scope/Finalizer parameter in ANY param list
    val hasFinalizerParam = finalizerParamFlags.flatten.exists(identity)

    // Collect dependencies (non-Finalizer params from all lists)
    val depTypes: List[TypeRepr] = paramLists.flatten.flatMap { param =>
      val paramType = tpe.memberType(param).dealias.simplified
      if (MacroCore.isFinalizerType(paramType)) None
      else Some(paramType)
    }

    if (depTypes.nonEmpty) {
      MacroCore.abortHasDependencies(tpe.show, depTypes.map(_.show))
    }

    val isAutoCloseable = tpe <:< TypeRepr.of[AutoCloseable]
    val ctorSym         = sym.primaryConstructor

    // Generate resource body
    if (hasFinalizerParam) {
      // Constructor takes Scope/Finalizer in some param list - build correct Apply chain
      '{
        Resource.shared[T] { scope =>
          ${
            val ctorTerm = Select(New(TypeTree.of[T]), ctorSym)
            // Build Apply chain matching the actual param lists
            val applied =
              paramLists.zip(finalizerParamFlags).foldLeft(ctorTerm: Term) { case (acc, (params, isFinalizerFlags)) =>
                if (params.isEmpty) {
                  Apply(acc, Nil)
                } else {
                  val args = params.zip(isFinalizerFlags).map { case (param, isFinalizer) =>
                    if (isFinalizer) '{ scope }.asTerm
                    else {
                      val paramType = tpe.memberType(param)
                      MacroCore.abortUnsupportedImplicitParam(tpe.show, paramType.show)
                    }
                  }
                  Apply(acc, args)
                }
              }
            applied.asExprOf[T]
          }
        }
      }
    } else if (isAutoCloseable) {
      // AutoCloseable - register finalizer
      '{
        Resource.shared[T] { scope =>
          val instance = ${
            val ctorTerm = Select(New(TypeTree.of[T]), ctorSym)
            Apply(ctorTerm, Nil).asExprOf[T]
          }
          scope.defer(instance.asInstanceOf[AutoCloseable].close())
          instance
        }
      }
    } else {
      // Simple case - no dependencies, no cleanup
      '{
        Resource.shared[T] { _ =>
          ${
            val ctorTerm = Select(New(TypeTree.of[T]), ctorSym)
            Apply(ctorTerm, Nil).asExprOf[T]
          }
        }
      }
    }
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Resource.from[T](wires*) - with explicit wires
  // ─────────────────────────────────────────────────────────────────────────

  def deriveResourceWithOverridesImpl[T: Type](wiresExpr: Expr[Seq[Wire[?, ?]]])(using Quotes): Expr[Resource[T]] = {
    import quotes.reflect.*

    val tpe = TypeRepr.of[T]

    // Helper to normalize type for consistent map keys
    def normalizeType(t: TypeRepr): TypeRepr = t.dealias.widen.simplified
    def typeKey(t: TypeRepr): String         = normalizeType(t).show

    // Extract wire expressions from varargs
    val wireExprs: List[Expr[Wire[?, ?]]] = wiresExpr match {
      case Varargs(wires) => wires.toList
      case other          =>
        MacroCore.abortInvalidVarargs(other.show)
    }

    // Parse explicit wires: Map from type key to (wireExpr, outType, inTypes, isShared)
    case class WireInfo(
      wireExpr: Expr[Wire[?, ?]],
      outType: TypeRepr,
      inTypes: List[TypeRepr],
      isShared: Boolean,
      isExplicit: Boolean
    )

    def parseWireExpr(wireExpr: Expr[Wire[?, ?]]): WireInfo = {
      val wireTpe = wireExpr.asTerm.tpe.widen.dealias.simplified

      val (inType, outType) = wireTpe match {
        case AppliedType(_, List(in, out)) => (in.dealias.simplified, out.dealias.simplified)
        case other                         =>
          MacroCore.abortCannotExtractWireTypes(other.show)
      }

      val inTypes  = MacroCore.flattenIntersection(inType)
      val isShared = wireTpe.baseType(TypeRepr.of[Wire.Shared[?, ?]].typeSymbol).typeSymbol != defn.NothingClass

      WireInfo(wireExpr, outType, inTypes, isShared, isExplicit = true)
    }

    val explicitWires: List[WireInfo] = wireExprs.map(parseWireExpr)

    // Check for unmakeable types
    def isUnmakeableType(t: TypeRepr): Boolean = {
      val sym  = t.typeSymbol
      val name = sym.fullName

      val primitives = Set(
        "scala.Predef.String",
        "java.lang.String",
        "scala.Int",
        "scala.Long",
        "scala.Double",
        "scala.Float",
        "scala.Boolean",
        "scala.Byte",
        "scala.Short",
        "scala.Char",
        "scala.Unit",
        "scala.Nothing",
        "scala.Any",
        "scala.AnyRef"
      )
      if (primitives.contains(name)) return true
      if (name.startsWith("scala.Function")) return true

      val collections = Set(
        "scala.collection.immutable.List",
        "scala.collection.immutable.Seq",
        "scala.collection.immutable.Set",
        "scala.collection.immutable.Map",
        "scala.Option"
      )
      if (collections.exists(c => name.startsWith(c))) return true

      false
    }

    // Auto-create a Wire.shared for a type
    def autoCreateWire(targetType: TypeRepr, chain: List[String]): WireInfo = {
      val sym = targetType.typeSymbol

      if (isUnmakeableType(targetType)) {
        MacroCore.abortUnmakeableType(targetType.show, chain)
      }

      if (!sym.isClassDef || sym.flags.is(Flags.Trait) || sym.flags.is(Flags.Abstract)) {
        MacroCore.abortAbstractType(targetType.show, chain)
      }

      val ctor = sym.primaryConstructor
      if (ctor == Symbol.noSymbol) {
        MacroCore.abortNoCtorForAutoCreate(targetType.show, chain)
      }

      // Use WireCodeGen to derive the wire
      targetType.asType match {
        case '[t] =>
          val (inTypeRepr, wireExpr) = WireCodeGen.deriveWire[t](WireCodeGen.WireKind.Shared)
          val inTypes                = MacroCore.flattenIntersection(inTypeRepr)
          WireInfo(wireExpr.asExprOf[Wire[?, ?]], targetType, inTypes, isShared = true, isExplicit = false)
      }
    }

    // Build the wire map by resolving T and all its dependencies
    // wireMap: keyed by the wire's OUTPUT type (canonical key)
    // aliasMap: maps required types to their canonical key (for subtype resolution)
    val wireMap  = scala.collection.mutable.Map[String, WireInfo]()
    val aliasMap = scala.collection.mutable.Map[String, String]()

    def abortIfCycle(path: List[String], key: String): Unit =
      abortIfCanonicalCycle(path, path, key)

    def abortIfCanonicalCycle(path: List[String], canonicalPath: List[String], key: String): Unit =
      if (path.contains(key)) {
        val cycleStart = path.indexOf(key)
        val cyclePath  = List.newBuilder[String]
        var idx        = cycleStart
        while (idx < path.length) {
          val name      = path(idx)
          val canonical = if (idx < canonicalPath.length) canonicalPath(idx) else null
          cyclePath.addOne(name)
          if ((canonical ne null) && canonical != name) cyclePath.addOne(canonical)
          idx += 1
        }
        cyclePath.addOne(key)
        MacroCore.abortDependencyCycle(cyclePath.result())
      }

    def resolveWire(targetType: TypeRepr, chain: List[String], canonicalChain: List[String]): Unit = {
      val requiredKey = typeKey(targetType)

      // Check for a cycle before the alias early return: every ancestor on
      // `chain` is already registered in `aliasMap`, so checking `aliasMap`
      // first would hide the cycle and let code generation fail later.
      abortIfCanonicalCycle(chain, canonicalChain, requiredKey)

      // Check if we already have an alias for this type
      aliasMap.get(requiredKey) match {
        case Some(canonicalKey) =>
          abortIfCycle(canonicalChain, canonicalKey)
          return
        case None =>
      }

      // Find matching wire from explicit wires (including subtype matches)
      val matchingWires = explicitWires.filter { we =>
        normalizeType(we.outType) <:< normalizeType(targetType)
      }

      val wire: WireInfo = matchingWires match {
        case Nil =>
          // No explicit wire - auto-create
          autoCreateWire(targetType, chain)

        case List(single) =>
          // Exactly one match - use it
          single

        case multiple =>
          // Multiple matches - ambiguity error
          import zio.blocks.scope.internal.ErrorMessages
          val providers = multiple.map { we =>
            ErrorMessages.ProviderInfo(we.outType.show, None)
          }
          MacroCore.abortDuplicateProvider(targetType.show, providers)
      }

      // Use the wire's output type as the canonical key
      val canonicalKey = typeKey(wire.outType)

      // A wire whose output is already being expanded is a cycle even when
      // reached through a different required type (e.g. a subtype alias).
      abortIfCycle(canonicalChain, canonicalKey)

      // Register the alias from required type to canonical type
      aliasMap(requiredKey) = canonicalKey

      // Only add to wireMap if not already present (another required type may have added it)
      if (!wireMap.contains(canonicalKey)) {
        wireMap(canonicalKey) = wire

        // Recurse into dependencies using canonical key in chain
        val newChain          = chain :+ requiredKey
        val newCanonicalChain = canonicalChain :+ canonicalKey
        wire.inTypes.foreach { depType =>
          resolveWire(depType, newChain, newCanonicalChain)
        }
      }
    }

    // Start resolution from T
    resolveWire(tpe, Nil, Nil)

    // Validate: check for duplicate parameter types within constructors
    wireMap.values.foreach { we =>
      val paramTypes = we.inTypes.map(t => typeKey(t))
      val duplicates = paramTypes.groupBy(identity).filter(_._2.size > 1).keys
      if (duplicates.nonEmpty) {
        MacroCore.abortDuplicateParamType(we.outType.show, duplicates.head)
      }
    }

    // Topological sort - leaves first, T last
    // Use aliasMap to resolve dependency types to their canonical keys
    val aliasMapFinal = aliasMap.toMap

    def canonicalKeyFor(depType: TypeRepr): String = {
      val requiredKey = typeKey(depType)
      aliasMapFinal.getOrElse(requiredKey, requiredKey)
    }

    def topologicalSort(): List[String] = {
      val visited = scala.collection.mutable.Set[String]()
      val result  = scala.collection.mutable.ListBuffer[String]()

      def visit(key: String): Unit = {
        if (visited.contains(key)) return
        visited += key

        wireMap.get(key).foreach { we =>
          we.inTypes.foreach { dep =>
            visit(canonicalKeyFor(dep))
          }
        }

        result += key
      }

      wireMap.keys.toList.sorted.foreach(visit)
      result.toList
    }

    val sorted       = topologicalSort()
    val targetKey    = canonicalKeyFor(tpe)
    val wireMapFinal = wireMap.toMap

    // ═══════════════════════════════════════════════════════════════════════
    // PHASE 4: Generate Resource Composition
    // ═══════════════════════════════════════════════════════════════════════
    //
    // The key insight: Resource.shared must wrap the ENTIRE construction
    // including dependency acquisition. If we put Resource.shared inside a
    // flatMap, we get a new Resource.shared instance per call, breaking sharing.
    //
    // Correct structure for shared type Mid with dependency Leaf:
    //   val resMid = Resource.shared[Mid] { finalizer =>
    //     val leaf = resLeaf.make(finalizer)
    //     wire.make(finalizer, ctx.add(leaf))
    //   }
    //
    // NOT:
    //   val resMid = resLeaf.flatMap { leaf =>
    //     Resource.shared[Mid](f => wire.make(f, ctx))  // Wrong: new instance per call!
    //   }

    // Build a helper to create context from values (used for explicit wires)
    def buildContextFromValues(values: List[(TypeRepr, Expr[?])]): Expr[Context[?]] =
      values.foldLeft('{ Context.empty }: Expr[Context[?]]) { case (ctxExpr, (t, valueExpr)) =>
        t.asType match {
          case '[vt] =>
            val typedValue = valueExpr.asExprOf[vt]
            '{ $ctxExpr.add[vt]($typedValue)(using summonInline[IsNominalType[vt]]) }
        }
      }

    // Generate a direct constructor call for a type, bypassing Wire and Context.
    // Used for auto-created (non-explicit) wires where the macro knows the constructor.
    // Defined locally to share the same Quotes context as the caller.
    def generateDirectCtorCall[OutT: Type](
      scopeExpr: Expr[Scope],
      depValues: List[(TypeRepr, Expr[?])]
    ): Expr[OutT] = {
      val outTpe = TypeRepr.of[OutT]
      val outSym = outTpe.typeSymbol

      val ctor       = outSym.primaryConstructor
      val paramLists = ctor.paramSymss

      val isAutoCloseable = outTpe <:< TypeRepr.of[AutoCloseable]

      def findDepValue(paramType: TypeRepr): Term = {
        val normalizedParam = paramType.dealias.widen.simplified
        // Prefer exact type match, fall back to subtype match, abort on ambiguity
        val exactMatch = depValues.find { case (depTpe, _) =>
          val normalizedDep = depTpe.dealias.widen.simplified
          normalizedDep =:= normalizedParam
        }
        val matched = exactMatch.orElse {
          val subtypeMatches = depValues.filter { case (depTpe, _) =>
            depTpe.dealias.widen.simplified <:< normalizedParam
          }
          if (subtypeMatches.size > 1)
            report.errorAndAbort(
              s"Ambiguous dependency for ${paramType.show}: " +
                s"multiple deps match: ${subtypeMatches.map(_._1.show).mkString(", ")}"
            )
          subtypeMatches.headOption
        }
        matched match {
          case Some((_, expr)) =>
            paramType.asType match {
              case '[pt] => '{ ${ expr }.asInstanceOf[pt] }.asTerm
            }
          case None =>
            report.errorAndAbort(s"Bug: no dep value found for ${paramType.show}")
        }
      }

      val argListTerms: List[List[Term]] = paramLists.map { params =>
        params.map { param =>
          val paramType = outTpe.memberType(param).dealias.simplified
          if (MacroCore.isScopeType(paramType) || MacroCore.isFinalizerType(paramType))
            scopeExpr.asTerm
          else
            findDepValue(paramType)
        }
      }

      val ctorTerm = Select(New(TypeTree.of[OutT]), ctor)
      val applied  = argListTerms.foldLeft[Term](ctorTerm) { (fn, args) =>
        Apply(fn, args)
      }

      val instanceExpr = applied.asExprOf[OutT]

      if (isAutoCloseable) {
        '{
          val instance = $instanceExpr
          $scopeExpr.defer(instance.asInstanceOf[AutoCloseable].close())
          instance
        }
      } else {
        instanceExpr
      }
    }

    // Create a Resource expression for a type given its dependencies' Resource expressions.
    // For auto-created (non-explicit) wires, generates direct constructor calls bypassing
    // Wire and Context entirely — eliminating all Context allocation and lookup overhead.
    // For explicit (user-provided) wires, uses the original Context-based path.
    def createResourceExpr(
      we: WireInfo,
      depResources: Map[String, (TypeRepr, Expr[Resource[?]])]
    ): Expr[Resource[?]] = {
      val deps = we.inTypes

      we.outType.asType match {
        case '[outT] =>
          if (deps.isEmpty) {
            if (!we.isExplicit) {
              // Auto-created leaf: direct construction, no Wire or Context needed
              if (we.isShared) {
                '{
                  Resource.shared[outT] { scope =>
                    ${ generateDirectCtorCall[outT]('scope, Nil) }
                  }
                }
              } else {
                '{
                  Resource.unique[outT] { scope =>
                    ${ generateDirectCtorCall[outT]('scope, Nil) }
                  }
                }
              }
            } else {
              // Explicit leaf: use Wire + Context (user-provided makeFn)
              val wireExpr = we.wireExpr
              if (we.isShared) {
                '{
                  val wire = $wireExpr.asInstanceOf[Wire[Any, outT]]
                  Resource.shared[outT](scope => wire.make(scope, Context.empty.asInstanceOf[Context[Any]]))
                }
              } else {
                '{
                  val wire = $wireExpr.asInstanceOf[Wire[Any, outT]]
                  Resource.unique[outT](scope => wire.make(scope, Context.empty.asInstanceOf[Context[Any]]))
                }
              }
            }
          } else if (we.isShared) {
            // Shared type with dependencies - wrap entire construction in Resource.shared
            def buildDepAcquisition(
              remainingDeps: List[TypeRepr],
              boundValues: List[(TypeRepr, Expr[?])],
              scopeExpr: Expr[Scope]
            ): Expr[outT] =
              remainingDeps match {
                case Nil =>
                  if (!we.isExplicit) {
                    // Auto-created: direct constructor call, bypassing Wire + Context
                    generateDirectCtorCall[outT](scopeExpr, boundValues)
                  } else {
                    // Explicit wire: use Context-based path
                    val wireExpr = we.wireExpr
                    val ctxExpr  = buildContextFromValues(boundValues)
                    '{
                      val wire = $wireExpr.asInstanceOf[Wire[Any, outT]]
                      wire.make($scopeExpr, $ctxExpr.asInstanceOf[Context[Any]])
                    }
                  }

                case dep :: rest =>
                  val depKey      = canonicalKeyFor(dep)
                  val (_, depRes) = depResources(depKey)

                  dep.asType match {
                    case '[depT] =>
                      val typedDepRes = depRes.asExprOf[Resource[depT]]
                      '{
                        val depValue: depT = $typedDepRes.make($scopeExpr)
                        ${ buildDepAcquisition(rest, boundValues :+ (dep, 'depValue), scopeExpr) }
                      }
                  }
              }

            '{
              Resource.shared[outT] { scope =>
                ${ buildDepAcquisition(deps, Nil, 'scope) }
              }
            }
          } else {
            // Unique type with dependencies - use flatMap chain
            def buildChain(
              remainingDeps: List[TypeRepr],
              boundValues: List[(TypeRepr, Expr[?])]
            ): Expr[Resource[outT]] =
              remainingDeps match {
                case Nil =>
                  if (!we.isExplicit) {
                    // Auto-created: direct constructor call, bypassing Wire + Context
                    '{
                      Resource.unique[outT] { scope =>
                        ${ generateDirectCtorCall[outT]('scope, boundValues) }
                      }
                    }
                  } else {
                    // Explicit wire: use Context-based path
                    val wireExpr = we.wireExpr
                    val ctxExpr  = buildContextFromValues(boundValues)
                    '{
                      val wire = $wireExpr.asInstanceOf[Wire[Any, outT]]
                      Resource.unique[outT](scope => wire.make(scope, $ctxExpr.asInstanceOf[Context[Any]]))
                    }
                  }

                case dep :: rest =>
                  val depKey      = canonicalKeyFor(dep)
                  val (_, depRes) = depResources(depKey)

                  dep.asType match {
                    case '[depT] =>
                      val typedDepRes = depRes.asExprOf[Resource[depT]]
                      '{
                        $typedDepRes.flatMap { (depValue: depT) =>
                          ${ buildChain(rest, boundValues :+ (dep, 'depValue)) }
                        }
                      }
                  }
              }

            buildChain(deps, Nil)
          }
      }
    }

    // Now we need to generate val bindings for each resource.
    // We'll use a recursive let pattern to build up the block.
    def generateResourceBlock(
      remaining: List[String],
      built: Map[String, (TypeRepr, Expr[Resource[?]])]
    ): Expr[Resource[T]] =
      remaining match {
        case Nil =>
          // All resources built, return the target
          val (_, targetRes) = built(targetKey)
          targetRes.asExprOf[Resource[T]]

        case key :: rest =>
          val we      = wireMapFinal(key)
          val resExpr = createResourceExpr(we, built)

          we.outType.asType match {
            case '[outT] =>
              val typedResExpr = resExpr.asExprOf[Resource[outT]]
              '{
                val res: Resource[outT] = $typedResExpr
                ${
                  val newBuilt = built + (key -> (we.outType, '{ res }.asExprOf[Resource[?]]))
                  generateResourceBlock(rest, newBuilt)
                }
              }
          }
      }

    generateResourceBlock(sorted, Map.empty)
  }
}
