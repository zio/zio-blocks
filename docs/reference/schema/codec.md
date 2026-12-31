---
id: codec
title: "Codec"
---

`Codec[A]` is the base abstraction for encoding values of type `A` to bytes and decoding them back. It forms the foundation of ZIO Blocks' multi-format serialization system, enabling a single `Schema[A]` to derive codecs for JSON, Avro, TOON, MessagePack, Thrift, CSV, and other formats integrated through `Codec`/`Format`. BSON's `BsonCodec` is not a subtype of `codec.Codec` because it operates on native `BsonReader`, `BsonWriter`, and `BsonValue` APIs. It nevertheless participates in shared type-class derivation through `Schema[A].derive(BsonCodecDeriver)`; `BsonSchemaCodec` remains a compatibility facade.

## Overview

Every codec is built from two traits with one abstract method each:

```scala
trait Encoder[-A] {
  def encode(value: A): Array[Byte]
}

trait Decoder[+A] {
  def decode(input: Array[Byte]): Either[SchemaError, A]
}

trait Codec[A] extends Encoder[A] with Decoder[A]
```

- **`encode`** returns the encoded form of `value` as a new byte array.
- **`decode`** reads a byte array and returns either a `SchemaError` describing the failure or the decoded value.

Both traits provide defaulted overloads for zero-copy work: `Encoder#encodeTo` writes into a caller-provided `ByteSink`, `Encoder#encodeToChunk` returns a `Chunk[Byte]`, `Decoder#decode(input, from, to)` validates the slice bounds — a null array or an invalid range comes back as a `Left` — and then delegates to the protected `Decoder#decodeSlice`, which copies the slice by default, and `Decoder#decodeFrom` reads a `ByteSource`: on the last region it hands the borrowed range to `decodeSlice`, and otherwise the default copies the remaining regions and decodes them. Concrete codecs may override `encodeTo`, `encodeToChunk`, `decodeSlice` and `decodeFrom` to avoid the copy or stream across regions; the abstract contract stays byte-array based.

NIO convenience overloads (`ByteBuffer`, `InputStream`, `String`, and so on) live only on the concrete format codecs such as `JsonCodec` or `CsvCodec`, not on `Encoder`, `Decoder` or `Codec` themselves.

End users rarely interact with `Codec` directly. Instead, they work with format-specific subclasses like `JsonCodec[A]` or `ToonCodec[A]`, which add convenience methods for common input/output types.

Given a `Schema[A]`, you can derive a codec for any supported format by calling `Schema[A].derive(format)`, which uses the `Deriver` associated with that format to generate the appropriate codec instance. For example, to derive a JSON codec:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

case class Person(name: String, age: Int)

object Person {
  // Derive a schema for Person (required for codec derivation)
  implicit val schema: Schema[Person] = Schema.derived
   // Derive a JSON codec from the schema 
  val codec: JsonCodec[Person] = schema.derive(JsonFormat)
}

// Encode
val bytes: Array[Byte] = Person.codec.encode(Person("Alice", 30))

// Decode
val result: Either[SchemaError, Person] = Person.codec.decode(bytes)
```

## Installation

To include the base schema module with JSON support, add the following dependency to your `build.sbt`:

```scala
// ZIO Blocks schema module
libraryDependencies += "dev.zio" %% "zio-blocks-schema" % "@VERSION@"
```

Additional format modules are separate artifacts:

```scala
// ZIO Blocks schema avro module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-avro"        % "@VERSION@"
// ZIO Blocks schema bson module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-bson"        % "@VERSION@"
// ZIO Blocks schema csv module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-csv"         % "@VERSION@"
// ZIO Blocks schema messagepack module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-messagepack" % "@VERSION@"
// ZIO Blocks schema thrift module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-thrift"      % "@VERSION@"
// ZIO Blocks schema toon module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-toon"        % "@VERSION@"
// ZIO Blocks schema xml module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-xml"         % "@VERSION@"
// ZIO Blocks schema yaml module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-yaml"        % "@VERSION@"
```

For cross-platform projects (Scala.js):

```scala
// ZIO Blocks schema module
libraryDependencies += "dev.zio" %%% "zio-blocks-schema" % "@VERSION@"
```

Supported Scala versions: 2.13.x and 3.x.

## Encoder, Decoder and Codec

The codec system in ZIO Blocks is organized as a layered hierarchy, and every codec works on bytes:

```
Encoder[-A]  — encode(value): Array[Byte]
Decoder[+A]  — decode(input: Array[Byte]): Either[SchemaError, A]
└── Codec[A] extends Encoder[A] with Decoder[A]
    ├── AvroCodec[A]
    ├── CsvCodec[A]
    ├── JsonCodec[A]
    ├── MessagePackCodec[A]
    ├── ThriftCodec[A]
    ├── ToonCodec[A]
    ├── XmlCodec[A]
    └── YamlCodec[A]
