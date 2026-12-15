name         := "sql-examples"
version      := "0.1.0"
scalaVersion := "3.9.0"

publish / skip := true
run / fork     := true

scalacOptions ++= Seq("-deprecation", "-encoding", "UTF-8", "-feature", "-unchecked")
scalacOptions ++= (if (scalaVersion.value.startsWith("3."))
                     Seq("-Werror", "-Wconf:msg=trait App in package scala is deprecated:s")
                   else
                     Nil) // examples stay on `extends App` (embedded verbatim in docs); only that deprecation is silenced

// Scala 3.8+ artifacts are published with `@experimental` APIs, which consumers must opt into.
scalacOptions ++= {
  CrossVersion.partialVersion(scalaVersion.value) match {
    case Some((3, minor)) if minor >= 8 => Seq("-experimental")
    case _                              => Seq.empty
  }
}

val zioBlocksVersion = sys.props.getOrElse("zio.blocks.version", "0.0.58")

// `publishLocal` publishes the current 3.9 snapshot as `zio-blocks-*`; the released
// For Scala 3.10+, artifacts are published as `zio-blocks-next-*`.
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

// The zio-blocks streams jar is class file 65 (Java 21). Its main sources compile on JDK 17, but the
// tests load those classes at run time, so on JDK 17 the test sources are skipped with a warning.
val javaMajor = System.getProperty("java.specification.version").split('.').last.toInt

def skipBelowJdk21(sources: Seq[File], log: Logger): Seq[File] =
  if (javaMajor >= 21) sources
  else {
    log.warn(s"sql-examples tests need JDK 21 or newer (running on JDK $javaMajor); skipping test compilation")
    Nil
  }

Test / unmanagedSources := skipBelowJdk21((Test / unmanagedSources).value, streams.value.log)

libraryDependencies ++= Seq(
  zioBlocks("sql").value,
  zioBlocks("streams").value,
  zioBlocks("sql-zio").value,
  zioBlocks("data-migration").value,
  "org.xerial"     % "sqlite-jdbc"  % "3.55.0.0",
  "org.postgresql" % "postgresql"   % "42.7.14",
  "com.zaxxer"     % "HikariCP"     % "7.1.0",
  "dev.zio"       %% "zio-test"     % "2.1.28" % Test,
  "dev.zio"       %% "zio-test-sbt" % "2.1.28" % Test
)
