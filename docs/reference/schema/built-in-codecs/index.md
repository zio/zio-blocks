---
id: index
title: "Built-in Formats and Codecs"
sidebar_label: "Built-in Formats and Codecs"
---

ZIO Blocks Schema provides codec derivation for multiple serialization formats. Once you have a `Schema[A]`, formats can be passed to `Schema.derive`, while BSON is derived with `Schema[A].derive(BsonCodecDeriver)`. The older `BsonSchemaCodec.bsonCodec(schema)` API remains a compatibility facade. See the [Format documentation](../format.md) for details.

## Built-in Codecs

![Codec pipeline: Schema[A] derives a Deriver[XCodec], which builds an XCodec[A] that encodes to and decodes from a ByteBuffer or CharBuffer](./img/codec-pipeline-light.svg#gh-light-mode-only)
![Codec pipeline: Schema[A] derives a Deriver[XCodec], which builds an XCodec[A] that encodes to and decodes from a ByteBuffer or CharBuffer](./img/codec-pipeline-dark.svg#gh-dark-mode-only)

*`Schema#derive` takes a format, whose default deriver builds the codec, or a configured deriver; the codec then encodes to and decodes from bytes or text.*

Here's a summary of the codecs currently supported by ZIO Blocks. Most codecs provide a `BinaryFormat` or `TextFormat`; BSON provides a `Deriver` because it operates on native BSON readers, writers, and values. See the dedicated documentation for details:

| Derivation API      | Codec Type            | MIME Type             | Module                          | Documentation                   |
|---------------------|-----------------------|-----------------------|---------------------------------|---------------------------------|
| `JsonFormat`        | `JsonCodec[A]`        | `application/json`    | `zio-blocks-schema`             | [JSON](./json/index.md)         |
| `AvroFormat`        | `AvroCodec[A]`        | `application/avro`    | `zio-blocks-schema-avro`        | [Avro](./avro.md)               |
| `BsonCodecDeriver`  | `BsonCodec[A]`        | `application/bson`    | `zio-blocks-schema-bson`        | [BSON](./bson.md)               |
| `CsvFormat`         | `CsvCodec[A]`         | `text/csv`            | `zio-blocks-schema-csv`         | [CSV](./csv.md)                 |
| `MessagePackFormat` | `MessagePackCodec[A]` | `application/msgpack` | `zio-blocks-schema-messagepack` | [MessagePack](./messagepack.md) |
| `ThriftFormat`      | `ThriftCodec[A]`      | `application/thrift`  | `zio-blocks-schema-thrift`      | [Thrift](./thrift.md)           |
| `ToonFormat`        | `ToonCodec[A]`        | `text/toon`           | `zio-blocks-schema-toon`        | [TOON](./toon.md)               |
| `XmlFormat`         | `XmlCodec[A]`         | `application/xml`     | `zio-blocks-schema-xml`         | [XML](./xml.md)                 |
| `YamlFormat`        | `YamlCodec[A]`        | `application/yaml`    | `zio-blocks-schema-yaml`        | [YAML](./yaml.md)               |

The module names above are for Scala 3.9. On Scala 3.10 and newer, use the `zio-blocks-next-` modules instead, for example `zio-blocks-next-schema-yaml`, and add `scalacOptions += "-experimental"` (see [How to Add ZIO Blocks to Your Build](../../../getting-started/installation.md)).

## Supported Types

Most formats support the full set of ZIO Blocks Schema primitive types. Some formats have limitations:
- **CSV** supports only flat records and primitive types (no variants, `Option` fields, sequences, maps, or dynamic types)
- **XML** supports records, sequences, and variants with configurable discriminator strategies
- Other formats support all composite types listed below

For format-specific limitations, see the dedicated codec documentation.

**Numeric Types**:
- `Boolean`, `Byte`, `Short`, `Int`, `Long`, `Float`, `Double`, `Char`
- `BigInt`, `BigDecimal`

**Text Types**:
- `String`

**Special Types**:
- `Unit`, `UUID`, `Currency`

**Java Time Types**:
- `Instant`, `LocalDate`, `LocalTime`, `LocalDateTime`
- `OffsetTime`, `OffsetDateTime`, `ZonedDateTime`
- `Duration`, `Period`
- `Year`, `YearMonth`, `MonthDay`
- `DayOfWeek`, `Month`
- `ZoneId`, `ZoneOffset`

**Composite Types**:
- Records (case classes)
- Variants (sealed traits)
- Sequences (`List`, `Vector`, `Set`, `Array`, etc.)
- Maps (`Map[K, V]`)
- Options (`Option[A]`)
- Eithers (`Either[A, B]`)
- Wrappers (newtypes)

## Cross-Platform Support

| Format      | JVM | Scala.js |
|-------------|-----|----------|
| JSON        | ✓   | ✓        |
| TOON        | ✓   | ✓        |
| MessagePack | ✓   | ✓        |
| CSV         | ✓   | ✓        |
| XML         | ✓   | ✓        |
| YAML        | ✓   | ✓        |
| Avro        | ✓   | ✗        |
| Thrift      | ✓   | ✗        |
| BSON        | ✓   | ✗        |

## Error Handling

All formats return `Either[SchemaError, A]` for decoding operations. Errors include path information for debugging, showing exactly where in nested structures a decoding failure occurred. See individual codec documentation for format-specific error details.

## See Also

- [One Type, Many Formats](../../../guides/one-type-many-formats.md) - a tutorial that derives JSON, YAML, XML, TOON, MessagePack, Avro and CSV codecs from one `Schema` and round-trips a catalog through each.
