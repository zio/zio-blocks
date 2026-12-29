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

package zio.blocks.config.yaml

import zio.blocks.config.{ConfigError, ConfigSource}
import zio.blocks.maybe.Maybe
import zio.test._

object YamlConfigSourceSpec extends ZIOSpecDefault {
  def spec = suite("YamlConfigSource")(
    test("ConfigSource.fromYaml parses simple scalar values") {
      val yaml   = "key: value"
      val result = ConfigSource.fromYaml(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("key").map(_.value) == Maybe.present("value"))
    },
    test("parses simple scalar values") {
      val yaml   = "key: value"
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("key").map(_.value) == Maybe.present("value"))
    },
    test("flattens nested mappings with dot notation") {
      val yaml = """
                   |database:
                   |  host: localhost
                   |  port: 5432
                   |""".stripMargin
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("database.host").map(_.value) == Maybe.present("localhost")) &&
      assertTrue(result.toOption.get.get("database.port").map(_.value) == Maybe.present("5432"))
    },
    test("handles sequences with indexed keys") {
      val yaml = """
                   |items:
                   |  - apple
                   |  - banana
                   |  - cherry
                   |""".stripMargin
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("items.0").map(_.value) == Maybe.present("apple")) &&
      assertTrue(result.toOption.get.get("items.1").map(_.value) == Maybe.present("banana")) &&
      assertTrue(result.toOption.get.get("items.2").map(_.value) == Maybe.present("cherry"))
    },
    test("handles deeply nested structures") {
      val yaml = """
                   |app:
                   |  server:
                   |    http:
                   |      port: 8080
                   |      host: 0.0.0.0
                   |""".stripMargin
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("app.server.http.port").map(_.value) == Maybe.present("8080")) &&
      assertTrue(result.toOption.get.get("app.server.http.host").map(_.value) == Maybe.present("0.0.0.0"))
    },
    test("handles mixed nested mappings and sequences") {
      val yaml = """
                   |servers:
                   |  - name: server1
                   |    port: 8080
                   |  - name: server2
                   |    port: 8081
                   |""".stripMargin
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("servers.0.name").map(_.value) == Maybe.present("server1")) &&
      assertTrue(result.toOption.get.get("servers.0.port").map(_.value) == Maybe.present("8080")) &&
      assertTrue(result.toOption.get.get("servers.1.name").map(_.value) == Maybe.present("server2")) &&
      assertTrue(result.toOption.get.get("servers.1.port").map(_.value) == Maybe.present("8081"))
    },
    test("skips null values") {
      val yaml = """
                   |key1: value1
                   |key2: null
                   |key3: value3
                   |""".stripMargin
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("key1").map(_.value) == Maybe.present("value1")) &&
      assertTrue(result.toOption.get.get("key2").isEmpty) &&
      assertTrue(result.toOption.get.get("key3").map(_.value) == Maybe.present("value3"))
    },
    test("handles flow sequence value") {
      val yaml   = "key: [a, b, c]"
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("key.0").map(_.value) == Maybe.present("a")) &&
      assertTrue(result.toOption.get.get("key.1").map(_.value) == Maybe.present("b")) &&
      assertTrue(result.toOption.get.get("key.2").map(_.value) == Maybe.present("c"))
    },
    test("uses custom sourceId in provenance") {
      val yaml   = "key: value"
      val result = YamlConfigSource.fromString(yaml, "custom:source")
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("key").map(_.provenance.sourceId) == Maybe.present("custom:source"))
    },
    test("handles empty YAML") {
      val yaml   = ""
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("nonexistent").isEmpty)
    },
    test("handles quoted string values") {
      val yaml = """
                   |single: 'single quoted'
                   |double: "double quoted"
                   |unquoted: unquoted
                   |""".stripMargin
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("single").map(_.value) == Maybe.present("single quoted")) &&
      assertTrue(result.toOption.get.get("double").map(_.value) == Maybe.present("double quoted")) &&
      assertTrue(result.toOption.get.get("unquoted").map(_.value) == Maybe.present("unquoted"))
    },
    test("all returns all keys with matching prefix") {
      val yaml = """
                   |database:
                   |  host: localhost
                   |  port: 5432
                   |cache:
                   |  ttl: 3600
                   |""".stripMargin
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.all("database").size == 2) &&
      assertTrue(result.toOption.get.all("database").contains("database.host")) &&
      assertTrue(result.toOption.get.all("database").contains("database.port"))
    },
    test("malformed YAML treated as scalar value") {
      val result = YamlConfigSource.fromString("key: ]]][[[")
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("key").map(_.value) == Maybe.present("]]][[["))
    },
    test("triple-nested object keys accessible via dot notation") {
      val yaml = """
                   |outer:
                   |  inner:
                   |    value: deep
                   |""".stripMargin
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("outer.inner.value").map(_.value) == Maybe.present("deep"))
    },
    test("tilde null value results in None from get") {
      val yaml   = "missing: ~"
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("missing").isEmpty)
    },
    test("numeric YAML value stored as string representation") {
      val yaml   = "count: 42"
      val result = YamlConfigSource.fromString(yaml)
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("count").map(_.value) == Maybe.present("42"))
    },
    test("rejects nesting beyond the default depth limit") {
      val depth  = YamlConfigSource.MaxNestingDepth + 1
      val yaml   = ("{a: " * depth) + "leaf" + ("}" * depth)
      val result = YamlConfigSource.fromString(yaml, "yaml:deep")
      assertTrue(result.isLeft) &&
      assertTrue(
        result.left.toOption.get.message.contains("nesting depth") &&
          result.left.toOption.get.message.contains("yaml:deep")
      )
    },
    test("accepts nesting at exactly the default depth limit") {
      val depth  = YamlConfigSource.MaxNestingDepth
      val yaml   = ("{a: " * depth) + "leaf" + ("}" * depth)
      val result = YamlConfigSource.fromString(yaml, "yaml:ok")
      val key    = List.fill(depth)("a").mkString(".")
      assertTrue(result.isRight && result.toOption.get.get(key).exists(_.value == "leaf"))
    },
    test("honours an explicit nesting depth limit") {
      val yaml        = "a: {b: 1}"
      val allowed     = ConfigSource.fromYaml(yaml, "yaml:custom", 2)
      val tooDeep     = ConfigSource.fromYaml(yaml, "yaml:custom", 1)
      val nonPositive = YamlConfigSource.fromString(yaml, "yaml:custom", 0)
      assertTrue(
        allowed.isRight,
        tooDeep.isLeft,
        tooDeep.left.exists(_.message.contains("nesting depth 1")),
        nonPositive.isLeft,
        nonPositive.left.exists(_.message.contains("maxNestingDepth"))
      )
    },
    test("does not expand YAML alias references") {
      val yaml   = "base: &base [\"a\", \"b\"]\nref: *base\n"
      val result = YamlConfigSource.fromString(yaml, "yaml:alias")
      assertTrue(result.isRight) &&
      assertTrue(result.toOption.get.get("ref.0").isEmpty) &&
      assertTrue(result.toOption.get.get("base").isDefined)
    },
    test("treats YAML tags as literal text instead of constructing typed values") {
      val yaml   = "payload: !!python/object/apply:os.system [\"echo pwned\"]\n"
      val result = YamlConfigSource.fromString(yaml, "yaml:tag")
      assertTrue(result.isRight) &&
      assertTrue(
        result.toOption.get
          .get("payload")
          .map(_.value)
          .exists(value => value.startsWith("!!python/object/apply:os.system") && value.contains("echo pwned"))
      )
    },
    suite("parse error redaction")(
      test("unterminated YAML constructs return ParseError") {
        val examples = List("key: \"unterminated", "key: 'unterminated", "items: [a, b", "map: {a: 1")
        val results  = examples.map(input => YamlConfigSource.fromString(input, "yaml:strict"))
        assertTrue(results.forall(_.isLeft)) &&
        assertTrue(results.forall(_.left.exists(_.message.contains("valid YAML"))))
      },
      test("invalid YAML does not leak document excerpt or cause, contains source and expected format") {
        // `bad: "` triggers StringIndexOutOfBounds via unquoteDouble substring bounds, while secret is in prior line
        val secret   = "SENTINEL_YAML_SECRET_7a8b9c0d1e2f3a4b5c6d7e8f9a0b1c2d3e4f5a6b7c8d9e0"
        val badYaml  = s"secretKey: $secret\nbad: \""
        val sourceId = "test-yaml-source"
        val result   = YamlConfigSource.fromString(badYaml, sourceId)
        assertTrue(result.isLeft) &&
        assertTrue(result.left.toOption.get.isInstanceOf[ConfigError.ParseError]) &&
        assertTrue(!result.left.toOption.get.message.contains(secret)) &&
        assertTrue(!result.left.toOption.get.getMessage.contains(secret)) &&
        assertTrue(result.left.toOption.get.message.contains(sourceId)) &&
        assertTrue(result.left.toOption.get.message.contains("valid YAML"))
      },
      test("invalid YAML with secret in long document does not leak") {
        val secret  = "SENTINEL_YAML_LONG_ffffffffeeeeeeeeddddddddccccccccbbbbbbbb111111222222333333444444"
        val badYaml = s"secretKey: $secret\nbad: \"\n" + ("x" * 120)
        val result  = YamlConfigSource.fromString(badYaml, "yaml:long")
        assertTrue(result.isLeft) &&
        assertTrue(!result.left.toOption.get.message.contains(secret)) &&
        assertTrue(!result.left.toOption.get.getMessage.contains(secret)) &&
        assertTrue(result.left.toOption.get.message.contains("valid YAML")) &&
        assertTrue(result.left.toOption.get.message.contains("yaml:long"))
      },
      test("invalid YAML error wrapped in Composite still redacted") {
        val secret  = "SENTINEL_YAML_COMPOSITE_aaa111bbb222ccc333ddd444eee555fff666ggg777hhh888"
        val badYaml = s"secretKey: $secret\nbad: \""
        val result  = YamlConfigSource.fromString(badYaml, "yaml:composite")
        assertTrue(result.isLeft) &&
        assertTrue {
          val composite = ConfigError.Composite(new ::(result.left.toOption.get, Nil))
          !composite.message.contains(secret) && !composite.getMessage.contains(secret) &&
          composite.message.contains("valid YAML") && composite.message.contains("yaml:composite")
        }
      },
      test("ParseError with empty path hides cause text even if cause contains secret") {
        val secret = "SENTINEL_PARSE_CAUSE_YAML_123456abcdef123456abcdef123456abcdef"
        val cause  = new RuntimeException(s"yaml parse error near '$secret'")
        val err    = ConfigError.ParseError("", "yaml:string", "valid YAML", Some(cause))
        assertTrue(!err.message.contains(secret)) &&
        assertTrue(!err.getMessage.contains(secret)) &&
        assertTrue(err.message.contains("valid YAML")) &&
        assertTrue(err.message.contains("yaml:string")) &&
        assertTrue(err.cause.exists(_.getMessage.contains(secret)))
      },
      test("non-empty path ParseError still includes cause for diagnostics") {
        val cause = new RuntimeException("unexpected end")
        val err   = ConfigError.ParseError("some.key", "yaml:string", "valid YAML", Some(cause))
        assertTrue(err.message.contains("unexpected end")) &&
        assertTrue(err.getMessage.contains("unexpected end"))
      }
    )
  )
}
