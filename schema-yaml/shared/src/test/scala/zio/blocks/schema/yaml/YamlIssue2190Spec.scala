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
    suite("interpolator splices after an apostrophe or quote in a plain scalar")(
      test("a hostile string stays one string value") {
        val values                                   = List("a\nadmin: true", "true", "a, role:admin", "x # y", "it's")
        def json(key: String, value: String): String =
          Yaml.Mapping.fromStringKeys(key -> Yaml.Scalar(value, Some(YamlTag.Str))).toJson.print
        assertTrue(
          values.map(x => yaml"don't: $x".toJson.print) == values.map(json("don't", _)),
          values.map(x => yaml"""a"b: $x""".toJson.print) == values.map(json("a\"b", _))
        )
      },
      test("collections, Yaml trees and None stay nested under their key") {
        val list                 = List("a", "b")
        val tree: Yaml           = Yaml.Mapping.fromStringKeys("admin" -> Yaml.Scalar("yes"))
        val none: Option[String] = None
        val seq                  = Yaml.Sequence(Yaml.Scalar("a"), Yaml.Scalar("b"))
        assertTrue(
          yaml"don't: $list" == Yaml.Mapping.fromStringKeys("don't" -> seq),
          yaml"- don't: $tree" == Yaml.Sequence(Yaml.Mapping.fromStringKeys("don't" -> tree)),
          yaml"{don't: $tree}" == Yaml.Mapping.fromStringKeys("don't" -> tree),
          yaml"""a: don't
b: $tree""" ==
            Yaml.Mapping.fromStringKeys("a" -> Yaml.Scalar("don't"), "b" -> tree),
          yaml"don't: $none" == Yaml.Mapping.fromStringKeys("don't" -> Yaml.NullValue)
        )
      },
      test("only a quote at the start of a node opens a string") {
        def inString(parts: String*): List[Boolean] =
          YamlContextDetector
            .detectContexts(parts)
            .fold(_ => Nil, _.toList.map(_ == YamlInterpolationContext.InString))

        val plain = List(
          inString("don't: ", ""),
          inString("a\"b: ", ""),
          inString("- don't: ", ""),
          inString("{don't: ", "}"),
          inString("[a'b, ", "]"),
          inString("a: x # don't\nb: ", ""),
          inString("", "'s: ", ""),
          inString("a: |\n  'tis ", "\nb: ", ""),
          inString("a: some\n  'tis ", "\nb: ", ""),
          inString("- some\n  'tis ", "\n- ", "")
        )
        val quoted = List(
          inString("'", "'"),
          inString("k: \"a ", " b ", "\""),
          inString("k: 'it''s ", "'"),
          inString("- '", "'"),
          inString("- k: '", "'"),
          inString("- a: x\n  b: '", "'"),
          inString("k:\n  '", "'"),
          inString("k: !!str '", "'"),
          inString("{\"k\":\"", "\"}"),
          inString("[a, '", "']"),
          inString("a: |\n  text\nb: '", "'")
        )
        assertTrue(plain.forall(flags => flags.nonEmpty && !flags.contains(true))) &&
        assertTrue(quoted.forall(flags => flags.nonEmpty && !flags.contains(false)))
      }
    ),
    test("invalid lines after a mapping are not read as keys") {
      val inputs = List(
        "k: v\n- 'x: y'",
        "k: v\n- [a: b]",
        "k: v\n- x: y",
        "k: v\n? 'x: y'",
        "? 'x: y'",
        "- a: 1\n  - 'x: y'",
        "k: v\n[a] 'x: y'",
        "[a] 'x: y'"
      )
      assertTrue(inputs.forall(i => Try(YamlReader.read(i)).toEither.left.exists(_.isInstanceOf[YamlCodecError])))
    },
    test("keys that only look like indicators are still keys") {
      assertTrue(
        readJson("-a: 1\n?b: 2\n-: 3\n[a, b]: 4\n") == """{"-a":1,"?b":2,"-":3,"[a, b]":4}"""
      )
    },
    test("unclosed flow collections and quotes are still rejected") {
      val inputs = List("a: [don't\n", "a: {don't: 'x}\n", "[a, 'b]", "{a: \"b}", "[!!str 'a]")
      assertTrue(inputs.forall(i => Try(YamlReader.read(i)).toEither.left.exists(_.isInstanceOf[YamlCodecError])))
    }
  )
}
