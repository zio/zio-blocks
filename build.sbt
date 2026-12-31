import BuildHelper.*
import MimaSettings.mimaSettings
import org.scalajs.linker.interface.ModuleKind
import zio.sbt.githubactions.{CancelInProgress, Concurrency, Condition, DeployPreviewMode}

Global / onChangedBuildSource := ReloadOnSourceChanges

lazy val generateMediaTypes = taskKey[File]("Generate MediaTypes.scala from mime-db")
lazy val generateApiDocs    = taskKey[File]("Generate the unified Scaladoc into website/static/api")

generateMediaTypes := GenerateMediaTypes.generateMediaTypesTask.value

inThisBuild(
  List(
    name         := "ZIO Blocks",
    organization := "dev.zio",
    homepage     := Some(url("https://zio.dev")),
    licenses     := List(
      "Apache-2.0" -> url("https://www.apache.org/licenses/LICENSE-2.0")
    ),
    startYear     := Some(2024),
    headerLicense := Some(HeaderLicense.ALv2("2024-2026", "John A. De Goes and the ZIO Contributors")),
    developers    := List(
      Developer(
        "jdegoes",
        "John De Goes",
        "john@degoes.net",
        url("https://degoes.net")
      )
    )
  )
)

// CI workflow. The job definitions live in project/CiWorkflow.scala; `sbt ciGenerateGithubWorkflow`
// renders them to .github/workflows/ci.yml, which is committed and must not be hand-edited.
inThisBuild(
  List(
    ciEnabledBranches := Seq("main"),
    // No `id-token: write` for the whole workflow (the plugin's default): any step of any job could then request an
    // OIDC token. `CiWorkflow.releaseDocs` grants it to the one job that needs it.
    ciWorkflowPermissions := Some(Map("contents" -> "read")),
    // JVM flags go through SBT_OPTS rather than JDK_JAVA_OPTIONS: the latter makes `java -version`
    // print a NOTE containing commas, which breaks cache key validation in setup-sbt and
    // coursier/cache-action.
    // Maven Central rate-limits the parallel CI matrix (HTTP 429). Resolve through
    // Google's Maven Central mirror, keeping Maven Central as a fallback; the mirror
    // file also covers the `cs install --contrib sbt` lookup inside
    // coursier/setup-action, which build-level resolvers cannot reach.
    ciWorkflowEnv := Map(
      "SBT_OPTS" -> (
        "-XX:+PrintCommandLineFlags -Djava.locale.providers=CLDR,JRE" +
          " -Dsbt.override.build.repos=true -Dsbt.repository.config=.github/sbt-repositories"
      ),
      "COURSIER_EXTRA_MIRRORS" -> "${{ github.workspace }}/.github/coursier-mirrors",
      "COURSIER_REPOSITORIES"  -> s"$MavenCentralMirror|$MavenCentralFallback"
    ),
    // Scala Steward launches sbt with the repo's .jvmopts removed
    // (scala-steward-action defaults ignore-opts-files to true), so without
    // this the ~120-project build runs on sbt's 1 GB default heap and dies
    // with OutOfMemoryError while the Scala version updates are applied
    // (seen daily since 15 Nov 2026). Heap flags go through both SBT_OPTS
    // (read by the sbt launcher) and JAVA_OPTS (read by the coursier
    // bootloaders the action uses), mirroring .jvmopts with a smaller heap
    // that fits the 16 GB runner alongside the Steward JVM itself.
    ciScalaStewardWorkflowEnv := Map(
      "SBT_OPTS"  -> "-Xmx4g -Xss2M -XX:+UseG1GC -Dfile.encoding=UTF8",
      "JAVA_OPTS" -> "-Xmx4g -Xss2M -XX:+UseG1GC -Dfile.encoding=UTF8"
    ),
    // Cancel superseded pull request runs, but never cancel a push or release run.
    ciConcurrency := Some(
      Concurrency(
        group = "ci-pr-${{ github.event_name == 'pull_request' && github.event.pull_request.number || github.ref }}",
        cancelInProgress = CancelInProgress.When(Condition.Expression("github.event_name == 'pull_request'"))
      )
    ),
    // Deploy the Netlify preview only when a contributor ticks the checkbox in the bot comment,
    // instead of on every successful PR run, to save Netlify credits.
    ciEnableDeployPreview := true,
    ciDeployPreviewMode   := DeployPreviewMode.OnDemand,
    ciBuildJobs           := Seq(CiWorkflow.buildDocs.value, CiWorkflow.landing.value),
    ciLintJobs            := Seq(CiWorkflow.lint.value),
    ciTestJobs            := Seq(
      CiWorkflow.testJVM.value,
      CiWorkflow.testJS.value,
      CiWorkflow.testExamples.value
    ),
    ciReleaseJobs := Seq(
      CiWorkflow.release.value,
      CiWorkflow.releaseSnapshot213.value,
      CiWorkflow.releaseSnapshot39.value,
      CiWorkflow.releaseSnapshot310.value
    ),
    ciPostReleaseJobs         := Seq(CiWorkflow.releaseDocs.value),
    ciPullRequestApprovalJobs := Seq("lint", "testJVM", "testJS", "testExamples", "buildDocs")
  )
)

// These zio-sbt-ci keys are read by the plugin's workflow generator and commands rather than by
// another setting, so sbt's `lintUnused` check reports them as unused. Exclude them explicitly.
Global / excludeLintKeys ++= Set(ciDeployPreviewMode, ciEnableDeployPreview, ciScalaStewardWorkflowEnv)

com.github.sbt.git.SbtGit.useReadableConsoleGit

addCommandAlias(
  "configCoverage",
  // Project-scoped coverage for config adapters only. Global `coverage` sets
  // `ThisBuild / coverageEnabled := true`, which instruments the entire
  // dependency graph including schema (136 sources) and OOMs at 12GB after a
  // clean. This alias disables global instrumentation and enables it only for
  // the three adapter JVM projects, then runs clean/test/report per adapter
  // so each report is isolated and does not pull in schema instrumentation.
  "; set ThisBuild / coverageEnabled := false" +
    "; set LocalProject(\"config-yamlJVM\") / coverageEnabled := true" +
    "; set LocalProject(\"config-jsonJVM\") / coverageEnabled := true" +
    "; set LocalProject(\"config-hoconJVM\") / coverageEnabled := true" +
    "; config-yamlJVM/clean; config-yamlJVM/test; config-yamlJVM/coverageReport" +
    "; config-jsonJVM/clean; config-jsonJVM/test; config-jsonJVM/coverageReport" +
    "; config-hoconJVM/clean; config-hoconJVM/test; config-hoconJVM/coverageReport" +
    "; set ThisBuild / coverageEnabled := false"
)
addCommandAlias("build", "; fmt; coverage; root/test; coverageReport")
addCommandAlias("fmt", "all root/scalafmtSbt root/scalafmtAll")
addCommandAlias("fmtCheck", "all root/scalafmtSbtCheck root/scalafmtCheckAll")
addCommandAlias(
  "fmtChanged",
  "; set scalafmtFilter in ThisBuild := \"diff-ref=main\"; scalafmtAll; set scalafmtFilter in ThisBuild := \"\""
)
addCommandAlias(
  "fmtDirty",
  "; set scalafmtFilter in ThisBuild := \"diff-ref=HEAD\"; scalafmtAll; set scalafmtFilter in ThisBuild := \"\""
)
addCommandAlias(
  "checkDirty",
  "; set scalafmtFilter in ThisBuild := \"diff-ref=HEAD\"; scalafmtCheckAll; set scalafmtFilter in ThisBuild := \"\""
)
addCommandAlias("check", "; scalafmtSbtCheck; scalafmtCheckAll")
addCommandAlias("mimaChecks", "all schemaJVM/mimaReportBinaryIssues")
addCommandAlias(
  "asyncTestPr",
  "++3.9.0; streamsJVM/test; streamsJS/test; ++3.10.0; streamsJVM/test"
)
addCommandAlias(
  "asyncTestNightly",
  "asyncTestPr; ++3.9.0; streamsJVM/testOnly zio.blocks.streams.BufferStressSpec zio.blocks.streams.ConcurrentStressSpec zio.blocks.streams.ResourceLeakSpec; streamsJS/testOnly zio.blocks.streams.ResourceLeakSpec; ++3.10.0; streamsJVM/testOnly zio.blocks.streams.BufferStressSpec zio.blocks.streams.ConcurrentStressSpec zio.blocks.streams.ResourceLeakSpec"
)
addCommandAlias(
  "asyncTestSoak",
  "asyncTestNightly; ++3.9.0; streamsJVM/testOnly zio.blocks.streams.AsyncNioReadersSpec zio.blocks.streams.NioReadersWritersSpec zio.blocks.streams.ConcurrentMapParReaderSpec zio.blocks.streams.ConcurrentMergeReaderSpec; streamsJS/testOnly zio.blocks.streams.ReadableStreamReadersSpec; ++3.10.0; streamsJVM/testOnly zio.blocks.streams.AsyncNioReadersSpec zio.blocks.streams.NioReadersWritersSpec zio.blocks.streams.ConcurrentMapParReaderSpec zio.blocks.streams.ConcurrentMergeReaderSpec"
)
addCommandAlias(
  "asyncReplay",
  "streamsJVM/testOnly zio.blocks.streams.verification.AsyncTestingCompletionSpec -- -t replay"
)
addCommandAlias(
  "asyncCriticalCoverage",
  "++3.9.0; project streamsJVM; coverage; test; coverageReport"
)
lazy val testJVMScala2Command =
  // The 2.13 lane is the foundation set only: bytes, chunk, typeid, maybe, markdown and schema.
  "typeidJVM/test; maybeJVM/test; chunkJVM/test; bytesJVM/test; markdownJVM/test; schemaJVM/test"

lazy val testJVMScala3Command =
  "typeidJVM/test; maybeJVM/test; chunkJVM/test; bytesJVM/test; markdownJVM/test; combinatorsJVM/test; ringbufferJVM/test; schemaJVM/test; scaladoc-check/test; streamsJVM/test; schema-toonJVM/test; schema-messagepackJVM/test; schema-avro/test; " +
    "schema-thrift/test; schema-bson/test; schema-xmlJVM/test; schema-yamlJVM/test; schema-csvJVM/test; contextJVM/test; scopeJVM/test; muxJVM/test; mediatypeJVM/test; http-modelJVM/test; " +
    "http-model-schemaJVM/test; configJVM/test; config-yamlJVM/test; config-jsonJVM/test; config-hoconJVM/test; endpointJVM/test; openapiJVM/test; smithy/test; sqlJVM/test; sql-zio/test; scaladoc-check-scala3/test; codegen/test; htmlJVM/test; datastarJVM/test; htmxJVM/test; asyncJVM/test; dataMigrationJVM/test; projectionJVM/test; jwtJVM/test" +
    whenJdkAtLeast(25, "telemetryJVM/test; otel/test; scaladoc-check-jdk21/test")

