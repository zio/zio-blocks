---
id: db-codec-deriver
title: "DbCodecDeriver"
description: "Reference for DbCodecDeriver, the schema-driven derivation engine that converts a Schema[A] into a DbCodec[A] in the sql module."
keywords:
  - "DbCodecDeriver schema derivation"
  - "DbCodec automatic derivation"
  - "Deriver DbCodec"
  - "SqlNameMapper column naming"
  - "withColumnNameMapper"
  - "deriveRecord deriveVariant"
  - "JSON fallback codec"
---

`DbCodecDeriver` is a schema-driven derivation engine that converts a `Schema[A]` into a `DbCodec[A]`. 

The companion object `DbCodecDeriver` is itself an instance of the class constructed with the default `SqlNameMapper.SnakeCase`. `DbCodec.derived`, `DbCodec.builder`, `DbCodec.derivedWith`, and `Table.derived` all delegate to this deriver for the row codec; application code rarely constructs or calls it directly.

Key properties:
- **Schema-driven** — derivation is entirely data-driven from the `Schema`'s `Reflect` tree; no separate macro or annotation processor is involved beyond `Schema.derived`.
- **Configurable naming** — the `columnNameMapper: SqlNameMapper` constructor parameter controls how Scala field names become SQL column names; the default is `SnakeCase`.
- **Annotation-aware** — `@Modifier.transient` fields are skipped; `@Modifier.rename` overrides the mapper for individual fields; `@Modifier.config("sql.inline","true")` flattens a nested record into the parent's column list.
- **JSON fallback** — non-inline nested records, sequences, maps, and dynamic values are stored as one `DbValue.DbJsonb` column, which the dialects type `JSONB` (PostgreSQL) or `TEXT` (SQLite). `Table.derived` and `Repo.derived` now use the row codec, so their DDL matches this layout and no longer throws for a collection field. A `List[String]` field is still **not** a SQL `varchar[]`, and a nested value type is **not** decoded by a `given DbCodec` for that type. Use [`DbCodec.arrayOf`](./db-codec.md#dbcodecarrayof--sql-array-columns) for a real array column and an explicit `instance` override (paired with `DbCodec#withRepresentative`) for a driver-specific column type.

The structural shape of `DbCodecDeriver` is:

```scala
class DbCodecDeriver(
  columnNameMapper: SqlNameMapper = SqlNameMapper.SnakeCase
) extends Deriver[DbCodec]

object DbCodecDeriver extends DbCodecDeriver(SqlNameMapper.SnakeCase) {
  def withColumnNameMapper(mapper: SqlNameMapper): DbCodecDeriver
}
```

## Usage

The following example shows the three most common ways to reach `DbCodecDeriver`: through the `derives` clause on a case class, through `DbCodec.derived` (equivalent), and through `DbCodecDeriver.withColumnNameMapper` when a non-default naming strategy is needed.

```scala mdoc
import zio.blocks.schema.Schema
import zio.blocks.sql.{DbCodec, DbCodecDeriver, SqlNameMapper}

// 1. Derives clause — most concise
case class User(userId: Int, fullName: String) derives DbCodec
DbCodec[User].columns

// 2. DbCodec.derived — equivalent, explicit
case class Event(eventId: Long, eventType: String)
object Event { implicit val schema: Schema[Event] = Schema.derived }
```

```scala mdoc:silent
val eventCodec = DbCodec.derived[Event]
```

```scala mdoc
eventCodec.columns

// 3. withColumnNameMapper — use Identity when your DB already uses camelCase
case class Widget(widgetId: Int, widgetName: String)
object Widget { implicit val schema: Schema[Widget] = Schema.derived }
```

```scala mdoc:silent
val identityDeriver = DbCodecDeriver.withColumnNameMapper(SqlNameMapper.Identity)

val widgetCodec     = Widget.schema.deriving(identityDeriver).derive
```

```scala mdoc
widgetCodec.columns
```

## Field codec overrides

A `given DbCodec[FieldType]` in scope is **not** consulted for a record field. Derivation follows the field's `Schema`; non-inline nested records, sequences, and maps use the JSONB fallback regardless of any called codec. This is the usual cause of `JSONB decode error: expected '{'` when a column such as a pgvector embedding stores text like `[1,2,3]`. Overrides go through the ordinary derivation builder, so they apply to nested record fields instead of the JSONB fallback.

Override one field of a record with `instance(parentTypeId, fieldName, codec)`:

```scala mdoc:reset
import zio.blocks.schema.Schema
import zio.blocks.typeid.TypeId
import zio.blocks.sql._

case class Embedding(values: List[Double])
object Embedding { implicit val schema: Schema[Embedding] = Schema.derived }

case class RowDetail(id: Int, embedding: Embedding)
object RowDetail { implicit val schema: Schema[RowDetail] = Schema.derived }

val embeddingCodec: DbCodec[Embedding] =
  DbCodec[String].transform[Embedding] { text =>
    Embedding(text.stripPrefix("[").stripSuffix("]").split(",").toList.map(_.toDouble))
  }(e => e.values.mkString("[", ",", "]"))

val rowCodec: DbCodec[RowDetail] =
  DbCodec.derivedWith[RowDetail](
    _.instance(TypeId.of[RowDetail], "embedding", embeddingCodec)
  )

rowCodec.columns
```

Override every occurrence of a type with `instance(typeId, codec)` — for example a pgvector `Embedding`, a real SQL array, or another driver-specific column:

```scala mdoc:compile-only
val typeLevelCodec: DbCodec[RowDetail] =
  DbCodec.derivedWith[RowDetail](
    _.instance(TypeId.of[Embedding], embeddingCodec)
  )
```

The term-name form wins over the type-level form for the same field. Both reach nested record fields that would otherwise use JSONB, top-level record/wrapper derivation, and single-column fields. `Table.derived` and `Repo.derived` summon the row codec implicitly, so a `given DbCodec[RowDetail] = DbCodec.derivedWith(...)` in scope is used without passing it explicitly.

Resolution order for a field is:

1. `instance(parentTypeId, fieldName, codec)` for `(parent type, field name)`.
2. `instance(typeId, codec)` for the field's own type, including a nested record field's `TypeId`.
3. `@Modifier.config("sql.inline", "true")` on a nested record (flatten into parent columns).
4. JSONB for non-inline nested records, sequences, and maps.
5. The normal single-column codec.

Use this for driver-specific field types and for real SQL array columns (`DbCodec.arrayOf`); see [DbCodec](./db-codec.md#dbcodecarrayof--sql-array-columns).

A type-level override's codec is expected to use [`DbValue.Raw`](./db-value.md#raw--driver-specific-values) for the write side so driver-specific values stay parameterized. Registering a type once with `instance(typeId, codec)` is the dialect-extension point; no separate registry type is needed. See [ADR-002](../../adr/2026-11-22-sql-postgres-type-extension.md) for the `zio-blocks-sql-postgres` module shape and the deferred read/DDL work.

## See Also

For the naming strategy that `DbCodecDeriver` applies, see [SqlNameMapper](./sql-name-mapper.md). For the `DbCodec` type that derivation produces, see [DbCodec](./db-codec.md). For `Table.derived` and DDL generation, see [Table](./table.md).
