---
id: migration
title: "Migration"
---

`Migration[A, B]` is ZIO Blocks Schema's typed API for evolving data from one schema version to another. It wraps a [`DynamicMigration`](#dynamicmigration) core, made of inspectable, composable data, with typed source and target schemas, giving you a builder-based workflow for adding fields, dropping fields, renaming fields, changing types, migrating nested values, transforming collections and maps, and composing migrations.

> **Scala 3 only:** the migration API is part of the Scala 3 artifacts (`zio-blocks-schema_3`); it is not available in the Scala 2.13 build.

## Overview

The migration system is split into three layers:

- **`Migration[A, B]`** — typed migration between source type `A` and target type `B`
- **`DynamicMigration`** — untyped runtime representation built from actions that can be inspected, composed and reversed
- **`MigrationBuilder[A, B, Changeset]`** — macro-validated builder that accumulates actions and checks that the target shape is fully handled before `build`

```
Migration[A, B]
  ├── sourceSchema: Schema[A]
  ├── targetSchema: Schema[B]
  ├── dynamicMigration: DynamicMigration
  │      └── actions: Chunk[MigrationAction]
  │             ├── AddField / DropField / RenameField
  │             ├── TransformField / ChangeFieldType
  │             ├── MandateField / OptionalizeField
  │             ├── RenameCase / TransformCase
  │             ├── MigrateField
  │             ├── TransformElements / TransformKeys / TransformValues
  │             └── Irreversible
  └── plan: MigrationPlan (Direct / Register / DynamicFallback)
```

`Migration` is the user-facing entry point. It compiles its `plan` once, when it is built, and runs that plan for every value. `DynamicMigration` remains the canonical, inspectable data representation and the fallback for every case specialization cannot reproduce exactly. It has no `Schema` yet, so it cannot be encoded with a codec the way a `DynamicPatch` can.

## Creating a Migration

The normal entry point is `Migration.newBuilder[A, B]`:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.migration._

case class PersonV1(name: String)
case class PersonV2(name: String, age: Int)

object PersonV1 {
  implicit val schema: Schema[PersonV1] = Schema.derived
}

object PersonV2 {
  implicit val schema: Schema[PersonV2] = Schema.derived
}

val migration: Migration[PersonV1, PersonV2] =
  Migration
    .newBuilder[PersonV1, PersonV2]
    .addField(_.age, SchemaExpr.literal(0))
    .build
```

Applying the migration runs its compiled [`MigrationPlan`](#execution-plans). For the common record case the plan reads and writes fields directly (or, on Scala 3, through macro-generated field accesses and a constructor call), so most migrations never build a `DynamicValue`. Every plan returns the same result and the same structured errors as the dynamic path:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.migration._

case class PersonV1(name: String)
case class PersonV2(name: String, age: Int)

object PersonV1 {
  implicit val schema: Schema[PersonV1] = Schema.derived
}

object PersonV2 {
  implicit val schema: Schema[PersonV2] = Schema.derived
}

val migration = Migration
  .newBuilder[PersonV1, PersonV2]
  .addField(_.age, SchemaExpr.literal(0))
  .build

val result = migration(PersonV1("Alice"))
// Right(PersonV2("Alice", 0))
```


## Core Operations

### `Migration#apply`

Transforms a typed value:

```scala
def apply(value: A): Either[SchemaError, B]
```

### `Migration#reverse`

Returns the **structural reverse** of the migration:

```scala
def reverse: Migration[B, A]
```

This is best-effort at runtime. Actions that lose information (for example `TransformField`, `ChangeFieldType`, `OptionalizeField`, or collection-wide transforms) reverse to `Irreversible`, which causes reverse execution to fail with a descriptive error instead of silently fabricating data.

### Composition

Migrations compose with `++` or `andThen`. The composed migration is specialized only when this migration's target schema equals `that`'s source schema, so the shared schema boundary is validated; otherwise it runs the canonical dynamic path:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.migration._

case class PersonV1(name: String)
case class PersonV2(name: String, age: Int)
case class PersonV3(name: String, age: Int, city: String)

object PersonV1 { implicit val schema: Schema[PersonV1] = Schema.derived }
object PersonV2 { implicit val schema: Schema[PersonV2] = Schema.derived }
object PersonV3 { implicit val schema: Schema[PersonV3] = Schema.derived }

val migration = Migration
  .newBuilder[PersonV1, PersonV2]
  .addField(_.age, SchemaExpr.literal(0))
  .build

val addCity = Migration
  .newBuilder[PersonV2, PersonV3]
  .addField(_.city, SchemaExpr.literal(""))
  .build