lazy val testJSScala3Command =
  "typeidJS/test; maybeJS/test; chunkJS/test; bytesJS/test; markdownJS/test; combinatorsJS/test; ringbufferJS/test; schemaJS/test; streamsJS/test; schema-toonJS/test; schema-messagepackJS/test; openapiJS/test; " +
    "schema-xmlJS/test; schema-yamlJS/test; schema-csvJS/test; contextJS/test; scopeJS/test; muxJS/test; mediatypeJS/test; http-modelJS/test; http-model-schemaJS/test; configJS/test; config-yamlJS/test; config-jsonJS/test; config-hoconJS/test; endpointJS/test; sqlJS/test; htmlJS/test; datastarJS/test; htmxJS/test; asyncJS/test; dataMigrationJS/test; jwtJS/test"

lazy val testJS1Scala3Command =
  "typeidJS/test; maybeJS/test; chunkJS/test; bytesJS/test; markdownJS/test; combinatorsJS/test; ringbufferJS/test; schemaJS/test; streamsJS/test; schema-toonJS/test; schema-messagepackJS/test; asyncJS/test"

lazy val testJS2Scala3Command =
  "openapiJS/test; schema-xmlJS/test; schema-yamlJS/test; schema-csvJS/test; contextJS/test; scopeJS/test; mediatypeJS/test; http-modelJS/test; http-model-schemaJS/test; configJS/test; config-yamlJS/test; config-jsonJS/test; config-hoconJS/test; endpointJS/test; sqlJS/test; htmlJS/test; datastarJS/test; htmxJS/test; jwtJS/test"

lazy val docJVMScala2Command =
  // The 2.13 lane is the foundation set only: bytes, chunk, typeid, maybe, markdown and schema.
  "typeidJVM/doc; maybeJVM/doc; chunkJVM/doc; bytesJVM/doc; markdownJVM/doc; schemaJVM/doc"

lazy val docJVMScala3Command =
  "typeidJVM/doc; maybeJVM/doc; chunkJVM/doc; bytesJVM/doc; markdownJVM/doc; combinatorsJVM/doc; ringbufferJVM/doc; schemaJVM/doc; streamsJVM/doc; schema-toonJVM/doc; schema-messagepackJVM/doc; schema-avro/doc; " +
    "schema-thrift/doc; schema-bson/doc; schema-xmlJVM/doc; schema-yamlJVM/doc; schema-csvJVM/doc; contextJVM/doc; scopeJVM/doc; muxJVM/doc; mediatypeJVM/doc; http-modelJVM/doc; " +
    "http-model-schemaJVM/doc; openapiJVM/doc; smithy/doc; sqlJVM/doc; sql-zio/doc; codegen/doc; htmlJVM/doc; datastarJVM/doc; htmxJVM/doc; asyncJVM/doc; dataMigrationJVM/doc; projectionJVM/doc; jwtJVM/doc" +
    whenJdkAtLeast(25, "telemetryJVM/doc; otel/doc")

lazy val docJSScala3Command =
  "typeidJS/doc; maybeJS/doc; chunkJS/doc; bytesJS/doc; markdownJS/doc; combinatorsJS/doc; ringbufferJS/doc; schemaJS/doc; streamsJS/doc; schema-toonJS/doc; schema-messagepackJS/doc; openapiJS/doc; " +
    "schema-xmlJS/doc; schema-yamlJS/doc; schema-csvJS/doc; contextJS/doc; scopeJS/doc; muxJS/doc; mediatypeJS/doc; http-modelJS/doc; http-model-schemaJS/doc; sqlJS/doc; htmlJS/doc; datastarJS/doc; htmxJS/doc; asyncJS/doc; dataMigrationJS/doc; jwtJS/doc"

lazy val docJSScala3Batch1Command =
  "typeidJS/doc; maybeJS/doc; chunkJS/doc; bytesJS/doc; markdownJS/doc; combinatorsJS/doc; ringbufferJS/doc; schemaJS/doc; streamsJS/doc; schema-toonJS/doc; schema-messagepackJS/doc; openapiJS/doc; asyncJS/doc"

lazy val docJSScala3Batch2Command =
  "schema-xmlJS/doc; schema-yamlJS/doc; schema-csvJS/doc; contextJS/doc; scopeJS/doc; mediatypeJS/doc; http-modelJS/doc; http-model-schemaJS/doc; endpointJS/doc; sqlJS/doc; htmlJS/doc; datastarJS/doc; htmxJS/doc; jwtJS/doc"

def whenJdkAtLeast(minVersion: Int, command: String): String = {
  val currentVersion = System.getProperty("java.specification.version", "17").toInt
  if (currentVersion >= minVersion) s"; $command" else ""
}

def scalaCommandForVersion(version: String, scala2Command: String, scala3Command: String): String =
  CrossVersion.partialVersion(version) match {
    case Some((2, _)) => scala2Command
    case _            => scala3Command
  }

def selectedProjectCommands(
  extracted: sbt.Extracted,
  version: String,
  commandString: String,
  selection: AffectedProjects.Selection
): Seq[(String, String)] =
  commandString
    .split(';')
    .iterator
    .map(_.trim)
    .filter(_.nonEmpty)
    .flatMap { command =>
      val projectId = command.takeWhile(_ != '/')
      val supported = extracted.get(LocalProject(projectId) / crossScalaVersions).contains(version)
      if (supported && selection.isAffected(projectId)) Some((projectId, command))
      else None
    }
    .toSeq

def commandForScalaVersion(name: String, scala2Command: String, scala3Command: String): Command =
  Command.command(name) { state =>
    val extracted = Project.extract(state)
    val version   = extracted.get(LocalProject("schemaJVM") / scalaVersion)
    val selected  = scalaCommandForVersion(version, scala2Command, scala3Command)
    val selection = CiAffected.selection(extracted)
    CiAffected.writeFlags(selection)
    state.log.info(CiAffected.summary(selection))

    val commands     = selectedProjectCommands(extracted, version, selected, selection)
    val testCommands = commands.filter { case (_, command) =>
      command.endsWith("/test") || command.endsWith("/testOnly")
    }
    val testedState = commands.foldLeft(state) { case (current, (_, command)) =>
      Command.process(command, current, msg => current.log.error(msg))
    }

    // Scoverage assigns cross-project hits to the project that owns the instrumented
    // classes, so reports run only after every selected test has finished; reporting
    // one project earlier would undercount it relative to the full run. The root
    // coverageReport aggregates every project and fails untested ones, so report only
    // the selected projects here.
    testCommands.foldLeft(testedState) { case (current, (projectId, _)) =>
      if (CiAffected.isCoverageEnabled(extracted, projectId))
        Command.process(s"$projectId/coverageReport", current, msg => current.log.error(msg))
      else current
    }
  }

def ciAffectedPlanCommand: Command = Command.command("ciAffectedPlan") { state =>
  val extracted = Project.extract(state)
  val version   = extracted.get(LocalProject("schemaJVM") / scalaVersion)
  val selection = CiAffected.selection(extracted)
  state.log.info(CiAffected.summary(selection))
  state.log.info(CiAffected.flagSummary(selection))

  def logLane(label: String, scala2Command: String, scala3Command: String): Unit = {
    val commandString = scalaCommandForVersion(version, scala2Command, scala3Command)
    val commands      = selectedProjectCommands(extracted, version, commandString, selection).map(_._2)
    val rendered      = if (commands.isEmpty) "<none>" else commands.mkString("; ")
    state.log.info(s"[ci-affected] plan $label ($version): $rendered")
  }
  logLane("testJVM", testJVMScala2Command, testJVMScala3Command)
  logLane("testJS", "", testJSScala3Command)
  logLane("docJVM", docJVMScala2Command, docJVMScala3Command)
  logLane("docJS", "", docJSScala3Command)

  val exampleInfos = CiAffected.exampleInfos(CiAffected.rootBase(extracted))
  val examples     = AffectedProjects.affectedExamples(
    selection.changedFiles,
    selection,
    CiAffected.projectInfos(extracted),
    exampleInfos
  )
  state.log.info("[ci-affected] plan examples: " + (if (examples.isEmpty) "<none>" else examples.mkString(" ")))
  exampleInfos.foreach { example =>
    state.log.info(s"[ci-affected] example ${example.dir}: [${example.moduleDirs.mkString(",")}]")
  }
  state
}

def ciWriteAffectedExamplesCommand: Command = Command.command("ciWriteAffectedExamples") { state =>
  val extracted = Project.extract(state)
  val selection = CiAffected.selection(extracted)
  val examples  = CiAffected.writeAffectedExamples(extracted, selection)
  state.log.info("[ci-affected] examples: " + (if (examples.isEmpty) "<none>" else examples.mkString(" ")))
  state
}

commands ++= Seq(
  commandForScalaVersion("testJVM", testJVMScala2Command, testJVMScala3Command),
  // 2.13 is JVM only (see BuildHelper.Scala213FoundationVersions), so the Scala.js commands have no 2.13 arm.
  commandForScalaVersion("testJS", "", testJSScala3Command),
  commandForScalaVersion("testJS1", "", testJS1Scala3Command),
  commandForScalaVersion("testJS2", "", testJS2Scala3Command),
  commandForScalaVersion("docJVM", docJVMScala2Command, docJVMScala3Command),
  commandForScalaVersion("docJS1", "", docJSScala3Batch1Command),
  commandForScalaVersion("docJS2", "", docJSScala3Batch2Command),
  commandForScalaVersion("docJS", "", docJSScala3Command),
  ciAffectedPlanCommand,
  ciWriteAffectedExamplesCommand
)

lazy val root = project
  .in(file("."))
  .settings(
    publish / skip := true
  )
  .aggregate(
    typeid.jvm,
    typeid.js,
    maybe.jvm,
    maybe.js,
    combinators.jvm,
    combinators.js,
    context.jvm,
    context.js,
    scope.jvm,
    scope.js,
    sql.jvm,
    sql.js,
    `sql-zio`,
    schema.jvm,
    schema.js,
    `schema-avro`,
    `schema-messagepack`.jvm,
    `schema-messagepack`.js,
    `schema-thrift`,
    `schema-bson`,
    codegen,
    `schema-toon`.jvm,
    `schema-toon`.js,
    `schema-xml`.jvm,
    `schema-xml`.js,
    openapi.jvm,
    openapi.js,
    `schema-yaml`.jvm,
    `schema-yaml`.js,
    `schema-csv`.js,
    `schema-csv`.jvm,
    streams.jvm,
    streams.js,
    chunk.jvm,
    chunk.js,
    bytes.jvm,
    bytes.js,
    mediatype.jvm,
    mediatype.js,
    config.jvm,
    config.js,
    `config-yaml`.jvm,
    `config-yaml`.js,
    `config-json`.jvm,
    `config-json`.js,
    `config-hocon`.jvm,
    `config-hocon`.js,
    `http-model`.jvm,
    `http-model`.js,
    `http-model-schema`.jvm,
    `http-model-schema`.js,
    endpoint.jvm,
    endpoint.js,
    markdown.jvm,
    markdown.js,
    html.jvm,
    html.js,
    datastar.jvm,
    datastar.js,
    htmx.jvm,
    htmx.js,
    jwt.jvm,
    jwt.js,
    async.jvm,
    async.js,
    `async-benchmarks`,
    `async-benchmarks-js`,
    scalaNextTests.jvm,
    scalaNextTests.js,
    `scaladoc-check`,
    `scaladoc-check-scala3`,
    `scaladoc-check-jdk21`,
    benchmarks,
    `scope-benchmarks`,
    `http-model-benchmarks`,
    `sql-benchmarks`,
    `http-model-schema-benchmarks`,
    `streams-benchmark`,
    docs,
    ringbuffer.jvm,
    ringbuffer.js,
    ringbufferBenchmarks,
    mux.jvm,
    mux.js,
    smithy,
    telemetry.jvm,
    telemetry.js,
    otel,
    dataMigration.jvm,
    dataMigration.js,
    projection.jvm,
    asyncExamples,
    capstoneExamples,
    configExamples,
    datastarExamples,
    endpointExamples,
    htmlExamples,
    httpModelExamples,
    jwtExamples,
    muxExamples,
    openapiExamples,
    schemaExamples,
    scopeExamples,
    smithyExamples,
    sqlExamples,
    streamsExamples,
    telemetryExamples,
    zioBlocksExamples,
    zioBlocksHtmxExamples,
    `projection-examples`
  )

