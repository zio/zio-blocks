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

import zio.test._

object AffectedProjectsSpec extends ZIOSpecDefault {

  private def project(
    id: String,
    baseDir: String,
    dependencies: Seq[String] = Nil,
    sourceDirs: Seq[String] = Nil
  ): AffectedProjects.ProjectInfo = {
    val moduleDir = baseDir.takeWhile(_ != '/')
    val dirs      = if (sourceDirs.nonEmpty) sourceDirs else Seq(s"$baseDir/src/main/scala", s"$baseDir/src/test/scala")
    AffectedProjects.ProjectInfo(id, baseDir, dirs, dependencies, moduleDir)
  }

  private val projects = Seq(
    project("root", "", sourceDirs = Nil),
    project("chunkJVM", "chunk/jvm"),
    project("chunkJS", "chunk/js"),
    project(
      "schemaJVM",
      "schema/jvm",
      Seq("chunkJVM"),
      Seq(
        "schema/jvm/src/main/scala",
        "schema/jvm/src/test/scala",
        "schema/shared/src/main/scala",
        "schema/shared/src/test/scala"
      )
    ),
    project(
      "schemaJS",
      "schema/js",
      Seq("chunkJS"),
      Seq(
        "schema/js/src/main/scala",
        "schema/js/src/test/scala",
        "schema/shared/src/main/scala",
        "schema/shared/src/test/scala"
      )
    ),
    project("jwtJVM", "jwt/jvm", Seq("chunkJVM")),
    project("jwtJS", "jwt/js", Seq("chunkJS")),
    project("testDepJVM", "testdep/jvm", Seq("jwtJVM")),
    project("standalone", "standalone"),
    project("scaladoc-check", "scaladoc-check", Seq("schemaJVM", "jwtJVM")),
    project("docs", "zio-blocks-docs", Seq("schemaJVM", "jwtJVM"))
  )

  private def selected(paths: String*): AffectedProjects.Selection =
    AffectedProjects.select(paths, projects)

  private def selectedSeq(paths: Seq[String]): AffectedProjects.Selection =
    AffectedProjects.select(paths, projects)