```

`Encoder` is contravariant and `Decoder` covariant, so a `Codec[A]` fits wherever an `Encoder[Supertype]` or `Decoder[Subtype]` is expected. BSON extends none of them: its `BsonCodec` is a pair of a BSON encoder and a BSON decoder.

All built-in codecs, text formats included, encode to and decode from `Array[Byte]`. The JSON, Avro, TOON, MessagePack, Thrift, XML and YAML codecs operate on UTF-8 or binary bytes; the CSV codec, `CsvCodec`, encodes one row to UTF-8 bytes and reads them back. NIO convenience overloads (`ByteBuffer`, streams) are declared on the concrete format codecs where a format offers them, never on the unified traits.

To add a format of your own, extend `Codec[A]`; [How to Write a Codec for a New Wire Format](../../guides/write-a-codec-for-a-new-wire-format.md) builds a `Codec` and its deriver step by step.

Earlier releases exposed `BinaryCodec[A]` over `ByteBuffer` and `TextCodec[A]` over `CharBuffer`, with matching `BinaryFormat` and `TextFormat`. Every codec now extends `Codec[A]` and every format is a `Format[TC]`; NIO overloads remain on the concrete codecs. The standalone `schema-examples` builds are pinned to the released 0.0.58 artifacts and can still use those older types.

## Byte Sinks and Sources

Two small types let callers that already hold a buffer skip the intermediate array:

- **`ByteSink`** — a mutable output buffer that exposes its backing `array`, `position` and `limit`. `Encoder#encodeTo` writes into it: an encoder either copies with `sink.write(bytes, offset, length)`, or writes directly into `sink.array` between `position` and `limit` and calls `commit` with the new absolute position, calling `ensureWritable(n)` first when it needs room. `ByteSink.growing(initialCapacity)` creates a reusable sink that doubles its array as needed: call `reset()` before each value and `toArray` for the bytes written since the reset. See [Bytes](../bytes.md) for the fixed, chunked, and flushing sinks.
- **`ByteSource`** — a forward-only sequence of borrowed regions; `ByteSource(array, from, to)` is a single-region source over `[from, to)`. `Decoder#decodeFrom` reads the current region in place when it is the last one, or copies the remaining regions by default; codecs such as JSON and Avro stream across regions without materializing the whole input. The decoder must not modify the array or keep the source after the call returns. See [Bytes](../bytes.md) for chunk and stream factories.

```scala mdoc:compile-only
import zio.blocks.bytes.{ByteSink, ByteSource}
import zio.blocks.schema._
import zio.blocks.schema.json._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(JsonFormat)

// Encode into a reusable growing sink
val sink = ByteSink.growing(256)
codec.encodeTo(Person("Alice", 30), sink)
val written: Array[Byte] = sink.toArray // call sink.reset() before the next value

// Decode from a borrowed range
val source = ByteSource(written, 0, written.length)
val person: Either[SchemaError, Person] = codec.decodeFrom(source)
```

## Deriving Codecs

### Using Schema.derive

The primary way to obtain a codec is through `Schema[A].derive`:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

// Pass a Format object to get a codec for that format
val jsonCodec: JsonCodec[Person] = Schema[Person].derive(JsonFormat)
```

This works with any format:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._
import zio.blocks.schema.toon._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val jsonCodec = Schema[Person].derive(JsonFormat)
val toonCodec = Schema[Person].derive(ToonFormat)
```

