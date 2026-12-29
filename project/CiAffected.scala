import sbt._
import sbt.Keys._

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * sbt-side glue for CI's affected-project filter.
 *
 * Reads the changed-file list and output paths from environment variables set
 * by `.github/scripts/ci-changes.sh`, builds the project graph from the loaded
 * sbt build, and delegates the actual selection to the pure `AffectedProjects`
 * helper. Without those variables (local development), every command runs as
 * before.
 */
object CiAffected {

  private val ChangedFilesFileEnv = "ZIO_BLOCKS_CHANGED_FILES_FILE"
  private val FullRunEnv          = "ZIO_BLOCKS_FULL_RUN"
  private val FlagsFileEnv        = "ZIO_BLOCKS_AFFECTED_FLAGS_FILE"
  private val ExamplesFileEnv     = "ZIO_BLOCKS_AFFECTED_EXAMPLES_FILE"

  private def env(name: String): Option[String] =
    sys.env.get(name).map(_.trim).filter(_.nonEmpty)

  private def readLines(file: File): Seq[String] = {
    val lines = Files.readAllLines(file.toPath, StandardCharsets.UTF_8)
    val it    = lines.iterator()
    val buf   = scala.collection.mutable.ArrayBuffer.empty[String]
    while (it.hasNext) buf += it.next()
    buf.toSeq
  }

  private def writeLines(file: File, lines: Seq[String]): Unit = {
    Option(file.getParentFile).foreach(_.mkdirs())
    val content = if (lines.isEmpty) "" else lines.mkString("\n") + "\n"
    Files.write(file.toPath, content.getBytes(StandardCharsets.UTF_8))
  }

  /** The changed files reported by CI, or `None` when not running under CI. */
  def changedFiles(): Option[Seq[String]] =
    env(ChangedFilesFileEnv).map { path =>
      val file = new File(path)
      if (file.isFile) readLines(file) else Nil
    }

  def fullRunRequested: Boolean =
    env(FullRunEnv).exists(_.equalsIgnoreCase("true"))

  def selection(extracted: Extracted): AffectedProjects.Selection =
    if (fullRunRequested) AffectedProjects.Selection.full()
    else
      changedFiles() match {
        case Some(files) => AffectedProjects.select(files, projectInfos(extracted))
        case None        => AffectedProjects.Selection.full()
      }

  private def normalizeRelative(root: File, file: File): String = {
    val rootPath = root.toPath.toAbsolutePath.normalize()
    val filePath = file.toPath.toAbsolutePath.normalize()
    val relative = if (filePath.startsWith(rootPath)) rootPath.relativize(filePath).toString else filePath.toString
    AffectedProjects.normalizePath(relative)
  }

  def rootBase(extracted: Extracted): File = {
    val structure = extracted.structure
    (LocalProject("root") / baseDirectory)
      .get(structure.data)
      .getOrElse(new File(".").getAbsoluteFile)
  }

  def projectInfos(extracted: Extracted): Seq[AffectedProjects.ProjectInfo] = {
    val structure         = extracted.structure
    val root              = rootBase(extracted)
    val mainBuild         = extracted.currentRef.build
    val buildDependencies = extracted.get(sbt.Keys.buildDependencies)

    structure.allProjectPairs.flatMap { case (resolved, ref) =>
      if (ref.build != mainBuild) Nil
      else {
        val baseDir    = normalizeRelative(root, resolved.base)
        val moduleDir  = if (baseDir.isEmpty) "" else baseDir.takeWhile(_ != '/')
        val sourceDirs = (
          (ref / Compile / unmanagedSourceDirectories).get(structure.data).getOrElse(Nil) ++
            (ref / Test / unmanagedSourceDirectories).get(structure.data).getOrElse(Nil) ++
            (ref / Compile / unmanagedResourceDirectories).get(structure.data).getOrElse(Nil) ++
            (ref / Test / unmanagedResourceDirectories).get(structure.data).getOrElse(Nil)
        ).map(dir => normalizeRelative(root, dir)).filter(_.nonEmpty).distinct
        val dependencies = buildDependencies.classpathRefs(ref).map(_.project).distinct
        Seq(AffectedProjects.ProjectInfo(ref.project, baseDir, sourceDirs, dependencies, moduleDir))
      }
    }
  }

  def isCoverageEnabled(extracted: Extracted, projectId: String): Boolean =
    (LocalProject(projectId) / scoverage.ScoverageKeys.coverageEnabled)
      .get(extracted.structure.data)
      .getOrElse(false)

  def flags(selection: AffectedProjects.Selection): Seq[(String, Boolean)] =
    Seq(
      "ZIB_RUN_CONFIG_COVERAGE" -> selection.isAffectedAny(
        Seq("config-yamlJVM", "config-jsonJVM", "config-hoconJVM")
      ),
      "ZIB_RUN_JWT_COVERAGE"  -> selection.isAffected("jwtJVM"),
      "ZIB_RUN_BENCHMARKS"    -> selection.isAffected("benchmarks"),
      "ZIB_RUN_SQL_DUMP"      -> selection.isAffected("sqlJVM"),
      "ZIB_RUN_SCALANEXT_JVM" -> selection.isAffected("scalaNextTestsJVM"),
      "ZIB_RUN_SCALANEXT_JS"  -> selection.isAffected("scalaNextTestsJS")
    )

  def writeFlags(selection: AffectedProjects.Selection): Unit =
    env(FlagsFileEnv).foreach { path =>
      writeLines(new File(path), flags(selection).map { case (name, value) => s"$name=$value" })
    }

  def exampleInfos(root: File): Seq[AffectedProjects.ExampleInfo] =
    Option(root.listFiles()).toSeq.flatten
      .filter(dir => dir.isDirectory && dir.getName.endsWith("-examples") && new File(dir, "build.sbt").isFile)
      .sortBy(_.getName)
      .map { dir =>
        val buildFile = new File(dir, "build.sbt")
        val content   = new String(Files.readAllBytes(buildFile.toPath), StandardCharsets.UTF_8)
        AffectedProjects.ExampleInfo(dir.getName, AffectedProjects.exampleModulesFromBuildSbt(content))
      }

  def writeAffectedExamples(extracted: Extracted, selection: AffectedProjects.Selection): Seq[String] = {
    val examples = exampleInfos(rootBase(extracted))
    val selected =
      AffectedProjects.affectedExamples(selection.changedFiles, selection, projectInfos(extracted), examples)
    env(ExamplesFileEnv).foreach(path => writeLines(new File(path), selected))
    selected
  }

  def summary(selection: AffectedProjects.Selection): String = {
    val affected = selection.affectedProjects.toSeq.sorted.mkString(",")
    s"[ci-affected] changed=${selection.changedFiles.size} runAll=${selection.runAll} affected=[$affected]"
  }

  def flagSummary(selection: AffectedProjects.Selection): String =
    "[ci-affected] flags=" + flags(selection).map { case (name, value) => s"$name=$value" }.mkString(" ")
}
