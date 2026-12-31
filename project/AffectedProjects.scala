import scala.collection.mutable

/**
 * Pure selection logic for CI's affected-project filter.
 *
 * sbt compiles this file (Scala 2.12) and `scaladoc-check / Test` compiles it
 * again to unit-test it, so it stays plain Scala accepted by all versions. The
 * sbt glue that turns the build structure and changed files into these plain
 * values lives in `CiAffected.scala`.
 */
object AffectedProjects {

  /**
   * One build project, with the relative path data needed to attribute changed
   * files to it.
   *
   * @param id
   *   sbt project id (`schemaJVM`, `jwtJS`, `benchmarks`, ...)
   * @param baseDir
   *   project base directory relative to the repository root (no trailing `/`;
   *   empty for the root project)
   * @param sourceDirs
   *   relative compile and test source/resource directories, including the
   *   shared directories of a cross-project
   * @param dependencies
   *   project ids on this project's classpath, including `test->test` edges
   * @param moduleDir
   *   first path segment of `baseDir`, shared by the JVM and JS variants of a
   *   cross-project (`schema/jvm` and `schema/js` both have `schema`); empty
   *   for the root project
   */
  final case class ProjectInfo(
    id: String,
    baseDir: String,
    sourceDirs: Seq[String],
    dependencies: Seq[String],
    moduleDir: String
  )

  /**
   * One standalone example build and the module directories whose published
   * artifacts it references.
   */
  final case class ExampleInfo(dir: String, moduleDirs: Seq[String])

  final case class Selection(affectedProjects: Set[String], runAll: Boolean, changedFiles: Seq[String]) {
    def isAffected(projectId: String): Boolean = runAll || affectedProjects.contains(projectId)

    def isAffectedAny(projectIds: Iterable[String]): Boolean = runAll || projectIds.exists(affectedProjects.contains)
  }

  object Selection {
    def full(changedFiles: Seq[String] = Nil): Selection =
      Selection(Set.empty[String], runAll = true, changedFiles)
  }

  private val ExampleArtifactAliases: Map[String, String] = Map(
    "data-migration" -> "dataMigration",
    "http-htmx"      -> "htmx",
    "telemetry-otel" -> "otel"
  )

  private val ZioBlocksRef = """zioBlocks\(\s*"([^"]+)"\s*\)""".r

  /** Normalize a repository-relative path for prefix comparisons. */
  def normalizePath(raw: String): String = {
    val slashed = raw.trim.replace('\\', '/')
    var p       = slashed
    while (p.startsWith("./")) p = p.substring(2)
    while (p.length > 1 && p.endsWith("/")) p = p.substring(0, p.length - 1)
    p
  }

  /**
   * Reads the artifact names a standalone example build references through its
   * `zioBlocks("...")` helper and maps them to module directory names.
   */
  def exampleModulesFromBuildSbt(content: String): Seq[String] =
    ZioBlocksRef
      .findAllMatchIn(content)
      .map(m => ExampleArtifactAliases.getOrElse(m.group(1), m.group(1)))
      .toSeq
      .distinct
      .sorted

  /**
   * Selects the projects that must be rebuilt/tested for the changed files.
   *
   * A build-global input, an unknown path, or an empty change set forces a full
   * run; known documentation/site/example paths affect no root project.
   */
  def select(changedFiles: Seq[String], projects: Seq[ProjectInfo]): Selection = {
    val normalized = changedFiles.map(normalizePath).filter(_.nonEmpty).distinct

    if (normalized.isEmpty || normalized.exists(isBuildGlobal)) Selection.full(normalized)
    else {
      val seeds   = mutable.Set.empty[String]
      var unknown = false

      normalized.foreach { path =>
        val matched = matchPath(path, projects)
        if (matched.nonEmpty) matched.foreach(seeds += _)
        else if (!isNonCode(path)) unknown = true
      }

      if (unknown) Selection.full(normalized)
      else Selection(reverseClosure(seeds.toSet, projects), runAll = false, normalized)
    }
  }

