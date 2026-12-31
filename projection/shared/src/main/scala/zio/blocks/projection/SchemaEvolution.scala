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

package zio.blocks.projection

import zio.*
import zio.blocks.schema.{DynamicOptic, Modifier, Schema}
import zio.blocks.schema.migration.{Migration, MigrationAction}
import zio.blocks.sql.{ColumnMeta, SqlDialect, SqlNameMapper, Table}

/**
 * Settings for the functions of [[SchemaEvolution]] that take one.
 * [[ProjectionEngine]] does not read them; it has its own `lazyRebuild` and
 * `rebuildParallelism` in [[ProjectionEngineConfig]].
 *
 * @param rebuildParallelism
 *   how many projections `bulkRebuildPending` rebuilds at once
 * @param lazyRebuild
 *   not read by any function
 * @param enableMigrationShortcut
 *   whether `checkAndRebuild` tries the add-column shortcut before a full
 *   rebuild
 */
final case class SchemaEvolutionConfig(
  rebuildParallelism: Int = 4,
  lazyRebuild: Boolean = false,
  enableMigrationShortcut: Boolean = true
)

/** Holds the default [[SchemaEvolutionConfig]]. */
object SchemaEvolutionConfig {

  /**
   * The default settings: 4 rebuilds at once, and the migration shortcut on.
   */
  val default: SchemaEvolutionConfig = SchemaEvolutionConfig()
}

/**
 * Detects schema drift via [[SchemaHash]] and rebuilds or migrates projection
 * stores. [[ProjectionEngine]] calls these functions during `start` and
 * `query`; call them yourself to rebuild a projection on demand.
 *
 * @see
 *   [[https://zioblocks.com/reference/projection/migration/ Migration]]
 */
object SchemaEvolution {

  // Saved while a rebuild runs. It is no SHA-256 hash, so it matches no schema, and it is shorter than one
  private val RebuildingHash = "rebuilding"

  /**
   * Whether the store holds a schema hash that differs from the current hash of
   * `A`. A store without a hash, such as a new one, gives `false`.
   */
  def needsRebuild[A: Schema](store: ProjectionStore[A]): Task[Boolean] =
    for {
      current <- ZIO.succeed(SchemaHash.compute[A])
      stored  <- store.getSchemaHash
    } yield stored.exists(_ != current)

  /**
   * Brings the store up to date if [[needsRebuild]] says so: with the migration
   * shortcut when `config.enableMigrationShortcut` is on and `migrationOpt`
   * qualifies, and otherwise with a full [[rebuild]]. Returns whether it
   * changed anything.
   */
  @scala.annotation.nowarn
  def checkAndRebuild[A: Schema: EntityPath](
    store: ProjectionStore[A],
    eventStore: EventStore[?],
    spec: Projection[A],
    config: SchemaEvolutionConfig = SchemaEvolutionConfig.default,
    migrationOpt: Option[Migration[?, A]] = None
  ): Task[Boolean] =
    for {
      current <- ZIO.succeed(SchemaHash.compute[A])
      stored  <- store.getSchemaHash
      needs    = stored.exists(_ != current)
      rebuilt <- if (!needs) ZIO.succeed(false)
                 else if (!config.enableMigrationShortcut) rebuild(store, eventStore, spec, current).as(true)
                 else
                   tryMigrationShortcut(store, migrationOpt, current).flatMap {
                     case true  => ZIO.succeed(true)
                     case false => rebuild(store, eventStore, spec, current).as(true)
                   }
    } yield rebuilt

