---
id: migration
title: "Migrating Read Models and Events"
sidebar_label: "Migration"
description: "What happens when the row type of a projection or the stored events change: how the engine notices a changed read model and rebuilds it, the add-column shortcut, renamed event cases, changed event fields, and the limits of each."
keywords:
  - "Event Sourcing"
  - "Schema Evolution"
  - "Read Model Rebuild"
  - "Event Versioning"
  - "Migration"
---

Code changes after data exists. In an event-sourced application, two kinds of stored data can fall out of step with the code:

- the rows of a read model, the `A` of a `Projection[A]`, kept in a projection store;
- the events, kept in an event store.

They are handled in opposite ways. The rows are derived from the events, so they can be thrown away and rebuilt by replaying the events. The events are the source of truth and are never rewritten, so new code has to read old events as they were stored.

Find your change:

- You added, removed, renamed or changed a field of the row type: [Full Rebuild](#full-rebuild), or [Adding Fields Without a Rebuild](#adding-fields-without-a-rebuild--registermigration) when you only add `Option` or `Maybe` fields.
- You changed what a handler does: [Rebuilding on Demand](#rebuilding-on-demand).
- You renamed the row class or the projection: [Renaming the Row Class or the Projection](#renaming-the-row-class-or-the-projection).
- You renamed a case of the event type: [Renaming an Event Case](#renaming-an-event-case).
- You added, removed or changed a field of an event: [Changing the Fields of an Event](#changing-the-fields-of-an-event).

This page is about the data a projection keeps. For the `Migration` type itself, see [Migration](../schema/migration.md); for migrating a relational database while it runs, see [Data Migration](../data-migration.md).

## Changing the Read Model

The rows of a projection are kept in a table named after the row class, in snake_case (`UserProfile` becomes `user_profile`), with one column for each field. On every `start`, the engine checks whether that table still matches the row type, so a change is handled when the new version of the application starts.

### How a Change Is Detected — `SchemaHash`

```scala
object SchemaHash {
  def compute[A: Schema]: String
}
```

`compute` returns a fingerprint of the shape of `A`: a SHA-256 hash, as 64 hex characters. The store keeps the fingerprint of the rows it holds next to the watermarks, the sequence number of the last event applied from each source, in a table called `_projection_meta`; see [Metadata for Several Sources](#metadata-for-several-sources). On `start`, the engine compares the stored fingerprint with the current one:

- No fingerprint is stored, as in a new store: it stores the current one.
- The fingerprints are the same: nothing happens.
- They differ: the rows are out of date. The engine takes the [shortcut](#adding-fields-without-a-rebuild--registermigration) if one is registered and fits, and otherwise [rebuilds](#full-rebuild) the rows. With [`lazyRebuild`](#rebuilding-later--lazyrebuild) on, it only marks the projection for a later rebuild.

The fingerprint changes when you:

- rename the row class;
- add, remove, rename or reorder a field;
- change the type of a field, for example from `Int` to `Long`;
- change the fields of a case class used directly as the type of a field.

It does not change when you:

- change the fields of a case class held in an `Option`, a `List` or another collection;
- add a case to a sealed trait used as the type of a field;
- move `@Modifier.id` to another field;
- add, change or remove a modifier on a field, such as `@Modifier.rename`, `@Modifier.transient` or `@Modifier.config`;
- change a handler.

For those, see [Rebuilding on Demand](#rebuilding-on-demand).

:::caution
`@Modifier.rename` and `@Modifier.transient` change the columns the application expects, but not the fingerprint, so a release that only adds or removes one of them starts without a rebuild and with the old table. SQLite reads a missing column as its own name, and a column that became transient makes inserts fail if it is `NOT NULL`. After a rename of the ID column, old rows are not found and new writes fail until the rows are rebuilt. [Rebuild on demand](#rebuilding-on-demand) after such a change.
:::

### Full Rebuild

A full rebuild throws the rows away and computes them again from the stored events:

1. The saved fingerprint is replaced with `rebuilding`, which matches no row type. Then the table is dropped and created again, with the columns of the current row type.
2. The watermark of every source of the projection is set back to 0.
3. Every event of every source is read, from the first one, and applied through the handlers.
4. Each source's watermark and the new fingerprint are saved.
5. The engine then goes on as usual: it catches up on newer events and follows new ones.

`start` waits for the rebuild, so with a long history the application takes longer to start. In return, old rows get real values for new fields, computed from the events. An event whose change cannot be applied to the table is logged and skipped without moving that source's watermark past it, until a later event succeeds. If the table cannot be recreated, or saving a source's watermark fails, the rebuild fails and the new fingerprint is not saved. A rebuild that fails or is interrupted leaves `rebuilding` as the fingerprint, so the next start rebuilds again and does not take the shortcut; until then the partially rebuilt rows stay visible to queries. An event that can no longer be decoded stops the replay of that source; see [Changing the Fields of an Event](#changing-the-fields-of-an-event).

The example below runs two versions of an application on the same files. The first keeps `UserProfile(id, name)`; the second adds `email`, so its `start` rebuilds the table, and the old users get their email from the stored events:

```scala mdoc:embed:projection-examples/src/main/scala/projection/examples/Example8SchemaEvolution.scala

```

It prints `After rebuild, user-1: Alice <alice@example.com>`.

### Adding Fields Without a Rebuild — `registerMigration`

When the only change is new optional fields, each an `Option` or a `Maybe`, the engine can add the columns instead of replaying the events. Describe the change with a `Migration` from the old row type to the new one, and register it on the engine:

```scala
final class ProjectionEngine {
  def registerMigration[Old, New](spec: Projection[New], migration: Migration[Old, New]): Task[Unit]
}
```

Build the migration with `Migration.newBuilder[Old, New]`, one `addField` for each new field, and `build`; see [Migration](../schema/migration.md). The rules:

- Register it before `start`, which is when the fingerprints are compared.
- The engine keeps it under the projection's name, so registering another one replaces it.
- It is used only when every step of the migration adds a top-level field. Any other step, such as a rename, means a full rebuild.
- Every added field must be an `Option` or a `Maybe` in the new row type. A migration that adds a field of another type, such as a `String` or an `Int`, means a full rebuild, also when its other fields are optional.
- A new field that is an optional case class, such as `Option[Address]`, means a full rebuild: it is stored under `<field>_<subfield>` columns. `Table.derived`, and so `SQLiteProjectionStore`, does not support one with several fields at all.
- Each new field becomes a column added with `ALTER TABLE ... ADD COLUMN`, with the name and type it has in a new table: the field name in snake_case, or the name from [`@Modifier.rename`](../schema/modifier.md). A `@Modifier.transient` field has no column. The watermark is kept, and no event is replayed.
- The columns of the old row type plus the added ones must be the columns of the new row type, in name and SQL type, and each old field must keep its column name. Otherwise the engine does a full rebuild, for example when the release that adds a field also puts `@Modifier.rename` on another one, or makes one `@Modifier.transient`.
- `SQLiteProjectionStore` also compares with the columns its table really has, so it finds such a change when the old row type of the migration carries the new modifier too, or when an earlier release changed a modifier without a rebuild. A column that someone added to the table by hand also means a full rebuild, which drops that column. A custom store is not asked for its columns: write the old row type with the modifiers the old release had, or the change goes unnoticed.
- The fingerprint is saved only after every column is there. If a column cannot be added, the engine logs the failure and does a full rebuild instead. If the application stops between two columns, the next `start` finds the old fingerprint and adds the missing ones.

The old rows get no value in the new columns: the default given to `addField` is not written. They read back as `None` or `Maybe.absent`, whatever the default was. If old rows need a real value, rebuild them instead: [rebuild on demand](#rebuilding-on-demand), or register no migration.

A field of any other type cannot be read from an empty column, which is why it takes a full rebuild. An earlier version of the engine took the shortcut for such fields too. If it migrated your database that way, reading an old row fails with `SqlNullDecodeException`, and the saved fingerprint already matches, so no rebuild starts by itself: [rebuild on demand](#rebuilding-on-demand).

Earlier versions could also leave a column missing: when adding it failed, and for a field with `@Modifier.rename` or an optional case class, where they added a column under the wrong name. SQLite then reads the missing column as its own name, so old rows may show a text such as `nickName` instead of no value. [Rebuild on demand](#rebuilding-on-demand) to repair such a table.

An [engine without event stores](#limitations) cannot fall back to a rebuild. It keeps the rows and their fingerprint as they are, so nothing is lost, and a later engine with event stores migrates them. Until then, queries through the new row type fail, because the table lacks the new columns.

The engine checks that the migration describes the change it finds before taking the shortcut: the migration's source schema must match the schema hash saved with the rows, and its target schema must match the current row type. If either does not match, for example when another field changed or no schema hash was saved, the engine rebuilds the rows from the events instead. Register a migration only in the version of the application that makes that change, and remove it afterwards.

The example below runs the two versions of the full rebuild example again, with a migration registered for the second version, where `email` is an `Option[String]`. The old users come back without an email:

```scala mdoc:embed:projection-examples/src/main/scala/projection/examples/Example9MigrationShortcut.scala

```

It prints `After migration, user-1: Alice <no email>`, and for the event appended afterwards, `New event, user-3:    Carol <carol@example.com>`.

### Rebuilding Later — `lazyRebuild`

```scala
final case class ProjectionEngineConfig(
  // ...
  rebuildParallelism: Int = 4,
  lazyRebuild: Boolean = false,
  evolution: SchemaEvolutionConfig = SchemaEvolutionConfig.default
)
```

By default, `start` rebuilds a changed projection before it returns. With `lazyRebuild = true`, it only marks the projection as pending, so the application starts at once:

- The first `query` of the projection waits while it is rebuilt, or while the shortcut runs.
- A background fiber rebuilds the pending projections one after the other, in groups of `rebuildParallelism`.
- `queryByName` does not trigger the rebuild.

Until then, the engine keeps applying events to the old table, and the events that no longer fit it fail and are logged. The rebuild applies them again from the stored events. The `evolution` settings are not read by the engine; see [`SchemaEvolution`](#schemaevolution). The other settings are described under [Configuration](./projection-engine.md#configuration).

### Rebuilding on Demand

Some changes need a rebuild that the engine cannot detect: a handler that now computes something else, or a change the fingerprint does not see. There are two ways to rebuild:

- Delete the projection's store file while the application is stopped: `<folder>/<name>.db`, with its `-wal` and `-shm` files. For a cross-entity projection, delete its `<name>_shard_*.db` files too, and for a global projection the file is `global/<name>.db`. When the application starts, the empty store has no fingerprint and a watermark of 0 for each source, so the engine applies every stored event of every source again as it catches up.
- In code, call `SchemaEvolution.rebuildWithHash` on the store before the engine starts, or `SchemaEvolution.rebuildAll` when the projection reads several sources. They empty the store and apply every stored event again, with the current handlers.

The example below runs three versions of an application on the same files. The second changes the handler to store the names in upper case, and its old rows keep their names, because nothing triggers a rebuild. The third rebuilds on demand, before the engine starts:

```scala mdoc:embed:projection-examples/src/main/scala/projection/examples/Example10RebuildOnDemand.scala

```

It prints `V2 user-1: Alice (not rebuilt)`, then `After rebuildWithHash, user-1: ALICE`.

### Metadata for Several Sources

`_projection_meta` keeps one row for the schema hash and the legacy single-source watermark, named `<table>` (the row type's table in snake_case), and one row for each source's watermark, named `<table>:<source>`. A `%` or `:` in either part is percent-encoded as `%25` or `%3A`. For example, the SQLite store of `Stats` reading `srcA` and `srcB` has rows `stats`, `stats:srcA` and `stats:srcB` in `_projection_meta`.

When a database written by an older version has only the `<table>` row, `start` upgrades it before catch-up:

- **Single source:** the legacy `last_seq` is copied to the source's row, so the projection resumes after the last event it had applied and keeps its rows.
- **Several sources:** the shared `last_seq` cannot be attributed to any one source. Every source starts at 0 and the existing rows are cleared, so the engine replays every source from the beginning once, rebuilding the rows without skipping events and without applying them twice. If the projection is cross-entity, also delete its shard files, as for any rebuild.
- **No event stores:** an engine created with `make` or `makeWithConfig` has nothing to replay, so `start` skips the upgrade and leaves the legacy metadata and rows intact; a later engine with event stores upgrades them.

A store written by a custom `ProjectionStore[A]` keeps working through the default implementations of `getLastProcessedSeqFor`, `updateLastProcessedSeqFor` and `migrateLegacyWatermark`, which fall back to the old single-watermark methods; override them to track sources independently.

### Renaming the Row Class or the Projection

The name of the row class is also the name of its table. When you rename the class, the engine finds no table and no fingerprint under the new name: it creates an empty table and fills it by applying every stored event, as for a new projection. The old table stays in the file, unused.

To keep the table, give the renamed class its old table name with `@Modifier.config("sql.table_name", ...)`. The class name is part of the fingerprint, so the engine then rebuilds that table as for any other change:

```scala mdoc:compile-only
import zio.blocks.projection.*
import zio.blocks.schema.{Modifier, Schema}

// Renamed from UserProfile; the annotation keeps the table `user_profile`
@Modifier.config("sql.table_name", "user_profile")
case class Profile(@Modifier.id userId: String, name: String)
object Profile {
  implicit val schema: Schema[Profile]         = Schema.derived[Profile]
  implicit val entityPath: EntityPath[Profile] = EntityPath.derived[Profile]
}
```

Renaming the projection, or moving it to another folder with its `EntityPath`, gives it a new file: the engine builds it from scratch from the stored events, and the old file stays. A migration registered with `registerMigration` is looked up under the new name.

## Changing Events

Events are never rewritten. Each stored event is a row of the event store's `events` table, with a sequence number, a tag and a payload. The tag says which case of the event type the event is, and the payload is the event as JSON, keyed by the case name:

```text
seq | tag          | payload
1   | UserLoggedIn | {"UserLoggedIn":{"userId":"user-1"}}
```

When events are read back, to catch up or to rebuild, the store keeps only the rows whose tag it knows, and decodes each payload with the current event type.

### Which Stored Events Are Read

The store knows the tags the event type has now, and the old names of renamed cases that you declared with a migration. Every read keeps only the events with those tags, including catching up and rebuilding. An event under any other tag, for example of a case that was removed, or renamed without a migration, is skipped without an error. When the store is created, it logs a warning that lists the tags it found in the database and cannot explain:

```text
Unknown event tags detected: Closed, Opened not in known tags Activated
```

So removing a case from the event type hides its stored events from every read, including a full rebuild.

### Renaming an Event Case

A renamed case keeps its old name in the stored events, in their tag and in their JSON. To go on reading them, describe the rename with a `Migration` of the event type to itself, and create the event store with it:

```scala
object SQLiteEventStore {
  def make[E: Schema](transactor: Transactor, migration: Migration[E, E]): Task[SQLiteEventStore[E]]
}
```

The other event store factories take a migration the same way; see [EventStore](./event-store.md#creating-a-store--make).

```scala mdoc:compile-only
import zio.*
import zio.blocks.projection.*
import zio.blocks.schema.Schema
import zio.blocks.schema.migration.Migration

sealed trait LoginEvent
object LoginEvent {
  case class UserAuthenticated(userId: String) extends LoginEvent // was UserLoggedIn
  implicit val schema: Schema[LoginEvent] = Schema.derived[LoginEvent]
}

val renames: Migration[LoginEvent, LoginEvent] =
  Migration.newBuilder[LoginEvent, LoginEvent].renameCase("UserLoggedIn", "UserAuthenticated").build

def openEvents(cache: TransactorCache): Task[SQLiteEventStore[LoginEvent]] =
  cache.get("events/logins.db").flatMap(tx => SQLiteEventStore.make[LoginEvent](tx, renames))
```

The store then:

- reads the events saved under the old name too, also when a read asks only for the new tag;
- decodes them as the renamed case;
- reports them under the new tag, so the handlers only need `on[UserAuthenticated]`;
- saves new events under the new name.

The stored events themselves are not changed. The rules:

- Only `renameCase` steps make old names readable. Do not rely on other steps of the migration to change stored events.
- If a case was renamed more than once, list every rename: `UserLoggedIn` to `UserSignedIn`, then `UserSignedIn` to `UserAuthenticated`, makes both old names read as `UserAuthenticated`.
- Keep the renames for as long as events with the old names exist.

The example below appends an event with the old version of the event type, then reads it back through a store created with the rename. It also prints the aliases the store works out:

```scala mdoc:embed:projection-examples/src/main/scala/projection/examples/Example11TagRename.scala

```

It prints `seq 1: tag UserAuthenticated, user-1, UserAuthenticated(user-1,10:00)` for the event stored as `UserLoggedIn`.

### Numeric Tags — `@eventTag`

```scala
final class eventTag(val value: Int) extends StaticAnnotation
```

By default, the tag of an event is the name of its case. `@eventTag(n)` on a case makes the tag the number `n` instead. Only the tag changes: the payload stays keyed by the case name. The numbers are not checked for uniqueness.

Renaming a numbered case needs care. The number still matches, but the stored payloads carry the old case name, so they no longer decode, and the read fails. `renameCase` does not help, because it works on tags, not on payloads. Instead, keep the old name readable with [`@Modifier.alias`](../schema/modifier.md#alias) on the renamed case:

```scala mdoc:compile-only
import zio.blocks.projection.eventTag
import zio.blocks.schema.{Modifier, Schema}

sealed trait LoginEvent
object LoginEvent {
  // Renamed from UserLoggedIn, which was stored with the tag 1
  @eventTag(1)
  @Modifier.alias("UserLoggedIn")
  case class UserAuthenticated(userId: String) extends LoginEvent

  @eventTag(2)
  case class UserLoggedOut(userId: String) extends LoginEvent

  implicit val schema: Schema[LoginEvent] = Schema.derived[LoginEvent]
}
```

Removing `@eventTag` from a case changes its tag back to the case name, so the events stored under the number are no longer read; see [Which Stored Events Are Read](#which-stored-events-are-read).

### Changing the Fields of an Event

Stored payloads are not migrated. An old event is decoded with the current case class, and the JSON codec decides what it becomes:

- **Added field:** it takes the field's default value, `None` for an `Option`, or an empty collection. A field with none of these makes the event unreadable, with `missing required field`.
- **Removed field:** its stored value is ignored.
- **Renamed field:** the new name counts as missing, unless the field keeps its old name as an alias: `@Modifier.alias("owner") holder: String`.
- **Changed type:** the event is unreadable unless the stored value still fits the new type, as a `String` fits an `Option[String]`.

:::caution
A field that holds its default value is not written to the payload. If you change the default later, the old events that had the default read back with the new one.
:::

So add a field as an `Option` or with a default, and never change a default or a type: add a new field or a new case instead.

The example below stores two events with the first version of an event type, then reads them back with two newer versions:

```scala mdoc:embed:projection-examples/src/main/scala/projection/examples/Example12EventFieldChanges.scala

```

It prints `V2 reads seq 1: AccountOpened(alice,EUR,None,List())`, and for the third version `missing required field "country"`.

An event that cannot be decoded fails the whole read:

- While catching up, the engine stops reading that source and logs `bind failed`. It does not follow the source's new events either, until the application is restarted with code that can read the event.
- During a full rebuild, the replay of that source stops at that event and is logged. The rows hold the events before it, the new fingerprint is saved, and the failed source's watermark is saved at the last event the replay applied (or 0 if none); the watermarks of other sources are saved too. When the application next starts with fixed code, the engine catches up that source after the saved watermark, so already-applied events are not applied again and the unreadable event is retried. After fixing the code, [rebuild on demand](#rebuilding-on-demand) is also safe. If saving the watermark fails instead, the rebuild fails and the new fingerprint is not saved, so the next start replays the rebuild from scratch.

## Limitations

These cases are not handled yet:

- **Cross-entity projections.** A full rebuild writes every row to the main file and leaves the shard files as they were. Later events for those rows fail with `no column named ...`, and queries return the stale rows of the main file. To rebuild such a projection, stop the application and delete the main file and its shard files.
- **Old multi-source databases.** An existing projection that reads several sources and was written with the old shared watermark cannot recover its per-source positions; on upgrade its rows are cleared and every source replays from 0. See [Metadata for Several Sources](#metadata-for-several-sources).
- **Engines without event stores.** An engine created with `make` or `makeWithConfig` has no event stores, so it cannot rebuild, take the add-column shortcut, or migrate old metadata: it logs `no EventStore for source ...`, keeps the old fingerprint, legacy metadata and rows, and queries fail on a changed table.
- **`TestEngine`.** It starts the engine inside `make`, on new in-memory stores, so a test can neither store an old fingerprint first nor register a migration before `start`. Test a migration with two engines in a row on SQLite files, as the examples on this page do.

## Advanced: Running the Steps Yourself

:::note[Advanced]
You do not need this section to migrate a projection: the engine runs these steps for you. It documents the building blocks, for tests and for custom runners.
:::

### `SchemaEvolution`

```scala
object SchemaEvolution {
  def needsRebuild[A: Schema](store: ProjectionStore[A]): Task[Boolean]
  def rebuild[A](store: ProjectionStore[A], eventStore: EventStore[_], spec: Projection[A], currentHash: String): Task[Unit]
  def rebuildAll[A](store: ProjectionStore[A], sources: List[(String, EventStore[_])], spec: Projection[A], currentHash: String): Task[Unit]
  def rebuildWithHash[A: Schema: EntityPath](store: ProjectionStore[A], eventStore: EventStore[_], spec: Projection[A]): Task[Unit]
  def isSimpleAddFieldMigration(migration: Migration[?, ?]): Boolean
  def tryMigrationShortcut[A: Schema: EntityPath](
    store: ProjectionStore[A],
    migrationOpt: Option[Migration[?, A]],
    currentHash: String
  ): Task[Boolean]
  def checkAndRebuild[A: Schema: EntityPath](
    store: ProjectionStore[A],
    eventStore: EventStore[_],
    spec: Projection[A],
    config: SchemaEvolutionConfig = SchemaEvolutionConfig.default,
    migrationOpt: Option[Migration[?, A]] = None
  ): Task[Boolean]
}
```

- `needsRebuild` is `true` when a fingerprint is stored and differs from the current one. It is `false` for a new store.
- `rebuild` does the [full rebuild](#full-rebuild) from one event store, attributed to the projection's first source, saves the fingerprint you pass, and resets all declared source watermarks to 0; the sources not replayed stay at 0 so the next catch-up replays them. `rebuildAll` rebuilds from every `(sourceName, eventStore)` pair, resetting and saving each source's watermark, and does nothing for an empty list; `rebuildWithHash` computes the fingerprint from `A` and calls `rebuild`.
- `isSimpleAddFieldMigration` checks the steps of a migration: it is not empty, and every step adds a top-level field. It is useful in a test. It does not check that the added fields are optional, which the shortcut also requires.
- `tryMigrationShortcut` runs the shortcut and returns `true`, or returns `false` when there is no migration, it does not qualify, an added field is not an `Option` or a `Maybe` in `A` or is an optional case class, the columns do not fit as described [above](#adding-fields-without-a-rebuild--registermigration), the store has no saved schema hash, or the migration's source or target schema does not match the stored and current hashes. It also returns `false`, leaving the saved hash as it was, when a column cannot be added; call `rebuild` or `rebuildAll` then.
- `checkAndRebuild` compares the fingerprints, then runs the shortcut or a single-store rebuild, like the engine does on `start` for one source. On `start` with several sources the engine calls `rebuildAll`, so it replays every source. It returns `true` when it changed the store.

`SchemaEvolutionConfig` configures these helpers, not the engine:

```scala
final case class SchemaEvolutionConfig(
  rebuildParallelism: Int = 4,
  lazyRebuild: Boolean = false,
  enableMigrationShortcut: Boolean = true
)
```

- `enableMigrationShortcut = false` makes `checkAndRebuild` always rebuild.
- `rebuildParallelism` is how many projections `bulkRebuildPending` rebuilds at the same time.
- `lazyRebuild` is not read.

The other members of `SchemaEvolution`, `tryMigrationShortcutForSpec`, `registerMigration`, `lazyRebuildIfNeeded` and `bulkRebuildPending`, are the engine's own building blocks and are not meant to be called directly. A custom store takes part in a rebuild, in per-source watermarks and in the shortcut through `recreateTable`, `addColumn`, `updateLastProcessedSeqFor` and the other per-source metadata methods; see [ProjectionStore](./projection-store.md).

### `TagInfo` and `TagResolver`

The event store gathers what it knows about tags in a `TagInfo`, built by `TagResolver` from the event type and the migration:

```scala
final case class TagInfo(
  aliases: Map[String, String],
  allTags: Set[String],
  currentTags: Set[String],
  migration: DynamicMigration
) {
  def isOldTag(tag: String): Boolean
  def currentTagFor(oldTag: String): Option[String]
  def normalize(tag: String): String
  def migrateValue(dv: DynamicValue): Either[SchemaError, DynamicValue]
  def expandRequested(requested: Set[String]): Set[String]
  def unknownTags(distinctDbTags: Set[String]): Set[String]
}
```

- `aliases` maps each old tag to the current tag it became, with chains of renames followed.
- `currentTags` are the tags of the event type now, and `allTags` adds the old ones.
- `migration` is the migration the store was given.
- `isOldTag` and `currentTagFor` look a tag up in `aliases`. `normalize` returns the current tag for an old one, and any other tag unchanged.
- `expandRequested` widens the tags that a read asks for with their old names. An empty request means all the known tags.
- `unknownTags` returns the tags found in the database that are neither current nor old; they make the startup warning.
- `migrateValue` runs the migration on a decoded value. The store uses it only as a fallback, when a renamed event does not decode after its old case name was replaced.

```scala
object TagResolver {
  def resolve[E: Schema]: TagInfo
  def resolve[E: Schema](migration: Migration[E, E]): TagInfo
  def resolveOpt[E](opt: Option[Migration[E, E]])(using schema: Schema[E]): TagInfo
  def resolveImplicit[E: Schema](implicit migration: Migration[E, E] = null): TagInfo
  inline def resolveAuto[E](using schema: Schema[E]): TagInfo
  def currentTags[E](using schema: Schema[E]): Set[String]
  def allTags[E: Schema](migration: Migration[E, E] = null): Set[String]
  def aliases[E: Schema](migration: Migration[E, E] = null): Map[String, String]
  def aliasMap[E](migration: Migration[E, E]): Map[String, String]
  def aliasMapFromDynamic(dm: DynamicMigration): Map[String, String]
  def unknownTags(tagInfo: TagInfo, distinctDbTags: Set[String]): Set[String]
}
```

- `resolve` builds the `TagInfo` of an event type, with the aliases of a migration when you give one; `SQLiteEventStore.make` uses it. `resolveOpt` takes the migration as an `Option`, and `resolveImplicit` and `resolveAuto` use a migration found in implicit scope, if there is one.
- `currentTags`, `allTags` and `aliases` each return one part of the `TagInfo`. `aliasMap` gives the aliases of a migration with chains followed, and `aliasMapFromDynamic` the renames of a `DynamicMigration`, without following chains.
- `unknownTags` is the same as `TagInfo#unknownTags`.

The `TagResolver[E]` trait is a view of one `TagInfo`: implement `tagInfo`, and `aliases`, `allTags` and `currentTags` come from it. For how the event store uses its `TagInfo`, see [EventStore](./event-store.md#the-stores-tags--taginfo).

## See Also

- [ProjectionEngine](./projection-engine.md) — `start`, `query` and the engine's configuration.
- [EventStore[E]](./event-store.md) — the event store and its factories.
- [ProjectionStore[A]](./projection-store.md) — the store hooks `recreateTable` and `addColumn`.
- [Testing](./testing.md) — the in-memory helpers.
- [Migration](../schema/migration.md) — building a `Migration`: `addField`, `renameCase` and the other steps.
- [Modifier](../schema/modifier.md) — `alias`, `rename` and `config`.
