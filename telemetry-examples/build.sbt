name         := "telemetry-examples"
version      := "0.1.0"
scalaVersion := "3.9.0"

publish / skip := true
run / fork     := true

scalacOptions ++= Seq("-deprecation", "-encoding", "UTF-8", "-feature", "-unchecked")
scalacOptions ++= (if (scalaVersion.value.startsWith("3."))
                     Seq("-Werror", "-Wconf:msg=trait App in package scala is deprecated:s")
                   else
                     Nil) // examples stay on `extends App` (embedded verbatim in docs); only that deprecation is silenced

// Scala 3.10+ artifacts are published with `@experimental` APIs, which consumers must opt into.
scalacOptions ++= {
  CrossVersion.partialVersion(scalaVersion.value) match {
    case Some((3, minor)) if minor >= 10 => Seq("-experimental")
    case _                               => Seq.empty
  }
}

val zioBlocksVersion = sys.props.getOrElse("zio.blocks.version", "0.0.58")

// `publishLocal` publishes the current 3.9 snapshot as `zio-blocks-*`. Released
// artifacts on Scala 3.10+ are published as `zio-blocks-next-*`.
val localSnapshot = sys.props.contains("zio.blocks.version")

def zioBlocks(module: String) = Def.setting {
  val prefix =
    if (localSnapshot) "zio-blocks"
    else
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((3, minor)) if minor >= 10 => "zio-blocks-next"
        case _                               => "zio-blocks"
      }
  "dev.zio" %% s"$prefix-$module" % zioBlocksVersion
}

libraryDependencies ++= Seq(
  zioBlocks("telemetry").value,
  zioBlocks("telemetry-otel").value,
  zioBlocks("http-model").value,
  zioBlocks("async").value,
  "dev.zio" %% "zio-test"     % "2.1.28" % Test,
  "dev.zio" %% "zio-test-sbt" % "2.1.28" % Test
)

// The telemetry module is compiled for Java 21, and its `log.*` macros run inside the compiler, so
// even compiling these examples needs JDK 21 or newer. CI also compiles every example build on
// JDK 17; there the sources are skipped with a warning instead of failing the build.
val javaMajor = System.getProperty("java.specification.version").split('.').last.toInt

def skipBelowJdk21(sources: Seq[File], log: Logger): Seq[File] =
  if (javaMajor >= 21) sources
  else {
    log.warn(s"telemetry-examples needs JDK 21 or newer (running on JDK $javaMajor); skipping compilation")
    Nil
  }

// The `log.*` macros of the 0.0.56 telemetry jar expand to a call into `private[telemetry] GlobalLogState`, which
// Scala 2.13 rejects at the call site, so the examples that log through `log.*` are skipped on Scala 2.13.
val usesLogMacros = """\blog\.(trace|debug|info|warn|error|fatal)\(""".r

def skipOnScala2(sources: Seq[File], scalaV: String): Seq[File] =
  CrossVersion.partialVersion(scalaV) match {
    case Some((2, _)) => sources.filterNot(f => usesLogMacros.findFirstIn(IO.read(f)).isDefined)
    case _            => sources
  }

Compile / unmanagedSources := skipOnScala2(
  skipBelowJdk21((Compile / unmanagedSources).value, streams.value.log),
  scalaVersion.value
)
Test / unmanagedSources := skipOnScala2(
  skipBelowJdk21((Test / unmanagedSources).value, streams.value.log),
  scalaVersion.value
).filterNot(f =>
  CrossVersion.partialVersion(scalaVersion.value).exists(_._1 == 2) && f.getName == "GlobalTelemetrySpec.scala"
)