  def spec: Spec[TestEnvironment, Any] = suite("AffectedProjects")(
    suite("select")(
      test("docs-only change affects no Scala project") {
        val result = selected("docs/guides/some-guide.md")
        assertTrue(!result.runAll, result.affectedProjects.isEmpty)
      },
      test("website-only change affects no Scala project") {
        val result = selected("website/src/pages/index.js")
        assertTrue(!result.runAll, result.affectedProjects.isEmpty)
      },
      test("standalone example change is non-code for root projects") {
        val result = selected("jwt-examples/src/main/scala/App.scala")
        assertTrue(!result.runAll, result.affectedProjects.isEmpty)
      },
      test("assets change is non-code for Scala projects") {
        val result = selected("assets/logo/zio-blocks-mark.svg")
        assertTrue(!result.runAll, result.affectedProjects.isEmpty)
      },
      test("build-global inputs force a full run") {
        val inputs = Seq(
          "build.sbt",
          "custom.sbt",
          "project/CiWorkflow.scala",
          ".github/workflows/ci.yml",
          ".github/scripts/ci-changes.sh",
          ".jvmopts"
        )
        assertTrue(inputs.forall(path => selected(path).runAll))
      },
      test("unknown paths force a full run") {
        assertTrue(selected("new-module/src/main/scala/Foo.scala").runAll)
      },
      test("empty change set forces a full run") {
        assertTrue(AffectedProjects.select(Nil, projects).runAll)
      },
      test("shared jwt source affects both platforms and reverse dependents only") {
        val result = selected("jwt/shared/src/main/scala/zio/blocks/jwt/Jwt.scala")
        assertTrue(
          !result.runAll,
          result.affectedProjects ==
            Set("jwtJVM", "jwtJS", "testDepJVM", "scaladoc-check", "docs")
        )
      },
      test("shared chunk source fans out to all reverse dependents but not standalone") {
        val result = selected("chunk/shared/src/main/scala/zio/blocks/chunk/Chunk.scala")
        assertTrue(
          !result.runAll,
          result.affectedProjects == Set(
            "chunkJVM",
            "chunkJS",
            "schemaJVM",
            "schemaJS",
            "jwtJVM",
            "jwtJS",
            "testDepJVM",
            "scaladoc-check",
            "docs"
          )
        )
      },
      test("JVM-only base path does not affect the JS sibling") {
        val result = selected("chunk/jvm/other.txt")
        assertTrue(
          !result.runAll,
          result.affectedProjects == Set("chunkJVM", "schemaJVM", "jwtJVM", "testDepJVM", "scaladoc-check", "docs")
        )
      },
      test("path outside source dirs falls back to the module directory") {
        val result = selected("jwt/scala-2/src/main/scala/Jwt.scala")
        assertTrue(result.affectedProjects.contains("jwtJVM"), result.affectedProjects.contains("jwtJS"))
      },
      test("stray file inside a module directory conservatively affects the module") {
        val result = selected("jwt/notes.txt")
        assertTrue(result.affectedProjects.contains("jwtJVM"), result.affectedProjects.contains("jwtJS"))
      },
      test("normalizes leading ./ and backslashes") {
        val result = selected("./jwt/shared\\src\\main\\scala\\Jwt.scala")
        assertTrue(result.affectedProjects.contains("jwtJVM"), result.affectedProjects.contains("jwtJS"))
      }
    ),
    suite("affectedExamples")(
      test("docs-only change selects no parsed example") {
        val examples = Seq(
          AffectedProjects.ExampleInfo("jwt-examples", Seq("jwt", "http-model", "config")),
          AffectedProjects.ExampleInfo("schema-examples", Seq("schema", "chunk"))
        )
        val result = AffectedProjects.affectedExamples(
          Seq("docs/guides/some-guide.md"),
          selected("docs/guides/some-guide.md"),
          projects,
          examples
        )
        assertTrue(result.isEmpty)
      },
      test("jwt change selects only jwt-examples") {
        val examples = Seq(
          AffectedProjects.ExampleInfo("jwt-examples", Seq("jwt", "http-model", "config")),
          AffectedProjects.ExampleInfo("schema-examples", Seq("schema", "chunk")),
          AffectedProjects.ExampleInfo("mux-examples", Seq("mux"))
        )
        val changed = Seq("jwt/shared/src/main/scala/Jwt.scala")
        val result  = AffectedProjects.affectedExamples(changed, selectedSeq(changed), projects, examples)
        assertTrue(result == Seq("jwt-examples"))
      },
      test("chunk change selects examples referencing affected dependent modules") {
        val examples = Seq(
          AffectedProjects.ExampleInfo("jwt-examples", Seq("jwt", "http-model", "config")),
          AffectedProjects.ExampleInfo("schema-examples", Seq("schema", "chunk")),
          AffectedProjects.ExampleInfo("mux-examples", Seq("mux"))
        )
        val changed = Seq("chunk/shared/src/main/scala/Chunk.scala")
        val result  = AffectedProjects.affectedExamples(changed, selectedSeq(changed), projects, examples)
        assertTrue(result == Seq("jwt-examples", "schema-examples"))
      },
      test("direct example directory change selects that example") {
        val examples = Seq(
          AffectedProjects.ExampleInfo("jwt-examples", Seq("jwt", "http-model", "config")),
          AffectedProjects.ExampleInfo("schema-examples", Seq("schema", "chunk"))
        )
        val changed = Seq("jwt-examples/src/main/scala/App.scala")
        val result  = AffectedProjects.affectedExamples(changed, selectedSeq(changed), projects, examples)
        assertTrue(result == Seq("jwt-examples"))
      },
      test("full run selects all examples") {
        val examples = Seq(
          AffectedProjects.ExampleInfo("jwt-examples", Seq("jwt")),
          AffectedProjects.ExampleInfo("mystery-examples", Nil)
        )
        val changed = Seq("build.sbt")
        val result  = AffectedProjects.affectedExamples(changed, selectedSeq(changed), projects, examples)
        assertTrue(result == Seq("jwt-examples", "mystery-examples"))
      },
      test("unparsed example dependencies are always selected") {
        val examples = Seq(
          AffectedProjects.ExampleInfo("jwt-examples", Seq("jwt")),
          AffectedProjects.ExampleInfo("mystery-examples", Nil)
        )
        val changed = Seq("docs/guide.md")
        val result  = AffectedProjects.affectedExamples(changed, selectedSeq(changed), projects, examples)
        assertTrue(result == Seq("mystery-examples"))
      }
    ),
    suite("exampleModulesFromBuildSbt")(
      test("maps artifact aliases and ignores the helper definition") {
        val content =
          """def zioBlocks(module: String) = Def.setting { s"zio-blocks-$module" }
            |libraryDependencies ++= Seq(
            |  zioBlocks("schema").value,
            |  zioBlocks("data-migration").value,
            |  zioBlocks("http-htmx").value,
            |  zioBlocks("telemetry-otel").value,
            |  zioBlocks("schema").value
            |)
            |""".stripMargin
        assertTrue(
          AffectedProjects.exampleModulesFromBuildSbt(content) == Seq("dataMigration", "htmx", "otel", "schema")
        )
      }
    )
  )
}