### Using Schema.deriving for Customization

For more control over the derived codec, use `deriving` to get a `DerivationBuilder`. This lets you override instances for specific substructures or inject modifiers before finalizing:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

case class Person(name: String, age: Int)
object Person extends CompanionOptics[Person] {
  implicit val schema: Schema[Person] = Schema.derived
  val name = $(_.name)
  val age  = $(_.age)
}

// Override the codec for the "name" field
val customNameCodec = new JsonCodec[String] {
  def decodeValue(in: JsonReader): String = in.readString()
  def encodeValue(x: String, out: JsonWriter): Unit = out.writeVal(x.toUpperCase)
}

val codec: JsonCodec[Person] = Schema[Person]
  .deriving(JsonFormat.deriver)
  .instance(Person.name, customNameCodec)
  .derive
```

To apply the same override to every codec you derive, register it on the deriver instead (see [Overriding a Type on a Deriver](#overriding-a-type-on-a-deriver)).

### Using Schema#decode and Schema#encode

`Schema` also provides `decode` and `encode` methods that internally call `derive` (with caching) and then delegate to the codec. Both work on byte arrays:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._
import java.nio.charset.StandardCharsets

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

// Encode directly from Schema: returns the encoded bytes
val bytes: Array[Byte] = Schema[Person].encode(JsonFormat)(Person("Alice", 30))
val json = new String(bytes, StandardCharsets.UTF_8) // {"name":"Alice","age":30}

// Decode directly from Schema
val result: Either[SchemaError, Person] = Schema[Person].decode(JsonFormat)(bytes)

// Decode a slice of the array
val sliced: Either[SchemaError, Person] = Schema[Person].decodeRange(JsonFormat)(bytes, 0, bytes.length)

// Decode a borrowed range without copying
val source = zio.blocks.bytes.ByteSource(bytes, 0, bytes.length)
val fromSource: Either[SchemaError, Person] = Schema[Person].decodeFrom(JsonFormat)(source)
```

### Using a Deriver Directly

Each `Format` object contains a `Deriver[TC]` that can also be passed to `derive`:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

// These are equivalent:
val codec1 = Schema[Person].derive(JsonFormat)
val codec2 = Schema[Person].derive(JsonFormat.deriver)
```

Passing a `Deriver` directly is useful when working with custom or configured derivers (see [Configuring Codecs](#configuring-codecs)).

### Overriding a Type on a Deriver

`Deriver#withInstance` returns a new `Deriver[TC]` that uses a codec you supply wherever a given type appears, at any depth, and derives everything else as before. Use it when the same override must apply to every codec derived through that deriver.