  /**
   * Rebuilds the rows from the events of one event store: saves `"rebuilding"`
   * as the schema hash, recreates the table (or empties it if that fails), sets
   * the source's watermark to `0`, applies the events that
   * `eventStore.readAll()` returns through the handlers of `spec`, saves the
   * highest sequence number as that source's watermark, and saves
   * `currentHash`.
   *
   * The source is the projection's first declared source, or `"_default"` when
   * it declares none. When the projection declares several sources, all their
   * watermarks are reset to `0`, so the engine later catches the other sources
   * up from the beginning instead of skipping their events; use [[rebuildAll]]
   * to replay every source at once.
   *
   * An event whose action fails is logged and skipped, and an `Insert` that
   * fails is tried again as an upsert. A read of the events that fails is
   * logged too; the source's watermark is saved at the last sequence the replay
   * applied, so the next catch-up resumes after it instead of applying those
   * events twice, and the hash is saved anyway.
   */
  def rebuild[A](
    store: ProjectionStore[A],
    eventStore: EventStore[?],
    spec: Projection[A],
    currentHash: String
  ): Task[Unit] = {
    val declared = sourceNamesOf(spec)
    rebuildInternal(store, declared, List(declared.head -> eventStore), spec, currentHash)
  }

  /**
   * Rebuilds the rows from the events of every source of a projection: saves
   * `"rebuilding"` as the schema hash, recreates the table (or empties it if
   * that fails), resets the watermark of each source in `sources` to `0`,
   * replays each source's events in the order given through the handlers of
   * `spec`, saves each source's highest sequence number as that source's
   * watermark, and saves `currentHash`.
   *
   * A source whose read fails is logged and keeps the watermark of the last
   * sequence the replay applied (or `0` if none), while the other sources still
   * save theirs; the next catch-up resumes the failed source after that
   * sequence without losing or repeating events. An event whose action fails is
   * logged and skipped without moving the watermark past it, until a later
   * event succeeds, and an `Insert` that fails is tried again as an upsert. If
   * saving a source's watermark fails, the whole rebuild fails and the new
   * schema hash is not saved. A rebuild that fails or is stopped leaves the
   * hash at `"rebuilding"`, so the next start rebuilds again, without the
   * migration shortcut.
   *
   * An empty `sources` list changes nothing, because there is no source to
   * replay into the emptied store. The engine checks for resolved sources
   * before calling this method.
   *
   * @param sources
   *   the resolved sources of the projection, as `(sourceName, eventStore)`
   *   pairs
   */
  def rebuildAll[A](
    store: ProjectionStore[A],
    sources: List[(String, EventStore[?])],
    spec: Projection[A],
    currentHash: String
  ): Task[Unit] =
    if (sources.isEmpty) ZIO.unit
    else rebuildInternal(store, sources.map(_._1).distinct, sources, spec, currentHash)

  private def sourceNamesOf(spec: Projection[?]): List[String] = {
    val declared = spec.bindings.map(_.sourceName).distinct
    if (declared.isEmpty) List("_default") else declared
  }

  private def rebuildInternal[A](
    store: ProjectionStore[A],
    resetSources: List[String],
    replays: List[(String, EventStore[?])],
    spec: Projection[A],
    currentHash: String
  ): Task[Unit] =
    for {
      // The old hash must be gone before the rows are: if the rebuild stops half way, a matching hash would let the next
      // start take the migration shortcut and skip it
      _ <- store.updateSchemaHash(RebuildingHash)
      _ <- store.recreateTable().catchAll(_ => store.truncate)
      _ <- ZIO.foreachDiscard(resetSources)(source => store.updateLastProcessedSeqFor(source, 0L))
      _ <- ZIO.foreachDiscard(replays) { case (source, eventStore) =>
             replaySource(store, source, eventStore, spec)
           }
      _ <- store.updateSchemaHash(currentHash)
    } yield ()

  /** Same as [[rebuild]], with the current hash of `A`'s schema. */
  @scala.annotation.nowarn
  def rebuildWithHash[A: Schema: EntityPath](
    store: ProjectionStore[A],
    eventStore: EventStore[?],
    spec: Projection[A]
  ): Task[Unit] = {
    val h = SchemaHash.compute[A]
    rebuild(store, eventStore, spec, h)
  }

