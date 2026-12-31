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

package zio.blocks.scope.internal

/**
 * Shared error and warning message rendering for Scope macros.
 *
 * This object provides beautiful, consistent, cross-platform error messages
 * with ASCII diagrams, color support, and actionable hints.
 *
 * All macro error messages in both Scala 2 and Scala 3 should use this renderer
 * to ensure consistent user experience.
 */
object ErrorMessages {

  // ─────────────────────────────────────────────────────────────────────────
  // Terminal Colors
  // ─────────────────────────────────────────────────────────────────────────

  /** ANSI escape sequences and helpers that colour text for a terminal. */
  object Colors {

    /**
     * Returns `true` unless the `NO_COLOR` environment variable is set to a
     * non-empty value or the `sbt.log.noformat` system property is `true`.
     */
    def shouldUseColor: Boolean = {
      val noColor     = sys.env.get("NO_COLOR").exists(_.nonEmpty)
      val sbtNoFormat = sys.props.get("sbt.log.noformat").contains("true")
      !noColor && !sbtNoFormat
    }

    /** The ANSI escape that resets all attributes. */
    val Reset = "\u001b[0m"

    /** The ANSI escape that switches to bold. */
    val Bold = "\u001b[1m"

    /** The ANSI escape that sets a red foreground. */
    val Red = "\u001b[31m"

    /** The ANSI escape that sets a green foreground. */
    val Green = "\u001b[32m"

    /** The ANSI escape that sets a yellow foreground. */
    val Yellow = "\u001b[33m"

    /** The ANSI escape that sets a blue foreground. */
    val Blue = "\u001b[34m"

    /** The ANSI escape that sets a cyan foreground. */
    val Cyan = "\u001b[36m"

    /** The ANSI escape that sets a gray foreground. */
    val Gray = "\u001b[90m"

    /**
     * Wraps `s` in the red escape and a reset when `color` is `true`; returns
     * `s` unchanged otherwise.
     */
    def red(s: String, color: Boolean): String = if (color) s"$Red$s$Reset" else s

    /**
     * Wraps `s` in the green escape and a reset when `color` is `true`; returns
     * `s` unchanged otherwise.
     */
    def green(s: String, color: Boolean): String = if (color) s"$Green$s$Reset" else s

    /**
     * Wraps `s` in the yellow escape and a reset when `color` is `true`;
     * returns `s` unchanged otherwise.
     */
    def yellow(s: String, color: Boolean): String = if (color) s"$Yellow$s$Reset" else s

    /**
     * Wraps `s` in the blue escape and a reset when `color` is `true`; returns
     * `s` unchanged otherwise.
     */
    def blue(s: String, color: Boolean): String = if (color) s"$Blue$s$Reset" else s

    /**
     * Wraps `s` in the cyan escape and a reset when `color` is `true`; returns
     * `s` unchanged otherwise.
     */
    def cyan(s: String, color: Boolean): String = if (color) s"$Cyan$s$Reset" else s

    /**
     * Wraps `s` in the gray escape and a reset when `color` is `true`; returns
     * `s` unchanged otherwise.
     */
    def gray(s: String, color: Boolean): String = if (color) s"$Gray$s$Reset" else s

    /**
     * Wraps `s` in the bold escape and a reset when `color` is `true`; returns
     * `s` unchanged otherwise.
     */
    def bold(s: String, color: Boolean): String = if (color) s"$Bold$s$Reset" else s
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Dependency Graph Model (for visualization)
  // ─────────────────────────────────────────────────────────────────────────

  /** Status of a dependency in the graph. */
  sealed trait DepStatus

  /** The statuses a [[DepStatus]] can have. */
  object DepStatus {

    /** The dependency is available; rendered with a green check mark. */
    case object Found extends DepStatus

    /** The dependency is not available; rendered with a red cross. */
    case object Missing extends DepStatus

    /**
     * The dependency is not resolved yet; rendered with a gray question mark.
     */
    case object Pending extends DepStatus
  }

  /** A node in the dependency tree for visualization. */
  final case class DepNode(
    name: String,
    status: DepStatus,
    children: List[DepNode] = Nil
  )