`DerivationBuilder#instance` (see [Using Schema.deriving for Customization](#using-schemaderiving-for-customization)) changes a single `DerivationBuilder#derive` call, so an override that every type needs, such as money written as a JSON string to keep its precision in JavaScript clients, would have to be repeated for each type. An `implicit` codec in scope doesn't help either: derivation never searches for codec implicits. `Deriver#withInstance` registers the override once on the deriver instead:

| Situation                                                    | Right choice                                    |
|--------------------------------------------------------------|-------------------------------------------------|
| One override for a single derived codec                      | `Schema[A].deriving(deriver).instance(...)`     |
| The same override in every codec derived through a deriver   | `deriver.withInstance(...)`                     |

`Deriver#withInstance` has two overloads, one for every occurrence of a type and one for a single field of a parent type, and `Deriver#withModifier` has matching ones:

```scala
trait Deriver[TC[_]] {
  final def withInstance[A](instance: => TC[A])(implicit typeId: TypeId[A]): Deriver[TC]
  final def withInstance[A, B](typeId: TypeId[A], termName: String, instance: => TC[B]): Deriver[TC]
  final def withModifier[A](typeId: TypeId[A], modifier: Modifier.Reflect): Deriver[TC]
  final def withModifier[A](typeId: TypeId[A], termName: String, modifier: Modifier.Term): Deriver[TC]
}
```

The following billing service writes every `BigDecimal` as a JSON string, in invoices and in the line items nested inside them, and renames one field:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.derive.Deriver
import zio.blocks.schema.json._
import zio.blocks.typeid.TypeId

case class LineItem(sku: String, unitPrice: BigDecimal, quantity: Int)
object LineItem {
  implicit val schema: Schema[LineItem] = Schema.derived
}

case class Invoice(number: String, total: BigDecimal, items: List[LineItem])
object Invoice {
  implicit val schema: Schema[Invoice] = Schema.derived
}

val moneyAsString: JsonCodec[BigDecimal] = new JsonCodec[BigDecimal] {
  def decodeValue(in: JsonReader): BigDecimal = {
    val s = in.readString()
    try BigDecimal(s)
    catch { case _: NumberFormatException => error(s"expected a decimal string, got: $s") }
  }

  def encodeValue(x: BigDecimal, out: JsonWriter): Unit =
    out.writeVal(x.bigDecimal.toPlainString)
}

val billingDeriver: Deriver[JsonCodec] =
  JsonCodecDeriver
    .withFieldNameMapper(NameMapper.SnakeCase)
    .withInstance[BigDecimal](moneyAsString)
    .withModifier(TypeId.of[Invoice], "number", Modifier.rename("invoice_no"))

val invoiceCodec: JsonCodec[Invoice]   = Schema[Invoice].deriving(billingDeriver).derive
val lineItemCodec: JsonCodec[LineItem] = Schema[LineItem].deriving(billingDeriver).derive
```

`Deriver#withInstance[A]` finds the type through an implicit `TypeId[A]`, which ZIO Blocks provides for built-in types. Keep these points in mind:

- `Deriver#withInstance` and `Deriver#withModifier` return a plain `Deriver[TC]`, so call format options such as `JsonCodecDeriver#withFieldNameMapper` first, as above, and the overrides last.
- The field-level overload doesn't check at compile time that the codec's type matches the field's type.
- When the deriver and a `DerivationBuilder` override the same type or field, the deriver's override wins.
- `toJsonString` and `fromJson` always use the default codec from `Schema#jsonCodec`, so call `JsonCodec#encodeToString` and `JsonCodec#decode` on the codec derived through your deriver.

See also: [Customizing Derivation with Instance and Modifier Overrides](./type-class-derivation.md#customizing-derivation-with-instance-and-modifier-overrides) for every override and its resolution order, and the guide [How to Override the Codec for One Type Everywhere](../../guides/override-codec-for-one-type.md) for a step-by-step walkthrough. For decoding and encoding speed, see [How to Tune JSON Encoding and Decoding for Throughput](../../guides/tune-json-throughput.md).

## Convenience Methods on Format-Specific Codecs

While the base `Encoder` and `Decoder` traits define only `encode(value): Array[Byte]` and `decode(input): Array[Byte]`, format-specific subclasses like `JsonCodec` and `ToonCodec` add convenience overloads for common I/O types.

### JsonCodec Convenience Methods

`JsonCodec[A]` provides the following overloads beyond the base byte-array API:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(JsonFormat)
val person = Person("Alice", 30)

// Array[Byte]
val bytes: Array[Byte] = codec.encode(person)
val fromBytes1: Either[SchemaError, Person] = codec.decode(bytes)
val fromBytes2: Either[SchemaError, Person] = codec.decode(bytes, 0, bytes.length)

// String
val jsonStr: String = codec.encodeToString(person)
val fromStr: Either[SchemaError, Person] = codec.decode("""{"name":"Alice","age":30}""")

// InputStream / OutputStream
import java.io.{ByteArrayInputStream, ByteArrayOutputStream}

val os = new ByteArrayOutputStream()
codec.encode(person, os)

val is = new ByteArrayInputStream(os.toByteArray)
val fromStream: Either[SchemaError, Person] = codec.decode(is)
```

### ToonCodec Convenience Methods

`ToonCodec[A]` provides the same set of overloads:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.toon._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(ToonFormat)
val person = Person("Alice", 30)

// Array[Byte]
val bytes: Array[Byte] = codec.encode(person)
val fromBytes: Either[SchemaError, Person] = codec.decode(bytes)

// String
val toonStr: String = codec.encodeToString(person)
val fromStr: Either[SchemaError, Person] = codec.decode("name: Alice\nage: 30")
```

### Summary of Convenience Methods

Concrete format codecs (JSON, TOON, MessagePack, Avro, Thrift) expose the following methods (availability may vary by format):

| Method                                                                   | Description                                      |
|--------------------------------------------------------------------------|--------------------------------------------------|
| `encode(value): Array[Byte]`                                             | Encode to a byte array                           |
| `decode(input: Array[Byte]): Either[SchemaError, A]`                     | Decode from a byte array                         |
| `decode(input: Array[Byte], from: Int, to: Int): Either[SchemaError, A]` | Decode from a byte array slice (validates the range) |
| `encode(value, output: ByteBuffer): Unit`                                | Encode into a `ByteBuffer`                       |
| `decode(input: ByteBuffer): Either[SchemaError, A]`                      | Decode from a `ByteBuffer`                       |
| `encode(value, output: OutputStream): Unit`                              | Encode into an `OutputStream` (JSON, TOON, Avro) |
| `decode(input: InputStream): Either[SchemaError, A]`                     | Decode from an `InputStream` (JSON, TOON, Avro)  |
| `encodeToString(value): String`                                          | Encode to a `String` (JSON, TOON)                |
| `decode(input: String): Either[SchemaError, A]`                          | Decode from a `String` (JSON, TOON)              |

The `String`-based methods are available on text-oriented codecs (JSON, TOON) but not on purely binary formats like Avro or Thrift.

## Configuring Codecs

Format-specific derivers support configuration options that control encoding behavior. Instead of passing a `Format` object to `derive`, you pass a configured `Deriver`:

### JSON Configuration

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

case class Person(
  firstName: String,
  lastName: String,
  middleName: Option[String] = None
)

object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val customDeriver = JsonCodecDeriver
  .withFieldNameMapper(NameMapper.SnakeCase)
  .withTransientNone(true)
  .withRejectExtraFields(true)

val codec = Schema[Person].derive(customDeriver)

// Encodes as: {"first_name":"Alice","last_name":"Smith"}
// (middleName omitted because it is None and transientNone is true)
val json = codec.encodeToString(Person("Alice", "Smith"))
```

| Option                          | Description                                            | Default    |
|---------------------------------|--------------------------------------------------------|------------|
| `withFieldNameMapper`           | Transform field names (Identity, SnakeCase, KebabCase) | `Identity` |
| `withCaseNameMapper`            | Transform variant/case names                           | `Identity` |
| `withDiscriminatorKind`         | ADT discriminator style (Key, Field, None)             | `Key`      |
| `withRejectExtraFields`         | Error on unknown fields during decoding                | `false`    |
| `withEnumValuesAsStrings`       | Encode enum values as strings                          | `true`     |
| `withTransientNone`             | Omit `None` values from output                         | `true`     |
| `withTransientEmptyCollection`  | Omit empty collections from output                     | `true`     |
| `withTransientDefaultValue`     | Omit fields with default values                        | `true`     |
| `withRequireOptionFields`       | Require optional fields in input                       | `false`    |
| `withRequireCollectionFields`   | Require collection fields in input                     | `false`    |
| `withRequireDefaultValueFields` | Require fields with defaults in input                  | `false`    |

### TOON Configuration

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.toon._

case class Person(
  firstName: String,
  lastName: String
)

object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val customDeriver = ToonCodecDeriver
  .withFieldNameMapper(NameMapper.SnakeCase)
  .withArrayFormat(ArrayFormat.Tabular)
  .withDiscriminatorKind(DiscriminatorKind.Field("type"))

val codec = Schema[Person].derive(customDeriver)
```

## Error Handling

All `decode` operations return `Either[SchemaError, A]`. `SchemaError` includes path information that pinpoints where in the data structure decoding failed:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

case class Address(street: String, city: String)

object Address {
  implicit val schema: Schema[Address] = Schema.derived
}

case class Person(name: String, address: Address)

object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(JsonFormat)

// Missing required field
val result = codec.decode("""{"name":"Alice","address":{}}""")

result match {
  case Right(person) => println(person)
  case Left(error)   => error.errors.foreach(e => println(s"Error: ${e.message}"))
}
```
