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

import zio.blocks.schema.json.{Json, JsonCodec}

import scala.util.control.NonFatal

/**
 * Conversions between [[Yaml]] trees and [[zio.blocks.schema.json.Json]]
 * values, behind `Yaml#toJson` and `Yaml.fromJson`.
 */
object YamlJsonInterop {

  /**
   * Converts a tree to JSON. A `Str` tag forces a string, and other scalar tags
   * constrain the JSON type; an untagged scalar's type is guessed from its
   * text, as `Yaml#toJson` describes.
   */
  def yamlToJson(yaml: Yaml): Json = yaml match {
    case Yaml.Mapping(entries) =>
      new Json.Object(entries.map {
        case (Yaml.Scalar(key, _), value) => (key, yamlToJson(value))
        case (key, value)                 => (key.print, yamlToJson(value))
      })
    case Yaml.Sequence(elements) => new Json.Array(elements.map(yamlToJson))
    case Yaml.Scalar(value, tag) =>
      tag match {
        case Some(YamlTag.Str)  => new Json.String(value)
        case Some(YamlTag.Null) => Json.Null
        case Some(YamlTag.Bool) =>
          value match {
            case "true" | "True" | "TRUE"    => Json.True
            case "false" | "False" | "FALSE" => Json.False
            case _                           => new Json.String(value)
          }
        case Some(YamlTag.Int) | Some(YamlTag.Float) => parseNumber(value)
        case _                                       => inferScalar(value)
      }
    case _ => Json.Null
  }

  private def parseNumber(value: String): Json =
    if (value.nonEmpty && (Character.isDigit(value.charAt(0)) || value.charAt(0) == '-' || value.charAt(0) == '+')) {
      try Json.Number(JsonCodec.bigDecimalCodec.decodeUnsafe(value))
      catch {
        case err if NonFatal(err) => new Json.String(value)
      }
    } else new Json.String(value)

  private def inferScalar(value: String): Json =
    value match {
      case "true" | "True" | "TRUE"                                                  => Json.True
      case "false" | "False" | "FALSE"                                               => Json.False
      case "null" | "~" | "Null" | "NULL"                                            => Json.Null
      case s if s.nonEmpty && (Character.isDigit(s.charAt(0)) || s.charAt(0) == '-') => parseNumber(value)
      case _                                                                         => new Json.String(value)
    }

  /**
   * Converts JSON to a tree, tagging numbers and booleans, as `Yaml.fromJson`
   * describes.
   */
  def jsonToYaml(json: Json): Yaml = json match {
    case obj: Json.Object => new Yaml.Mapping(obj.value.map { case (k, v) => (Yaml.Scalar(k), jsonToYaml(v)) })
    case arr: Json.Array  => new Yaml.Sequence(arr.value.map(jsonToYaml))
    case str: Json.String => new Yaml.Scalar(str.value, stringTagIfAmbiguous(str.value))
    case num: Json.Number =>
      if (num.value.isWhole) {
        new Yaml.Scalar(JsonCodec.bigIntCodec.encodeToString(num.value.toBigInt), tag = new Some(YamlTag.Int))
      } else new Yaml.Scalar(JsonCodec.bigDecimalCodec.encodeToString(num.value), tag = new Some(YamlTag.Float))
    case bool: Json.Boolean => new Yaml.Scalar(bool.value.toString, tag = Some(YamlTag.Bool))
    case _                  => Yaml.NullValue
  }

  private def stringTagIfAmbiguous(value: String): Option[YamlTag] = {
    val special = value match {
      case "true" | "True" | "TRUE" | "false" | "False" | "FALSE" | "null" | "~" | "Null" | "NULL" => true
      case _                                                                                       => false
    }
    if (special) Some(YamlTag.Str)
    else if (value.nonEmpty && (Character.isDigit(value.charAt(0)) || value.charAt(0) == '-')) {
      try {
        JsonCodec.bigDecimalCodec.decodeUnsafe(value)
        Some(YamlTag.Str)
      } catch {
        case err if NonFatal(err) => None
      }
    } else None
  }
}