val combined: Migration[PersonV1, PersonV3] = migration ++ addCity
```

## Builder Operations

`MigrationBuilder` uses selector expressions made of field accesses, such as `_.field` and `_.nested.field`. The selector syntax `each`, `eachKey`, `eachValue`, `at`, `atKey`, `when` and `wrapped` exists in the API but does not compile in any builder method, a known bug in 0.0.56; migrate nested collections with `migrateField` or with `MigrationAction`s. The builder's third type parameter, `Changeset`, tracks which operations have already been applied so `build` can validate completeness.

### Record operations

- `addField(_.target, default)`
- `dropField(_.source, defaultForReverse)`
- `renameField(_.from, _.to)`
- `transformField(_.from, _.to, expr)`
- `mandateField(_.optionalSource, _.target, default)` — supports both `Option` and `Maybe` sources (`Maybe` is the Blocks default optional API)
- `optionalizeField(_.source, _.optionalTarget)` — supports both `Option` and `Maybe` targets (`Maybe` is the Blocks default optional API)
- `changeFieldType(_.source, expr)`

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.migration._

case class UserV1(firstName: String, nickname: Option[String], age: Int)
case class UserV2(fullName: String, nickname: String, age: String)

object UserV1 {
  implicit val schema: Schema[UserV1] = Schema.derived
}

object UserV2 {
  implicit val schema: Schema[UserV2] = Schema.derived
}

val userMigration = Migration
  .newBuilder[UserV1, UserV2]
  .renameField(_.firstName, _.fullName)
  .mandateField(_.nickname, _.nickname, SchemaExpr.literal("anonymous"))
  .changeFieldType(_.age, SchemaExpr.literal("30"))
  .build
```


`transformField` and `changeFieldType` evaluate their `SchemaExpr` against the currently focused field value, not the entire root record. In practice, that means the expression should be written in terms of the value being replaced.

### Nested migration with `migrateField`

When a nested value has its own migration, use `migrateField`:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.migration._

case class AddressV1(street: String, city: String)
case class AddressV2(street: String, city: String, zip: String)
case class PersonWithAddressV1(name: String, address: AddressV1)
case class PersonWithAddressV2(name: String, address: AddressV2)

object AddressV1 { implicit val schema: Schema[AddressV1] = Schema.derived }
object AddressV2 { implicit val schema: Schema[AddressV2] = Schema.derived }
object PersonWithAddressV1 { implicit val schema: Schema[PersonWithAddressV1] = Schema.derived }
object PersonWithAddressV2 { implicit val schema: Schema[PersonWithAddressV2] = Schema.derived }

val addressMigration = Migration
  .newBuilder[AddressV1, AddressV2]
  .addField(_.zip, SchemaExpr.literal("00000"))
  .build

val personMigration = Migration
  .newBuilder[PersonWithAddressV1, PersonWithAddressV2]
  .migrateField(_.address, addressMigration)
  .build
```

There is no `transformNested` builder method in the current API. Nested structural changes are expressed by building a migration for the nested type and applying it with `migrateField`.

### Enum and collection operations

- `renameCase(from, to)`
- `transformCase(caseName)(...)`
- `transformElements(_.items, expr)`
- `transformKeys(_.data, expr)`
- `transformValues(_.data, expr)`

Collection and map transforms are map-like operations. The `SchemaExpr` is evaluated once per matched value:

- `transformElements` evaluates against each collection element
- `transformKeys` evaluates against each map key
- `transformValues` evaluates against each map value

For example, `transformElements(_.scores, expr)` runs `expr` separately for every element in `scores`, and `transformValues(_.metadata, expr)` runs it separately for every map value.

## `build`

```scala
def build(using ev: MigrationComplete[A, B, Changeset]): Migration[A, B]
```

`build` runs macro validation. It checks that every field needed to transform `A` into `B` is either:

- auto-mapped by identical source/target structure, or
- explicitly handled by one of the builder operations

If the migration is incomplete, the code fails to compile.

This validated `build` step is the public completion path for `MigrationBuilder`. If you need unvalidated or dynamically assembled migrations, work at the `DynamicMigration` layer and wrap it with `Migration.fromDynamic`.

## Execution plans

Every `Migration` compiles a `MigrationPlan` once, when it is built, and exposes it as `migration.plan`:

| Plan | How it runs | When it is chosen |
|---|---|---|
| `MigrationPlan.Direct(steps)` | Scala 3 compile-time generated field accesses and target constructor | A Scala 3 `MigrationBuilder#build` whose record actions are statically known, top-level and supported by a literal default |
| `MigrationPlan.Register(steps)` | Schema register layouts: deconstruct source, write target registers, construct | Any supported record migration whose actions are known at run time (`fromDynamic`, `++`/`reverse`, or a builder the direct macro leaves to the register compiler) |
| `MigrationPlan.DynamicFallback(reason)` | Canonical `DynamicValue` path | Anything specialization cannot reproduce exactly; `reason` says why |

`plan.isSpecialized` is `true` for `Direct` and `Register` plans, and `plan.fallbackReason` is `Some(reason)` for `DynamicFallback`. Plans are observable but never change behavior: specialized and dynamic execution return the same `Right` value or the same `Left` `SchemaError` (same error kind and path).

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.migration._

case class PersonV1(name: String)
case class PersonV2(name: String, age: Int)