// Example projects are standalone builds (see AGENTS.md) that depend on published artifacts, so the
// root build only references them, the way zio-http does, instead of defining them as subprojects.
lazy val asyncExamples         = RootProject(file("async-examples"))
lazy val capstoneExamples      = RootProject(file("capstone-examples"))
lazy val configExamples        = RootProject(file("config-examples"))
lazy val datastarExamples      = RootProject(file("datastar-examples"))
lazy val endpointExamples      = RootProject(file("endpoint-examples"))
lazy val htmlExamples          = RootProject(file("html-examples"))
lazy val httpModelExamples     = RootProject(file("http-model-examples"))
lazy val jwtExamples           = RootProject(file("jwt-examples"))
lazy val muxExamples           = RootProject(file("mux-examples"))
lazy val openapiExamples       = RootProject(file("openapi-examples"))
lazy val schemaExamples        = RootProject(file("schema-examples"))
lazy val scopeExamples         = RootProject(file("scope-examples"))
lazy val smithyExamples        = RootProject(file("smithy-examples"))
lazy val sqlExamples           = RootProject(file("sql-examples"))
lazy val streamsExamples       = RootProject(file("streams-examples"))
lazy val telemetryExamples     = RootProject(file("telemetry-examples"))
lazy val zioBlocksExamples     = RootProject(file("zio-blocks-examples"))
lazy val zioBlocksHtmxExamples = RootProject(file("zio-blocks-htmx-examples"))

lazy val ringbuffer = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-ringbuffer"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.ringbuffer"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val typeid = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(chunk)
  .settings(stdSettings("zio-blocks-typeid", Scala213FoundationVersions))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.typeid"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettingsNoScala2)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq(
          "org.scala-lang" % "scala-reflect" % scalaVersion.value
        )
      case _ =>
        Seq()
    }),
    coverageMinimumStmtTotal   := 75,
    coverageMinimumBranchTotal := 67
  )

lazy val maybe = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(typeid)
  .settings(stdSettings("zio-blocks-maybe", Scala213FoundationVersions))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.maybe"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettingsNoScala2)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq(
          "org.scala-lang" % "scala-reflect" % scalaVersion.value
        )
      case _ =>
        Seq()
    }),
    // Scala 3 opaque/inline Maybe companion methods execute in tests but can still
    // report zero aggregate scoverage under the root coverage task.
    coverageFailOnMinimum      := false,
    coverageMinimumStmtTotal   := 95,
    coverageMinimumBranchTotal := 90
  )

lazy val combinators = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-combinators"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.combinators"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq(
          "org.scala-lang" % "scala-reflect"  % scalaVersion.value, // Compile scope for macros
          "org.scala-lang" % "scala-compiler" % scalaVersion.value % Test
        )
      case _ =>
        Seq()
    }),
    coverageMinimumStmtTotal   := 58,
    coverageMinimumBranchTotal := 25
  )

lazy val context = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(typeid)
  .settings(stdSettings("zio-blocks-context"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.context"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq(
          "org.scala-lang" % "scala-reflect" % scalaVersion.value
        )
      case _ =>
        Seq()
    }),
    coverageMinimumStmtTotal   := 92,
    coverageMinimumBranchTotal := 80
  )

lazy val scope = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(context, chunk)
  .settings(stdSettings("zio-blocks-scope"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.scope"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq(
          "org.scala-lang" % "scala-reflect" % scalaVersion.value
        )
      case _ =>
        Seq()
    }),
    coverageMinimumStmtTotal   := 78,
    coverageMinimumBranchTotal := 65
  )

