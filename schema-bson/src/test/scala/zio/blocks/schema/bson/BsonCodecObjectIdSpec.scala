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

package zio.blocks.schema.bson

import org.bson.types.ObjectId
import zio.blocks.schema._
import zio.blocks.typeid.{Owner, TypeId}
import zio.test._

/**
 * Tests for ObjectId support in BSON codec. Covers:
 *   - Direct ObjectId encoding/decoding with ObjectIdSupport
 *   - ObjectId wrapped in AnyVal (CustomerId)
 *   - ObjectId used in case classes (Customer)
 *   - Lists of ObjectId wrappers
 *   - Config.withNativeObjectId(true) for explicit enablement
 */
object BsonCodecObjectIdSpec extends SchemaBaseSpec {

  // Import ObjectId schema support
  import ObjectIdSupport._

  // CustomerId is an AnyVal wrapper around ObjectId
  case class CustomerId(value: ObjectId) extends AnyVal

  object CustomerId {
    // Schema for CustomerId - must be a Wrapper (not Record) to encode as bare ObjectId
    // Using Schema.derived would create a Record with field "value", encoding as {"value": <ObjectId>}
    // Instead, we manually create a Wrapper schema that transparently wraps ObjectId
    implicit val schema: Schema[CustomerId] = new Schema(
      new Reflect.Wrapper[zio.blocks.schema.binding.Binding, CustomerId, ObjectId](
        wrapped = objectIdSchema.reflect,
        typeId = TypeId.nominal[CustomerId](
          "CustomerId",
          Owner.fromPackagePath("zio.blocks.schema.bson").term("BsonCodecObjectIdSpec")
        ),
        wrapperBinding = new zio.blocks.schema.binding.Binding.Wrapper[CustomerId, ObjectId](
          wrap = oid => CustomerId(oid),
          unwrap = cid => cid.value
        )
      )
    )
  }

  // Customer uses ObjectId for id and List of CustomerId for friends
  case class Customer(id: CustomerId, name: String, age: Int, invitedFriends: List[CustomerId])

  object Customer {
    implicit val schema: Schema[Customer] = Schema.derived

    val example: Customer = Customer(
      id = CustomerId(new ObjectId("507f1f77bcf86cd799439011")),
      name = "Joseph",
      age = 18,
      invitedFriends = List(
        CustomerId(new ObjectId("507f1f77bcf86cd799439012")),
        CustomerId(new ObjectId("507f1f77bcf86cd799439013"))
      )
    )

    // Generator for CustomerId
    def genCustomerId: Gen[Any, CustomerId] =
      Gen.listOfN(12)(Gen.byte).map(bs => new ObjectId(bs.toArray)).map(CustomerId.apply)

    // Generator for Customer
    def gen: Gen[Any, Customer] =
      for {
        id      <- genCustomerId
        name    <- Gen.alphaNumericStringBounded(1, 20)
        age     <- Gen.int(0, 120)
        friends <- Gen.listOfBounded(0, 5)(genCustomerId)
      } yield Customer(id, name, age, friends)
  }