  private def replaySource[A](
    store: ProjectionStore[A],
    source: String,
    eventStore: EventStore[?],
    spec: Projection[A]
  ): Task[Unit] = {
    val esAny = eventStore.asInstanceOf[EventStore[Any]]
    for {
      ref <- Ref.make[Long](0L)
      _   <- esAny
             .readAll()
             .mapZIO { env =>
               val ctx = ProjectionContext(env.entityId, env.timestamp, env.seq, Some(env.entityId))
               ZIO
                 .attempt(spec.handle(env.event, ctx, Some(source)))
                 .catchAll { e =>
                   ZIO.logError(
                     s"SchemaEvolution replay handler failed for source '$source' at seq ${env.seq}: ${e.getMessage}"
                   ) *> ZIO.succeed(None)
                 }
                 .flatMap {
                   case None      => ZIO.unit
                   case Some(act) =>
                     applyAction(store, act, ctx)
                       .flatMap(_ => ref.update(m => math.max(m, env.seq)))
                       .catchAll(e =>
                         ZIO.logError(
                           s"SchemaEvolution replay apply failed for source '$source' at seq ${env.seq}: ${e.getMessage}"
                         )
                       )
                 }
             }
             .runDrain
             .catchAll(e =>
               ZIO.logError(s"SchemaEvolution replay failed for source '$source': ${e.getMessage}") *> ZIO.unit
             )
      max <- ref.get
      _   <- store.updateLastProcessedSeqFor(source, max)
    } yield ()
  }

  private def applyAction[A](
    store: ProjectionStore[A],
    action: ProjectionAction[A],
    ctx: ProjectionContext
  ): Task[Unit] =
    action match {
      case ProjectionAction.Insert(v)    => store.insert(v).catchAll(_ => store.upsert(v))
      case ProjectionAction.Upsert(v)    => store.upsert(v)
      case ProjectionAction.Update(mods) => store.updateFields(ctx.entityId, mods)
      case ProjectionAction.Delete       => store.delete(ctx.entityId)
      case ProjectionAction.Truncate     => store.truncate
      case ProjectionAction.Noop         => ZIO.unit
    }

  // ---------------------------------------------------------------------------
  // Migration shortcut: ALTER TABLE ADD COLUMN for simple AddField migrations
  // ---------------------------------------------------------------------------

  /**
   * Whether `migration` has at least one action, and every action adds a
   * top-level field. Only such a migration can take the add-column shortcut,
   * and [[tryMigrationShortcut]] also requires every added field to be optional
   * in the row type, and not an optional record, which this method does not
   * check.
   */
  def isSimpleAddFieldMigration(migration: Migration[?, ?]): Boolean = {
    val actions = migration.dynamicMigration.actions
    actions.nonEmpty && actions.forall {
      case _: MigrationAction.AddField => true
      case _                           => false
    } && actions.forall {
      case a: MigrationAction.AddField => a.at.nodes.size == 1 && a.at.nodes.head.isInstanceOf[DynamicOptic.Node.Field]
      case _                           => false
    }
  }