lazy val sql = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(schema, scope, streams)
  .settings(stdSettings("zio-blocks-sql", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.sql"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0,
    scalacOptions ++= Seq(
      "-Wconf:msg=IN placeholder:warning",
      "-Wconf:msg=IN operator with empty:warning",
      "-Wconf:msg=compile-time DbArray:warning"
    )
  )
  .jvmSettings(
    libraryDependencies ++= Seq(
      "org.xerial"     % "sqlite-jdbc" % "3.55.0.0" % Test,
      "org.postgresql" % "postgresql"  % "42.7.15"  % Test
    )
  )

lazy val dataMigration = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(sql, schema, maybe)
  .settings(stdSettings("zio-blocks-data-migration"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.data.migration"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .settings(crossScalaVersions := Seq("3.9.0", "3.10.0"))
  .jvmSettings(
    libraryDependencies ++= Seq(
      "org.xerial"     % "sqlite-jdbc" % "3.53.2.0" % Test,
      "org.postgresql" % "postgresql"  % "42.7.15"  % Test
    )
  )
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

// Unlike the standalone example builds, this one depends on the local projection module, so its examples
// always use the latest API instead of waiting for a release (zio-http does the same for its `zio-http-example`).
lazy val `projection-examples` = project
  .in(file("projection-examples"))
  .settings(stdSettings("zio-blocks-projection-examples", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .dependsOn(projection.jvm)
  // Examples are copy-paste templates and are embedded in the docs, so they carry no licence header. Setting
  // `headerLicense := None` is not enough: sbt-header then falls back to the licence detected from `licenses`.
  .disablePlugins(HeaderPlugin)
  .settings(
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0,
    scalacOptions -= "-Werror",
    // The run is forked, so that the examples write their SQLite files into this folder and not the root.
    Compile / fork := true,
    // Several examples are runnable on their own, so `projection-examples/run` needs to know which one to start.
    Compile / mainClass := Some("projection.examples.ProjectionExampleApp"),
    // The projection module only has the SQLite driver as a test dependency, and the examples run on SQLite files.
    libraryDependencies += "org.xerial" % "sqlite-jdbc" % "3.55.0.0"
  )

lazy val projection = crossProject(JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(schema, sql, scope)
  .settings(stdSettings("zio-blocks-projection", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.projection"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio"          % "2.1.28",
      "dev.zio" %%% "zio-streams"  % "2.1.28",
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 75,
    coverageMinimumBranchTotal := 67
  )
  .jvmSettings(
    libraryDependencies ++= Seq(
      "org.xerial" % "sqlite-jdbc" % "3.53.2.1" % Test
    )
  )

lazy val `sql-zio` = project
  .settings(stdSettings("zio-blocks-sql-zio", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .dependsOn(sql.jvm)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio"   %% "zio"          % "2.1.28",
      "dev.zio"   %% "zio-test"     % "2.1.28"   % Test,
      "dev.zio"   %% "zio-test-sbt" % "2.1.28"   % Test,
      "org.xerial" % "sqlite-jdbc"  % "3.55.0.0" % Test
    ),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val `scope-benchmarks` = project
  .in(file("scope-benchmarks"))
  .settings(stdSettings("zio-blocks-scope-benchmarks", Seq("3.9.0")))
  .dependsOn(scope.jvm)
  .enablePlugins(JmhPlugin)
  .settings(
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val `http-model-benchmarks` = project
  .in(file("http-model-benchmarks"))
  .settings(stdSettings("zio-blocks-http-model-benchmarks", Seq("3.9.0")))
  .dependsOn(`http-model`.jvm)
  .enablePlugins(JmhPlugin)
  .settings(
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val mux = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(maybe)
  .jvmConfigure(_.dependsOn(ringbuffer.jvm % "compile->compile;test->test"))
  .settings(stdSettings("zio-blocks-mux", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.mux"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val schema = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(typeid)
  .settings(stdSettings("zio-blocks-schema", Scala213FoundationVersions))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.schema"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettingsNoScala2)
  .dependsOn(bytes)
  .dependsOn(chunk)
  .dependsOn(markdown)
  .dependsOn(maybe)
  .settings(
    compileOrder := CompileOrder.JavaThenScala,
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-prelude"  % "1.0.0-RC49" % Test,
      "dev.zio" %%% "zio-test"     % "2.1.28"     % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28"     % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq(
          "org.scala-lang" % "scala-reflect" % scalaVersion.value
        )
      case _ =>
        Seq()
    }),
    coverageMinimumStmtTotal   := 85,
    coverageMinimumBranchTotal := 81
  )
  .jvmSettings(
    libraryDependencies ++= (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq()
      case _ =>
        Seq(
          "io.github.kitlangton" %%% "neotype" % "0.7.2" % Test
        )
    })
  )
  .jsSettings(
    Compile / doc / sources := {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((2, _)) => (Compile / sources).value
        case _            => Nil
      }
    },
    libraryDependencies ++= Seq(
      "io.github.cquiroz" %%% "scala-java-time"            % "2.11.0",
      "io.github.cquiroz" %%% "scala-java-time-tzdb"       % "2.11.0",
      "io.github.cquiroz" %%% "scala-java-locales"         % "1.6.0" % Test,
      "io.github.cquiroz" %%% "locales-full-currencies-db" % "1.6.0" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq()
      case _ =>
        Seq(
          "io.github.kitlangton" %%% "neotype" % "0.7.2" % Test
        )
    })
  )

lazy val telemetry = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(context, chunk)
  .settings(stdSettings("zio-blocks-telemetry"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.telemetry"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
      case _ =>
        Seq()
    }),
    coverageMinimumStmtTotal   := 82,
    coverageMinimumBranchTotal := 72,
    coverageExcludedFiles      := Seq(
      ".*PlatformExecutor.*",
      ".*BuildInfo.*"
    ).mkString(";"),
    Compile / scalacOptions ++= {
      if (scalaVersion.value.startsWith("2."))
        Seq("-Wconf:cat=unchecked:s")
      else Nil
    }
  )
  .jvmSettings(
    mimaSettings(failOnProblem = false),
    // Tests share GlobalLogState (mutable singleton); parallel specs cause race conditions.
    Test / parallelExecution := false,
    // Thread.ofVirtual() (used in PlatformExecutor) is a Java 21 API, so this
    // module raises the default -release. Cap at 21: scalac rejects 25 as a
    // -java-output-version regardless of the JDK it is running on.
    Compile / scalacOptions := {
      val base = (Compile / scalacOptions).value
      base.zipWithIndex.flatMap { case (opt, i) =>
        if ((opt == "11" || opt == "17") && i > 0 && base(i - 1) == "-release") Seq("21")
        else Seq(opt)
      }
    }
  )
  .jsSettings(jsSettings)

lazy val otel = project
  .in(file("otel"))
  .settings(stdSettings("zio-blocks-telemetry-otel"))
  .dependsOn(telemetry.jvm)
  .settings(buildInfoSettings("zio.blocks.telemetry.otel"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
      case _ =>
        Seq()
    }),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0,
    // The exporter specs create scheduled executors backed by virtual threads and leave retry
    // workers running past the end of a test. In-process those outlive the suite and have taken
    // sbt itself down on JDK 25 (silent exit 1 right after "tests passed"). Fork so that any
    // such crash is confined to the test JVM, and reported instead of killing the build.
    Test / fork := true
  )
  .settings(
    mimaSettings(failOnProblem = false),
    Compile / scalacOptions := {
      val base = (Compile / scalacOptions).value
      base.zipWithIndex.flatMap { case (opt, i) =>
        if ((opt == "11" || opt == "17") && i > 0 && base(i - 1) == "-release") Seq("21")
        else Seq(opt)
      }
    }
  )

lazy val telemetryBenchmarks = project
  .in(file("telemetry-benchmarks"))
  .settings(stdSettings("zio-blocks-telemetry-benchmarks", Seq(BuildHelper.Scala3)))
  .dependsOn(telemetry.jvm)
  .enablePlugins(JmhPlugin)
  .settings(
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0,
    libraryDependencies ++= Seq(
      "com.outr" %% "scribe"      % "3.15.3",
      "com.outr" %% "scribe-file" % "3.15.3"
    )
  )

lazy val streams = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(scope, chunk, combinators, ringbuffer, async)
  .settings(stdSettings("zio-blocks-streams"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.streams"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    Compile / doc / scalacOptions ~= (_.filterNot(_ == "-Xfatal-warnings"))
  )
  .jvmSettings(
    mimaSettings(failOnProblem = false),
    // Stream tests create concurrent producer threads; run specs sequentially
    // to avoid CPU starvation across specs (parallelExecution := true is the
    // default from stdSettings).
    Test / parallelExecution := false,
    // Repeated coverage runs in a persistent sbt server otherwise reuse the
    // Invoker's in-process seen-ID set after measurements are deleted.
    Test / fork := coverageEnabled.value,
    // Scoverage instrumentation substantially enlarges the mutually recursive
    // async-interpreter frames. Keep production yield thresholds independent
    // of test instrumentation while retaining deep-graph coverage on CI.
    Test / javaOptions ++= (if (coverageEnabled.value) Seq("-Xss4m") else Seq.empty),
    // Ratchet the first truthful whole-module async-reader coverage baseline.
    coverageMinimumStmtTotal   := 62,
    coverageMinimumBranchTotal := 55,
    // Streams requires JDK 21+ (Project Loom virtual threads).
    // Override the default -release flag so Thread.ofVirtual() is available.
    // Only set -release 21 when running on JDK 21+; on JDK 17 CI, skip
    // compilation of streams (tests will be skipped due to compilation failure).
    scalacOptions ~= (opts => removeOptionWithValue(opts, "-release")),
    scalacOptions ++= {
      val jdkVersion = System.getProperty("java.specification.version", "17").toInt
      if (jdkVersion >= 21) Seq("-release", "21") else Seq("-release", jdkVersion.toString)
    },
    Compile / doc / scalacOptions ~= (opts => removeOptionWithValue(opts, "-release")),
    scalacOptions ++= Seq(
      // scope.leak is used intentionally throughout Streams internals
      "-Wconf:msg=being leaked from scope:s",
      // Streams is a WIP module; suppress unused-import warnings during development
      "-Wconf:msg=unused.*import:s",
      "-Wconf:msg=unused.*local.*val:s",
      // Alphanumeric infix in tests (andThen, etc.)
      "-Wconf:msg=Alphanumeric method.*infix:s"
    ),
    javacOptions ++= {
      val jdkVersion = System.getProperty("java.specification.version", "17").toInt
      if (jdkVersion >= 21) Seq("--release", "21") else Seq("--release", jdkVersion.toString)
    }
  )
  .jsSettings(
    jsSettings,
    scalacOptions ++= Seq(
      // scope.leak is used intentionally throughout Streams internals
      "-Wconf:msg=being leaked from scope:s",
      // Alphanumeric infix in tests (andThen, etc.)
      "-Wconf:msg=Alphanumeric method.*infix:s"
    )
  )
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val chunk = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-chunk", Scala213FoundationVersions))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.chunk"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettingsNoScala2)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 91,
    coverageMinimumBranchTotal := 86
  )

lazy val bytes = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(chunk)
  .settings(stdSettings("zio-blocks-bytes", Scala213FoundationVersions))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.bytes"))
  .enablePlugins(BuildInfoPlugin)
  // New/unreleased module: no prior artifacts exist, so MiMa previousArtifacts is legitimately empty.
  .jvmSettings(
    mimaPreviousArtifacts := Set(),
    // Forked test JVM flushes scoverage measurements correctly after a project-scoped `clean`.
    Test / fork := true
  )
  .jsSettings(jsSettingsNoScala2)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 85,
    coverageMinimumBranchTotal := 81
  )

lazy val mediatype = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(maybe)
  .settings(stdSettings("zio-blocks-mediatype"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.mediatype"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
      case _ => Seq()
    }),
    coverageMinimumStmtTotal   := 99,
    coverageMinimumBranchTotal := 93
  )

lazy val config = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(schema, scope, maybe)
  .settings(stdSettings("zio-blocks-config"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.config"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(
    mimaSettings(failOnProblem = false),
    // Specs share FlagSource.Registry (mutable singleton); parallel specs cause race
    // conditions. TestAspect.sequential only orders tests within a spec, so it does not
    // help here. jsSettings already sets this; the JVM inherits `true` from stdSettings.
    Test / parallelExecution := false
  )
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 80,
    coverageMinimumBranchTotal := 70
  )

lazy val `config-yaml` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(config, `schema-yaml`)
  .settings(stdSettings("zio-blocks-config-yaml"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.config.yaml"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jvmSettings(
    // Forked JVM is required for scoverage to correctly write measurements after `clean`:
    // with Test/fork := false the instrumented classes run in sbt's JVM and the
    // measurements file is not flushed when `clean` is executed in project scope
    // (e.g. `project config-yamlJVM; clean; coverage; test; coverageReport` reports 0%).
    Test / fork := true
  )
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    // Skipped in global `coverage` aggregate to avoid OOM via schema
    // instrumentation; `configCoverage` re-enables via `set` and enforces
    // nonzero thresholds with forked clean tests.
    coverageEnabled := false,
    // Measured 2026-08-31 Scala 3 JVM via `project config-yamlJVM; coverage; test; coverageReport`:
    // Statement 72.22%, Branch 66.67% (clean 72.22% with fork). Set just below with modest margin.
    coverageMinimumStmtTotal   := 71,
    coverageMinimumBranchTotal := 65
  )

lazy val `config-json` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(config, schema)
  .settings(stdSettings("zio-blocks-config-json"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.config.json"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jvmSettings(
    // Forked JVM required for clean coverage (see config-yaml comment).
    Test / fork := true
  )
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    // Skipped in global `coverage` aggregate; `configCoverage` re-enables.
    coverageEnabled := false,
    // Measured 2026-08-31 Scala 3 JVM via `project config-jsonJVM; coverage; test; coverageReport`:
    // Statement 92.59%, Branch 86.67% (clean 92.59% with fork). Set just below with modest margin.
    coverageMinimumStmtTotal   := 91,
    coverageMinimumBranchTotal := 85
  )

lazy val `config-hocon` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(config)
  .settings(stdSettings("zio-blocks-config-hocon"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.config.hocon"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jvmSettings(
    // Forked JVM required for clean coverage (see config-yaml comment).
    Test / fork := true
  )
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    // Skipped in global `coverage` aggregate; `configCoverage` re-enables.
    coverageEnabled := false,
    // Measured 2026-08-31 Scala 3 JVM via `project config-hoconJVM; coverage; test; coverageReport`:
    // Statement 76.30-77.58%, Branch 67.54-67.84% (clean 76.30/67.54 with fork). Set just below with modest margin.
    coverageMinimumStmtTotal   := 76,
    coverageMinimumBranchTotal := 66
  )

lazy val `http-model` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-http-model", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.http"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false))
  )
  .dependsOn(bytes, chunk, mediatype, streams, maybe)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 95,
    coverageMinimumBranchTotal := 94
  )

lazy val `http-model-schema` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-http-model-schema", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.http.schema"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false))
  )
  .dependsOn(`http-model`, schema)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 67,
    coverageMinimumBranchTotal := 51
  )

lazy val endpoint = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-endpoint", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.endpoint"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false))
  )
  .dependsOn(`http-model`, schema, combinators, mediatype, markdown)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val markdown = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-markdown", Scala213FoundationVersions))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.markdown"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettingsNoScala2)
  .dependsOn(chunk)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
      case _ => Seq()
    }),
    coverageMinimumStmtTotal   := 16,
    coverageMinimumBranchTotal := 13
  )

lazy val `schema-avro` = project
  .settings(stdSettings("zio-blocks-schema-avro"))
  .dependsOn(schema.jvm % "compile->compile;test->test")
  .settings(buildInfoSettings("zio.blocks.schema.avro"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "org.apache.avro" % "avro"         % "1.12.2",
      "dev.zio"        %% "zio-test"     % "2.1.28" % Test,
      "dev.zio"        %% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq()
      case _ =>
        Seq(
          "io.github.kitlangton" %% "neotype" % "0.7.2" % Test
        )
    }),
    coverageMinimumStmtTotal   := 96,
    coverageMinimumBranchTotal := 91
  )