  /** Information about a wire provider for duplicate detection. */
  final case class ProviderInfo(label: String, location: Option[String])

  // ─────────────────────────────────────────────────────────────────────────
  // Common Formatting Helpers
  // ─────────────────────────────────────────────────────────────────────────

  private val lineWidth = 80

  private def header(title: String, color: Boolean): String = {
    import Colors._
    val sep = "─" * (lineWidth - title.length - 4)
    s"${gray("──", color)} ${bold(title, color)} ${gray(sep, color)}"
  }

  private def footer(color: Boolean): String = {
    import Colors._
    gray("─" * lineWidth, color)
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Runtime Errors (closed-scope operations)
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * RE1: allocate called on a closed scope.
   *
   * @param scopeClass
   *   the runtime class name of the scope (e.g. "Scope.Child" or
   *   "Scope.global")
   */
  def renderAllocateOnClosedScope(scopeClass: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot allocate resource: scope is already closed.
       |
       |  ${bold("Scope:", color)} ${cyan(scopeClass, color)}
       |
       |  ${bold("What happened:", color)}
       |    A call to ${cyan("allocate", color)} was made on a scope whose finalizers have
       |    already run. The resource was never acquired, or, if the scope closed
       |    during its acquisition, it has been released again.
       |
       |  ${bold("Common causes:", color)}
       |    ${gray("•", color)} A scope reference escaped a ${cyan("scoped { }", color)} block (e.g. stored in a
       |      field, captured in a ${cyan("Future", color)} or passed to another thread).
       |    ${gray("•", color)} ${cyan("close()", color)} was called on an ${cyan("OpenScope", color)} before all
       |      allocations inside it completed.
       |
       |  ${yellow("Fix:", color)}
       |    Call ${cyan("allocate", color)} only inside a live ${cyan("scoped { }", color)} block, or before
       |    calling ${cyan("close()", color)} on an ${cyan("OpenScope", color)}.
       |
       |    ${gray("// Correct usage:", color)}
       |    ${cyan("Scope.global.scoped { scope =>", color)}
       |    ${cyan("  import scope.*", color)}
       |    ${cyan("  val db = allocate(Resource(new Database))", color)}
       |    ${cyan("  $(db)(_.query(\"SELECT 1\"))", color)}
       |    ${cyan("}", color)}
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * RE2: open() called on a closed scope.
   *
   * @param scopeClass
   *   the runtime class name of the scope
   */
  def renderOpenOnClosedScope(scopeClass: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot open child scope: scope is already closed.
       |
       |  ${bold("Scope:", color)} ${cyan(scopeClass, color)}
       |
       |  ${bold("What happened:", color)}
       |    A call to ${cyan("open()", color)} was made on a scope whose finalizers have
       |    already run. No child scope was created.
       |
       |  ${bold("Common causes:", color)}
       |    ${gray("•", color)} A scope reference escaped a ${cyan("scoped { }", color)} block and ${cyan(
        "open()",
        color
      )}
       |      was called after the block exited.
       |    ${gray("•", color)} ${cyan("close()", color)} was called on the parent ${cyan("OpenScope", color)} before
       |      ${cyan("open()", color)} was called on it.
       |
       |  ${yellow("Fix:", color)}
       |    Call ${cyan("open()", color)} only on a live (not yet closed) scope.
       |
       |    ${gray("// Correct usage:", color)}
       |    ${cyan("Scope.global.scoped { scope =>", color)}
       |    ${cyan("  import scope.*", color)}
       |    ${cyan("  val child = open()", color)}
       |    ${cyan("  $(child)(_.scope.allocate(Resource(new Database)))", color)}
       |    ${cyan("}", color)}
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * RE3: $ called on a closed scope.
   *
   * @param scopeClass
   *   the runtime class name of the scope
   */
  def renderUseOnClosedScope(scopeClass: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot access scoped value: scope is already closed.
       |
       |  ${bold("Scope:", color)} ${cyan(scopeClass, color)}
       |
       |  ${bold("What happened:", color)}
       |    The ${cyan("$", color)} operator was called on a scope whose finalizers have
       |    already run. The underlying resource may have been released.
       |    Accessing it would be undefined behavior.
       |
       |  ${bold("Common causes:", color)}
       |    ${gray("•", color)} A ${cyan("$[A]", color)} value or its owning scope escaped a ${cyan("scoped { }", color)}
       |      block (e.g. captured in a ${cyan("Future", color)}, stored in a field, or
       |      passed to another thread).
       |    ${gray("•", color)} ${cyan("close()", color)} was called on an ${cyan("OpenScope", color)} that still has
       |      live ${cyan("$[A]", color)} values being accessed.
       |
       |  ${yellow("Fix:", color)}
       |    Ensure all ${cyan("$", color)} calls occur strictly within the ${cyan("scoped { }", color)}
       |    block that owns the value, and that the scope has not been closed.
       |
       |    ${gray("// Correct usage:", color)}
       |    ${cyan("Scope.global.scoped { scope =>", color)}
       |    ${cyan("  import scope.*", color)}
       |    ${cyan("  val db = allocate(Resource(new Database))", color)}
       |    ${cyan("  $(db)(_.query(\"SELECT 1\"))  // $ used inside the block", color)}
       |    ${cyan("}", color)}
       |
       |${footer(color)}""".stripMargin
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Warning Messages
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * W1: Leak warning - value being leaked from scope.
   */
  def renderLeakWarning(sourceCode: String, scopeName: String, color: Boolean): String = {
    import Colors._

    val caretLine   = " " * ("leak(".length) + "^"
    val pointerLine = " " * ("leak(".length) + "|"

    s"""${header("Scope Warning", color)}
       |
       |  leak($sourceCode)
       |  $caretLine
       |  $pointerLine
       |
       |  ${yellow("Warning:", color)} ${cyan(sourceCode, color)} is being leaked from scope ${cyan(scopeName, color)}.
       |  This may result in undefined behavior.
       |
       |  ${yellow("Hint:", color)}
       |     If you know this data type is not resourceful, then add an ${cyan("Unscoped", color)}
       |     instance for it so you do not need to leak it.
       |
       |${footer(color)}""".stripMargin
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Type Structure Errors (E1-E3)
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * E1: Not a class - type is trait, abstract, primitive, etc.
   */
  def renderNotAClass(typeName: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot derive Wire for ${cyan(typeName, color)}: not a class.
       |
       |  ${yellow("Hint:", color)} Use ${cyan("Wire.Shared", color)} / ${cyan("Wire.Unique", color)} directly.
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E2: No primary constructor.
   *
   * No user code reaches it, because every Scala class has a primary
   * constructor (a known bug).
   */
  def renderNoPrimaryCtor(typeName: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  ${cyan(typeName, color)} has no primary constructor.
       |
       |  ${yellow("Hint:", color)} Use ${cyan("Wire.Shared", color)} / ${cyan("Wire.Unique", color)} directly
       |        with a custom construction strategy.
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E3: Subtype conflict - two dependencies have subtype relationship.
   *
   * Its hint builds the wrapper name by prefixing `Wrapped` to the full type
   * name, so for a type in a package the suggested code does not compile (a
   * known bug).
   */
  def renderSubtypeConflict(
    typeName: String,
    subtype: String,
    supertype: String,
    color: Boolean
  ): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Dependency type conflict in ${cyan(typeName, color)}
       |
       |  ${red(subtype, color)} is a subtype of ${red(supertype, color)}.
       |
       |  When both types are dependencies, Context cannot reliably distinguish
       |  them. The more specific type may be retrieved when the more general
       |  type is requested.
       |
       |  ${yellow("To fix this, wrap one or both types in a distinct wrapper:", color)}
       |
       |    ${cyan(s"case class Wrapped$supertype(value: $supertype)", color)}
       |    ${gray("or", color)}
       |    ${cyan(s"opaque type Wrapped$supertype = $supertype", color)}
       |
       |${footer(color)}""".stripMargin
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Resource.from[T] Errors (E4-E5)
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * E4: Has dependencies - Resource.from[T] used but T has dependencies.
   */
  def renderHasDependencies(
    typeName: String,
    dependencies: List[String],
    color: Boolean
  ): String = {
    import Colors._

    val depList = dependencies.map(d => s"    ${gray("•", color)} ${cyan(d, color)}").mkString("\n")

    s"""${header("Scope Error", color)}
       |
       |  ${cyan(s"Resource.from[$typeName]", color)} cannot be derived.
       |
       |  ${cyan(typeName, color)} has dependencies that must be provided:
       |$depList
       |
       |  ${yellow("Hint:", color)} Use ${cyan(s"Resource.from[$typeName](wire1, wire2, ...)", color)}
       |        to provide wires for all dependencies.
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E5: Unsupported implicit parameter type.
   *
   * The macros report E4 for such a parameter first, so E5 is not reached (a
   * known bug).
   */
  def renderUnsupportedImplicitParam(
    typeName: String,
    paramType: String,
    color: Boolean
  ): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Unsupported implicit parameter in ${cyan(typeName, color)}
       |
       |  Parameter type ${red(paramType, color)} cannot be injected automatically.
       |
       |  ${yellow("Hint:", color)} Only ${cyan("Finalizer", color)} is supported as an implicit parameter.
       |        Use explicit parameters for other dependencies.
       |
       |${footer(color)}""".stripMargin
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Wire Resolution Errors (E6-E13)
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * E6: Cannot extract wire types.
   *
   * Reached only by an argument whose static type is not `Wire[In, Out]`, such
   * as `???`.
   */
  def renderCannotExtractWireTypes(wireType: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot extract types from wire expression.
       |
       |  Wire type: ${cyan(wireType, color)}
       |
       |  ${yellow("Hint:", color)} Ensure the wire has type ${cyan("Wire[In, Out]", color)}.
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E7: Unmakeable type - primitives, collections, functions cannot be
   * auto-created.
   */
  def renderUnmakeableType(
    typeName: String,
    requiredByChain: List[String],
    color: Boolean
  ): String = {
    import Colors._

    val chainDiagram = renderRequiredByChain(requiredByChain, color)

    s"""${header("Scope Error", color)}
       |
       |  Cannot auto-create ${red(typeName, color)}
       |
       |  This type (primitive, collection, or function) cannot be auto-created.
       |
       |$chainDiagram
       |
       |  ${yellow("Fix:", color)} Provide ${cyan("Wire(value)", color)} with the desired value:
       |
       |    ${cyan(s"Resource.from[...](", color)}
       |      ${cyan(s"Wire(...),  // provide a value for $typeName", color)}
       |      ${cyan("...", color)}
       |    ${cyan(")", color)}
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E8: Abstract type cannot be auto-created.
   */
  def renderAbstractType(
    typeName: String,
    requiredByChain: List[String],
    color: Boolean
  ): String = {
    import Colors._

    val chainDiagram = renderRequiredByChain(requiredByChain, color)

    s"""${header("Scope Error", color)}
       |
       |  Cannot auto-create ${red(typeName, color)}
       |
       |  This type is abstract (trait or abstract class).
       |
       |$chainDiagram
       |
       |  ${yellow("Fix:", color)} Provide a wire for a concrete implementation:
       |
       |    ${cyan(s"Resource.from[...](", color)}
       |      ${cyan(s"Wire.shared[ConcreteImpl],  // provides $typeName", color)}
       |      ${cyan("...", color)}
       |    ${cyan(")", color)}
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E9: No constructor for auto-create.
   *
   * No user code reaches it, because every Scala class has a primary
   * constructor (a known bug).
   */
  def renderNoCtorForAutoCreate(
    typeName: String,
    requiredByChain: List[String],
    color: Boolean
  ): String = {
    import Colors._

    val chainDiagram = renderRequiredByChain(requiredByChain, color)

    s"""${header("Scope Error", color)}
       |
       |  Cannot auto-create ${red(typeName, color)}
       |
       |  This type has no primary constructor.
       |
       |$chainDiagram
       |
       |  ${yellow("Fix:", color)} Provide an explicit wire:
       |
       |    ${cyan(s"Resource.from[...](", color)}
       |      ${cyan(s"Wire.Shared[..., $typeName] { (f, ctx) => ... },", color)}
       |      ${cyan("...", color)}
       |    ${cyan(")", color)}
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E10: Dependency cycle detected.
   *
   * Renders an ASCII cycle diagram showing the circular dependency.
   */
  def renderDependencyCycle(cyclePath: List[String], color: Boolean): String = {
    import Colors._

    if (cyclePath.isEmpty) {
      return s"""${header("Scope Error", color)}
                |
                |  Dependency cycle detected (empty path)
                |
                |${footer(color)}""".stripMargin
    }

    val cycleViz = renderCycleDiagram(cyclePath, color)

    s"""${header("Scope Error", color)}
       |
       |  Dependency cycle detected
       |
       |$cycleViz
       |
       |  ${yellow("Break the cycle by:", color)}
       |    ${gray("•", color)} Introducing an interface/trait
       |    ${gray("•", color)} Using lazy initialization
       |    ${gray("•", color)} Restructuring dependencies
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E11: Duplicate provider - multiple wires provide the same type.
   */
  def renderDuplicateProvider(
    typeName: String,
    providers: List[ProviderInfo],
    color: Boolean
  ): String = {
    import Colors._

    val providerList = providers.zipWithIndex.map { case (p, i) =>
      val loc = p.location.map(l => s" ${gray(s"at $l", color)}").getOrElse("")
      s"    ${yellow((i + 1).toString, color)}. ${cyan(p.label, color)}$loc"
    }.mkString("\n")

    s"""${header("Scope Error", color)}
       |
       |  Multiple providers for ${cyan(typeName, color)}
       |
       |  ${bold("Conflicting wires:", color)}
       |$providerList
       |
       |  ${yellow("Hint:", color)} Remove duplicate wires or use distinct wrapper types.
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E12: Duplicate parameter type - constructor has multiple params of same
   * type.
   *
   * On Scala 3 the macros never reach it: both parameters receive the same
   * instance (a known bug).
   */
  def renderDuplicateParamType(
    typeName: String,
    paramType: String,
    color: Boolean
  ): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Constructor of ${cyan(typeName, color)} has multiple parameters of type ${red(paramType, color)}
       |
       |  Context is type-indexed and cannot supply distinct values for the same type.
       |
       |  ${yellow("Fix:", color)} Wrap one parameter in an opaque type to distinguish them:
       |
       |    ${cyan(s"opaque type First$paramType = $paramType", color)}
       |    ${gray("or", color)}
       |    ${cyan(s"case class First$paramType(value: $paramType)", color)}
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E13: Invalid varargs - expected varargs of Wire expressions.
   */
  def renderInvalidVarargs(actualType: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Expected varargs of ${cyan("Wire[?, ?]", color)} expressions.
       |
       |  Got: ${red(actualType, color)}
       |
       |  ${yellow("Hint:", color)} Use ${cyan("Resource.from[T](wire1, wire2, ...)", color)}
       |
       |${footer(color)}""".stripMargin
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Unscoped Derivation Errors (E14-E17)
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * E14: Type parameter not deducible from parent type arguments.
   */
  def renderTypeParamNotDeducible(
    typeParam: String,
    childType: String,
    parentType: String,
    color: Boolean
  ): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot derive ${cyan("Unscoped", color)} for ${cyan(parentType, color)}
       |
       |  Type parameter ${red(s"'$typeParam'", color)} of ${cyan(s"'$childType'", color)}
       |  cannot be deduced from type arguments of ${cyan(s"'$parentType'", color)}.
       |
       |  ${yellow("Hint:", color)} Provide explicit type arguments or simplify the type hierarchy.
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E15: Sealed type has no known subclasses.
   */
  def renderSealedNoSubclasses(typeName: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot derive ${cyan("Unscoped", color)} for sealed type ${cyan(s"'$typeName'", color)}
       |
       |  No known subclasses found.
       |
       |  ${yellow("Hint:", color)} Ensure the sealed type has at least one concrete subclass
       |        defined in the same file.
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E16: No Unscoped instance found for type.
   */
  def renderNoUnscopedInstance(
    topLevelType: String,
    problemType: String,
    context: String,
    color: Boolean
  ): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot derive ${cyan("Unscoped", color)} for ${cyan(s"'$topLevelType'", color)}
       |
       |  No ${cyan("Unscoped", color)} instance found for $context type ${red(s"'$problemType'", color)}.
       |
       |  Only case classes, sealed traits, case objects, and types with existing
       |  ${cyan("Unscoped", color)} instances are supported.
       |
       |  ${yellow("Hint:", color)} Define an ${cyan(s"Unscoped[$problemType]", color)} instance:
       |
       |    ${cyan(s"given Unscoped[$problemType] = new Unscoped[$problemType] {}", color)}
       |
       |${footer(color)}""".stripMargin
  }

  /**
   * E17: No primary constructor found during Unscoped derivation.
   */
  def renderNoPrimaryCtorForUnscoped(typeName: String, color: Boolean): String = {
    import Colors._

    s"""${header("Scope Error", color)}
       |
       |  Cannot derive ${cyan("Unscoped", color)} for ${cyan(s"'$typeName'", color)}
       |
       |  No primary constructor found.
       |
       |  ${yellow("Hint:", color)} Define an explicit ${cyan("Unscoped", color)} instance:
       |
       |    ${cyan(s"given Unscoped[$typeName] = new Unscoped[$typeName] {}", color)}
       |
       |${footer(color)}""".stripMargin
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Missing Dependency Error (with full dependency tree visualization)
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * Render a missing dependency error with full dependency tree visualization.
   *
   * This is the most complex error, showing:
   *   - Which dependency is missing
   *   - The resolution stack (how we got here)
   *   - A tree view of all dependencies with their status
   *   - Actionable hints
   *
   * Neither macro calls it (a known bug): a missing dependency is derived from
   * its constructor, or fails with E7 or E8.
   */
  def renderMissingDependency(
    requiredBy: String,
    missing: List[String],
    found: List[String],
    stack: List[String],
    dependencyTree: Option[DepNode],
    color: Boolean
  ): String = {
    import Colors._

    val missingList = missing.headOption.getOrElse("Unknown")

    val stackViz = if (stack.nonEmpty) {
      val items = stack.map(s => s"    ${cyan("→", color)} $s")
      s"""
         |  ${bold("Resolution Stack:", color)}
         |${items.mkString("\n")}
         |    ${cyan("→", color)} ${gray("(root)", color)}""".stripMargin
    } else ""

    val foundLines   = found.map(f => s"    ${green("✓", color)} $f  ${gray("— found", color)}")
    val missingLines = missing.map(m => s"    ${red("✗", color)} $m  ${gray("— missing", color)}")
    val deps         = (foundLines ++ missingLines).mkString("\n")

    val treeViz = dependencyTree match {
      case Some(root) =>
        val lines = new StringBuilder
        lines.append(s"  ${bold("Dependency Tree:", color)}\n")
        renderDepTree(root, "    ", isLast = true, isRoot = true, color, lines)
        lines.toString.stripSuffix("\n")
      case None => ""
    }

    val hint = missing.headOption.map { m =>
      s"""  ${yellow("Hint:", color)} Either:
         |    ${gray("•", color)} ${cyan(s".injected[$m].injected[$requiredBy]", color)}     ${gray(
          s"— $m visible in stack",
          color
        )}
         |    ${gray("•", color)} ${cyan(s".injected[$requiredBy](shared[$m])", color)}      ${gray(
          s"— $m as private dependency",
          color
        )}""".stripMargin
    }.getOrElse("")

    val requiresSection = s"  ${bold(s"$requiredBy requires:", color)}\n$deps"

    val sb = new StringBuilder
    sb.append(header("Scope Error", color))
    sb.append("\n\n")
    sb.append(s"  Missing dependency: ${red(missingList, color)}")
    if (stackViz.nonEmpty) {
      sb.append("\n")
      sb.append(stackViz)
    }
    if (treeViz.nonEmpty) {
      sb.append("\n\n")
      sb.append(treeViz)
    }
    sb.append("\n\n")
    sb.append(requiresSection)
    if (hint.nonEmpty) {
      sb.append("\n\n")
      sb.append(hint)
    }
    sb.append("\n\n")
    sb.append(footer(color))
    sb.toString
  }

  // ─────────────────────────────────────────────────────────────────────────
  // ASCII Diagram Helpers
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * Render a "required by" chain showing how we got to a missing dependency.
   */
  private def renderRequiredByChain(chain: List[String], color: Boolean): String = {
    import Colors._

    if (chain.isEmpty) return ""

    val items = chain.reverse.zipWithIndex.map { case (item, idx) =>
      val prefix = if (idx == 0) "  " else "    "
      val arrow  = if (idx == chain.length - 1) "└── " else "├── "
      s"$prefix$arrow${cyan(item, color)}"
    }

    s"""  ${bold("Required by:", color)}
       |${items.mkString("\n")}""".stripMargin
  }

  /**
   * Render a cycle diagram for dependency cycles.
   *
   * Example output: ┌─────────┐ │ ▼ A ──► B ──► C ▲ │ └─────────┘
   */
  private def renderCycleDiagram(cyclePath: List[String], color: Boolean): String = {
    import Colors._

    if (cyclePath.size < 2) {
      val single = cyclePath.headOption.getOrElse("?")
      return s"    ${cyan(single, color)} ──► ${cyan(single, color)} ${gray("(self-reference)", color)}"
    }

    // For a cycle A → B → C → A, we draw:
    //   ┌─────────────┐
    //   │             ▼
    //   A ──► B ──► C
    //   ▲             │
    //   └─────────────┘

    val first       = cyclePath.head
    val rest        = cyclePath.tail.dropRight(1)                              // drop the repeated first element
    val allInCycle  = first :: rest
    val arrowChain  = allInCycle.map(s => cyan(s, color)).mkString(" ──► ")
    val chainLength = allInCycle.map(_.length).sum + (allInCycle.size - 1) * 5 // " ──► " = 5 chars

    val topLine    = s"    ┌${"─" * (chainLength - 2)}┐"
    val topArrow   = s"    │${" " * (chainLength - 2)}▼"
    val bottomUp   = s"    ▲${" " * (chainLength - 2)}│"
    val bottomLine = s"    └${"─" * (chainLength - 2)}┘"

    s"""  ${bold("Cycle:", color)}
       |$topLine
       |$topArrow
       |    $arrowChain
       |$bottomUp
       |$bottomLine""".stripMargin
  }

  /**
   * Render a dependency tree with box-drawing characters.
   *
   * Example output: App ├── Database ✓ │ └── Config ✓ └── Service ✗ └── Missing
   * ✗
   */
  private def renderDepTree(
    node: DepNode,
    prefix: String,
    isLast: Boolean,
    isRoot: Boolean,
    color: Boolean,
    sb: StringBuilder
  ): Unit = {
    import Colors._

    val connector = if (isRoot) "" else if (isLast) "└── " else "├── "

    val statusIndicator = node.status match {
      case DepStatus.Found   => s" ${green("✓", color)}"
      case DepStatus.Missing => s" ${red("✗", color)}"
      case DepStatus.Pending => s" ${gray("?", color)}"
    }

    val nodeName = node.status match {
      case DepStatus.Found   => green(node.name, color)
      case DepStatus.Missing => red(node.name, color)
      case DepStatus.Pending => gray(node.name, color)
    }

    sb.append(s"$prefix$connector$nodeName$statusIndicator\n")

    val childPrefix = if (isRoot) prefix else prefix + (if (isLast) "    " else "│   ")

    val children = node.children
    children.zipWithIndex.foreach { case (child, idx) =>
      val childIsLast = idx == children.length - 1
      renderDepTree(child, childPrefix, childIsLast, isRoot = false, color, sb)
    }
  }
}