object PersonV1 { implicit val schema: Schema[PersonV1] = Schema.derived }
object PersonV2 { implicit val schema: Schema[PersonV2] = Schema.derived }

val migration = Migration
  .newBuilder[PersonV1, PersonV2]
  .addField(_.age, SchemaExpr.literal(0))
  .build

migration.plan match {
  case MigrationPlan.Direct(steps)           => println(s"direct plan with $steps steps")
  case MigrationPlan.Register(steps)         => println(s"register plan with $steps steps")
  case MigrationPlan.DynamicFallback(reason) => println(s"dynamic fallback: $reason")
}
```

Supported specialized record actions are `AddField` with a literal default, `DropField`, `RenameField`, and `TransformField`/`ChangeFieldType` with a literal expression, plus unchanged same-name fields. The following select `DynamicFallback`: nested selectors, variant actions (`RenameCase`/`TransformCase`), `MandateField`/`OptionalizeField`, `MigrateField`, collection/map actions, non-literal expressions, non-primitive literal defaults, field types that are unsafe to share (such as dynamic or wrapper fields), and invalid action sequences. The Direct plan is built only for case-class records; the Register plan specializes any supported record migration, including Scala 3 structural record types.

Specialized execution has two observable consequences of its design: unchanged object fields are passed by reference (as a hand-written `B(a.name, a.address)` would), and literal defaults are decoded once and reused for every call. Literal defaults are limited to primitive values (`DynamicValue.Primitive`) for that reason; non-primitive literal defaults stay on the dynamic path. The Direct plan also assumes the schemas' record bindings match the case class's standard constructor and field accessors; schemas built by hand with custom `Binding.Record`s should use `Migration.fromDynamic` so the register plan observes those bindings.

## `DynamicMigration`

`DynamicMigration` is the untyped runtime representation:

```scala
final case class DynamicMigration(actions: Chunk[MigrationAction]) {
  def apply(value: DynamicValue): Either[SchemaError, DynamicValue]
  def ++(that: DynamicMigration): DynamicMigration
  def andThen(that: DynamicMigration): DynamicMigration
  def reverse: DynamicMigration
  def isEmpty: Boolean
  def size: Int
}
```

Use it when you need to inspect or apply migrations without keeping the original Scala types around.

In 0.0.56 there is no way to store or send a `DynamicMigration`: no codec can write it. Keep migrations in code instead, for example as a map from a stored data version to the `Migration` that upgrades it, and store only the version number next to the data.

## `MigrationAction`

`MigrationAction` is the ADT used by `DynamicMigration`. Its cases are data that can be inspected and compared, but no `Schema` is provided for them, and a literal inside an action (`DynamicSchemaExpr.Literal`, which every `SchemaExpr.literal` becomes) holds the `Schema` of its value, so an action can't be encoded either.

| Action | Purpose | Reverse behavior |
|---|---|---|
| `AddField` | add a field with a default expression | `DropField` |
| `DropField` | remove a field | `AddField` using stored reverse default |
| `RenameField` | rename a record field | structural inverse rename |
| `TransformField` | replace a field by evaluating an expression against the current field value | `Irreversible` |
| `MandateField` | convert `Option[A]` or `Maybe[A]` to `A` with default for `None`/`Absent` | `OptionalizeField` |
| `OptionalizeField` | wrap a value in `Some`/`Present` according to `OptionalKind` (defaults to `Maybe`) | `Irreversible` |
| `ChangeFieldType` | replace a field with a converted value computed from the current field value | `Irreversible` |
| `RenameCase` | rename enum case | inverse rename |
| `TransformCase` | run actions inside a specific case | reverse inner actions in reverse order |
| `MigrateField` | apply a nested `DynamicMigration` to a field | reverse nested migration |
| `TransformElements` | replace each collection element by evaluating the expression on that element | `Irreversible` |
| `TransformKeys` | replace each map key by evaluating the expression on that key | `Irreversible` |
| `TransformValues` | replace each map value by evaluating the expression on that value | `Irreversible` |
| `Irreversible` | explicit non-invertible sentinel | itself |

## Errors

Migration execution returns [`SchemaError`](./schema-error.md), with migration-specific kinds including:

- path not found
- type mismatch
- missing default
- transform failure
- field/case not found
- invalid value
- mandate failure

Errors carry a [`DynamicOptic`](./dynamic-optic.md) path so failures can be traced to the precise field or nested location that failed.

## Relationship to Other Schema-Evolution APIs

`Into` and `As` derive structural conversions automatically. `Migration` is lower-level and more explicit:

- use [`Into`](./schema-evolution/into.md) for one-way derived schema evolution
- use [`As`](./schema-evolution/as.md) for bidirectional derived evolution
- use `Migration` when you need explicit, inspectable, composable transformation steps

:::tip
For a step-by-step walkthrough rather than a reference, follow the [Evolve Your Data](../../guides/evolve-your-data.md) tutorial, which builds a `Migration` that renames a field and shows the compile-time completeness check.
:::