lazy val codegen = project
  .settings(stdSettings("zio-blocks-codegen"))
  .settings(buildInfoSettings("zio.blocks.codegen"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 85,
    coverageMinimumBranchTotal := 75
  )

lazy val `schema-thrift` = project
  .settings(stdSettings("zio-blocks-schema-thrift"))
  .dependsOn(schema.jvm % "compile->compile;test->test")
  .settings(buildInfoSettings("zio.blocks.schema.thrift"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "org.apache.thrift"  % "libthrift"              % "0.25.0",
      "jakarta.annotation" % "jakarta.annotation-api" % "3.0.0",
      "dev.zio"           %% "zio-test"               % "2.1.28" % Test,
      "dev.zio"           %% "zio-test-sbt"           % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 86,
    coverageMinimumBranchTotal := 77
  )

lazy val `schema-bson` = project
  .settings(stdSettings("zio-blocks-schema-bson"))
  .dependsOn(schema.jvm % "compile->compile;test->test")
  .settings(buildInfoSettings("zio.blocks.schema.bson"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "org.mongodb" % "bson"         % "5.17.0",
      "dev.zio"    %% "zio-test"     % "2.1.28" % Test,
      "dev.zio"    %% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq()
      case _ =>
        Seq(
          "io.github.kitlangton" %% "neotype" % "0.7.2" % Test
        )
    }),
    coverageMinimumStmtTotal   := 66,
    coverageMinimumBranchTotal := 58
  )

lazy val smithy = project
  .settings(stdSettings("zio-blocks-smithy"))
  .settings(buildInfoSettings("zio.blocks.smithy"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 85,
    coverageMinimumBranchTotal := 76
  )

lazy val `schema-messagepack` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Pure)
  .settings(stdSettings("zio-blocks-schema-messagepack"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.schema.msgpack"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .dependsOn(schema % "compile->compile;test->test")
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 75,
    coverageMinimumBranchTotal := 67
  )
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    libraryDependencies ++= Seq(
      "io.github.cquiroz" %%% "scala-java-locales"         % "1.6.0" % Test,
      "io.github.cquiroz" %%% "locales-full-currencies-db" % "1.6.0" % Test
    )
  )

lazy val `schema-toon` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Pure)
  .settings(stdSettings("zio-blocks-schema-toon"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.schema.toon"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .dependsOn(schema % "compile->compile;test->test")
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 81,
    coverageMinimumBranchTotal := 73
  )
  .jvmSettings(
    libraryDependencies ++= (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq()
      case _ =>
        Seq(
          "io.github.kitlangton" %%% "neotype" % "0.7.2" % Test
        )
    })
  )
  .jsSettings(
    libraryDependencies ++= Seq(
      "io.github.cquiroz" %%% "scala-java-locales"         % "1.6.0" % Test,
      "io.github.cquiroz" %%% "locales-full-currencies-db" % "1.6.0" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq()
      case _ =>
        Seq(
          "io.github.kitlangton" %% "neotype" % "0.7.2" % Test
        )
    })
  )

lazy val `schema-xml` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Pure)
  .settings(stdSettings("zio-blocks-schema-xml"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.schema.xml"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false))
  )
  .dependsOn(schema % "compile->compile;test->test")
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 79,
    coverageMinimumBranchTotal := 70
  )

lazy val openapi = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-openapi"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.openapi"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false))
  )
  .dependsOn(schema % "compile->compile;test->test", markdown)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 81,
    coverageMinimumBranchTotal := 54
  )

lazy val `schema-yaml` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-schema-yaml"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.schema.yaml"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false))
  )
  .dependsOn(schema % "compile->compile;test->test", markdown)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 88,
    coverageMinimumBranchTotal := 83
  )

lazy val `schema-csv` = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Pure)
  .settings(stdSettings("zio-blocks-schema-csv"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.schema.csv"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .dependsOn(schema)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    coverageMinimumStmtTotal   := 80,
    coverageMinimumBranchTotal := 70
  )
  .jsSettings(
    libraryDependencies ++= Seq(
      "io.github.cquiroz" %%% "scala-java-locales"         % "1.6.0" % Test,
      "io.github.cquiroz" %%% "locales-full-currencies-db" % "1.6.0" % Test
    )
  )

lazy val scalaNextTests = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Pure)
  .settings(stdSettings("zio-blocks-scala-next-tests", Seq("3.10.0")))
  .dependsOn(schema % "compile->compile;test->test")
  .settings(crossProjectSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageEnabled            := coverageEnabled.value && scalaBinaryVersion.value != "2.13",
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )
  .jsSettings(jsSettings)

// Compiles every code example in the Scaladoc of the modules listed in `scaladocCheckedModules`
// (see docs/dev/scaladoc-style.md). To check another module, add it to that list. It needs the
// same Scala versions as the others, and its sources must live under `<module-dir>/`. Every
// example gets the import of its module's package (`ScaladocSnippets.moduleImport`), which is
// `zio.blocks.<module-dir>` with `-` read as `.` (`schema-avro` is `zio.blocks.schema.avro`)
// unless `ScaladocSnippets.packageOverrides` names another (`http-model` is `zio.http`,
// `http-model-schema` is `zio.http.schema`, `schema-messagepack` is `zio.blocks.schema.msgpack`,
// `markdown` is `zio.blocks.docs`, `otel` is `zio.blocks.telemetry.otel`; `datastar`, `htmx` and
// `dataMigration` have entries too). A module whose package breaks the rule needs an entry first. Not
// published. The extractor lives in project/ScaladocSnippets.scala so that sbt can run it as a
// source generator; the Test configuration compiles that file again to unit-test it.
lazy val fatalWarningFlags: Set[String] = Set("-Werror", "-Xfatal-warnings")

lazy val scaladocCheckedModules: Seq[Project] =
  Seq(
    chunk.jvm,
    bytes.jvm,
    schema.jvm,
    scope.jvm,
    streams.jvm,
    config.jvm,
    `config-hocon`.jvm,
    `config-json`.jvm,
    `config-yaml`.jvm,
    typeid.jvm,
    `http-model`.jvm,
    `http-model-schema`.jvm,
    `schema-messagepack`.jvm,
    html.jvm,
    markdown.jvm,
    async.jvm,
    `schema-avro`,
    `schema-bson`,
    `schema-csv`.jvm,
    `schema-thrift`,
    jwt.jvm,
    `schema-toon`.jvm,
    `schema-xml`.jvm,
    `schema-yaml`.jvm,
    endpoint.jvm,
    maybe.jvm,
    combinators.jvm,
    context.jvm,
    openapi.jvm,
    codegen,
    smithy,
    ringbuffer.jvm
  )

lazy val `scaladoc-check` = project
  .in(file("scaladoc-check"))
  .settings(stdSettings("zio-blocks-scaladoc-check"))
  .dependsOn(scaladocCheckedModules.map(p => p: ClasspathDep[ProjectReference]): _*)
  .settings(scaladocCheckSettings(scaladocCheckedModules))
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %% "zio-test-sbt" % "2.1.28" % Test
    ),
    Test / unmanagedSources ++= Seq(
      (ThisBuild / baseDirectory).value / "project" / "ScaladocSnippets.scala",
      (ThisBuild / baseDirectory).value / "project" / "AffectedProjects.scala"
    ),
    // `Test / scalacOptions` delegates to the Compile ones, so put the fatal flags back: the specs and
    // the project/*.scala helpers are ordinary code. (The generated snippets are Compile sources.)
    Test / scalacOptions := (Test / scalacOptions).value ++ (schema.jvm / Compile / scalacOptions).value
      .filter(fatalWarningFlags)
  )

// Compiles the Scaladoc examples of the Scala-3-only modules listed in `scaladocCheckedScala3Modules`
// the way `scaladoc-check` does for the others (same settings, same package rule), on 3.9.x and
// 3.10.x only. The extractor's unit tests run in `scaladoc-check`. Not published.
lazy val scaladocCheckedScala3Modules: Seq[Project] =
  Seq(
    sql.jvm,
    `sql-zio`,
    projection.jvm,
    dataMigration.jvm,
    htmx.jvm,
    datastar.jvm,
    mux.jvm
  )

