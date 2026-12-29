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

import zio.blocks.chunk.Chunk
import zio.blocks.schema.SchemaBaseSpec
import zio.blocks.schema.json.Json
import zio.test._
import scala.util.Try

/**
 * Regression coverage for zio/zio-blocks issue #2114, compared against YAML 1.2
 * and yaml-test-suite expectations (SnakeYAML Engine 2.9, PyYAML, serde_yaml,
 * js-yaml).
 */
object YamlIssue2114Spec extends SchemaBaseSpec {

  private def readJson(input: String): String = YamlReader.read(input).toJson.print

  private def isRejected(input: String): TestResult = {
    val result = Try(YamlReader.read(input)).toEither
    assertTrue(result.isLeft) &&
    assertTrue(result.swap.toOption.exists(_.isInstanceOf[YamlCodecError]))
  }

  def spec: Spec[TestEnvironment, Any] = suite("YAML issue #2114 regressions")(
    suite("content is not silently lost")(
      test("block sequence at the indentation of its key") {
        assertTrue(
          readJson("a:\n- b\n- c: 1\n  d: 2\ne: 3\n") == """{"a":["b",{"c":1,"d":2}],"e":3}"""
        )
      },
      test("literal block as a sequence item") {
        assertTrue(readJson("a:\n  - |\n    x\n  - name: n\n") == """{"a":["x\n",{"name":"n"}]}""")
      },
      test("folded block as a sequence item") {
        assertTrue(readJson("- >\n  x\n- y\n") == """["x\n","y"]""")
      },
      test("hash lines inside a literal block are content") {
        assertTrue(readJson("a: |\n  # not a comment\n  echo hi\n") == """{"a":"# not a comment\necho hi\n"}""")
      },
      test("multi-line plain scalar") {
        assertTrue(readJson("a: x\n  y\nb: 1\n") == """{"a":"x y","b":1}""")
      },
      test("multi-line double-quoted scalar") {
        assertTrue(readJson("a: \"x\n  y\"\nb: 1\n") == """{"a":"x y","b":1}""")
      },
      test("multi-line single-quoted scalar") {
        assertTrue(readJson("a: 'x\n  y'\nb: 1\n") == """{"a":"x y","b":1}""")
      },
      test("multi-line flow sequence") {
        assertTrue(readJson("a: [\n  b,\n  c\n]\n") == """{"a":["b","c"]}""")
      }
    ),
    suite("quoted and block scalars preserve string typing")(
      test("quoted scalars that look like numbers, booleans or null stay strings") {
        assertTrue(
          readJson("a: '1.0'\nb: \"12\"\nc: 'true'\nd: \"null\"\n") ==
            """{"a":"1.0","b":"12","c":"true","d":"null"}"""
        )
      },
      test("quoted items in a flow sequence stay strings") {
        assertTrue(readJson("a: ['1', \"true\"]\n") == """{"a":["1","true"]}""")
      },
      test("literal block holding true stays a string") {
        assertTrue(readJson("a: |\n  true\n") == """{"a":"true\n"}""")
      },
      test("stripped literal block holding true stays a string") {
        assertTrue(readJson("a: |-\n  true\n") == """{"a":"true"}""")
      }
    ),
    suite("block scalar chomping and indentation")(
      test("literal clip keeps the final newline") {
        assertTrue(readJson("a: |\n  x\n  y\n") == """{"a":"x\ny\n"}""")
      },
      test("folded clip keeps the final newline") {
        assertTrue(readJson("a: >\n  x\n  y\n") == """{"a":"x y\n"}""")
      },
      test("literal keep preserves trailing newlines") {
        assertTrue(readJson("a: |+\n  x\n\nb: 1\n") == """{"a":"x\n\n","b":1}""")
      },
      test("literal strip removes the final newline") {
        assertTrue(readJson("a: |-\n  x\n  y\n") == """{"a":"x\ny"}""")
      },
      test("folded block with an empty line") {
        assertTrue(readJson("a: >-\n  x\n\n  y\n") == """{"a":"x\ny"}""")
      },
      test("explicit indentation indicator") {
        assertTrue(readJson("a: |2\n    x\n  y\n") == """{"a":"  x\ny\n"}""")
      }
    ),
    suite("invalid YAML is rejected with a typed error")(
      test("unclosed flow sequence")(isRejected("a: [\n")),
      test("unclosed flow mapping")(isRejected("a: {b: 1\n")),
      test("unclosed flow mapping with nested value")(isRejected("a: {b: {c: 1}\n")),
      test("unclosed double-quoted scalar")(isRejected("a: \"x\nb: 1\n")),
      test("unclosed single-quoted scalar")(isRejected("a: 'x\nb: 1\n")),
      test("lone quote does not throw a raw index error") {
        val result = Try(YamlReader.read("\"")).toEither
        assertTrue(result.isLeft) && assertTrue(result.swap.toOption.exists(_.isInstanceOf[YamlCodecError]))
      },
      test("inconsistent indentation")(isRejected("a:\n  b: 1\n c: 2\n")),
      test("tab used as indentation")(isRejected("a:\n\tb: 1\n")),
      test("tab used as indentation after spaces")(isRejected("a:\n  \tb: 1\n")),
      test("colon-space inside a plain scalar")(isRejected("a: b: c\n")),
      test("content after a closing quote")(isRejected("a: 'x' y\n")),
      test("duplicate block mapping keys")(isRejected("a: 1\na: 2\n")),
      test("duplicate nested mapping keys")(isRejected("a:\n  b: 1\n  b: 2\n")),
      test("duplicate flow mapping keys")(isRejected("{a: 1, a: 2}")),
      test("control character in a plain scalar")(isRejected("a: x\u0001y\n")),
      test("invalid escape sequence is rejected")(isRejected("a: \"\\q\"\n"))
    ),
    suite("unsupported features error instead of becoming content")(
      test("anchor and alias")(isRejected("a: &x 1\nb: *x\n")),
      test("alias without anchor")(isRejected("a: *x\n")),
      test("unsupported custom tag")(isRejected("a: !foo 1\n")),
      test("unsupported binary tag")(isRejected("a: !!binary SGVsbG8=\n")),
      test("standard scalar tag is honored") {
        assertTrue(readJson("a: !!str 1\n") == """{"a":"1"}""")
      },
      test("multiple documents in a single-document reader")(isRejected("a: 1\n---\nb: 2\n")),
      test("content after document end marker")(isRejected("a: 1\n...\nb: 2\n")),
      test("document end marker after a document is allowed") {
        assertTrue(readJson("a: 1\n...\n") == """{"a":1}""")
      }
    ),
    suite("security and resource bounds")(
      test("anchor and alias duplication bomb is rejected without expansion") {
        isRejected(
          "a: &a [x, x, x, x, x, x, x, x, x, x]\nb: &b [*a, *a, *a, *a, *a, *a, *a, *a]\nc: &c [*b, *b, *b, *b, *b, *b, *b, *b]\nd: [*c, *c]\n"
        )
      },
      test("deep flow nesting fails cleanly with a typed depth error") {
        val input  = "a: " + ("[" * 200) + ("]" * 200)
        val result = Try(YamlReader.read(input)).toEither
        assertTrue(result.isLeft) &&
        assertTrue(result.swap.toOption.exists {
          case e: YamlCodecError => e.getMessage.contains("Maximum nesting depth")
          case _                 => false
        })
      },
      test("deep block nesting fails cleanly with a typed depth error") {
        val sb = new java.lang.StringBuilder
        var i  = 0
        while (i < 200) {
          sb.append(" " * i).append("k:\n")
          i += 1
        }
        sb.append(" " * 200).append("v\n")
        val result = Try(YamlReader.read(sb.toString)).toEither
        assertTrue(result.isLeft) &&
        assertTrue(result.swap.toOption.exists {
          case e: YamlCodecError => e.getMessage.contains("Maximum nesting depth")
          case _                 => false
        })
      },
      test("large scalar parses without truncation") {
        val payload = "x" * 20000
        val result  = YamlReader.read("a: " + payload + "\n")
        assertTrue(result == Yaml.Mapping.fromStringKeys("a" -> Yaml.Scalar(payload)))
      },
      test("valid surrogate pair escape decodes") {
        assertTrue(readJson("a: \"\\uD83D\\uDE00\"\n") == """{"a":"😀"}""")
      },
      test("code point escape decodes") {
        assertTrue(readJson("a: \"\\U0001F600\"\n") == """{"a":"😀"}""")
      },
      test("unpaired high surrogate escape is rejected")(isRejected("a: \"\\uD83D\"\n")),
      test("unpaired low surrogate escape is rejected")(isRejected("a: \"\\uDE00\"\n")),
      test("out-of-range code point escape is rejected")(isRejected("a: \"\\U00110000\"\n"))
    ),
    suite("writer quoting safety (compared with SnakeYAML/PyYAML/js-yaml)")(
      test("leading and trailing spaces are quoted and round-trip") {
        val values  = List(" leading", "trailing ", "\ttabbed", "tabbed\t")
        val results = values.map { v =>
          val written = YamlWriter.write(Yaml.Scalar(v))
          written.startsWith("\"") && YamlReader.read(written) == Yaml.Scalar(v)
        }
        assertTrue(results.forall(identity))
      },
      test("leading hash is quoted and round-trips") {
        val yaml = Yaml.Scalar("#not a comment")
        val out  = YamlWriter.write(yaml)
        assertTrue(out == "\"#not a comment\"") && assertTrue(YamlReader.read(out) == yaml)
      },
      test("trailing colon is quoted and round-trips") {
        val yaml = Yaml.Scalar("key:")
        val out  = YamlWriter.write(yaml)
        assertTrue(out == "\"key:\"") && assertTrue(YamlReader.read(out) == yaml)
      },
      test("leading dash-space is quoted and round-trips") {
        val yaml = Yaml.Scalar("- item")
        val out  = YamlWriter.write(yaml)
        assertTrue(out == "\"- item\"") && assertTrue(YamlReader.read(out) == yaml)
      },
      test("flow style quotes flow delimiters so output round-trips") {
        val values  = List("a,b", "a[b", "a]b", "a{b", "a}b")
        val results = values.map { v =>
          val tree = Yaml.Mapping.fromStringKeys("k" -> Yaml.Sequence(Yaml.Scalar(v), Yaml.Scalar("x")))
          val out  = YamlWriter.write(tree, YamlOptions.flow)
          YamlReader.read(out) == tree
        }
        assertTrue(results.forall(identity))
      },
      test("JSON strings that look typed stay strings through Yaml.toJson") {
        val json = new Json.Object(Chunk("a" -> new Json.String("true"), "b" -> new Json.String("1.0")))
        val yaml = Yaml.fromJson(json)
        assertTrue(yaml.toJson.print == """{"a":"true","b":"1.0"}""")
      },
      test("ambiguous quoted scalar prints and reads back as the same string") {
        val yaml = Yaml.Mapping.fromStringKeys("v" -> Yaml.Scalar("true", Some(YamlTag.Str)))
        val out  = YamlWriter.write(yaml)
        assertTrue(YamlReader.read(out).toJson.print == """{"v":"true"}""")
      }
    )
  )
}