  def spec = suite("BsonCodecObjectIdSpec")(
    suite("ObjectId primitive")(
      test("encode/decode ObjectId") {
        val oid     = new ObjectId("507f1f77bcf86cd799439011")
        val codec   = BsonSchemaCodec.bsonCodec(objectIdSchema)
        val bson    = codec.encoder.toBsonValue(oid)
        val decoded = codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(decoded == oid)
      },
      test("round-trip random ObjectIds") {
        val codec = BsonSchemaCodec.bsonCodec(objectIdSchema)
        val gen   = Gen.listOfN(12)(Gen.byte).map(bs => new ObjectId(bs.toArray))

        check(gen) { oid =>
          val bson    = codec.encoder.toBsonValue(oid)
          val decoded =
            codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

          assertTrue(decoded == oid)
        }
      },
      test("ObjectId encodes as BsonObjectId (not BsonString)") {
        val oid   = new ObjectId("507f1f77bcf86cd799439011")
        val codec = BsonSchemaCodec.bsonCodec(objectIdSchema)
        val bson  = codec.encoder.toBsonValue(oid)

        // Verify it's a BsonObjectId, not a BsonString
        assertTrue(bson.isObjectId)
      }
    ),
    suite("CustomerId (AnyVal wrapper)")(
      test("encode/decode CustomerId") {
        val customerId = CustomerId(new ObjectId("507f1f77bcf86cd799439011"))
        val codec      = BsonSchemaCodec.bsonCodec(CustomerId.schema)
        val bson       = codec.encoder.toBsonValue(customerId)
        val decoded    =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(decoded == customerId)
      },
      test("round-trip random CustomerIds") {
        val codec = BsonSchemaCodec.bsonCodec(CustomerId.schema)

        check(Customer.genCustomerId) { customerId =>
          val bson    = codec.encoder.toBsonValue(customerId)
          val decoded =
            codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

          assertTrue(decoded == customerId)
        }
      }
    ),
    suite("Customer with ObjectId fields")(
      test("encode/decode example Customer") {
        val customer = Customer.example
        val codec    = BsonSchemaCodec.bsonCodec(Customer.schema)
        val bson     = codec.encoder.toBsonValue(customer)
        val decoded  =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(decoded == customer)
      },
      test("Customer encodes to document with ObjectId fields") {
        val customer = Customer.example
        val codec    = BsonSchemaCodec.bsonCodec(Customer.schema)
        val bson     = codec.encoder.toBsonValue(customer).asDocument()

        // Verify structure
        assertTrue(
          bson.containsKey("id") &&
            bson.containsKey("name") &&
            bson.containsKey("age") &&
            bson.containsKey("invitedFriends") &&
            bson.get("id").isObjectId && // id field is ObjectId
            bson.get("name").isString &&
            bson.get("age").isInt32 &&
            bson.get("invitedFriends").isArray
        )
      },
      test("invitedFriends is array of ObjectIds") {
        val customer = Customer.example
        val codec    = BsonSchemaCodec.bsonCodec(Customer.schema)
        val bson     = codec.encoder.toBsonValue(customer).asDocument()

        val friends = bson.get("invitedFriends").asArray()
        assertTrue(
          friends.size() == 2 &&
            friends.get(0).isObjectId &&
            friends.get(1).isObjectId
        )
      },
      test("round-trip random Customers") {
        val codec = BsonSchemaCodec.bsonCodec(Customer.schema)

        check(Customer.gen) { customer =>
          val bson    = codec.encoder.toBsonValue(customer)
          val decoded =
            codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

          assertTrue(decoded == customer)
        }
      }
    ),
    suite("Edge cases")(
      test("empty invitedFriends list") {
        val customer = Customer(
          id = CustomerId(new ObjectId("507f1f77bcf86cd799439011")),
          name = "Alice",
          age = 25,
          invitedFriends = List.empty
        )
        val codec   = BsonSchemaCodec.bsonCodec(Customer.schema)
        val bson    = codec.encoder.toBsonValue(customer)
        val decoded =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(decoded == customer)
      },
      test("Customer with many friends") {
        val customer = Customer(
          id = CustomerId(new ObjectId("507f1f77bcf86cd799439011")),
          name = "Bob",
          age = 30,
          invitedFriends = (1 to 20).map(_ => CustomerId(ObjectId.get())).toList
        )
        val codec   = BsonSchemaCodec.bsonCodec(Customer.schema)
        val bson    = codec.encoder.toBsonValue(customer)
        val decoded =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(decoded.id == customer.id && decoded.invitedFriends.length == 20)
      }
    ),
    suite("Config.withNativeObjectId(true)")(
      test("ObjectId with config enabled encodes as OBJECT_ID") {
        val oid     = new ObjectId("507f1f77bcf86cd799439011")
        val config  = BsonSchemaCodec.Config.withNativeObjectId(true)
        val codec   = BsonSchemaCodec.bsonCodec(objectIdSchema, config)
        val bson    = codec.encoder.toBsonValue(oid)
        val decoded =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(
          decoded == oid,
          bson.isObjectId
        )
      },
      test("true rejects the hex string") {
        val oid    = new ObjectId("507f1f77bcf86cd799439011")
        val config = BsonSchemaCodec.Config.withNativeObjectId(true)
        val codec  = BsonSchemaCodec.bsonCodec(objectIdSchema, config)

        assertTrue(
          codec.decoder.fromBsonValue(new org.bson.BsonString(oid.toHexString)).isLeft
        )
      },
      test("Customer with config enabled") {
        val customer = Customer.example
        val config   = BsonSchemaCodec.Config.withNativeObjectId(true)
        val codec    = BsonSchemaCodec.bsonCodec(Customer.schema, config)
        val bson     = codec.encoder.toBsonValue(customer)
        val decoded  =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(decoded == customer)
      },
      test("config can be combined with other options") {
        val customer = Customer.example
        val config   = BsonSchemaCodec.Config
          .withNativeObjectId(true)
          .withIgnoreExtraFields(false)
        val codec   = BsonSchemaCodec.bsonCodec(Customer.schema, config)
        val bson    = codec.encoder.toBsonValue(customer)
        val decoded =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(decoded == customer)
      },
      test("config with discriminator field") {
        val customer = Customer.example
        val config   = BsonSchemaCodec.Config
          .withNativeObjectId(true)
          .withSumTypeHandling(BsonSchemaCodec.SumTypeHandling.DiscriminatorField("_type"))
        val codec   = BsonSchemaCodec.bsonCodec(Customer.schema, config)
        val bson    = codec.encoder.toBsonValue(customer)
        val decoded =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(decoded == customer)
      },
      test("round-trip with config enabled") {
        val codec = BsonSchemaCodec.bsonCodec(
          Customer.schema,
          BsonSchemaCodec.Config.withNativeObjectId(true)
        )

        check(Customer.gen) { customer =>
          val bson    = codec.encoder.toBsonValue(customer)
          val decoded =
            codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

          assertTrue(decoded == customer)
        }
      }
    ),
    suite("Config.withNativeObjectId(false)")(
      test("default config has useNativeObjectId=true") {
        assertTrue(BsonSchemaCodec.Config.useNativeObjectId == true)
      },
      test("ObjectIdSupport encodes native with the default config") {
        val oid   = new ObjectId("507f1f77bcf86cd799439011")
        val codec = BsonSchemaCodec.bsonCodec(objectIdSchema) // default config
        val bson  = codec.encoder.toBsonValue(oid)

        assertTrue(bson.isObjectId)
      },
      test("false encodes ObjectId as its hex string and decodes it back") {
        val oid    = new ObjectId("507f1f77bcf86cd799439011")
        val config = BsonSchemaCodec.Config.withNativeObjectId(false)
        val codec  = BsonSchemaCodec.bsonCodec(objectIdSchema, config)
        val bson   = codec.encoder.toBsonValue(oid)

        assertTrue(
          bson.isString,
          bson.asString().getValue == oid.toHexString,
          codec.decoder.fromBsonValue(bson) == Right(oid)
        )
      },
      test("false rejects a native OBJECT_ID") {
        val oid    = new ObjectId("507f1f77bcf86cd799439011")
        val config = BsonSchemaCodec.Config.withNativeObjectId(false)
        val codec  = BsonSchemaCodec.bsonCodec(objectIdSchema, config)

        assertTrue(
          codec.decoder.fromBsonValue(new org.bson.BsonObjectId(oid)).isLeft
        )
      },
      test("false stores and reads ObjectId fields in records as strings") {
        val customer = Customer.example
        val config   = BsonSchemaCodec.Config.withNativeObjectId(false)
        val codec    = BsonSchemaCodec.bsonCodec(Customer.schema, config)
        val bson     = codec.encoder.toBsonValue(customer).asDocument()
        val decoded  =
          codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)

        assertTrue(
          bson.get("id").isString,
          bson.get("invitedFriends").asArray().get(0).isString,
          decoded == customer
        )
      },
      test("false reports a malformed hex string at the field path") {
        val config = BsonSchemaCodec.Config.withNativeObjectId(false)
        val codec  = BsonSchemaCodec.bsonCodec(Customer.schema, config)
        val result = codec.decoder.fromBsonValue(
          org.bson.BsonDocument.parse(
            """{"id": "not-a-hex-id", "name": "x", "age": 1, "invitedFriends": []}"""
          )
        )
        assertTrue(
          result.isLeft,
          result.left.toOption.exists(_.render.startsWith(".id:"))
        )
      }
    )
  )
}
