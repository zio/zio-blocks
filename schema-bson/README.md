# ZIO Blocks Schema BSON

BSON (Binary JSON) codec support for ZIO Blocks Schema.

> **Note:** This module is JVM-only. It does not support Scala.js.

## Overview

This module provides automatic BSON serialization and deserialization for any type with a ZIO Blocks `Schema`. It uses MongoDB's native BSON library (`org.mongodb:bson`) to interface directly with MongoDB and other BSON-native tools. This allows you to use your ZIO Blocks Schema data models directly with MongoDB drivers without boilerplate code.

For a task-oriented walkthrough that stores case classes in MongoDB, see [How to Store Case Classes in MongoDB](../docs/guides/store-case-classes-in-mongodb.md).

## Installation

Add to your `build.sbt`:

```scala
libraryDependencies += "dev.zio" %% "zio-blocks-schema-bson" % "<version>"
```

This line is for Scala 3.9. On Scala 3.10 and newer, use `zio-blocks-next-schema-bson` instead and add `scalacOptions += "-experimental"`.

This module depends on `org.mongodb:bson:5.13.0`, which is included transitively.

## Usage

The examples below derive a BSON codec for a case class, encode and decode with it, and then customize the deriver.

### Basic Usage

Define your data models with schemas, then derive BSON codecs:

```scala
import org.bson.BsonValue
import zio.blocks.schema._
import zio.blocks.schema.bson._

case class Person(name: String, age: Int)

object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

// Derive through the shared type-class derivation framework
val codec: BsonCodec[Person] = Person.schema.derive(BsonCodecDeriver)

// The compatibility facade delegates to the same deriver:
val compatibleCodec: BsonCodec[Person] = BsonSchemaCodec.bsonCodec(Person.schema)

// Encode to BSON Value
val person = Person("Alice", 30)
val bson: BsonValue = codec.encoder.toBsonValue(person)
// Output: {"name": "Alice", "age": 30}

// Decode from BSON Value
val decoded: Person = codec.decoder.fromBsonValueUnsafe(bson, Nil, BsonDecoder.BsonDecoderContext.default)
```

### Configuration

You can customize the deriver directly:

```scala
import zio.blocks.schema._
import zio.blocks.schema.bson._

val deriver = BsonCodecDeriver
  .withIgnoreExtraFields(false)          // Fail on unknown fields
  .withSumTypeHandling(                  // Customize ADT encoding
    BsonSchemaCodec.SumTypeHandling.DiscriminatorField("_type")
  )

val codec = Person.schema.derive(deriver)
```

`BsonSchemaCodec.Config` remains supported by the compatibility facade. Because BSON implements `Deriver[BsonCodec]`, `Schema.deriving(BsonCodecDeriver)` also supports instance and modifier overrides for exact optics, types, and parent/term names.

#### Available Configuration Options

| Option                  | Description                                                                                                                                           | Default                     |
|-------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------|
| `withIgnoreExtraFields` | If true, extra fields in BSON are ignored. If false, decoding fails.                                                                                  | `true`                      |
| `withNativeObjectId`    | When true (the default), an `ObjectId` whose schema is `ObjectIdSupport.objectIdSchema` is stored as a native BSON ObjectId. When false, it is stored as its 24-character hex string. | `true` |
| `withSumTypeHandling`   | Strategy for encoding Sealed Traits / Enums.                                                                                                          | `WrapperWithClassNameField` |
| `withClassNameMapping`  | Function to transform class names (e.g. for remapping legacy data).                                                                                   | `identity`                  |

### Sum Type Handling

Polymorphism (Sealed Traits) can be handled in three ways:

1.  **WrapperWithClassNameField** (Default):
    Wraps the data in an object keyed by the case class name.
    ```json
    { "Circle": { "radius": 10 } }
    ```

2.  **DiscriminatorField**:
    Adds a type tag field to the data itself.
    ```scala
    import zio.blocks.schema.bson._
    import zio.blocks.schema.bson.BsonSchemaCodec.SumTypeHandling

    BsonCodecDeriver.withSumTypeHandling(SumTypeHandling.DiscriminatorField("type"))
    ```
    ```json
    { "type": "Circle", "radius": 10 }
    ```