lazy val `scaladoc-check-scala3` = project
  .in(file("scaladoc-check-scala3"))
  .settings(stdSettings("zio-blocks-scaladoc-check-scala3", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .dependsOn(scaladocCheckedScala3Modules.map(p => p: ClasspathDep[ProjectReference]): _*)
  .settings(scaladocCheckSettings(scaladocCheckedScala3Modules))

// Compiles the Scaladoc examples of the modules that need JDK 21 or newer, listed in
// `scaladocCheckedJdk21Modules`, the way `scaladoc-check` does for the others (same settings, same
// package rule). The `telemetry` jar is class file 65 and its `log.*` macros run inside the
// compiler, so even compiling code that uses it needs JDK 21+; `scaladoc-check` also runs on JDK 17,
// so these modules cannot join it. Run it only on JDK 21+: `testJVMScala2Command` and
// `testJVMScala3Command` add it through `whenJdkAtLeast(25, ...)`, as for telemetry's own tests.
// The extractor's unit tests run in `scaladoc-check`. Not published.
lazy val scaladocCheckedJdk21Modules: Seq[Project] =
  Seq(
    telemetry.jvm,
    otel
  )

lazy val `scaladoc-check-jdk21` = project
  .in(file("scaladoc-check-jdk21"))
  .settings(stdSettings("zio-blocks-scaladoc-check-jdk21"))
  .dependsOn(scaladocCheckedJdk21Modules.map(p => p: ClasspathDep[ProjectReference]): _*)
  .settings(scaladocCheckSettings(scaladocCheckedJdk21Modules))

// Settings shared by the example checkers. `modules` are the projects whose Scaladoc examples the
// checker compiles; the checker must also `dependsOn` them.
def scaladocCheckSettings(modules: Seq[Project]): Seq[Def.Setting[_]] = Seq(
  publish / skip             := true,
  mimaPreviousArtifacts      := Set(),
  coverageMinimumStmtTotal   := 0,
  coverageMinimumBranchTotal := 0,
  // Examples are user code the checker only has to compile. Two categories are inherent to Scaladoc
  // snippets: a bare expression shown for illustration (E129) and imports/parameters the extractor
  // cannot prove unused (E198). Silence those in the generated wrapper files only, so -Werror still
  // fails the build for a genuinely broken example.
  Compile / scalacOptions ++= Seq(
    "-Wconf:id=E129&src=.*scaladoc-snippets.*:s",
    "-Wconf:id=E198&src=.*scaladoc-snippets.*:s"
  ),
  // Examples are also compiled the way a user compiles them. A Scala 3 user of the main line
  // (3.9.x, `zio-blocks-*`) does not enable experimental mode, so drop -experimental and
  // -language:experimental.* below the next line: if a main-line module is ever built with
  // them again, scalac marks every top-level definition in it @experimental and these examples
  // fail with "... is marked @experimental". The next line (3.10+, `zio-blocks-next-*`) is
  // built with -experimental, so its users need the flag too: keep it.
  Compile / scalacOptions := {
    val options = (Compile / scalacOptions).value
    if (scalaVersion.value.startsWith("3.") && !BuildHelper.isScala3NextLine(scalaVersion.value))
      options.flatMap {
        case "-experimental"                               => None
        case language if language.startsWith("-language:") =>
          // `-language:a,experimental.b` keeps `a` and drops `experimental.b`
          val features = language.stripPrefix("-language:").split(',').filterNot(_.startsWith("experimental."))
          if (features.isEmpty) None else Some(features.mkString("-language:", ",", ""))
        case option => Some(option)
      }
    else options
  },
  Compile / sourceGenerators += Def.task {
    val root       = (ThisBuild / baseDirectory).value
    val outDir     = (Compile / sourceManaged).value / "scaladoc-snippets"
    val scalaMajor = CrossVersion.partialVersion(scalaVersion.value).fold(3)(_._1.toInt)
    // Each module's own source list already holds exactly the shared, jvm and version-specific
    // (scala-2, scala-3, scala-3.5+ ...) files for the current Scala version.
    val sources = modules.map(m => m / Compile / unmanagedSources).join.value.flatten.collect {
      case file if file.getName.endsWith(".scala") =>
        (IO.relativize(root, file).getOrElse(file.getPath).replace('\\', '/'), IO.read(file))
    }
    IO.delete(outDir) // drop wrappers of snippets that were removed or moved
    ScaladocSnippets.generate(sources, scalaMajor).map { case (name, content) =>
      val file = outDir / name
      IO.write(file, content)
      file
    }
  }.taskValue
)

lazy val benchmarks = project
  .settings(stdSettings("zio-blocks-benchmarks", Seq("3.9.0")))
  .dependsOn(schema.jvm % "compile->compile;test->test")
  .dependsOn(chunk.jvm)
  .dependsOn(`http-model`.jvm)
  .dependsOn(`http-model-schema`.jvm)
  .dependsOn(`schema-avro`)
  .dependsOn(`schema-toon`.jvm)
  .enablePlugins(JmhPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "com.vitthalmirji"                      %% "toon4s-core"           % "0.9.5",
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % "2.45.0",
      "com.sksamuel.avro4s"                   %% "avro4s-core"           % "5.0.15",
      "dev.zio"                               %% "zio-json"              % "0.10.0",
      "dev.zio"                               %% "zio-schema-avro"       % "1.8.6",
      "dev.zio"                               %% "zio-schema-json"       % "1.8.6",
      "io.github.arainko"                     %% "chanterelle"           % "0.1.7", // the last version that depends on Scala 3.7.x
      "com.softwaremill.quicklens"            %% "quicklens"             % "1.9.15",
      "dev.optics"                            %% "monocle-core"          % "3.3.0",
      "dev.optics"                            %% "monocle-macro"         % "3.3.0",
      "dev.zio"                               %% "zio-test"              % "2.1.28",
      "dev.zio"                               %% "zio-test-sbt"          % "2.1.28" % Test
    ),
    assembly / assemblyJarName       := "benchmarks.jar",
    assembly / assemblyMergeStrategy := {
      case x if x.endsWith("module-info.class") => MergeStrategy.discard
      case path                                 => MergeStrategy.defaultMergeStrategy(path)
    },
    assembly / fullClasspath   := (Jmh / fullClasspath).value,
    assembly / mainClass       := Some("org.openjdk.jmh.Main"),
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageEnabled            := coverageEnabled.value && scalaBinaryVersion.value != "2.13",
    coverageMinimumStmtTotal   := 30,
    coverageMinimumBranchTotal := 42
  )

lazy val `sql-benchmarks` = project
  .in(file("sql-benchmarks"))
  .settings(stdSettings("zio-blocks-sql-benchmarks", Seq("3.9.0")))
  .dependsOn(sql.jvm % "compile->compile;test->test")
  .enablePlugins(JmhPlugin)
  .settings(
    libraryDependencies ++= Seq(
      // In-memory SQLite table for the decode fixture; sql.jvm only has it as a
      // Test dep, so the benchmark (main sources) declares it directly.
      "org.xerial" % "sqlite-jdbc" % "3.55.0.0",
      // Real-world cross-library comparison: same Postgres server, same data —
      // zio-blocks via JDBC vs kyo-sql's native wire-protocol driver, plus a
      // hand-rolled raw-JDBC floor.
      "org.postgresql" % "postgresql"       % "42.7.15",
      "io.getkyo"     %% "kyo-sql"          % "1.0.0-RC7",
      "io.getkyo"     %% "kyo-sql-postgres" % "1.0.0-RC7"
    ),
    assembly / assemblyJarName       := "sql-benchmarks.jar",
    assembly / assemblyMergeStrategy := {
      case x if x.endsWith("module-info.class") => MergeStrategy.discard
      case path                                 => MergeStrategy.defaultMergeStrategy(path)
    },
    assembly / fullClasspath   := (Jmh / fullClasspath).value,
    assembly / mainClass       := Some("org.openjdk.jmh.Main"),
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageEnabled            := coverageEnabled.value && scalaBinaryVersion.value != "2.13",
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val ringbufferBenchmarks = project
  .in(file("ringbuffer-benchmarks"))
  .settings(stdSettings("zio-blocks-ringbuffer-benchmarks", Seq(BuildHelper.Scala3)))
  .dependsOn(ringbuffer.jvm)
  .enablePlugins(JmhPlugin)
  .settings(
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageMinimumStmtTotal   := 99,
    coverageMinimumBranchTotal := 99,
    libraryDependencies ++= Seq(
      "org.jctools" % "jctools-core" % "4.0.7"
    )
  )

lazy val `streams-benchmark` = project
  .in(file("streams-benchmark"))
  .settings(stdSettings("zio-blocks-streams-benchmark", Seq("3.9.0")))
  .dependsOn(streams.jvm)
  .enablePlugins(JmhPlugin)
  .settings(
    // Requires JDK 21+ for Thread.ofVirtual() (Project Loom)
    scalacOptions ~= { opts =>
      opts.zipWithIndex.flatMap { case (o, i) => if (o == "-release") None else Some((o, i)) }
        .map(_._1)
    },
    scalacOptions ++= {
      val jdkVersion = System.getProperty("java.specification.version", "17").toInt
      if (jdkVersion >= 21) Seq("-release", "21") else Seq("-release", jdkVersion.toString)
    },
    scalacOptions ++= Seq(
      "-Wconf:msg=being leaked from scope:s",
      "-Wconf:msg=unused.*import:s"
    ),
    javacOptions ++= {
      val jdkVersion = System.getProperty("java.specification.version", "17").toInt
      if (jdkVersion >= 21) Seq("--release", "21") else Seq("--release", jdkVersion.toString)
    },
    libraryDependencies ++= Seq(
      // fs2 — pull-based functional streams (Cats Effect)
      "co.fs2"        %% "fs2-core"    % "3.16.0",
      "org.typelevel" %% "cats-effect" % "3.7.2",
      // Apache Pekko Streams (Apache-2.0 fork of Akka Streams)
      "org.apache.pekko" %% "pekko-stream" % "2.1.0",
      // Kyo — algebraic effect streams (Scala 3 only)
      "io.getkyo" %% "kyo-prelude" % "1.0.0-RC7",
      "io.getkyo" %% "kyo-core"    % "1.0.0-RC7",
      // Ox — direct-style streaming (SoftwareMill, Scala 3 only)
      "com.softwaremill.ox" %% "core" % "1.1.3"
    ),
    assembly / assemblyJarName       := "streams-benchmark.jar",
    assembly / assemblyMergeStrategy := {
      case x if x.endsWith("module-info.class") => MergeStrategy.discard
      case x if x.contains("reference.conf")    => MergeStrategy.concat
      case path                                 => MergeStrategy.defaultMergeStrategy(path)
    },
    assembly / fullClasspath   := (Jmh / fullClasspath).value,
    assembly / mainClass       := Some("org.openjdk.jmh.Main"),
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val `http-model-schema-benchmarks` = project
  .in(file("http-model-schema-benchmarks"))
  .settings(stdSettings("zio-blocks-http-model-schema-benchmarks", Seq("3.9.0")))
  .dependsOn(`http-model-schema`.jvm)
  .enablePlugins(JmhPlugin)
  .settings(
    assembly / assemblyJarName       := "http-model-schema-benchmarks.jar",
    assembly / assemblyMergeStrategy := {
      case x if x.endsWith("module-info.class") => MergeStrategy.discard
      case path                                 => MergeStrategy.defaultMergeStrategy(path)
    },
    assembly / fullClasspath   := (Jmh / fullClasspath).value,
    assembly / mainClass       := Some("org.openjdk.jmh.Main"),
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0
  )

lazy val docs = project
  .in(file("zio-blocks-docs"))
  .settings(
    moduleName := "zio-blocks-docs",
    scalacOptions -= "-Yno-imports",
    scalacOptions -= "-Xfatal-warnings",
    projectName  := (ThisBuild / name).value,
    readmeBanner := {
      val logoBase = "https://raw.githubusercontent.com/zio/zio-blocks/main/assets/logo"
      // <picture> lets GitHub swap the lockup per theme: the wordmark is near-black ink, which
      // would be invisible on GitHub's dark canvas without the on-dark variant.
      s"""|
          |<picture>
          |  <source media="(prefers-color-scheme: dark)" srcset="$logoBase/zio-blocks-logo-on-dark.svg">
          |  <img alt="ZIO Blocks" src="$logoBase/zio-blocks-logo.svg" width="520">
          |</picture>
          |""".stripMargin
    },
    mainModuleName := (schema.jvm / moduleName).value,
    projectStage   := ProjectStage.Development,
    // The API reference served at /api on the website: one unified Scaladoc for every published
    // module (the JVM side of cross-built ones, since JVM and JS share the public API). A new
    // published module must be added here too.
    ScalaUnidoc / unidoc / unidocProjectFilter := inProjects(
      chunk.jvm,
      bytes.jvm,
      maybe.jvm,
      combinators.jvm,
      typeid.jvm,
      context.jvm,
      scope.jvm,
      ringbuffer.jvm,
      streams.jvm,
      async.jvm,
      mux.jvm,
      schema.jvm,
      `schema-avro`,
      `schema-bson`,
      `schema-csv`.jvm,
      `schema-messagepack`.jvm,
      `schema-thrift`,
      `schema-toon`.jvm,
      `schema-xml`.jvm,
      `schema-yaml`.jvm,
      dataMigration.jvm,
      projection.jvm,
      mediatype.jvm,
      `http-model`.jvm,
      `http-model-schema`.jvm,
      endpoint.jvm,
      openapi.jvm,
      jwt.jvm,
      markdown.jvm,
      html.jvm,
      datastar.jvm,
      htmx.jvm,
      smithy,
      codegen,
      sql.jvm,
      `sql-zio`,
      telemetry.jvm,
      otel,
      config.jvm,
      `config-yaml`.jvm,
      `config-json`.jvm,
      `config-hocon`.jvm
    ),
    ScalaUnidoc / unidoc / scalacOptions ++= {
      val root     = (ThisBuild / baseDirectory).value
      val revision = git.gitHeadCommit.value.getOrElse("main")
      Seq(
        "-project",
        "ZIO Blocks",
        "-project-version",
        version.value,
        "-project-logo",
        (root / "assets" / "logo" / "zio-blocks-mark.svg").getAbsolutePath,
        "-sourceroot",
        root.getAbsolutePath,
        s"-source-links:github://zio/zio-blocks/$revision",
        "-social-links:github::https://github.com/zio/zio-blocks",
        // Load the side menu from one JS file: inlined, it repeats the whole package tree on every
        // page and the site grows to about 1.5 GB.
        "-dynamic-side-menu"
      )
    },
    // sbt-api-mappings (via zio-sbt-website) maps every module to its javadoc.io page, so links
    // between documented types would leave the site for javadoc.io, which has no page for a
    // snapshot. Every module is documented here, so drop its mappings; other libraries keep theirs.
    ScalaUnidoc / unidoc / apiMappings ~= (_.filterNot { case (_, url) =>
      url.toString.startsWith("https://javadoc.io/page/dev.zio/zio-blocks")
    }),
    // Copies the unified Scaladoc into website/static/api, so `yarn build` publishes it at /api.
    generateApiDocs := {
      val apiDir = websiteDir.value.toFile / "static" / "api"
      val docDir = (ScalaUnidoc / doc).value
      IO.delete(apiDir)
      IO.copyDirectory(docDir, apiDir)
      // Scaladoc 3.9.0 bugs in scripts/ux.js break navigation; patch them in place.
      // Each patch fails the task once its target text is gone, so a Scaladoc upgrade that fixes
      // (or rewrites) the script gets the patch reviewed instead of silently skipped.
      val uxJsPatches = Seq(
        // The dynamic side menu interpolates `baseUrl`, an array of path segments, straight into its
        // links, so JavaScript joins it with commas: under /api every menu link becomes
        // ",api/zio.html", which resolves against the current page and 404s. (At a site root the
        // array is [""] and the bug is invisible.) Join it with "/".
        "return `${baseUrl}/${loc.join(\"/\")}.html`;" ->
          "return `${baseUrl.join(\"/\")}/${loc.join(\"/\")}.html`;",
        // Same-origin link clicks are loaded in place with jQuery's `$.get`, but Scaladoc no longer
        // ships jQuery: the click handler calls preventDefault and then throws "$ is not defined",
        // so no link on any page navigates. Use fetch, and fall back to a normal page load if the
        // request fails (the never-settling promise keeps the in-place load from running then).
        "$.get(href, function (data) {" ->
          ("fetch(href).then((r) => (r.ok ? r.text() : Promise.reject(r)))" +
            ".catch(() => { window.location.href = href; return new Promise(() => {}); })" +
            ".then(function (data) {"),
        // Back and Forward restore the page content but not the dynamic side menu, which keeps
        // highlighting the page you left. Update it the way a link click does.
        "  loadPageState(document, e.state);\n" ->
          ("  const oldLoc = getRawLoc();\n" +
            "  loadPageState(document, e.state);\n" +
            "  if (dynamicSideMenu && updateMenu) updateMenu(oldLoc, getRawLoc());\n"),
        // A URL naming a section (#attributes) rather than a member expands it with the member's toggle button,
        // which a section does not have, so the page setup throws there and skips the rest (code highlighting
        // included). Toggle the button only when there is one.
        "btn.classList.toggle(\"expand\");\n        btn.classList.toggle(\"expanded\");" ->
          "btn?.classList.toggle(\"expand\");\n        btn?.classList.toggle(\"expanded\");"
      )
      val uxJs        = apiDir / "scripts" / "ux.js"
      val patchedUxJs = uxJsPatches.foldLeft(IO.read(uxJs)) { case (src, (broken, fixed)) =>
        if (!src.contains(broken))
          sys.error(s"$uxJs no longer contains `$broken`: check whether Scaladoc fixed it and drop this patch")
        src.replace(broken, fixed)
      }
      IO.write(uxJs, patchedUxJs)
      Keys.streams.value.log.info(s"Copied the API docs from $docDir to $apiDir")
      apiDir
    },
    publish / skip := true,
    libraryDependencies ++= Seq(
      "dev.zio"   %% "zio-prelude"    % "1.0.0-RC49",
      "dev.zio"   %% "zio-sbt-source" % "0.8.17",
      "org.xerial" % "sqlite-jdbc"    % "3.53.2.0",
      // Lets the PostgreSQL connection-pool guide compile its HikariCP snippets; nothing connects.
      "com.zaxxer" % "HikariCP" % "7.1.0"
    ),
    // Iron (Scala 3.9+ only) for the Iron refined-types guide. Its ZIO Blocks module depends on a published
    // `zio-blocks-schema`, which is excluded so the guide compiles against this build's `schema` sources.
    libraryDependencies ++= {
      if (scalaBinaryVersion.value == "3")
        Seq(("io.github.iltotore" %% "iron-zio-blocks-schema" % "3.4.1").exclude("dev.zio", "zio-blocks-schema_3"))
      else Seq.empty
    },
    // Override @PROJECT_BADGES@ to exclude the javadoc badge and to anchor the Maven Central /
    // Sonatype Snapshot badges on the "zio-blocks-config" artifact instead of "zio-blocks-schema".
    // A malformed "0.017" version was once published for zio-blocks-schema_3 (and several other
    // modules); Maven Central is immutable, and Maven's version comparator ranks "0.017" (=[0,17])
    // above every real "0.0.x" release (=[0,0,x]), so any badge keyed off zio-blocks-schema_3 would
    // show "v0.017" forever. zio-blocks-config_3 was added after that bad publish and was never
    // poisoned, so it accurately reflects the project's real version (all modules in this monorepo
    // are released together under one version). Do not repoint these badges back at zio-blocks-schema_3.
    mdocVariables ++= Map(
      "PROJECT_BADGES" -> (
        "[![Development](https://img.shields.io/badge/Project%20Stage-Development-green.svg)](https://github.com/zio/zio/wiki/Project-Stages) " +
          "![CI Badge](https://github.com/zio/zio-blocks/workflows/CI/badge.svg) " +
          "[![Maven Central](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Frepo1.maven.org%2Fmaven2%2Fdev%2Fzio%2Fzio-blocks-config_3%2Fmaven-metadata.xml&label=Maven%20Central)](https://central.sonatype.com/artifact/dev.zio/zio-blocks-config_3) " +
          "[![Sonatype Snapshot](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Fcentral.sonatype.com%2Frepository%2Fmaven-snapshots%2Fdev%2Fzio%2Fzio-blocks-config_3%2Fmaven-metadata.xml&label=Sonatype%20Snapshot)](https://central.sonatype.com/repository/maven-snapshots/dev/zio/zio-blocks-config_3/) " +
          "[![ZIO Blocks](https://img.shields.io/github/stars/zio/zio-blocks?style=social)](https://github.com/zio/zio-blocks)"
      )
    ),
    websiteDir     := (ThisBuild / baseDirectory).value.toPath.resolve("website"),
    mdocOut        := (ThisBuild / baseDirectory).value / "website" / "docs",
    generateReadme := {
      val rootDir     = (ThisBuild / baseDirectory).value
      val docsIndex   = rootDir / "docs" / "index.md"
      val mdocIndex   = mdocOut.value / "index.md"
      val readmeFile  = rootDir / "README.md"
      val versionText = version.value
      val log         = sLog.value
      // Keep in sync with the PROJECT_BADGES mdocVariable above.
      val badges =
        "[![Development](https://img.shields.io/badge/Project%20Stage-Development-green.svg)](https://github.com/zio/zio/wiki/Project-Stages) " +
          "![CI Badge](https://github.com/zio/zio-blocks/workflows/CI/badge.svg) " +
          "[![Maven Central](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Frepo1.maven.org%2Fmaven2%2Fdev%2Fzio%2Fzio-blocks-config_3%2Fmaven-metadata.xml&label=Maven%20Central)](https://central.sonatype.com/artifact/dev.zio/zio-blocks-config_3) " +
          "[![Sonatype Snapshot](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Fcentral.sonatype.com%2Frepository%2Fmaven-snapshots%2Fdev%2Fzio%2Fzio-blocks-config_3%2Fmaven-metadata.xml&label=Sonatype%20Snapshot)](https://central.sonatype.com/repository/maven-snapshots/dev/zio/zio-blocks-config_3/) " +
          "[![ZIO Blocks](https://img.shields.io/github/stars/zio/zio-blocks?style=social)](https://github.com/zio/zio-blocks)"

      // The plugin renders the README from the mdoc output, so use it whenever it is up to date;
      // that keeps evaluated `scala mdoc` output in the README. Otherwise fall back to the source
      // page, substituting the mdoc variables and dropping the mdoc fence modifiers by hand so the
      // README can be regenerated without running mdoc.
      // The README also carries the landing page's text (the "What Is" lead, the principles, the four
      // walkthroughs and the compatibility table), which lives in docs/dev/landing.md, not docs/index.md.
      // Same as the landing generator (website/scripts/build-catalog.mjs), the two are joined into one page.
      val landingSource = rootDir / "docs" / "dev" / "landing.md"
      val landingMdoc   = mdocOut.value / "dev" / "landing.md"
      // Puts the landing sections back where the README has always had them: "What Is" and the principles
      // before "Getting Started", the walkthroughs and the compatibility table before "Guides".
      // The landing source links with `../guides/...` (it sits in docs/dev/); the README sits at the repo root and
      // expects the `./guides/...` form of docs/ links, which prefixUrlsWith then re-anchors under docs/.
      def mergeLanding(index: String, landingSource: String): String = {
        val landing                                = landingSource.replace("](../", "](./")
        def cut(text: String, marker: String): Int = {
          val at = text.indexOf(marker)
          if (at < 0) sys.error(s"README source has no `$marker` section")
          at + 1
        }
        val lead             = landing.substring(0, cut(landing, "\n## Schema\n"))
        val walkthroughs     = landing.substring(cut(landing, "\n## Schema\n"))
        val guidesAt         = cut(index, "\n## Guides\n")
        val gettingStartedAt = cut(index, "\n## Getting Started\n")
        val head             = index.substring(0, gettingStartedAt)
        val middle           = index.substring(gettingStartedAt, guidesAt)
        val guides           = index.substring(guidesAt)
        head + lead + middle + walkthroughs + guides
      }
      val (sourceFile, rawBody) =
        if (
          mdocIndex.exists && mdocIndex.lastModified >= docsIndex.lastModified &&
          landingMdoc.exists && landingMdoc.lastModified >= landingSource.lastModified
        )
          (mdocIndex, mergeLanding(IO.read(mdocIndex), IO.read(landingMdoc)))
        else {
          val substituted = mergeLanding(IO.read(docsIndex), IO.read(landingSource))
            .replace("@PROJECT_BADGES@", badges)
            .replace("@VERSION@", versionText)
            .replaceAll("(?m)^```scala[ \\t]+mdoc\\S*[ \\t]*$", "```scala")
          (docsIndex, substituted)
        }

      def removeYamlHeader(markdown: String): String =
        markdown.linesIterator.toList match {
          case "---" :: rest => rest.dropWhile(_ != "---").drop(1).mkString("\n")
          case _             => markdown
        }

      // Links in docs/index.md are relative to docs/; the README sits one level up, so every
      // relative link to a file has to be re-anchored. Mirrors WebsitePlugin.prefixUrlsWith.
      val relativeFileUrl                                      = """\(((?!http)\S*\.(png|jpg|mdx?|scala|java)\b)\)""".r
      def prefixUrlsWith(text: String, prefix: String): String =
        relativeFileUrl.replaceAllIn(
          text,
          m => java.util.regex.Matcher.quoteReplacement("(" + prefix + m.group(1) + ")")
        )

      def section(title: String, content: String): String = {
        val trimmed = content.trim
        if (trimmed.isEmpty) "" else "\n## " + title + "\n\n" + trimmed + "\n"
      }

      val introduction = prefixUrlsWith(removeYamlHeader(rawBody).trim, "docs/").trim

      val header =
        """[//]: # (This file was autogenerated using `zio-sbt-website` plugin via `sbt generateReadme` command.)
          |[//]: # (So please do not edit it manually. Instead, change "docs/index.md" file or sbt setting keys)
          |[//]: # (e.g. "readmeDocumentation" and "readmeSupport".)
          |""".stripMargin

      // Section order matches WebsiteUtils.generateReadme; empty settings render nothing.
      //
      // One deliberate departure from the plugin: no "# ${projectName}" heading. The banner is the
      // logo lockup, which already carries the wordmark, so the heading would render the project
      // name twice in a row. The image's alt text supplies the accessible name in its place. The plugin's
      // stock `generateReadme` would put the heading back, which is why this overrides it.
      val rendered =
        header +
          readmeBanner.value +
          "\n" + introduction + "\n" +
          section("Documentation", readmeDocumentation.value) +
          section("Contributing", readmeContribution.value) +
          section("Code of Conduct", readmeCodeOfConduct.value) +
          section("Support", readmeSupport.value) +
          section("Maintainers", readmeMaintainers.value) +
          section("Credits", readmeCredits.value) +
          section("Acknowledgement", readmeAcknowledgement.value) +
          section("License", readmeLicense.value)

      IO.write(readmeFile, rendered)
      log.info(s"Wrote ${readmeFile.getAbsolutePath} from ${sourceFile.getAbsolutePath}")
    }
  )
  .dependsOn(
    schema.jvm,
    markdown.jvm,
    context.jvm,
    scope.jvm,
    ringbuffer.jvm,
    streams.jvm,
    `schema-toon`.jvm,
    `schema-avro`,
    `schema-messagepack`.jvm,
    `schema-thrift`,
    `schema-bson`,
    `schema-xml`.jvm,
    `schema-csv`.jvm,
    `schema-yaml`.jvm,
    mediatype.jvm,
    endpoint.jvm,
    `http-model`.jvm,
    `http-model-schema`.jvm,
    openapi.jvm,
    codegen,
    html.jvm,
    datastar.jvm,
    smithy,
    htmx.jvm,
    mux.jvm,
    async.jvm,
    sql.jvm,
    `sql-zio`,
    dataMigration.jvm,
    telemetry.jvm,
    otel,
    config.jvm,
    `config-yaml`.jvm,
    `config-json`.jvm,
    `config-hocon`.jvm,
    projection.jvm,
    jwt.jvm
  )
  .enablePlugins(WebsitePlugin, ScalaUnidocPlugin)

lazy val html = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-html"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.html"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .dependsOn(chunk, schema)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
      case _ => Seq()
    }),
    coverageExcludedFiles := Seq(
      ".*TemplateInterpolators.*",
      ".*BuildInfo.*"
    ).mkString(";"),
    coverageMinimumStmtTotal   := 90,
    coverageMinimumBranchTotal := 90
  )