  /**
   * Takes the add-column shortcut if `migrationOpt` is a simple add-field
   * migration that fits the stored rows: every action adds a top-level field,
   * every added field is an `Option` or a `Maybe` in `A`, the migration's
   * source schema matches the store's saved schema hash, and its target schema
   * matches `currentHash`. Adds the column of each added field, with the name
   * and type it has in `Table.derived[A]` (the field name in snake_case, or the
   * name from `@Modifier.rename`), and saves `currentHash` once every column
   * has been added. A `@Modifier.transient` field has no column.
   *
   * The new columns hold `NULL` in the existing rows, which read back as `None`
   * or `Maybe.absent`; the defaults of the migration are not written. A field
   * of any other type cannot be decoded from `NULL`, so a migration that adds
   * one needs a full rebuild.
   *
   * Returns `false`, changing nothing, when there is no such migration, when an
   * added field is not optional or is an optional record (which is stored under
   * `<field>_<subfield>` names), when the store has no saved hash, or when
   * either hash does not match. It also returns `false` when `Table.derived[A]`
   * fails, and when `addColumn` or saving the hash fails: the failure is
   * logged, the saved hash stays as it was, and the columns added before it
   * remain, so the caller must do a full rebuild. If the process stops between
   * two columns, the hash is still the old one, and the next call adds the
   * remaining columns; `addColumn` therefore has to succeed for a column that
   * is already there.
   */
  @scala.annotation.nowarn
  def tryMigrationShortcut[A: Schema: EntityPath](
    store: ProjectionStore[A],
    migrationOpt: Option[Migration[?, A]],
    currentHash: String
  ): Task[Boolean] =
    migrationOpt match {
      case None    => ZIO.succeed(false)
      case Some(m) =>
        if (!isSimpleAddFieldMigration(m.asInstanceOf[Migration[?, ?]])) ZIO.succeed(false)
        else {
          val sourceHash = SchemaHash.computeForSchema(m.sourceSchema)
          val targetHash = SchemaHash.computeForSchema(m.targetSchema)
          store.getSchemaHash.catchAll(_ => ZIO.succeed(None)).flatMap { stored =>
            val addActions = m.dynamicMigration.actions.collect { case a: MigrationAction.AddField => a }
            if (
              !stored.contains(sourceHash) || targetHash != currentHash ||
              !addActions.forall(_.fieldName.exists(isOptionalField(summon[Schema[A]], _)))
            ) ZIO.succeed(false)
            else
              ZIO
                .attempt(addedColumns[A](addActions.flatMap(_.fieldName)))
                .flatMap {
                  case None          => ZIO.succeed(false)
                  case Some(columns) =>
                    ZIO
                      .foreachDiscard(columns) { column =>
                        store.addColumn(column.name, SqlDialect.SQLite.typeName(column.dbValue))
                      }
                      .zipRight(store.updateSchemaHash(currentHash))
                      .as(true)
                }
                .catchAll(e => ZIO.logWarning(s"SchemaEvolution migration shortcut failed: ${e.getMessage}").as(false))
          }
        }
    }

  // Only an Option or Maybe column can be decoded from the NULL that ADD COLUMN leaves in the existing rows
  private def isOptionalField(schema: Schema[?], name: String): Boolean =
    schema.reflect.asRecord.exists(
      _.fields.exists(field => field.name == name && (field.value.isOption || field.value.isMaybe))
    )

  // The columns of `Table.derived[A]` that hold the added fields, or None when one of them is an optional record, which
  // is stored under `<field>_<subfield>` names, or has no column of its own. A transient field is not stored at all.
  private def addedColumns[A: Schema](names: Iterable[String]): Option[List[ColumnMeta]] = {
    val added  = names.toSet
    val fields = summon[Schema[A]].reflect.asRecord.toList
      .flatMap(_.fields)
      .filter(field => added(field.name) && !field.modifiers.exists(_.isInstanceOf[Modifier.transient]))
    if (fields.exists(_.value.optionInnerType.exists(_.isRecord))) None
    else {
      val columnsByName = Table.derived[A].columnsMeta.map(column => column.name -> column).toMap
      val columns       = fields.map { field =>
        val renamed = field.modifiers.collectFirst { case rename: Modifier.rename => rename.name }
        columnsByName.get(renamed.getOrElse(SqlNameMapper.SnakeCase(field.name)))
      }
      if (columns.forall(_.isDefined)) Some(columns.flatten) else None
    }
  }

  /**
   * [[tryMigrationShortcut]] for a projection whose row type is not known
   * statically, as the engine has it.
   */
  def tryMigrationShortcutForSpec(
    spec: Projection[?],
    store: ProjectionStore[?],
    migrationOpt: Option[Migration[?, ?]],
    currentHash: String
  ): Task[Boolean] = {
    val s                            = spec.asInstanceOf[Projection[Any]]
    implicit val schema: Schema[Any] = s.schema.asInstanceOf[Schema[Any]]
    implicit val ep: EntityPath[Any] =
      s.entityPath.map(_.asInstanceOf[EntityPath[Any]]).getOrElse(EntityPath[Any](s.name, "id"))
    tryMigrationShortcut[Any](
      store.asInstanceOf[ProjectionStore[Any]],
      migrationOpt.map(_.asInstanceOf[Migration[?, Any]]),
      currentHash
    )
  }

