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

package zio.blocks.endpoint

import scala.compiletime.ops.boolean._
import scala.compiletime.testing.typeCheckErrors
import scala.util.NotGiven
import zio.test._

/**
 * Type-level checks for the additive path-variable registry: captures are
 * tracked by name and type, in path order; `.unused` becomes `PathVar.Ignored`;
 * and a requirement for an unknown name does not typecheck.
 */
object PathVarRegistrySpec extends ZIOSpecDefault {

  private type ContainsAll[Registry <: Tuple, Required <: Tuple] <: Boolean = Required match {
    case EmptyTuple   => true
    case head *: tail =>
      Tuple.Contains[Registry, head] && ContainsAll[Registry, tail]
  }

  private val threeSegments =
    PathCodec.int("id") / PathCodec.string("slug") / PathCodec.bool("flag")

  def spec: Spec[Any, Nothing] =
    suite("PathVar registry")(
      test("captures keep their literal names and decoded types in path order") {
        type Registry = threeSegments.PathVars
        val ids   = summon[Tuple.Contains[Registry, PathVar["id", Int]] =:= true]
        val slugs = summon[Tuple.Contains[Registry, PathVar["slug", String]] =:= true]
        val flags = summon[Tuple.Contains[Registry, PathVar["flag", Boolean]] =:= true]
        assertTrue(ids != null, slugs != null, flags != null)
      },
      test("a consumer can require the captures in any order") {
        type Registry = threeSegments.PathVars
        type Required = (PathVar["flag", Boolean], PathVar["id", Int], PathVar["slug", String])
        val all = summon[ContainsAll[Registry, Required] =:= true]
        assertTrue(all != null)
      },
      test("an unused capture is PathVar.Ignored and is distinct from PathVar") {
        val codec = PathCodec.int("id").unused
        type Registry = codec.PathVars
        val ignored          = summon[Registry =:= PathVar.Ignored["id", Int]]
        val notAPlainCapture = summon[NotGiven[Registry =:= PathVar["id", Int]]]
        assertTrue(ignored != null, notAPlainCapture != null)
      },
      test("a literal-only path keeps the empty registry") {
        val codec = PathCodec.literal("users")
        type Registry = codec.PathVars
        val empty = summon[Registry =:= EmptyTuple]
        assertTrue(empty != null)
      },
      test("requiring an unknown capture name does not compile") {
        val errors = typeCheckErrors("""
          import zio.blocks.endpoint._

          val codec = PathCodec.int("id") / PathCodec.string("slug")
          summon[Tuple.Contains[codec.PathVars, PathVar["missing", Int]] =:= true]
        """)
        assertTrue(errors.nonEmpty)
      }
    )
}
