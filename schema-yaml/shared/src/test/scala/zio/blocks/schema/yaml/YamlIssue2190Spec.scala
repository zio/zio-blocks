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

package zio.blocks.schema.yaml

import zio.blocks.schema.{Schema, SchemaBaseSpec}
import zio.test._
import scala.util.Try

/**
 * Regression coverage for zio/zio-blocks issue #2190: quotes and flow brackets
 * are indicators only at the start of a plain scalar.
 */
object YamlIssue2190Spec extends SchemaBaseSpec {

  private val keys = List("don't", "a\"b", "a[b", "a{b", "a]b", "a}b", "it's [new]", "plain")

  private def readJson(input: String): String = YamlReader.read(input).toJson.print

  private def roundTrips(tree: Yaml, options: YamlOptions = YamlOptions.default): Boolean =
    Try(YamlReader.read(YamlWriter.write(tree, options))).toOption.contains(tree)

  def spec: Spec[TestEnvironment, Any] = suite("YAML issue #2190 regressions")(
    test("map keys round-trip through the codec") {
      val codec = Schema[Map[String, Int]].derive(YamlFormat)
      assertTrue(keys.forall(k => codec.decode(codec.encode(Map(k -> 1))) == Right(Map(k -> 1))))
    },
    test("block mapping keys from other sources") {
      assertTrue(
        readJson("don't: 1\na\"b: 2\na[b: 3\na{b: 4\n") == """{"don't":1,"a\"b":2,"a[b":3,"a{b":4}"""
      )
    },
    test("keys in sequence items") {
      assertTrue(
        readJson("- don't: 1\n  a\"b: 2\n- a[b: 3\n- a{b: 4\n") ==
          """[{"don't":1,"a\"b":2},{"a[b":3},{"a{b":4}]"""
      )
    },
    test("quoted keys containing colon-space") {
      assertTrue(
        readJson("'don''t: x': 1\n\"a \\\" : b\": 2\n") == """{"don't: x":1,"a \" : b":2}""",
        readJson("- 'k: v': 1\n") == """[{"k: v":1}]""",
        roundTrips(Yaml.Mapping.fromStringKeys("don't: x" -> Yaml.Scalar("y"), "a[b: {c" -> Yaml.Scalar("d")))
      )
    },
    test("flow collections used as values") {
      assertTrue(
        readJson("don't: [a, 'b: c', \"]\"]\n") == """{"don't":["a","b: c","]"]}""",
        readJson("a[b: {c: \"}\", 'd]': e}\n") == """{"a[b":{"c":"}","d]":"e"}}""",
        readJson("- k: [don't, a\"b]\n- {don't: 1, a\"b: it's}\n") ==
          """[{"k":["don't","a\"b"]},{"don't":1,"a\"b":"it's"}]""",
        readJson("[don't, x, {a\"b: y}]") == """["don't","x",{"a\"b":"y"}]""",
        readJson("{\"a\":\"}\", b: !!str ']', \"c}\": 'd}'}") == """{"a":"}","b":"]","c}":"d}"}"""
      )
    },
    test("multi-line flow collection with apostrophes") {
      assertTrue(readJson("a: [don't,\n  'x]',\n  y'z\n]\n") == """{"a":["don't","x]","y'z"]}""")
    },
    test("flow style output round-trips") {
      val tree = Yaml.Mapping.fromStringKeys(
        "don't"  -> Yaml.Sequence(Yaml.Scalar("it's"), Yaml.Scalar("a\"b")),
        "a\"b"   -> Yaml.Mapping.fromStringKeys("don't" -> Yaml.Scalar("won't")),
        "a[b{"   -> Yaml.Scalar("x:'y"),
        "k: 'v'" -> Yaml.Scalar("]")
      )
      assertTrue(roundTrips(tree), roundTrips(tree, YamlOptions.flow))
    },
    test("tagged quoted scalars containing colon-space are not mappings") {
      assertTrue(
        readJson("- !!str 'a: b'\n") == """["a: b"]""",
        readJson("!!str \"a: b\"\n") == """"a: b""""
      )
    },
    test("unclosed flow collections and quotes are still rejected") {
      val inputs = List("a: [don't\n", "a: {don't: 'x}\n", "[a, 'b]", "{a: \"b}", "[!!str 'a]")
      assertTrue(inputs.forall(i => Try(YamlReader.read(i)).toEither.left.exists(_.isInstanceOf[YamlCodecError])))
    }
  )
}