lazy val datastar = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-datastar", Seq(Scala3, Scala3Next)))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.datastar"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false))
  )
  .dependsOn(html, `http-model`, endpoint)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
      case _ => Seq()
    })
  )

lazy val async = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-async"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.async"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(
    mimaSettings(failOnProblem = false),
    // DCA direct-style implementation: every Scala 3.x JVM build uses it
    // (`scala-3-dca` holds the transform, `scala-3-dca-direct` the
    // AsyncDirect entry point that delegates to it).
    Compile / unmanagedSourceDirectories ++= {
      val sharedMain = baseDirectory.value.getParentFile / "shared" / "src" / "main"
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((3, _)) =>
          Seq(sharedMain / "scala-3-dca", sharedMain / "scala-3-dca-direct")
        case _ => Seq.empty
      }
    }
  )
  .jsSettings(
    jsSettings,
    // Target ES2017 so Scala.js can emit native async/await (`js.async`/
    // `js.await`), used by the native direct-style implementation.
    scalaJSLinkerConfig ~= { _.withESFeatures(_.withESVersion(org.scalajs.linker.interface.ESVersion.ES2017)) },
    // Native direct-style implementation: `js.async`/`js.await` for
    // direct-position awaits (faster than DCA on JS), with the shared DCA
    // transform as fallback for awaits under lambdas / by-name args / nested
    // methods (which `js.await` cannot cross). Needs `scala-3-dca` (the
    // transform + CpsMonad) but NOT `scala-3-dca-direct` (it ships its own
    // AsyncDirect).
    Compile / unmanagedSourceDirectories ++= {
      val sharedMain = baseDirectory.value.getParentFile / "shared" / "src" / "main"
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((3, _)) => Seq(sharedMain / "scala-3-dca")
        case _            => Seq.empty
      }
    }
  )
  .dependsOn(combinators)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    // dotty-cps-async powers the `Async.async { ... .await ... }` rewrite on
    // every Scala 3 cell, including the fallback path for shapes the Scala.js
    // native `js.async`/`js.await` primitives cannot express. Scala 2 uses a
    // hand-written `scala-reflect` macro (`internal.AsyncMacros`) and must not
    // pull DCA onto its classpath.
    libraryDependencies ++= {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((3, _)) => Seq("io.github.dotty-cps-async" %%% "dotty-cps-async" % "1.4.2")
        case _            => Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
      }
    },
    // JVM scoverage floor (JS coverage is disabled repo-wide in jsSettings).
    // The floor is set from the Scala 3 lane, which additionally compiles the
    // dotty-cps-async bridge (`internal/AsyncDirect`, `AsyncCpsMonad`,
    // `AsyncRuntimeAwait`), whose macro markers / error messages run at compile
    // time (not runtime-instrumentable) and whose HOF blocking fallback only
    // fires when DCA has no AsyncShift. The remaining residual is dead-via-guard
    // defensive branches and Completer CAS-retry races — see
    // async/COVERAGE_DOCS_AUDIT.md for the per-line classification.
    coverageMinimumStmtTotal   := 92,
    coverageMinimumBranchTotal := 89
  )

