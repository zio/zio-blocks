---
id: db-codec
title: "DbCodec"
description: "Reference for DbCodec[A], the foundational bidirectional codec between Scala values and database columns in the sql module."
keywords:
  - "DbCodec Schema derivation"
  - "Bidirectional Column Codec"
  - "JDBC Row Mapping"
  - "DbResultReader DbParamWriter"
  - "JSONB Column Encoding"
  - "Opaque Type Codec"
  - "SQL Module Codec"
---

`DbCodec[A]` is a bidirectional codec between a Scala value of type `A` and one or more database columns. Every read-side operation — fetching rows from a result set — and every write-side operation — binding parameters to a prepared statement — flows through a `DbCodec`. It is the foundational type in the `sql` module: [`Frag`](./frag.md) uses it to decode query results, [`Table`](./table.md) carries it as column metadata, and [`Repo`](./repo.md) relies on it to map entity rows to and from the database.

Key properties:
- **Bidirectional** — the same type handles both encoding (write) and decoding (read), keeping the two directions in sync.
- **Multi-column** — a single codec spans any number of database columns; a case class codec produces one column per field.
- **Label-based and positional** — `readValue` supports order-independent decoding by column label or fast 1-based positional access per the JDBC convention.
- **Schema-driven** — `DbCodec.derived` and `DbCodecDeriver` produce codecs automatically from a `Schema[A]` at compile time, with no runtime reflection.
- **Explicit about `NULL`** — `Option[A]` and `Maybe[A]` codecs read SQL `NULL` as `None` and `Maybe.absent`. Non-optional types do not all reject it: `BigDecimal` and a derived `Char` field throw `IllegalStateException`, but in 0.0.56 a `String` or `Instant` reads `NULL` as `null` and the numeric types and `Boolean` read it as `0` and `false`, a known bug (see [Reading SQL `NULL`](#reading-sql-null)). Map every nullable column to `Option`, except a decimal one: in 0.0.56, `Option[BigDecimal]` also throws on `NULL`.

## Core API

```scala
import zio.blocks.sql.{DbResultReader, DbParamWriter, DbValue}
import zio.blocks.schema.derive.DerivationBuilder

trait DbCodec[A] {
  // Column inspection
  def columns: IndexedSeq[String]
  def columnCount: Int

  // Read operations
  def readValue(reader: DbResultReader, startIndex: Int): A
  def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A

  // Write operations
  def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit
  def toDbValues(value: A): IndexedSeq[DbValue]

  // Transformation
  def transform[B](read: A => B)(write: B => A): DbCodec[B]
}

object DbCodec {
  // Automatic derivation from Schema[A]
  inline given derived[A]: DbCodec[A]
  inline given derivedOpaque[A]: DbCodec[A]

  // Customize derivation
  inline def builder[A]: DerivationBuilder[DbCodec, A]
  inline def derivedWith[A](
    configure: DerivationBuilder[DbCodec, A] => DerivationBuilder[DbCodec, A]
  ): DbCodec[A]

  // Retrieval
  def apply[A](implicit codec: DbCodec[A]): DbCodec[A]

  // Built-in instances
  // given instances for: Int, Long, String, Boolean, Double, Float, Short, Byte,
  //                      BigDecimal, Instant, UUID, ...
}
```

Codecs for JSON/JSONB columns, type conversions, and specialized encoding strategies are also available through additional companion object methods and instances.

## Usage

The following example shows the core lifecycle of a `DbCodec`: deriving one automatically, inspecting its column metadata, encoding a value, handling nullable columns, and adapting the codec to a newtype:

```scala mdoc:reset
import zio.blocks.schema.Schema
import zio.blocks.sql._

// Derive a codec automatically — field names map to snake_case columns by default
case class User(id: Int, name: String, email: Option[String]) derives DbCodec
```

```scala mdoc:silent
val codec = DbCodec[User]
```

```scala mdoc
codec.columns
codec.columnCount

// Encode a value for use as SQL parameters
val params = codec.toDbValues(User(1, "Alice", Some("alice@example.com")))

// None encodes as SQL NULL
val nullParams = codec.toDbValues(User(2, "Bob", None))

// Adapt any codec to a newtype with transform — no full Schema needed
case class UserId(value: Int)
```

```scala mdoc:silent
val userIdCodec: DbCodec[UserId] = DbCodec[Int].transform(UserId(_))(_.value)
```

```scala mdoc
userIdCodec.columns
userIdCodec.toDbValues(UserId(42))
```

## Construction / Creating Instances

We can obtain a `DbCodec[A]` in several ways: automatic schema derivation (the most common path), structured derivation with field-level overrides, JSONB wrapping for complex types, opaque-type support, and manual composition.

### `DbCodec.derived` — Automatic schema-driven derivation

`DbCodec.derived` is a Scala 3 `inline given` that produces a `DbCodec[A]` by internally deriving `Schema[A]` and running it through `DbCodecDeriver`. Because it derives `Schema` itself, no explicit `Schema` needs to be in scope. It also enables the Scala 3 `derives` clause.

```scala
object DbCodec {
  inline given derived[A]: DbCodec[A]
}
```

The two most common spellings are the `derives` clause on the case class and explicit summoning:

```scala mdoc:invisible
// sql-zio is on the docs classpath: `import zio.blocks.sql._` above brings its
// subpackage `zio` into scope; restore the root package for the self-contained blocks below
import _root_.zio
```

```scala mdoc:compile-only
import zio.blocks.sql._

// Option 1: derives clause
case class Product(sku: String, price: BigDecimal, inStock: Boolean) derives DbCodec

// Option 2: explicit given
case class Category(id: Int, name: String)
given DbCodec[Category] = DbCodec.derived

// Columns follow the default SqlNameMapper (SnakeCase):
// Product → "sku", "price", "in_stock"
// Category → "id", "name"
```

`DbCodec.derived` delegates to `DbCodecDeriver`, which handles primitives, case classes, enums, sealed traits, `Option`/`Maybe` fields, and JSONB-encoded complex fields. Enum and sealed-trait variants serialize to their name as a `String` column unless annotated with `@Modifier.rename`.

:::tip
For case classes with fields that need custom codecs or name overrides, prefer `DbCodec.derivedWith` so you can supply those overrides through the `DerivationBuilder` API.
:::

### `DbCodec.derivedWith` — Derivation with field-level overrides

`DbCodec.derivedWith` derives a `DbCodec[A]` and applies caller-supplied overrides before finalizing the codec. This is the right choice when a specific field needs a custom codec — for example, a JSON-encoded value type or a field stored in a non-default format.

```scala
object DbCodec {
  inline def derivedWith[A](
    configure: DerivationBuilder[DbCodec, A] => DerivationBuilder[DbCodec, A]
  ): DbCodec[A]
}
```

The configure function receives a `DerivationBuilder[DbCodec, A]` and returns a modified one. We call `DerivationBuilder#instance` to attach a custom `DbCodec` for a specific field, identified by the enclosing type's `TypeId` and the field name:

```scala mdoc:reset
import zio.blocks.schema.Schema
import zio.blocks.typeid.TypeId
import zio.blocks.sql._

case class Tags(values: List[String])
object Tags { implicit val schema: Schema[Tags] = Schema.derived }

case class Product(id: Int, tags: Tags)
object Product { implicit val schema: Schema[Product] = Schema.derived }
```

```scala mdoc:silent
// tags is stored as a JSON string in the "tags" column
val tagsCodec: DbCodec[Tags] =
  DbCodec[String].transform(json => Tags(json.split(",").toList))(_.values.mkString(","))

val productCodec: DbCodec[Product] =
  DbCodec.derivedWith[Product](
    _.instance(TypeId.of[Product], "tags", tagsCodec)
  )
```

```scala mdoc
productCodec.columns
productCodec.columnCount
```

The `DbCodec.derivedWith` form of `instance(parentTypeId, fieldName, codec)` overrides single-column fields and nested record fields; a nested record field no longer silently falls back to JSONB when an override is supplied. The type-level `instance(typeId, codec)` overload also reaches nested record fields. A `given DbCodec[FieldType]` in scope is not consulted automatically for a field; a `given DbCodec[A]` for the whole row **is** used by `Table.derived`/`Repo.derived` — see [DbCodecDeriver](./db-codec-deriver.md#field-codec-overrides).

### `DbCodec.jsonb` — JSONB column codec

`DbCodec.jsonb` creates a `DbCodec[A]` that stores and retrieves a value of type `A` as a JSON document in a single column. It emits `DbValue.DbJsonb`, which `SqlDialect` maps to `JSONB` on PostgreSQL and `TEXT` on SQLite; PostgreSQL binds it with `Types.OTHER`, so a `jsonb` column needs no `stringtype=unspecified`. Two overloads are available: one using an implicit `JsonCodec[A]` for the encode/decode pair, and one accepting explicit functions.

```scala
object DbCodec {
  def jsonb[A](using jsonCodec: JsonCodec[A]): DbCodec[A]
  def jsonb[A](encode: A => String, decode: String => A): DbCodec[A]
}
```

The first overload requires a `JsonCodec[A]` (`zio.blocks.schema.json.JsonCodec`) in implicit scope:

```scala mdoc:reset
import zio.blocks.schema.Schema
import zio.blocks.schema.json.{JsonCodec, JsonCodecDeriver}
import zio.blocks.sql._

case class Address(street: String, city: String)
object Address {
  implicit val schema: Schema[Address]         = Schema.derived
  implicit val jsonCodec: JsonCodec[Address] = schema.deriving(JsonCodecDeriver).derive
}
```

```scala mdoc:silent
// Address is stored as a JSON string in a single TEXT/JSONB column
val codec: DbCodec[Address] = DbCodec.jsonb[Address]
```

```scala mdoc
codec.columns
codec.toDbValues(Address("Main St", "NYC"))
```

A decode failure reports the offending column (and 1-based index) and the schema error, including its path, for example `JSONB decode error at column 'embedding' (index 2): ...`. The payload is not included, so the exception is safe to log. This makes the common "a driver-specific column is being decoded as JSONB" mistake identifiable from the exception alone. Callers that can propagate failure as a value can use the in-package `decodeJsonbEither` step instead.

Use the two-argument overload when you supply custom encode/decode logic instead of relying on `JsonCodec`:

```scala mdoc
case class Point(x: Double, y: Double)
```

```scala mdoc:silent
// Custom JSON encoding using a hand-rolled format
val pointCodec: DbCodec[Point] = DbCodec.jsonb[Point](
  p => s"${p.x},${p.y}",
  s => { val parts = s.split(","); Point(parts(0).toDouble, parts(1).toDouble) }
)
```

```scala mdoc
pointCodec.toDbValues(Point(1.0, 2.0))
```

### `DbCodec.jsonbOption` — Nullable JSONB column codec

`DbCodec.jsonbOption` creates a `DbCodec[Option[A]]` that stores `Some(a)` as a JSON string and `None` as SQL `NULL`. Like `jsonb`, it has an implicit `JsonCodec[A]` overload and a two-argument overload:

```scala
object DbCodec {
  def jsonbOption[A](using jsonCodec: JsonCodec[A]): DbCodec[Option[A]]
  def jsonbOption[A](encode: A => String, decode: String => A): DbCodec[Option[A]]
}
```

The codec delegates to `DbCodec[Option[String]]` and applies the JSON encode/decode on the inner `String`, so `NULL` detection uses the underlying `Option[String]` codec's standard null handling:

```scala mdoc:silent
// Assume JsonCodec[Address] is in scope from the previous example
val nullableCodec: DbCodec[Option[Address]] = DbCodec.jsonbOption[Address]
```

```scala mdoc
nullableCodec.toDbValues(Some(Address("Elm St", "LA")))

nullableCodec.toDbValues(None)
```

### `DbCodec.arrayOf` — SQL array columns

A sequence field in a derived record falls back to a single JSONB column (see [DbCodecDeriver](./db-codec-deriver.md)). When the database column is a real SQL array, build an explicit array codec instead:

```scala
object DbCodec {
  def arrayOf[A](
    elementCodec: DbCodec[A],
    sqlElementType: String
  )(using scala.reflect.ClassTag[A]): DbCodec[Array[A]]
}
```

Reads call `DbResultReader#getArrayObjects` and decode every element through `elementCodec`; writes call `DbParamWriter#setArray` with `sqlElementType` (the name passed to `Connection.createArrayOf`). A SQL `NULL` array decodes to `null`, and the element codec must occupy exactly one column.

```scala mdoc:compile-only
import _root_.zio
import zio.blocks.sql._

val tagsCodec: DbCodec[Array[String]]   = DbCodec.arrayOf(DbCodec[String], "varchar")
val idsCodec: DbCodec[Array[Int]]       = DbCodec.arrayOf(DbCodec[Int], "integer")
val uuidCodec: DbCodec[java.util.UUID] =
  DbCodec[String].transform[java.util.UUID](java.util.UUID.fromString)(_.toString)
val uuidsCodec: DbCodec[Array[java.util.UUID]] = DbCodec.arrayOf(uuidCodec, "uuid")
```

Wrap the array codec in a field-level override when a record field is a SQL array:

```scala mdoc:compile-only
import _root_.zio
import zio.blocks.schema.Schema
import zio.blocks.typeid.TypeId
import zio.blocks.sql._

case class Product(id: Int, tags: Array[String])
object Product { implicit val schema: Schema[Product] = Schema.derived }

val codec: DbCodec[Product] =
  DbCodec.derivedWith[Product](
    _.instance(TypeId.of[Product], "tags", DbCodec.arrayOf(DbCodec[String], "varchar"))
  )
```

The `sql` module's unit tests exercise this at the codec/JDBC-adapter level. `PgArrayCodecSpec` performs a real `varchar[]`/`integer[]` round trip against PostgreSQL when `PG_ARRAY_INTEGRATION=1` is set (manual integration run).

### `DbCodec.derivedOpaque` — Opaque type derivation

`DbCodec.derivedOpaque` is a lower-priority `inline given` that produces a `DbCodec[A]` for Scala 3 opaque types by reusing the codec of the underlying type. Declare it by name: `given DbCodec[PartNumber] = DbCodec.derivedOpaque[PartNumber]`. Summoning `DbCodec[PartNumber]` without that given does not select it, because the compiler picks `DbCodec.derived`, which reads the underlying value directly and never calls the companion's `apply`; this is a known bug in 0.0.56.

```scala
object DbCodec {
  inline given derivedOpaque[A]: DbCodec[A]
}
```

For the decode direction the opaque type's companion `apply` is called. For the encode direction, if the opaque type is declared as a subtype of its underlying type (`opaque type T <: U = U`), the value is used directly; otherwise the companion must expose an `unwrap` method. With the given declared, a read that the companion's `apply` rejects fails. The opaque type lives in its own object, so the alias stays opaque where the given is declared:

```scala mdoc:reset
import scala.util.Try
import zio.blocks.sql._

object Ids {
  opaque type PartNumber <: String = String
  object PartNumber {
    def apply(value: String): PartNumber = {
      require(value.startsWith("PN-"), "not a product id: " + value)
      value
    }
  }
}
import Ids.PartNumber

given DbCodec[PartNumber] = DbCodec.derivedOpaque[PartNumber]

val transactor = JdbcTransactor.fromUrl("jdbc:sqlite::memory:", SqlDialect.SQLite)
```

```scala mdoc
transactor.connect(sql"SELECT 'PN-7' AS value".query[PartNumber])

Try(transactor.connect(sql"SELECT 'mug' AS value".query[PartNumber])).failed.map(_.getMessage)
```

A `PartNumber` field of a derived row type (`derives DbCodec`, `Table.derived`, `Repo.derived`) still skips `apply` in 0.0.56, with or without the given.

:::caution
`DbCodec.derivedOpaque` is a Scala 3-only macro. The `sql` module requires Scala 3.
:::

### `DbCodec.dbCodecFromAs` — Codec derivation via `As` conversion

`DbCodec.dbCodecFromAs` is a `given` that derives `DbCodec[B]` from `DbCodec[A]` and an `As[A, B]` conversion. Declare it by name for the type, for example `given DbCodec[Coupon] = DbCodec.dbCodecFromAs[String, Coupon]`. It is not selected automatically for any type that `DbCodec.derived` can derive, which includes every opaque type: summoning `DbCodec[Coupon]` without the given resolves to `derived` and ignores the `As`, a known bug in 0.0.56:

```scala
object DbCodec {
  given dbCodecFromAs[A, B](using conv: As[A, B], base: DbCodec[A]): DbCodec[B]
}
```

`As[A, B]` (from `zio.blocks.schema`) represents a validated conversion from `A` to `B` and from `B` back to `A`. The derived codec applies `As#into` on decode and `As#from` on encode; if either conversion returns a `Left`, an `IllegalStateException` is thrown at runtime:

```scala mdoc:invisible
// sql-zio is on the docs classpath: `import zio.blocks.sql._` above brings its
// subpackage `zio` into scope; restore the root package for the self-contained blocks below
import _root_.zio
```

```scala mdoc:compile-only
import zio.blocks.schema.As
import zio.blocks.sql._

// Suppose As[String, EmailAddress] is defined and EmailAddress wraps String;
// declare the codec by name, because it is not selected automatically:
// given DbCodec[EmailAddress] = DbCodec.dbCodecFromAs[String, EmailAddress]
```

For types without an `As` instance, use `DbCodec[A].transform` instead.

### `DbCodec.apply` — Summoning an instance

`DbCodec.apply` summons an implicitly available `DbCodec[A]` from the current scope. It is the standard way to access a codec without writing `implicitly` or `summon`:

```scala
object DbCodec {
  def apply[A](implicit codec: DbCodec[A]): DbCodec[A]
}
```

We use `DbCodec.apply` whenever we need a codec value without knowing its derivation path:

```scala mdoc:reset
import zio.blocks.sql._

case class Order(id: Long, status: String) derives DbCodec
```

```scala mdoc:silent
// Summon the derived codec
val codec: DbCodec[Order] = DbCodec[Order]
```

```scala mdoc
codec.columns
```

### `DbCodec.builder` — Derivation builder

`DbCodec.builder[A]` returns a `DerivationBuilder[DbCodec, A]` pre-seeded with the derived schema for `A`. Use it when you need to attach multiple field-level overrides before calling `.derive` to finalize the codec, giving you full control over the build process:

```scala
object DbCodec {
  inline def builder[A]: DerivationBuilder[DbCodec, A]
}
```

`DerivationBuilder` exposes `instance` to attach custom codecs for individual fields and `derive` to produce the final codec. `DbCodec.derivedWith` is a one-liner wrapper around `builder`:

```scala mdoc:invisible
// sql-zio is on the docs classpath: `import zio.blocks.sql._` above brings its
// subpackage `zio` into scope; restore the root package for the self-contained blocks below
import _root_.zio
```

```scala mdoc:compile-only
import zio.blocks.typeid.TypeId
import zio.blocks.sql._

case class Order(id: Long, tags: List[String], metadata: Map[String, String])

// Build manually — equivalent to derivedWith but explicit
val codec: DbCodec[Order] =
  DbCodec
    .builder[Order]
    .instance(TypeId.of[Order], "tags", DbCodec[String].transform(_.split(",").toList)(_.mkString(",")))
    .derive
```

## Predefined Instances

`DbCodec` provides `given` instances for all primitive and common JVM types. Each occupies a single column named `"value"`:

| Scala Type             | Given Name         | `DbValue` variant            | Notes                                              |
|------------------------|--------------------|------------------------------|----------------------------------------------------|
| `Int`                  | `intCodec`         | `DbValue.DbInt`              |                                                    |
| `Long`                 | `longCodec`        | `DbValue.DbLong`             |                                                    |
| `String`               | `stringCodec`      | `DbValue.DbString`           |                                                    |
| `Boolean`              | `booleanCodec`     | `DbValue.DbBoolean`          |                                                    |
| `Double`               | `doubleCodec`      | `DbValue.DbDouble`           |                                                    |
| `Float`                | `floatCodec`       | `DbValue.DbFloat`            |                                                    |
| `Short`                | `shortCodec`       | `DbValue.DbShort`            |                                                    |
| `Byte`                 | `byteCodec`        | `DbValue.DbByte`             |                                                    |
| `BigDecimal`           | `bigDecimalCodec`  | `DbValue.DbBigDecimal`       | Throws on SQL `NULL`; in 0.0.56 `Option[BigDecimal]` throws too (see [Reading SQL `NULL`](#reading-sql-null)). |
| `java.time.Instant`    | `instantCodec`     | `DbValue.DbInstant`          |                                                    |
| `Option[A]`            | `optionCodec`      | inner or `DbValue.DbNull`    | Requires a `DbCodec[A]`; single-column inner only. |
| `Maybe[A]`             | `maybeCodec`       | inner or `DbValue.DbNull`    | Requires a `DbCodec[A]`; single-column inner only. |

Of these, only `BigDecimal` throws on SQL `NULL`; [Reading SQL `NULL`](#reading-sql-null) shows what the others return. All primitive codecs set their single column name to `"value"`. When a primitive codec is used as part of a record derivation, `DbCodecDeriver` replaces the column name with the field name (after applying the `SqlNameMapper`).

## Core Operations

The five abstract and one final method on `DbCodec` divide into four operational groups: column metadata inspection, decoding from a result set, encoding to prepared-statement parameters, and transformation.

### Column Metadata

The column metadata methods expose the names and count of columns a codec spans. They are used by `Table`, `Repo`, and `Frag` to build SQL `SELECT`, `INSERT`, and `UPDATE` clauses without any per-call string assembly.

#### `columns` — Ordered column names

`DbCodec#columns` returns the ordered `IndexedSeq[String]` of database column names for this codec. The sequence matches the order in which `readValue` and `writeValue` consume and produce values.

```scala
trait DbCodec[A] {
  def columns: IndexedSeq[String]
}
```

For a case class codec produced by `DbCodec.derived`, each field maps to one column name after the `SqlNameMapper` (default: `SnakeCase`). Annotating a field with `@Modifier.rename("custom_name")` overrides the mapped name:

```scala mdoc:reset
import zio.blocks.schema.{Schema, Modifier}
import zio.blocks.sql._

case class BlogPost(
  @Modifier.rename("post_id") id: Int,
  authorName: String
) derives DbCodec

DbCodec[BlogPost].columns
```

#### `columnCount` — Number of columns

`DbCodec#columnCount` returns the number of columns this codec spans. It is derived from `columns.size` and provided as a concrete method:

```scala
trait DbCodec[A] {
  def columnCount: Int = columns.size
}
```

We use `columnCount` to validate multi-column usage and to calculate offsets when composing codecs. For all primitive codecs, `columnCount` is `1`. For a case class, it equals the number of non-transient fields (fields annotated with `@Modifier.transient()` are excluded):

```scala mdoc:reset
import zio.blocks.schema.{Schema, Modifier}
import zio.blocks.sql._

case class Event(name: String, @Modifier.transient() internalFlag: Boolean = false) derives DbCodec

DbCodec[Event].columnCount // "internalFlag" is excluded
```

### Reading / Decoding

The two `readValue` overloads decode a Scala value from a `DbResultReader`, which abstracts over a JDBC `ResultSet`. Query execution in `Frag` prefers the label-based overload so that result column order can differ from codec column order.

#### `readValue` — Positional read

`DbCodec#readValue(reader, startIndex)` reads a value of type `A` from the result reader starting at the given 1-based column index. For a multi-column codec, it reads `columnCount` consecutive columns beginning at `startIndex`. Internally this overload delegates to the label-based overload by calling `DbResultReader#columnLabel` for each offset.

```scala
trait DbCodec[A] {
  def readValue(reader: DbResultReader, startIndex: Int): A
}
```

The default implementation converts positional access to label-based access automatically, so implementing only the label-based overload is sufficient when writing a custom `DbCodec`:

```scala mdoc:invisible
// sql-zio is on the docs classpath: `import zio.blocks.sql._` above brings its
// subpackage `zio` into scope; restore the root package for the self-contained blocks below
import _root_.zio
```

```scala mdoc:compile-only
import zio.blocks.sql._

// For illustration: a custom single-column String codec
val uppercaseCodec: DbCodec[String] = new DbCodec[String] {
  val columns: IndexedSeq[String] = IndexedSeq("value")
  def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): String =
    reader.getString(columnLabels.head).toUpperCase
  def writeValue(writer: DbParamWriter, startIndex: Int, value: String): Unit =
    writer.setString(startIndex, value)
  def toDbValues(value: String): IndexedSeq[DbValue] =
    IndexedSeq(DbValue.DbString(value))
}

// positional overload works automatically
// uppercaseCodec.readValue(reader, 1) → delegates to label-based via columnLabel(1)
```

:::caution
`startIndex` is 1-based per the JDBC convention. Passing `0` will cause an out-of-bounds error in the underlying `ResultSet`.
:::

#### `readValue` — Label-based read

`DbCodec#readValue(reader, columnLabels)` reads a value of type `A` by looking up each column by label, allowing the result set's column order to differ from the codec's column order. `Frag#query` always calls this overload, passing the labels derived from the query's `SELECT` list.

```scala
trait DbCodec[A] {
  def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A
}
```

The caller must supply exactly `columnCount` labels in the logical order matching the codec's `columns` sequence. In practice, `Frag` constructs this sequence automatically from the query result metadata:

```scala mdoc:compile-only
import zio.blocks.sql._

case class User(id: Int, name: String) derives DbCodec

val codec = DbCodec[User]

// Calling with explicit labels — useful for custom result processing
// codec.readValue(reader, IndexedSeq("id", "name")) → User(...)
```

#### Reading SQL `NULL`

A column that may hold `NULL` belongs in an `Option` (or `Maybe`) field. The `Option` codec reads the inner value, then checks `DbResultReader#wasNull` and returns `None` for a `NULL`.

A non-optional field does not reliably reject a `NULL`. Only the `BigDecimal` codec and the `Char` codec that `DbCodecDeriver` uses throw `IllegalStateException`. In 0.0.56, the other primitive codecs return whatever the JDBC getter returns, a known bug: a `String` or `java.time.Instant` field holds `null`, and an `Int`, `Long`, `Double` or other numeric field holds `0` (`false` for a `Boolean`). `Frag#query`, `Frag#queryStream` and `Repo` all decode through these codecs, so a nullable column mapped to a non-`Option` field passes silently.

The two codecs that do throw have the opposite problem. The JDBC reader only learns that a column is `NULL` after the inner codec has read it, and the `BigDecimal` and `Char` codecs throw during that read, so in 0.0.56 `Option[BigDecimal]`, `Option[Char]` and their `Maybe` forms throw on `NULL` too, another known bug. Until it is fixed, read a nullable decimal column as `Option[String]` and convert it with `BigDecimal(_)`.

To see all of this, we read a table with one row of `NULL`s and one complete row into records with plain fields, with `Option` fields, and with a `BigDecimal` price in each form:

```scala mdoc:reset
import scala.util.Try
import zio.blocks.schema.Schema
import zio.blocks.sql._

case class Sale(id: Long, title: String, quantity: Int) derives DbCodec
case class NullableSale(id: Long, title: Option[String], quantity: Option[Int]) derives DbCodec
case class Price(id: Long, price: BigDecimal) derives DbCodec
case class NullablePrice(id: Long, price: Option[BigDecimal]) derives DbCodec
case class PriceText(id: Long, price: Option[String]) derives DbCodec

def errorOf[A](read: => A): Either[String, A] = Try(read).toEither.left.map(_.getMessage)

val (plain, nullable, price, nullablePrice, priceFromText) =
  JdbcTransactor.fromUrl("jdbc:sqlite::memory:", SqlDialect.SQLite).transact {
    sql"CREATE TABLE sale (id INTEGER NOT NULL, title TEXT, quantity INTEGER, price NUMERIC)".update
    sql"INSERT INTO sale (id) VALUES (1)".update
    sql"INSERT INTO sale VALUES (2, 'Zionomicon', 3, 49.99)".update

    (
      sql"SELECT id, title, quantity FROM sale ORDER BY id".query[Sale],
      sql"SELECT id, title, quantity FROM sale ORDER BY id".query[NullableSale],
      errorOf(sql"SELECT id, price FROM sale ORDER BY id".query[Price]),
      errorOf(sql"SELECT id, price FROM sale ORDER BY id".query[NullablePrice]),
      sql"SELECT id, price FROM sale ORDER BY id".query[PriceText].map(_.price.map(BigDecimal(_)))
    )
  }
```

The plain record reads the first row as `Sale(1, null, 0)`, which looks like a sale of zero copies with no title, while the `Option` record reports both columns as missing. Both `BigDecimal` forms fail on the `NULL` price, and reading the price as text gives `None` for the first row and the decimal for the second.

```scala mdoc:invisible
// restore the root `zio` package that `import zio.blocks.sql._` above shadows
import _root_.zio
```

### Writing / Encoding

The two encoding methods convert a Scala value into database parameters: `writeValue` binds values directly to a `DbParamWriter` (a prepared statement), while `toDbValues` converts them to the typed `DbValue` ADT for inspection, testing, and logging.

#### `writeValue` — Bind to a prepared statement

`DbCodec#writeValue` writes a value of type `A` to a `DbParamWriter` starting at the given 1-based parameter index. For a multi-column codec, it writes exactly `columnCount` consecutive parameters beginning at `startIndex`.

```scala
trait DbCodec[A] {
  def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit
}
```

`Frag` and `Repo` call this method to bind parameters when executing `INSERT` and `UPDATE` statements. For `None` / `Maybe.absent`, the codec calls `DbParamWriter#setNull` with `java.sql.Types.NULL`:

```scala mdoc:compile-only
import zio.blocks.sql._

case class Point(x: Double, y: Double) derives DbCodec

val codec = DbCodec[Point]
// codec.writeValue(writer, 1, Point(3.0, 4.0))
// → writer.setDouble(1, 3.0); writer.setDouble(2, 4.0)
```

:::caution
`startIndex` is 1-based. The codec writes exactly `columnCount` parameters, so if you compose two codecs at offsets `i` and `i + codec.columnCount`, the second start index must be adjusted accordingly.
:::

#### `toDbValues` — Convert to `DbValue` representation

`DbCodec#toDbValues` converts a value of type `A` into an `IndexedSeq[DbValue]`, one element per column. The result is parallel to `columns` — `toDbValues(v)(i)` corresponds to `columns(i)`.

```scala
trait DbCodec[A] {
  def toDbValues(value: A): IndexedSeq[DbValue]
}
```

`toDbValues` is used by `Frag` and `Repo` to inspect or log parameters before binding, and in tests to assert encoding behavior without a real database connection:

```scala mdoc:reset
import zio.blocks.sql._

case class Item(id: Int, name: String, price: Option[BigDecimal]) derives DbCodec
```

```scala mdoc:silent
val codec = DbCodec[Item]
```

```scala mdoc
codec.toDbValues(Item(1, "Widget", Some(BigDecimal("9.99"))))

codec.toDbValues(Item(2, "Gadget", None))
```

### Transformations

#### `transform` — Map a codec to a new type

`DbCodec#transform` returns a new `DbCodec[B]` by mapping the read direction with `read: A => B` and the write direction with `write: B => A`. The resulting codec shares the same `columns` as the original and is the lightest way to create a codec for a newtype or value wrapper without defining a full `Schema`:

```scala
trait DbCodec[A] {
  final def transform[B](read: A => B)(write: B => A): DbCodec[B]
}
```

Both `read` and `write` must be total functions; any exception they throw propagates to the caller. The transformed codec delegates all column metadata and read/write operations to the inner codec after applying the conversions:

```scala mdoc:reset
import zio.blocks.sql._

case class ProductId(value: String)
```

```scala mdoc:silent
// Adapt the String codec to ProductId without a Schema
val productIdCodec: DbCodec[ProductId] =
  DbCodec[String].transform(ProductId(_))(_.value)
```

```scala mdoc
productIdCodec.columns
productIdCodec.toDbValues(ProductId("abc-1"))
```

`DbCodec#transform` is also the engine behind `DbCodec.jsonb`, `DbCodec.jsonbOption`, and `DbCodec.dbCodecFromAs` — each of those constructors builds on top of an existing primitive or composite codec and applies `transform` to attach custom encode/decode logic.

## Supporting Types

The two interfaces that `DbCodec` depends on for its read and write operations are `DbResultReader` and `DbParamWriter`. Both abstract over the JDBC layer so the `sql` module's `shared` source compiles on Scala.js as well as the JVM, and so custom backends can substitute their own implementations without touching codec logic.

```
DbCodec[A]
   │  reads via         writes via
   ▼                    ▼
DbResultReader       DbParamWriter
   │                    │
JdbcResultSetReader  JdbcParamWriter
   │                    │
java.sql.ResultSet   java.sql.PreparedStatement
```

### `DbResultReader` — Result set abstraction

`DbResultReader` is the interface through which `DbCodec#readValue` reads column values from a query result. It supports both label-based access (e.g., `DbResultReader#getString("name")`) and 1-based positional access (e.g., `DbResultReader#getInt(1)`), plus `DbResultReader#wasNull` to detect SQL `NULL` after any `get*` call:

```scala
trait DbResultReader {
  def getInt(index: Int): Int
  def getInt(label: String): Int
  def getString(index: Int): String
  def getString(label: String): String
  def getBoolean(label: String): Boolean
  def getBigDecimal(label: String): java.math.BigDecimal
  def getInstant(label: String): java.time.Instant
  // ... and all other column types
  def columnLabel(index: Int): String
  def hasColumn(label: String): Boolean
  def wasNull: Boolean
}
```

`DbResultReader` is rarely used directly in application code. `Frag#query` wraps the JDBC `ResultSet` in a `JdbcResultSetReader` and passes it to the appropriate `DbCodec#readValue` call automatically.

### `DbParamWriter` — Prepared statement abstraction

`DbParamWriter` is the interface through which `DbCodec#writeValue` binds column values to a prepared statement. It follows the JDBC convention of 1-based parameter indexes and includes `setNull` for writing SQL `NULL`:

```scala
trait DbParamWriter {
  def setInt(index: Int, value: Int): Unit
  def setString(index: Int, value: String): Unit
  def setBoolean(index: Int, value: Boolean): Unit
  def setBigDecimal(index: Int, value: java.math.BigDecimal): Unit
  def setInstant(index: Int, value: java.time.Instant): Unit
  // ... and all other parameter types
  def setNull(index: Int, sqlType: Int): Unit
}
```

Like `DbResultReader`, `DbParamWriter` is not used directly in application code. `Frag#update` and `Repo` CRUD methods create a `JdbcParamWriter` wrapping a `java.sql.PreparedStatement` and pass it to `DbCodec#writeValue` internally.

## Integration

`DbCodec` sits at the center of the `sql` module's layered architecture. The diagram below shows how it connects to its neighbours:

```
Schema[A]
    │
    ▼  (DbCodecDeriver)
DbCodec[A] ◄────────────────────────────────┐
    │                                        │
    ├──► Table[A]                            │
    │         └──► Repo[E, ID]               │
    │                   │                    │
    │              CRUD methods              │
    │                   │                    │
    └──► Frag ──────────┘                    │
              (sql"..." interpolator)        │
                   │                         │
         Transactor#connect/transact         │
                   │                         │
             DbCon / DbTx                    │
            /         \                      │
  DbResultReader   DbParamWriter ────────────┘
  (readValue)      (writeValue)
```

See also the [How to Store and Search Vector Embeddings in PostgreSQL](../../guides/store-and-search-vector-embeddings.md) guide, which builds a `DbCodec` on `String` for a pgvector column and binds it as a parameter with the `sql` interpolator.