3.  **NoDiscriminator**:
    Tries to decode as every possible case until one succeeds. Useful for untagged unions.
    ```json
    { "radius": 10 }
    ```

### MongoDB ObjectId Support

MongoDB `ObjectId` is supported out of the box.

1.  **Automatic Detection**:
    If you use `ObjectIdSupport.objectIdSchema`, the codec automatically detects the type name `org.bson.types.ObjectId` and uses the native MongoDB ObjectId BSON type (12-byte binary) instead of a string:

    ```scala
    import org.bson.types.ObjectId
    import zio.blocks.schema._
    import zio.blocks.schema.bson.ObjectIdSupport._

    case class User(_id: ObjectId, name: String)
    object User {
      implicit val schema: Schema[User] = Schema.derived
    }
    // Result BSON: { "_id": ObjectId("..."), "name": "..." }
    ```

2.  **Manual Config**:
    `withNativeObjectId` controls how an `ObjectId` field whose schema is `ObjectIdSupport.objectIdSchema` is stored. It defaults to `true`, which stores native BSON ObjectIds. Set it to `false` to store and read the 24-character hex string instead. Import `ObjectIdSupport.objectIdSchema` in either case, as it supplies the schema.

## Modifiers

You can use standard ZIO Blocks Schema modifiers to control the BSON serialization.

### Renaming Fields and Cases

Use `@Modifier.rename` to change a field key, or the case name of a sealed-trait case, in the BSON document:

```scala
import zio.blocks.schema._

case class User(
  @Modifier.rename("user_name") name: String,
  @Modifier.rename("user_age") age: Int
)
// Result BSON: { "user_name": "Alice", "user_age": 30 }
```

### Transient Fields

Use `@Modifier.transient` to exclude a field from the BSON document.
- **Encoding:** The field is completely skipped.
- **Decoding:** The field is set to its default value (required) or ignored if optional.

In `Session`, the `cache` field is transient:

```scala
import zio.blocks.schema._

case class Session(
  id: String,
  @Modifier.transient cache: Map[String, Any] = Map.empty
)
// Encoding Session("123", Map(...)) -> { "id": "123" }
// Decoding { "id": "123" } -> Session("123", Map.empty)
```

### Aliases (Migration Support)

Use `@Modifier.alias` (often combined with `@rename`) on a case of a sealed trait to support multiple names during decoding. This is useful for migrating data without breaking compatibility:

```scala
import zio.blocks.schema._

sealed trait Shape

// Encodes as {"Round": {"r": 2}}
// Decodes {"Round": ...} or {"Circle": ...}
@Modifier.rename("Round")
@Modifier.alias("Circle")
case class Ring(r: Int) extends Shape
```

On a plain record, a class-level `@Modifier.rename` or `@Modifier.alias` has no effect, because the codec writes the fields of a record and not its class name. Put a rename on a field with `@Modifier.rename`, as shown above, and use `@Modifier.alias` only on sealed-trait cases.

## Supported Types

All 30 ZIO Blocks Schema primitive types are supported; the common ones map as follows:

-   `Boolean`, `Int` (Int32), `Long` (Int64), `Double`
-   `String`, `Char` (String)
-   `BigInt` (String), `BigDecimal` (Decimal128)
-   `UUID` (String)
-   `Instant`, `LocalDate`, `LocalDateTime` (String, in ISO-8601 form)
-   `Option`: `None` is stored as BSON `null` and `Some("x")` as the plain value `"x"`; a missing field, a `null` field and a plain value decode as `None` or `Some` respectively. The sum-type configuration does not apply to `Option`.
-   `Collections` (BSON Arrays)
-   `Maps` (BSON Documents)
-   `zio.blocks.schema.json.Json` (semantic BSON documents, arrays, and scalar values)

Semantic `Json` conversion preserves finite BSON double values except for signed zero, normalizes BSON signed zero to JSON zero, and rejects duplicate object field names that `BsonDocument` cannot represent.
