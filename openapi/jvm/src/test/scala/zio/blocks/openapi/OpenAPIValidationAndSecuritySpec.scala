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

package zio.blocks.openapi

import zio.blocks.chunk.{Chunk, ChunkMap}
import zio.blocks.docs.Doc
import zio.blocks.schema._
import zio.blocks.schema.json.Json
import zio.test._

object OpenAPIValidationAndSecuritySpec extends SchemaBaseSpec {
  import OpenAPICodec._

  private def field(json: Json, key: String): Option[Json] =
    json.fields.collectFirst { case kv if kv._1 == key => kv._2 }

  private def fieldValue(json: Json, key: String): Json =
    field(json, key).getOrElse(throw new IllegalStateException(s"missing field $key in $json"))

  def spec: Spec[TestEnvironment, Any] = suite("OpenAPI validation and security")(
    suite("ReferenceOr with $ref siblings")(
      test("a schema with $ref and sibling JSON Schema keywords is kept as a SchemaObject value") {
        val mediaJson = Json.Object(
          "schema" -> Json.Object(
            "$ref"     -> Json.String("#/components/schemas/Pet"),
            "examples" -> Json.Array(Json.Object("id" -> Json.Number(1)))
          )
        )
        val media               = mediaTypeCodec.decodeValue(mediaJson)
        val isValueWithSiblings = media.schema.exists {
          case ReferenceOr.Value(so) =>
            field(so.jsonSchema, "$ref").contains(Json.String("#/components/schemas/Pet")) &&
            field(so.jsonSchema, "examples").exists {
              case arr: Json.Array => arr.value.length == 1
              case _               => false
            }
          case _ => false
        }
        val reEncoded  = mediaTypeCodec.encodeValue(media)
        val schemaJson = fieldValue(reEncoded, "schema")
        assertTrue(
          isValueWithSiblings,
          field(schemaJson, "$ref").contains(Json.String("#/components/schemas/Pet")),
          field(schemaJson, "examples").isDefined
        )
      },
      test("a component schema with $ref and siblings round-trips those siblings") {
        val pet = Json.Object(
          "$ref"        -> Json.String("#/components/schemas/Pet"),
          "description" -> Json.String("A pet schema"),
          "examples"    -> Json.Array(Json.String("cat"))
        )
        val componentsJson = Json.Object("schemas" -> Json.Object("PetAlias" -> pet))
        val components     = componentsCodec.decodeValue(componentsJson)
        val reEncoded      = componentsCodec.encodeValue(components)
        val schemaJson     = fieldValue(fieldValue(reEncoded, "schemas"), "PetAlias")
        assertTrue(
          field(schemaJson, "$ref").contains(Json.String("#/components/schemas/Pet")),
          field(schemaJson, "description").contains(Json.String("A pet schema")),
          field(schemaJson, "examples").isDefined
        )
      },
      test("a plain $ref still decodes as ReferenceOr.Ref") {
        val mediaJson = Json.Object("schema" -> Json.Object("$ref" -> Json.String("#/components/schemas/Pet")))
        val media     = mediaTypeCodec.decodeValue(mediaJson)
        val isRef     = media.schema.exists {
          case ReferenceOr.Ref(reference) => reference.`$ref` == "#/components/schemas/Pet"
          case _                          => false
        }
        assertTrue(isRef)
      },
      test("direct referenceOrCodec calls with the schema object codec preserve sibling keywords") {
        val schemaJson = Json.Object(
          "$ref"     -> Json.String("#/components/schemas/Pet"),
          "examples" -> Json.Array(Json.String("cat"))
        )
        val decoded = referenceOrCodec[SchemaObject](using schemaObjectCodec).decodeValue(schemaJson)
        val kept    = decoded match {
          case ReferenceOr.Value(so) =>
            field(so.jsonSchema, "$ref").contains(Json.String("#/components/schemas/Pet")) &&
            field(so.jsonSchema, "examples").isDefined
          case _ => false
        }
        assertTrue(kept)
      }
    ),
    suite("RFC 6901 JSON pointer encoding")(
      test("schema names with slash and tilde are escaped in the reference but kept in components") {
        val (ref, (name, _)) = Schema[String].toRefSchema("Pet/../Admin~1")
        ref match {
          case ReferenceOr.Ref(reference) =>
            assertTrue(
              name == "Pet/../Admin~1",
              reference.`$ref` == "#/components/schemas/Pet~1..~1Admin~01"
            )
          case _ => assertTrue(false)
        }
      },
      test("schema names needing URI fragment percent-encoding are encoded") {
        val (ref, (name, _)) = Schema[String].toRefSchema("a b#c%d")
        ref match {
          case ReferenceOr.Ref(reference) =>
            assertTrue(
              name == "a b#c%d",
              reference.`$ref` == "#/components/schemas/a%20b%23c%25d"
            )
          case _ => assertTrue(false)
        }
      }
    ),
    suite("reference resolution safety")(
      test("local, external and file $refs survive OpenAPI codec round-trip without resolution") {
        val refs = Chunk(
          "#/components/schemas/Node",
          "https://example.com/schema.json#/definitions/Pet",
          "file:///etc/passwd",
          "../../secret.json#/x"
        )
        val nodeSchema = SchemaObject(
          jsonSchema = Json.Object(
            "type"       -> Json.String("object"),
            "properties" -> Json.Object("next" -> Json.Object("$ref" -> Json.String(refs.head)))
          )
        )
        val api = OpenAPI(
          openapi = "3.1.0",
          info = Info(title = "Refs", version = "1.0.0"),
          paths = Some(
            Paths(
              ChunkMap(
                "/items" -> PathItem(
                  get = Some(
                    Operation(
                      parameters = refs.map(r => ReferenceOr.Ref(Reference(r))),
                      responses = Responses(
                        ChunkMap(
                          "200" -> ReferenceOr.Value(
                            Response(
                              description = Doc.empty,
                              content = ChunkMap(
                                "application/json" -> MediaType(schema = Some(ReferenceOr.Value(nodeSchema)))
                              )
                            )
                          )
                        )
                      )
                    )
                  )
                )
              )
            )
          ),
          components = Some(Components(schemas = ChunkMap("Node" -> ReferenceOr.Value(nodeSchema))))
        )
        val decoded   = openAPICodec.decode(openAPICodec.encodeValue(api))
        val paramRefs = decoded.toOption
          .flatMap(_.paths)
          .flatMap(_.paths.get("/items"))
          .flatMap(_.get)
          .map(_.parameters.collect { case ReferenceOr.Ref(r) => r.`$ref` })
        val nodeRef = decoded.toOption
          .flatMap(_.components)
          .flatMap(_.schemas.get("Node"))
          .exists {
            case ReferenceOr.Value(so) =>
              field(so.jsonSchema, "properties")
                .flatMap(props => field(props, "next"))
                .flatMap(next => field(next, "$ref"))
                .contains(Json.String(refs.head))
            case _ => false
          }
        assertTrue(decoded.isRight, paramRefs.contains(refs), nodeRef)
      },
      test("self-referential schemas keep their $ref and render without recursion") {
        val schemaJson = Json.Object(
          "type"       -> Json.String("object"),
          "properties" -> Json.Object("next" -> Json.Object("$ref" -> Json.String("#/components/schemas/Node")))
        )
        val objectJson = Json.Object(
          "openapi"    -> Json.String("3.1.0"),
          "info"       -> Json.Object("title" -> Json.String("API"), "version" -> Json.String("1.0.0")),
          "components" -> Json.Object(
            "schemas" -> Json.Object("Node" -> schemaJson)
          )
        )
        val decoded  = openAPICodec.decode(objectJson)
        val rendered = decoded.map(openAPICodec.encodeValue(_).print)
        assertTrue(
          decoded.isRight,
          rendered.toOption.exists(_.contains("#/components/schemas/Node"))
        )
      }
    ),
    suite("JSON escaping")(
      test("OpenAPI 3.1 type arrays, nullable and dialect keywords survive schema round-trip") {
        val schemaJson = Json.Object(
          "type"     -> Json.Array(Json.String("string"), Json.String("null")),
          "nullable" -> Json.Boolean(true),
          "$schema"  -> Json.String("https://json-schema.org/draft/2020-12/schema")
        )
        val api = OpenAPI(
          openapi = "3.1.0",
          info = Info(title = "Schema Dialect API", version = "1.0.0"),
          jsonSchemaDialect = Some("https://spec.openapis.org/oas/3.1/dialect/base"),
          components = Some(
            Components(
              schemas = ChunkMap("NullableString" -> ReferenceOr.Value(SchemaObject(jsonSchema = schemaJson)))
            )
          )
        )
        val decoded = openAPICodec.decode(openAPICodec.encodeValue(api))
        assertTrue(
          decoded.isRight,
          decoded.toOption.exists(_.jsonSchemaDialect == api.jsonSchemaDialect),
          decoded.toOption.exists(_.components == api.components)
        )
      },
      test("openapi fields escape quotes, backslashes and controls and round-trip Unicode and line separators") {
        val title = "Quotes \" \\ \n \t \u0000 \u001f caf\u00e9 \ud83d\ude80"
        val ext   = "</script>\u2028\u2029"
        val api   = OpenAPI(
          openapi = "3.1.0",
          info = Info(title = title, version = "1.0.0", extensions = ChunkMap("x-evil" -> Json.String(ext))),
          extensions = ChunkMap("x-note" -> Json.String(title))
        )
        val printed  = openAPICodec.encodeValue(api).print
        val reparsed = Json.parse(printed)
        val decoded  = reparsed.toOption.flatMap(openAPICodec.decode(_).toOption)
        assertTrue(
          reparsed.isRight,
          !printed.exists(_ < ' '),
          printed.contains("\\\""),
          printed.contains("\\\\"),
          decoded.exists(_.info.title == title),
          decoded.exists(_.info.extensions.get("x-evil").contains(Json.String(ext))),
          decoded.exists(_.extensions.get("x-note").contains(Json.String(title)))
        )
      }
    ),
    suite("invalid OpenAPI fields rejected")(
      test("security requirements reject non-array and non-string scopes") {
        val nonArray  = securityRequirementCodec.decode(Json.Object("oauth" -> Json.String("read")))
        val nonString = securityRequirementCodec.decode(
          Json.Object("oauth" -> Json.Array(Json.String("read"), Json.Number(1)))
        )
        assertTrue(nonArray.isLeft, nonString.isLeft)
      },
      test("security schemes reject missing required fields") {
        val apiKeyMissingName = securitySchemeCodec.decode(
          Json.Object("type" -> Json.String("apiKey"), "in" -> Json.String("header"))
        )
        val apiKeyMissingIn = securitySchemeCodec.decode(
          Json.Object("type" -> Json.String("apiKey"), "name" -> Json.String("api_key"))
        )
        val httpMissingScheme = securitySchemeCodec.decode(Json.Object("type" -> Json.String("http")))
        val oauthMissingFlows = securitySchemeCodec.decode(Json.Object("type" -> Json.String("oauth2")))
        val oidcMissingUrl    = securitySchemeCodec.decode(Json.Object("type" -> Json.String("openIdConnect")))
        assertTrue(
          apiKeyMissingName.isLeft,
          apiKeyMissingIn.isLeft,
          httpMissingScheme.isLeft,
          oauthMissingFlows.isLeft,
          oidcMissingUrl.isLeft
        )
      },
      test("mutually exclusive fields are rejected by decoding") {
        val license = licenseCodec.decode(
          Json.Object(
            "name"       -> Json.String("MIT"),
            "identifier" -> Json.String("MIT"),
            "url"        -> Json.String("https://opensource.org/licenses/MIT")
          )
        )
        val example = exampleCodec.decode(
          Json.Object("value" -> Json.String("x"), "externalValue" -> Json.String("https://example.com/x"))
        )
        val link = linkCodec.decode(
          Json.Object("operationRef" -> Json.String("#/paths/x"), "operationId" -> Json.String("op"))
        )
        assertTrue(license.isLeft, example.isLeft, link.isLeft)
      },
      test("server variables reject a default outside the enum") {
        val result = serverVariableCodec.decode(
          Json.Object(
            "default" -> Json.String("prod"),
            "enum"    -> Json.Array(Json.String("dev"), Json.String("staging"))
          )
        )
        assertTrue(result.isLeft)
      },
      test("openAPI documents reject missing required openapi or info fields") {
        val missingOpenapi = openAPICodec.decode(
          Json.Object("info" -> Json.Object("title" -> Json.String("API"), "version" -> Json.String("1.0.0")))
        )
        val missingInfo = openAPICodec.decode(Json.Object("openapi" -> Json.String("3.1.0")))
        assertTrue(missingOpenapi.isLeft, missingInfo.isLeft)
      },
      test("schema objects reject non-object and non-boolean JSON") {
        val string = schemaObjectCodec.decode(Json.String("string"))
        val array  = schemaObjectCodec.decode(Json.Array(Json.String("string")))
        assertTrue(string.isLeft, array.isLeft)
      }
    ),
    suite("PathItem top-level $ref")(
      test("a path item with $ref round-trips through openAPICodec") {
        val api = OpenAPI(
          openapi = "3.1.0",
          info = Info(title = "Ref Paths", version = "1.0.0"),
          paths = Some(
            Paths(
              ChunkMap(
                "/pets" -> PathItem(
                  get = Some(Operation(operationId = Some("listPets"))),
                  `$ref` = Some("#/components/pathItems/Pet")
                ),
                "/pets/{petId}" -> PathItem(`$ref` = Some("#/components/pathItems/PetById"))
              )
            )
          ),
          components = Some(
            Components(
              pathItems = ChunkMap(
                "Pet" -> ReferenceOr.Value(PathItem(get = Some(Operation(operationId = Some("samePet")))))
              )
            )
          )
        )
        val json     = openAPICodec.encodeValue(api)
        val decoded  = openAPICodec.decode(json)
        val petsItem = decoded.toOption
          .flatMap(_.paths)
          .flatMap(_.paths.get("/pets"))
        val encodedPath = field(fieldValue(json, "paths"), "/pets")
        assertTrue(
          decoded == Right(api),
          petsItem.exists(_.`$ref`.contains("#/components/pathItems/Pet")),
          petsItem.exists(_.get.exists(_.operationId.contains("listPets"))),
          encodedPath.flatMap(p => field(p, "$ref")).contains(Json.String("#/components/pathItems/Pet"))
        )
      },
      test("decodes a top-level path item $ref from raw JSON and preserves siblings") {
        val document = Json.Object(
          "openapi" -> Json.String("3.1.0"),
          "info"    -> Json.Object("title" -> Json.String("Petstore"), "version" -> Json.String("1.0.0")),
          "paths"   -> Json.Object(
            "/pets/{petId}" -> Json.Object(
              "$ref"    -> Json.String("#/components/pathItems/Pet"),
              "summary" -> Json.String("The pet path")
            )
          )
        )
        val decoded       = openAPICodec.decode(document)
        val item          = decoded.toOption.flatMap(_.paths).flatMap(_.paths.get("/pets/{petId}"))
        val encoded       = decoded.map(openAPICodec.encodeValue).toOption
        val reencodedItem =
          encoded.flatMap(json => field(json, "paths")).flatMap(paths => field(paths, "/pets/{petId}"))
        assertTrue(
          item.exists(_.`$ref`.contains("#/components/pathItems/Pet")),
          item.exists(_.summary.isDefined),
          reencodedItem.flatMap(i => field(i, "$ref")).contains(Json.String("#/components/pathItems/Pet")),
          reencodedItem.flatMap(i => field(i, "summary")).isDefined
        )
      },
      test("rejects a non-string top-level $ref") {
        val malformed = Json.Object(
          "openapi" -> Json.String("3.1.0"),
          "info"    -> Json.Object("title" -> Json.String("API"), "version" -> Json.String("1.0.0")),
          "paths"   -> Json.Object("/pets" -> Json.Object("$ref" -> Json.Number(1)))
        )
        assertTrue(openAPICodec.decode(malformed).isLeft)
      },
      test("a component path item with $ref and sibling operations survives as a Value") {
        val api = OpenAPI(
          openapi = "3.1.0",
          info = Info(title = "Component Ref Paths", version = "1.0.0"),
          components = Some(
            Components(
              pathItems = ChunkMap(
                "Pet" -> ReferenceOr.Value(
                  PathItem(
                    `$ref` = Some("#/components/pathItems/PetBase"),
                    get = Some(Operation(operationId = Some("getPet")))
                  )
                ),
                "Pure" -> ReferenceOr.Ref(Reference(`$ref` = "#/components/pathItems/Pet"))
              )
            )
          )
        )
        val decoded = openAPICodec.decode(openAPICodec.encodeValue(api))
        val items   = decoded.toOption.flatMap(_.components).map(_.pathItems)
        assertTrue(
          decoded == Right(api),
          items.flatMap(_.get("Pet")).exists {
            case ReferenceOr.Value(pathItem) =>
              pathItem.`$ref`.contains("#/components/pathItems/PetBase") &&
              pathItem.get.exists(_.operationId.contains("getPet"))
            case _ => false
          },
          items.flatMap(_.get("Pure")).exists(_.isInstanceOf[ReferenceOr.Ref])
        )
      },
      test("raw component path item JSON with $ref siblings decodes as a PathItem value") {
        val document = Json.Object(
          "openapi"    -> Json.String("3.1.0"),
          "info"       -> Json.Object("title" -> Json.String("API"), "version" -> Json.String("1.0.0")),
          "components" -> Json.Object(
            "pathItems" -> Json.Object(
              "Pet" -> Json.Object(
                "$ref" -> Json.String("#/components/pathItems/PetBase"),
                "get"  -> Json.Object("operationId" -> Json.String("getPet"))
              )
            )
          )
        )
        val decoded = openAPICodec.decode(document)
        val item    = decoded.toOption.flatMap(_.components).flatMap(_.pathItems.get("Pet"))
        assertTrue(
          item.exists {
            case ReferenceOr.Value(pathItem) =>
              pathItem.`$ref`.contains("#/components/pathItems/PetBase") &&
              pathItem.get.exists(_.operationId.contains("getPet"))
            case _ => false
          }
        )
      }
    ),
    suite("JsonCodec text and byte methods")(
      test("encodeToString and decode(String) round-trip a document") {
        val api  = OpenAPI(openapi = "3.1.0", info = Info(title = "Text API", version = "1.0.0"))
        val text = openAPICodec.encodeToString(api)
        assertTrue(
          openAPICodec.decode(text) == Right(api),
          Json.parse(text).flatMap(openAPICodec.decode) == Right(api),
          text.contains("\"openapi\":\"3.1.0\"")
        )
      },
      test("encode bytes and decode bytes round-trip a document") {
        val api   = OpenAPI(openapi = "3.1.0", info = Info(title = "Bytes API", version = "1.0.0"))
        val bytes = openAPICodec.encode(api)
        assertTrue(openAPICodec.decode(bytes) == Right(api))
      },
      test("encode ByteBuffer and streams and decode ByteBuffer and InputStream") {
        val api    = OpenAPI(openapi = "3.1.0", info = Info(title = "Buffer API", version = "1.0.0"))
        val buffer = java.nio.ByteBuffer.allocate(4096)
        openAPICodec.encode(api, buffer)
        buffer.flip()
        val fromBuffer = openAPICodec.decode(buffer)
        val out        = new java.io.ByteArrayOutputStream()
        openAPICodec.encode(api, out)
        val in         = new java.io.ByteArrayInputStream(out.toByteArray)
        val fromStream = openAPICodec.decode(in)
        assertTrue(fromBuffer == Right(api), fromStream == Right(api))
      },
      test("decode(String) reports malformed JSON and invalid documents as Left") {
        val malformed   = openAPICodec.decode("{not json")
        val missingInfo = openAPICodec.decode("""{"openapi":"3.1.0"}""")
        assertTrue(malformed.isLeft, missingInfo.isLeft)
      }
    ),
    suite("bounded large payloads")(
      test("a deeply nested raw schema and a large enum round-trip") {
        val nested     = (1 to 64).foldLeft[Json](Json.String("leaf"))((inner, _) => Json.Object("items" -> inner))
        val enumValues =
          Chunk.fromIterable((1 to 500).map(i => Json.String(s"value-$i")))
        val schemaJson = Json.Object(
          "type"  -> Json.String("array"),
          "items" -> nested,
          "enum"  -> new Json.Array(enumValues)
        )
        val so      = SchemaObject(jsonSchema = schemaJson)
        val encoded = schemaObjectCodec.encodeValue(so)
        val decoded = schemaObjectCodec.decode(encoded)
        assertTrue(decoded.isRight, decoded == Right(so))
      }
    )
  )
}
