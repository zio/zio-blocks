---
id: format
title: "Format Type"
sidebar_label: "Format"
---

A `Format` is an abstraction that bundles together everything needed to serialize and deserialize data in a specific format (JSON, Avro, MessagePack, etc.). It unifies metadata related to serialization formats, such as MIME type and codec deriver, in a single place.

## Overview

The `Format` class defines the structure for any serialization format. Each format bundles a codec type `TC` (whose codecs are `Codec[A]`s), a MIME type, and the deriver used to generate codecs from schemas:

```scala mdoc:compile-only
import zio.blocks.schema.codec.Codec
import zio.blocks.schema.derive.Deriver

abstract class Format[TC[A] <: Codec[A]](val mimeType: String, val deriver: Deriver[TC]) {
  type TypeClass[A] = TC[A]
}
```

This design allows for a consistent API across different formats when deriving codecs from schemas. Having MIME type information helps with runtime content negotiation and format routing, for example in HTTP servers or message queues.

## Using a Format

You can easily call [`Schema[A].derive(format)`](./type-class-derivation.md#using-the-deriver-to-derive-type-class-instances) for any format that implements the `Format` trait to obtain a codec that can encode and decode values of type `A` according to that format's rules:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.toon._

case class Person(name: String, age: Int)

object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(ToonFormat)
val bytes: Array[Byte] = codec.encode(Person("Alice", 30))
val decoded: Either[SchemaError, Person] = codec.decode(bytes)
```

## Format Categories

Every format extends `Format` directly with its codec type: `abstract class Format[TC[A] <: Codec[A]](mimeType: String, deriver: Deriver[TC])`. Its codecs always encode to and decode from `Array[Byte]`, so one `Schema#encode`/`Schema#decode` API serves every format, text ones included — the CSV codec returns UTF-8 bytes for a row.

### Example: JsonFormat

The `JsonFormat` represents JSON serialization: its codec type is `JsonCodec`, its MIME type is `application/json`, and the deriver for generating codecs from schemas is `JsonCodecDeriver`:

```scala mdoc:compile-only
import zio.blocks.schema.json._

object MyJsonFormat extends zio.blocks.schema.codec.Format[JsonCodec]("application/json", JsonCodecDeriver)
```

## Defining a Custom Format

To add a new serialization format, define a codec base class that extends `Codec`, a `Deriver` that builds those codecs from a schema, and a `Format` singleton that ties them to a MIME type:

```scala mdoc:compile-only
import zio.blocks.schema.codec.{Codec, Format}
import zio.blocks.schema.derive.Deriver

// The codec type of the format: every codec the deriver builds extends it
abstract class MyCodec[A] extends Codec[A]

// One method per kind of schema node: primitive, record, variant, sequence, map, wrapper and dynamic value
lazy val myDeriver: Deriver[MyCodec] = ???

object MyFormat extends Format[MyCodec]("application/x-myformat", myDeriver)
```

`MyFormat` then works wherever a built-in format does, as in `Schema[A].derive(MyFormat)` and `Schema#decode(MyFormat)`. The guide [How to Write a Codec for a New Wire Format](../../guides/write-a-codec-for-a-new-wire-format.md) implements every `Deriver` method for a small binary format, with decode errors that carry a path, and [Type-class Derivation](./type-class-derivation.md) explains each method's parameters.

## Available Formats

ZIO Blocks provides multiple built-in formats. See the [Built-in Formats and Codecs](./built-in-codecs/index.md) section for a complete list of supported serialization formats and their respective codec modules.

## See Also

- [One Type, Many Formats](../../guides/one-type-many-formats.md) - a tutorial that derives several built-in formats from one `Schema` and round-trips data through each.
- [Built-in Formats and Codecs](./built-in-codecs/index.md) - every built-in format with its codec type and module.
