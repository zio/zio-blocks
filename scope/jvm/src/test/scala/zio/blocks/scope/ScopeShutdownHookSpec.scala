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

import zio.test._
import scala.sys.process._
import scala.collection.mutable.ArrayBuffer
import java.io.File
import java.net.{URL, URLClassLoader}
import java.util.concurrent.TimeUnit
import scala.io.Source

object ScopeShutdownHookSpec extends ZIOSpecDefault {
  private def javaPath: String = {
    val javaHome  = System.getProperty("java.home")
    val separator = File.separator
    s"$javaHome${separator}bin${separator}java"
  }

  private def buildClasspath: String = {
    val urls = ArrayBuffer.empty[URL]

    def collectUrls(cl: ClassLoader): Unit = cl match {
      case null                => ()
      case ucl: URLClassLoader =>
        urls ++= ucl.getURLs
        collectUrls(cl.getParent)
      case other =>
        collectUrls(other.getParent)
    }

    collectUrls(this.getClass.getClassLoader)
    urls.map(u => new File(u.toURI).getAbsolutePath).mkString(File.pathSeparator)
  }

  def spec = suite("Scope shutdown hook")(
    test("shutdown hook runs on JVM exit") {
      val classpath = buildClasspath
      val stdout    = ArrayBuffer.empty[String]
      val stderr    = ArrayBuffer.empty[String]
      val logger    = ProcessLogger(line => stdout += line, line => stderr += line)

      val exitCode = Process(Seq(javaPath, "-cp", classpath, "zio.blocks.scope.ShutdownHookTestMain")).!(logger)

      val output = stdout.mkString("\n")
      val errors = stderr.mkString("\n")

      if (exitCode != 0) {
        println(s"STDERR: $errors")
        println(s"STDOUT: $output")
      }

      assertTrue(exitCode == 0) &&
      assertTrue(output.contains("MAIN_FINISHED")) &&
      assertTrue(output.contains("SHUTDOWN_HOOK_RAN"))
    },
    test("sys.exit inside an acquisition exits") {
      assertTrue(runBounded("exit-in-acquire") == ((Some(1), Nil)))
    },
    test("sys.exit inside a nested acquisition releases everything registered so far, LIFO") {
      assertTrue(
        runBounded("exit-in-nested-acquire") ==
          ((Some(1), List("released nested", "released partial", "released earlier")))
      )
    },
    test("sys.exit inside an acquisition in an open scope releases everything registered so far") {
      assertTrue(
        runBounded("exit-in-open-scope-acquire") ==
          ((Some(1), List("released nested", "released partial", "released earlier")))
      )
    },
    test("shutdown waits for an acquisition that is about to return and releases it first") {
      assertTrue(
        runBounded("exit-before-acquire-returns") == ((Some(1), List("released lease", "released earlier")))
      )
    },
    test("shutdown waits for an acquisition in an open scope") {
      assertTrue(
        runBounded("exit-before-acquire-returns-in-open-scope") ==
          ((Some(1), List("released lease", "released earlier")))
      )
    },
    test("shutdown does not wait for the thread that called sys.exit") {
      assertTrue(runBounded("exit-in-acquire-does-not-wait") == ((Some(1), List("prompt"))))
    },
    test("exit is not blocked by an acquisition stuck on another thread") {
      assertTrue(
        runBounded("exit-while-another-thread-acquires") ==
          ((Some(1), List("released nested", "released partial", "released earlier")))
      )
    }
  )

  /**
   * Runs a [[ShutdownDuringAcquireTestMain]] scenario in a forked JVM and kills
   * it after 60 seconds, so that a hang fails the test. Returns the exit code
   * (`None` on a hang) and the output lines, without the notice that the JVM
   * prints when `JAVA_TOOL_OPTIONS` is set.
   */
  private def runBounded(scenario: String): (Option[Int], List[String]) = {
    val output  = File.createTempFile("scope-shutdown", ".log")
    val process = new java.lang.ProcessBuilder(
      javaPath,
      "-cp",
      buildClasspath,
      "zio.blocks.scope.ShutdownDuringAcquireTestMain",
      scenario
    ).redirectErrorStream(true).redirectOutput(output).start()
    try {
      val exited = process.waitFor(60, TimeUnit.SECONDS)
      val source = Source.fromFile(output)
      val lines  =
        try source.getLines().filterNot(_.startsWith("Picked up ")).toList
        finally source.close()
      (if (exited) Some(process.exitValue()) else None, lines)
    } finally {
      val _ = process.destroyForcibly()
      val _ = output.delete()
    }
  }
}
