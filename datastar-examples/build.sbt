name         := "datastar-examples"
version      := "0.1.0"
scalaVersion := "3.9.0"

publish / skip := true
run / fork     := true

scalacOptions ++= Seq("-deprecation", "-encoding", "UTF-8", "-feature", "-unchecked")
scalacOptions ++= (if (scalaVersion.value.startsWith("3.")) Seq("-Werror", "-Wconf:msg=trait App in package scala is deprecated:s") else Nil) // examples stay on `extends App` (embedded verbatim in docs); only that deprecation is silenced

// The zio-blocks-next-* artifacts (Scala 3.10+) are compiled with `-experimental`, which consumers must opt into.
scalacOptions ++= {
  CrossVersion.partialVersion(scalaVersion.value) match {
    case Some((3, minor)) if minor >= 10 => Seq("-experimental")
    case _                              => Seq.empty
  }
}

val zioBlocksVersion = "0.0.58"

// For Scala 3.10+, artifacts are published as `zio-blocks-next-*`; older Scala versions use `zio-blocks-*`.
def zioBlocks(module: String) = Def.setting {
  val prefix = CrossVersion.partialVersion(scalaVersion.value) match {
    case Some((3, minor)) if minor >= 10 => "zio-blocks-next"
    case _                              => "zio-blocks"
  }
  "dev.zio" %% s"$prefix-$module" % zioBlocksVersion
}

libraryDependencies ++= Seq(
  zioBlocks("datastar").value,
  zioBlocks("http-model").value,
  zioBlocks("html").value,
  zioBlocks("schema").value
)