  /**
   * The example directories that need to be rebuilt for this selection. A full
   * run selects every example; a direct change under an example directory or a
   * change to any module it references selects that example. An example whose
   * dependencies could not be parsed is always selected.
   */
  def affectedExamples(
    changedFiles: Seq[String],
    selection: Selection,
    projects: Seq[ProjectInfo],
    examples: Seq[ExampleInfo]
  ): Seq[String] = {
    val sortedExamples = examples.sortBy(_.dir)

    if (selection.runAll) sortedExamples.map(_.dir)
    else {
      val normalizedChanged               = changedFiles.map(normalizePath).filter(_.nonEmpty)
      val affectedModuleDirs: Set[String] =
        projects.filter(p => selection.isAffected(p.id) && p.moduleDir.nonEmpty).map(_.moduleDir).toSet

      sortedExamples.flatMap { example =>
        val dir          = normalizePath(example.dir)
        val dirChanged   = normalizedChanged.exists(path => path == dir || path.startsWith(dir + "/"))
        val moduleHit    = example.moduleDirs.exists(affectedModuleDirs.contains)
        val unparsedDeps = example.moduleDirs.isEmpty
        if (dirChanged || moduleHit || unparsedDeps) Some(dir) else None
      }
    }
  }

  private def isBuildGlobal(path: String): Boolean =
    path == "build.sbt" ||
      (!path.contains("/") && path.endsWith(".sbt")) ||
      path == "project" || path.startsWith("project/") ||
      path == ".jvmopts" ||
      path == ".github" || path.startsWith(".github/")

  private def isNonCode(path: String): Boolean = {
    val firstSegment                          = path.takeWhile(_ != '/')
    def topLevelFile(names: String*): Boolean = !path.contains("/") && names.contains(path)

    path == "docs" || path.startsWith("docs/") ||
    path == "website" || path.startsWith("website/") ||
    path == "assets" || path.startsWith("assets/") ||
    firstSegment.endsWith("-examples") && path.contains("/") ||
    path == ".claude" || path.startsWith(".claude/") ||
    path == ".omo" || path.startsWith(".omo/") ||
    path == ".sisyphus" || path.startsWith(".sisyphus/") ||
    (!path.contains("/") && path.endsWith(".md")) ||
    topLevelFile("LICENSE", ".gitignore", ".git-blame-ignore-revs", ".scalafmt.conf")
  }

  private def matchPath(path: String, projects: Seq[ProjectInfo]): Seq[String] = {
    val bySource = projects.filter(p => p.sourceDirs.exists(dir => pathMatches(path, dir))).map(_.id)
    if (bySource.nonEmpty) bySource
    else {
      val byBase = projects.filter(p => pathMatches(path, p.baseDir)).map(_.id)
      if (byBase.nonEmpty) byBase
      else {
        val moduleDir = path.takeWhile(_ != '/')
        if (moduleDir.nonEmpty) projects.filter(_.moduleDir == moduleDir).map(_.id) else Nil
      }
    }
  }

  private def pathMatches(path: String, prefix: String): Boolean =
    prefix.nonEmpty && (path == prefix || path.startsWith(prefix + "/"))

  private def reverseClosure(seeds: Set[String], projects: Seq[ProjectInfo]): Set[String] = {
    val reverse = mutable.Map.empty[String, mutable.Set[String]]
    projects.foreach { p =>
      p.dependencies.foreach { dep =>
        reverse.getOrElseUpdate(dep, mutable.Set.empty[String]) += p.id
      }
    }

    val result = mutable.Set.empty[String]
    val queue  = mutable.ArrayBuffer.empty[String]
    seeds.foreach { seed =>
      if (result.add(seed)) queue += seed
    }
    var index = 0
    while (index < queue.length) {
      val current = queue(index)
      index += 1
      reverse
        .get(current)
        .foreach(_.foreach { dependent =>
          if (result.add(dependent)) queue += dependent
        })
    }
    result.toSet
  }
}