lazy val `async-benchmarks` = project
  .in(file("async-benchmarks"))
  .settings(stdSettings("zio-blocks-async-benchmarks", Seq("3.9.0")))
  .dependsOn(async.jvm)
  .enablePlugins(JmhPlugin)
  .settings(
    libraryDependencies ++= Seq(
      // Cats Effect IO — boxed effect tree
      "org.typelevel" %% "cats-effect" % "3.7.2",
      // Kyo — algebraic-effect runtime with raw-value `A < S` (Scala 3 only)
      "io.getkyo" %% "kyo-core" % "0.19.0"
    ),
    publish / skip             := true,
    mimaPreviousArtifacts      := Set(),
    coverageMinimumStmtTotal   := 0,
    coverageMinimumBranchTotal := 0,
    // The `Async.async { ... }` direct-style benchmarks expand (via
    // dotty-cps-async) into a `cps.async[Async] { ctx ?=> ... }` whose context
    // parameter DCA leaves unused once every `.await` is rewritten to a flatMap
    // chain. That unused-parameter warning is DCA-generated code we don't
    // control; the repo only auto-suppresses unused warnings under `/test/`
    // paths, so silence it narrowly for the affected benchmark sources here.
    scalacOptions += "-Wconf:id=E198&src=.*AsyncBlock.*:s"
  )

// JS-native benchmark gate. JMH is JVM-only, so this is a Scala.js main that
// runs hand-rolled throughput + Node heap-delta allocation measurements (see
// `AsyncJsBench`). It depends on `async.js`, so selecting the Scala version
// chooses the cell under test (`++3.9.0; async-benchmarks-js/run`). The
// `jsEnv` passes Node `--expose-gc`
// so the harness can force a GC between heap reads. No Kyo / Cats Effect deps:
// JMH-grade cross-runtime throughput comparison is JVM-only (see
// `async-benchmarks`); this gate is about the JS hot-path allocation profile.
lazy val `async-benchmarks-js` = project
  .in(file("async-benchmarks-js"))
  .enablePlugins(org.scalajs.sbtplugin.ScalaJSPlugin)
  .settings(stdSettings("zio-blocks-async-benchmarks-js", Seq(BuildHelper.Scala3, BuildHelper.Scala3Next)))
  .settings(jsSettings)
  .dependsOn(async.js)
  .settings(
    publish / skip                  := true,
    mimaPreviousArtifacts           := Set(),
    coverageMinimumStmtTotal        := 0,
    coverageMinimumBranchTotal      := 0,
    scalaJSUseMainModuleInitializer := true,
    // Benchmark in production mode (Closure full optimization) so the measured
    // allocation/throughput reflects what ships, not the dev `fastLinkJS` output.
    scalaJSStage := FullOptStage,
    // ES2017 so the native `js.async`/`js.await` in `async.js` links.
    scalaJSLinkerConfig ~= {
      _.withESFeatures(_.withESVersion(org.scalajs.linker.interface.ESVersion.ES2017))
    },
    // Force a full GC between heap reads in the allocation measurement.
    jsEnv := new org.scalajs.jsenv.nodejs.NodeJSEnv(
      org.scalajs.jsenv.nodejs.NodeJSEnv.Config().withArgs(List("--expose-gc"))
    ),
    // DCA expands `Async.async { ... }` into a `cps.async[Async] { ctx ?=> ... }`
    // whose context parameter goes unused once every `.await` is rewritten; that
    // E198 warning is DCA-generated code we don't control (same as in
    // `async-benchmarks`).
    scalacOptions += "-Wconf:id=E198&src=.*AsyncJsBench.*:s"
  )

lazy val htmx = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .settings(stdSettings("zio-blocks-http-htmx", Seq(Scala3, Scala3Next)))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.http.htmx"))
  .enablePlugins(BuildInfoPlugin)
  .jvmSettings(mimaSettings(failOnProblem = false))
  .jsSettings(jsSettings)
  .jsSettings(
    Compile / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false)),
    Test / scalaJSLinkerConfig ~= (_.withOptimizer(false).withParallel(false))
  )
  .dependsOn(html, schema, `http-model`)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ) ++ (CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) =>
        Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
      case _ => Seq()
    }),
    coverageMinimumStmtTotal   := 85,
    coverageMinimumBranchTotal := 75
  )

lazy val jwt = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .dependsOn(chunk)
  .settings(stdSettings("zio-blocks-jwt"))
  .settings(crossProjectSettings)
  .settings(buildInfoSettings("zio.blocks.jwt"))
  .enablePlugins(BuildInfoPlugin)
  // JWT is new/unreleased: no prior artifacts exist, so MiMA previousArtifacts is legitimately empty.
  .jvmSettings(mimaPreviousArtifacts := Set())
  .jsSettings(jsSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %%% "zio-test"     % "2.1.28" % Test,
      "dev.zio" %%% "zio-test-sbt" % "2.1.28" % Test
    ),
    // Measured via `sbt jwtCoverage` (clean): 74.39% stmt / 71.72% branch.
    coverageMinimumStmtTotal   := 72,
    coverageMinimumBranchTotal := 70
  )

// Scoped JWT coverage gate: reliable for crossProject where global scoverage flush is unreliable.
// Additive: preserves global coverage (root/test coverageReport) unchanged.
// Usage: sbt jwtCoverage  (runs only jwtJVM with coverage and fails on thresholds above)
addCommandAlias("jwtCoverage", "; jwtJVM/clean; coverage; jwtJVM/test; jwtJVM/coverageReport")
