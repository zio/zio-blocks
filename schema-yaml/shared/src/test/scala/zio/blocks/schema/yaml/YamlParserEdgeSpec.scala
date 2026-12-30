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

import zio.blocks.schema.SchemaBaseSpec
import zio.blocks.schema.json.Json
import zio.test._
import scala.util.Try

/**
 * Additional edge/error coverage for YAML 1.2 constructs used by the reader.
 */
object YamlParserEdgeSpec extends SchemaBaseSpec {

  private def readJson(input: String): String = YamlReader.read(input).toJson.print

  private def rejected(input: String): Boolean =
    Try(YamlReader.read(input)).toEither.left.exists(_.isInstanceOf[YamlCodecError])

  def spec: Spec[TestEnvironment, Any] = suite("YamlParserEdgeSpec")(
    suite("document markers and directives")(
      test("document start/end markers with comments and empty documents") {
        val startComment = readJson("--- # ok\na: 1\n")
        val endComment   = readJson("a: 1\n... # end\n")
        val endOnly      = YamlReader.read("...") == Yaml.NullValue
        val startOnly    = YamlReader.read("--- # comment\n") == Yaml.NullValue
        assertTrue(startComment == """{"a":1}""") &&
        assertTrue(endComment == """{"a":1}""") &&
        assertTrue(endOnly) &&
        assertTrue(startOnly)
      },
      test("rejects directives and malformed document markers") {
        val cases = List(
          "%YAML 1.2\n---\na: 1\n",
          "--- extra\na: 1\n",
          "---\n---\na: 1\n",
          "... extra\na: 1\n",
          "a: 1\n... extra\n",
          "...\na: 1\n",
          "a: 1\n...\n---\nb: 2\n",
          "a: 1\n" + ("x" * 50) + "\n"
        )
        assertTrue(cases.forall(rejected))
      }
    ),
    suite("tags")(
      test("all standard scalar tags decode with the expected JSON type") {
        val input =
          "a: !!int 42\nb: !!float 1.5\nc: !!bool true\nd: !!null null\ne: !!str 1\nf: !!str\ng: !!null\n"
        assertTrue(
          readJson(input) == """{"a":42,"b":1.5,"c":true,"d":null,"e":"1","f":"","g":null}"""
        )
      },
      test("tag applies to quoted and comment-only nodes") {
        val quoted  = readJson("a: !!int \"42\"\n")
        val comment = readJson("a: !!int # comment\n")
        assertTrue(quoted == """{"a":42}""") && assertTrue(comment == """{"a":""}""")
      },
      test("scalar tag on a flow collection or unsupported tag is rejected") {
        val cases = List("a: !!str [1]\n", "a: ![1]\n", "a: !foo 1\n")
        assertTrue(cases.forall(rejected))
      },
      test("flow collection with tags") {
        assertTrue(
          readJson("a: [!!str 1, !!int '2', !!float 1.5, !!bool true, !!null null]\n") ==
            """{"a":["1",2,1.5,true,null]}"""
        )
      },
      test("tagged flow null and tilde stay strings with !!str") {
        assertTrue(
          readJson("a: [!!str null, !!str ~, !!null null]\n") == """{"a":["null","~",null]}"""
        )
      },
      test("repeated flow tags fail without recursing") {
        val input  = "a: [" + ("!!str " * 5000) + "1]\n"
        val result = Try(YamlReader.read(input)).toEither
        assertTrue(result.left.exists(_.isInstanceOf[YamlCodecError]))
      },
      test("double tag in flow is rejected") {
        assertTrue(rejected("a: [!!str !!int 1]\n"))
      }
    ),
    suite("plain scalar edge cases")(
      test("reserved and block indicators cannot start a plain scalar") {
        val cases = List("a: @x\n", "a: `x\n", "a: %x\n", "a: - x\n", "a: ? x\n", "a: : x\n")
        assertTrue(cases.forall(rejected))
      },
      test("multiline plain scalar folds blanks and ignores comments") {
        val blank         = readJson("a: x\n\n  y\nb: 1\n")
        val trailingBlank = readJson("a: x\n\nb: 1\n")
        val comment       = readJson("a: x\n  # comment\nb: 1\n")
        val inlineComment = readJson("a: x # trailing\nb: 1\n")
        val contInline    = readJson("a: x\n  y # trailing\nb: 1\n")
        assertTrue(blank == """{"a":"x\ny","b":1}""") &&
        assertTrue(trailingBlank == """{"a":"x","b":1}""") &&
        assertTrue(comment == """{"a":"x","b":1}""") &&
        assertTrue(inlineComment == """{"a":"x","b":1}""") &&
        assertTrue(contInline == """{"a":"x y","b":1}""")
      },
      test("plain root scalar with comment-like colon") {
        assertTrue(readJson("foo # c: 1\n") == "\"foo\"")
      }
    ),
    suite("quoted scalar edge cases")(
      test("multiline quoted scalars with blank lines and line continuation") {
        val blank     = readJson("a: \"x\n\n  y\"\n")
        val twoBlanks = readJson("a: \"x\n\n\n  y\"\n")
        val continued = readJson("a: \"x\\\n  y\"\n")
        val trailing  = readJson("a: \"x\n  \"\n")
        assertTrue(blank == """{"a":"x\ny"}""") &&
        assertTrue(twoBlanks == """{"a":"x\n\ny"}""") &&
        assertTrue(continued == """{"a":"xy"}""") &&
        assertTrue(trailing == """{"a":"x\n"}""")
      },
      test("single quoted multiline with doubled quote") {
        assertTrue(readJson("a: 'it''s\n  fine'\n") == """{"a":"it's fine"}""")
      },
      test("quoted scalar trailing comments and invalid tails") {
        val single = readJson("a: 'x' # comment\n")
        val double = readJson("a: \"x\"\t# comment\n")
        val bad1   = rejected("a: 'x'#comment\n")
        val bad2   = rejected("a: \"x\n  y\" z\n")
        assertTrue(single == """{"a":"x"}""") &&
        assertTrue(double == """{"a":"x"}""") &&
        assertTrue(bad1 && bad2)
      },
      test("quoted mapping keys with escapes and trailing junk") {
        val single = readJson("'it''s': 1\n")
        val double = readJson("\"a\\\"b\": 1\n")
        val bad    = rejected("'x' y: 1\n")
        assertTrue(single == """{"it's":1}""") &&
        assertTrue(double == """{"a\"b":1}""") &&
        assertTrue(bad)
      },
      test("all double-quoted escapes are decoded and invalid escapes rejected") {
        val all =
          "a: \"\\f\\v\\e\\0\\ \\N\\_\\L\\P\\x0a\\u0062\"\n"
        val result   = YamlReader.read(all)
        val expected = new Yaml.Scalar(
          "\f\u000b\u001b\u0000 \u0085\u00a0\u2028\u2029\nb",
          None
        )
        assertTrue(result == Yaml.Mapping.fromStringKeys("a" -> expected))
      },
      test("malformed short escapes and surrogate pairs are rejected") {
        val cases = List(
          "a: \"\\x1\"\n",
          "a: \"\\u123\"\n",
          "a: \"\\U1234567\"\n",
          "a: \"\\uD83D\\u0041\"\n",
          "a: \"\\U0000D800\"\n"
        )
        assertTrue(cases.forall(rejected))
      }
    ),
    suite("block scalar edge cases")(
      test("header modifiers and comments") {
        val comment = readJson("a: | # comment\n  x\n")
        val strip2  = readJson("a: |2-\n    x\n")
        val keep2   = readJson("a: |2+\n    x\n")
        val strip0  = readJson("a: |+2\n    x\n")
        assertTrue(comment == """{"a":"x\n"}""") &&
        assertTrue(strip2 == """{"a":"  x"}""") &&
        assertTrue(keep2 == """{"a":"  x\n"}""") &&
        assertTrue(strip0 == """{"a":"  x\n"}""")
      },
      test("invalid block scalar headers are rejected") {
        val cases = List("a: |--\n  x\n", "a: |22\n  x\n", "a: |x\n  x\n", "a: | junk\n  x\n")
        assertTrue(cases.forall(rejected))
      },
      test("leading blank lines and empty folded blocks") {
        val leadingBlank = readJson("a: |\n\n  x\n")
        val foldedEmpty  = readJson("a: >\n")
        val foldedEmpty2 = readJson("a: >\n   \n")
        assertTrue(leadingBlank == """{"a":"\nx\n"}""") &&
        assertTrue(foldedEmpty == """{"a":""}""") &&
        assertTrue(foldedEmpty2 == """{"a":""}""")
      },
      test("folded scalar with more-indented lines and keep chomping") {
        val indented = readJson("a: >\n  x\n    ind\n  y\n")
        val keep     = readJson("a: >+\n  x\n\nb: 1\n")
        assertTrue(indented == """{"a":"x\n  ind\ny\n"}""") &&
        assertTrue(keep == """{"a":"x\n\n","b":1}""")
      },
      test("folded scalar keeps leading blank lines") {
        assertTrue(readJson("a: >\n\n  x\n") == """{"a":"\nx\n"}""")
      },
      test("tagged block scalars are parsed as block scalars") {
        val mapping  = readJson("a: !!str |\n  x\n")
        val root     = YamlReader.read("!!str |\n  x\n")
        val sequence = readJson("- !!str |\n    x\n")
        assertTrue(mapping == """{"a":"x\n"}""") &&
        assertTrue(root == Yaml.Scalar("x\n", Some(YamlTag.Str))) &&
        assertTrue(sequence == """["x\n"]""") &&
        assertTrue(rejected("a: !foo |\n  x\n"))
      }
    ),
    suite("flow collection edge cases")(
      test("trailing commas and empty values") {
        val seq      = readJson("a: [1, 2,]\n")
        val map      = readJson("a: {x: 1,}\n")
        val emptyVal = readJson("a: {x: , y: 2}\n")
        assertTrue(seq == """{"a":[1,2]}""") &&
        assertTrue(map == """{"a":{"x":1}}""") &&
        assertTrue(emptyVal == """{"a":{"x":null,"y":2}}""")
      },
      test("flow errors: missing comma, colon, empty item, trailing content") {
        val cases = List(
          "a: [1, \"b\" c]\n",
          "a: {x: 1 y: 2}\n",
          "a: {x 1}\n",
          "a: [a, , b]\n",
          "a: [1] junk\n",
          "a: [1] # comment\n"
        )
        assertTrue(cases.take(5).forall(rejected)) &&
        assertTrue(readJson("a: [1] # comment\n") == """{"a":[1]}""")
      },
      test("flow quoted scalars, escapes and unterminated quotes") {
        val double = readJson("a: [\"x\\\"y\", \"a\\nb\"]\n")
        val single = readJson("a: ['it''s', 2]\n")
        val bad    = List("a: [\"abc]\n", "a: ['abc]\n")
        assertTrue(double == """{"a":["x\"y","a\nb"]}""") &&
        assertTrue(single == """{"a":["it's",2]}""") &&
        assertTrue(bad.forall(rejected))
      },
      test("flow anchors, aliases and scalar tags reject bad usage") {
        val cases = List(
          "a: [&x 1]\n",
          "a: [*x]\n",
          "a: [!!str]\n",
          "a: [!!str [1]]\n"
        )
        assertTrue(cases.forall(rejected))
      },
      test("multiline flow scalars, comments and doubled quotes") {
        val folded         = readJson("a: [\nx\n  y,\n  z\n]\n")
        val comment        = readJson("a: [\n  # comment\n  1,\n  'it''s'\n]\n")
        val multilineQuote = readJson("a: [\"x\n  y\", \"z\"]\n")
        val continued      = readJson("a: [\"x\\\n  y\"]\n")
        assertTrue(folded == """{"a":["x y","z"]}""") &&
        assertTrue(comment == """{"a":[1,"it's"]}""") &&
        assertTrue(multilineQuote == """{"a":["x y","z"]}""") &&
        assertTrue(continued == """{"a":["xy"]}""")
      },
      test("complex flow mapping keys use printed signature") {
        val ok  = readJson("a: {[x]: 1}\n")
        val bad = rejected("a: {[x]: 1, [x]: 2}\n")
        assertTrue(ok == """{"a":{"- x":1}}""") &&
        assertTrue(bad)
      }
    ),
    suite("document and sequence edge cases")(
      test("leading UTF-8 BOM is skipped") {
        val input = "\uFEFFa: 1\n"
        val bytes = input.getBytes("UTF-8")
        assertTrue(YamlReader.read(input) == Yaml.Mapping.fromStringKeys("a" -> Yaml.Scalar("1"))) &&
        assertTrue(YamlReader.readFromBytes(bytes) == YamlReader.read(input)) &&
        assertTrue(readJson(input) == """{"a":1}""")
      },
      test("sequence item comment before a nested value") {
        val scalar   = readJson("- # comment\n  x\n")
        val mapping  = readJson("- # comment\n  name: n\n")
        val sequence = readJson("- # comment\n  - a\n  - b\n")
        assertTrue(scalar == """["x"]""") &&
        assertTrue(mapping == """[{"name":"n"}]""") &&
        assertTrue(sequence == """[["a","b"]]""")
      }
    ),
    suite("additional JSON interop tag behavior")(
      test("tagged scalar variants convert with expected JSON type") {
        assertTrue(YamlJsonInterop.yamlToJson(Yaml.Scalar("x", Some(YamlTag.Null))) == Json.Null) &&
        assertTrue(YamlJsonInterop.yamlToJson(Yaml.Scalar("yes", Some(YamlTag.Bool))) == new Json.String("yes")) &&
        assertTrue(YamlJsonInterop.yamlToJson(Yaml.Scalar("12x", Some(YamlTag.Int))) == new Json.String("12x")) &&
        assertTrue(YamlJsonInterop.yamlToJson(Yaml.Scalar("+5", Some(YamlTag.Int))) == new Json.String("+5")) &&
        assertTrue(YamlJsonInterop.yamlToJson(Yaml.Scalar("abc", Some(YamlTag.Float))) == new Json.String("abc"))
      },
      test("jsonToYaml handles whole numbers, booleans and null") {
        val whole = YamlJsonInterop.jsonToYaml(Json.Number(BigDecimal(7)))
        val bool  = YamlJsonInterop.jsonToYaml(Json.True)
        val nil   = YamlJsonInterop.jsonToYaml(Json.Null)
        assertTrue(whole == Yaml.Scalar("7", Some(YamlTag.Int))) &&
        assertTrue(bool == Yaml.Scalar("true", Some(YamlTag.Bool))) &&
        assertTrue(nil == Yaml.NullValue)
      },
      test("ambiguous JSON strings are tagged and non-numeric strings are not") {
        val trueStr = YamlJsonInterop.jsonToYaml(new Json.String("true"))
        val numStr  = YamlJsonInterop.jsonToYaml(new Json.String("1.0"))
        val badNum  = YamlJsonInterop.jsonToYaml(new Json.String("1.0.x"))
        assertTrue(trueStr == Yaml.Scalar("true", Some(YamlTag.Str))) &&
        assertTrue(numStr == Yaml.Scalar("1.0", Some(YamlTag.Str))) &&
        assertTrue(badNum == Yaml.Scalar("1.0.x"))
      }
    )
  )
}