  /**
   * Adds `migration` to `registry` under `specName`, replacing any migration
   * already there.
   */
  @scala.annotation.nowarn
  def registerMigration[Old, New: Schema: EntityPath](
    migration: Migration[Old, New],
    registry: Ref[Map[String, Migration[?, ?]]],
    specName: String
  ): Task[Unit] =
    registry.update(_ + (specName -> migration.asInstanceOf[Migration[?, ?]]))

  // ---------------------------------------------------------------------------
  // Lazy rebuild helpers
  // ---------------------------------------------------------------------------

  /**
   * If `pendingRef` marks `spec` as pending, brings the store up to date (with
   * the shortcut or a full [[rebuild]]) and removes the mark. `rebuildSem`
   * makes concurrent callers wait, and the mark is checked again once the
   * permit is held, so the work runs once.
   */
  def lazyRebuildIfNeeded[A: Schema: EntityPath](
    store: ProjectionStore[A],
    eventStore: EventStore[?],
    spec: Projection[A],
    pendingRef: Ref[Map[String, Boolean]],
    rebuildSem: Semaphore,
    migrationOpt: Option[Migration[?, A]] = None
  ): Task[Unit] =
    pendingRef.get.map(_.getOrElse(spec.name, false)).flatMap {
      case false => ZIO.unit
      case true  =>
        rebuildSem.withPermit {
          pendingRef.get.map(_.getOrElse(spec.name, false)).flatMap {
            case false => ZIO.unit
            case true  =>
              val current = SchemaHash.compute[A]
              tryMigrationShortcut(store, migrationOpt, current).flatMap {
                case true  => pendingRef.update(_ - spec.name)
                case false =>
                  rebuild(store, eventStore, spec, current) *>
                    pendingRef.update(_ - spec.name)
              }
          }
        }
    }

  /**
   * Brings every projection that `pendingRef` marks as pending up to date,
   * `config.rebuildParallelism` at a time, and removes the marks. Each resolves
   * every source name of the projection against `eventStores`, falling back to
   * `"_default"` or any event store the way the engine does, and replays all
   * resolved sources. A projection with no resolved source stays pending. A
   * projection that fails is logged and stays pending.
   */
  def bulkRebuildPending(
    specs: List[Projection[?]],
    stores: Map[String, ProjectionStore[?]],
    eventStores: Map[String, EventStore[?]],
    pendingRef: Ref[Map[String, Boolean]],
    migrations: Map[String, Migration[?, ?]],
    config: SchemaEvolutionConfig
  ): Task[Unit] =
    pendingRef.get.flatMap { pending =>
      val toRebuild = specs.filter(s => pending.getOrElse(s.name, false))
      if (toRebuild.isEmpty) ZIO.unit
      else
        ZIO
          .foreachPar(toRebuild) { specAny =>
            val store   = stores(specAny.name).asInstanceOf[ProjectionStore[Any]]
            val sources = sourceNamesOf(specAny).flatMap { name =>
              eventStores
                .get(name)
                .orElse(eventStores.get("_default"))
                .orElse(eventStores.headOption.map(_._2))
                .map(name -> _)
            }
            if (sources.isEmpty) ZIO.unit
            else {
              val cur    = SchemaHash.compute[Any](using specAny.schema.asInstanceOf[Schema[Any]])
              val migOpt = migrations.get(specAny.name)
              tryMigrationShortcutForSpec(specAny, store, migOpt, cur).flatMap {
                case true  => pendingRef.update(_ - specAny.name)
                case false =>
                  val specCast = specAny.asInstanceOf[Projection[Any]]
                  rebuildAll[Any](store, sources, specCast, cur) *>
                    pendingRef.update(_ - specAny.name)
              }.catchAll(e => ZIO.logError(s"bulk rebuild $specAny failed: ${e.getMessage}") *> ZIO.unit)
            }
          }
          .withParallelism(config.rebuildParallelism)
          .unit
    }
}
