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
import zio.blocks.projection.testing.InMemoryProjectionStore
import zio.blocks.schema.Schema
import zio.stream.ZStream

import scala.util.Try

// ---------------------------------------------------------------------------
// Config
// ---------------------------------------------------------------------------

/**
 * Settings for a [[ProjectionEngine]].
 *
 * @param batchSize
 *   the most events read together while catching up on history. Each event of a
 *   batch is still applied, and its position saved, on its own.
 * @param batchTimeout
 *   how long catch-up waits for a batch to fill before it applies what it has
 * @param ringCapacity
 *   the capacity of the bounded hub that carries live events, where a hub is
 *   created from the config, as `TestEngine` does. An event store made with
 *   `SQLiteEventStore.make` has its own hub of 4,096 events.
 * @param rebuildParallelism
 *   the size of the groups in which the background pre-warm rebuilds pending
 *   projections when `lazyRebuild` is on. The groups, and the projections in
 *   them, are rebuilt one after the other.
 * @param lazyRebuild
 *   if `true`, a projection whose schema changed is only marked as pending at
 *   startup, and rebuilt on its first query or by the background pre-warm. If
 *   `false`, the default, it is rebuilt during `start`.
 * @param evolution
 *   settings for [[SchemaEvolution]]. The engine does not read them: it always
 *   tries the migration shortcut when a migration is registered for the
 *   projection, and uses its own `lazyRebuild` and `rebuildParallelism`.
 */
final case class ProjectionEngineConfig(
  batchSize: Int = 100,
  batchTimeout: zio.Duration = 50.millis,
  ringCapacity: Int = 4096,
  rebuildParallelism: Int = 4,
  lazyRebuild: Boolean = false,
  evolution: SchemaEvolutionConfig = SchemaEvolutionConfig.default
)

/** Holds the default [[ProjectionEngineConfig]]. */
object ProjectionEngineConfig {

  /**
   * The default settings: batches of 100 events with a 50 ms timeout, a hub
   * capacity of 4,096, groups of 4 for the pre-warm, and rebuilds during
   * `start`.
   */
  val default: ProjectionEngineConfig = ProjectionEngineConfig()
}

// ---------------------------------------------------------------------------
// Engine
// ---------------------------------------------------------------------------

/**
 * Runs projections: it reads events from [[EventStore]]s, applies each
 * [[Projection]]'s handlers, and keeps the results in [[ProjectionStore]]s that
 * can be queried.
 *
 * A [[Projection]] only describes what should happen. The engine is the part
 * that does it. Each projection gets a primary store, which is one SQLite file
 * per projection on the JVM or an in-memory map in tests.
 *
 * Lifecycle: [[start]] first upgrades any legacy single-watermark metadata,
 * compares each projection's stored schema hash with the current one, and
 * brings stale stores up to date unless `lazyRebuild` is on. Then, for each
 * source of each projection, it catches up on the events after that source's
 * own saved position, reading them in batches with `readFrom`, and only then
 * starts a fiber that follows the new events from the source's hub. `start`
 * returns once every source has caught up. [[query]] first applies any pending
 * lazy rebuild.
 *
 * Routing: for each event the engine builds a [[ProjectionContext]] from the
 * [[EventEnvelope]], runs the matching handler of the event's source (found
 * with [[Projection#handle]] and the source name), and applies the resulting
 * [[ProjectionAction]] to the store chosen by the projection's
 * [[ProjectionScope]]: the primary store for per-entity and global projections,
 * and a shard per routing key for cross-entity ones.
 *
 * Failures: an event whose handler throws, or that the store rejects, is logged
 * as an error and skipped; an event that no handler matches is skipped too, and
 * logged at debug level. Processing continues with the next event. The saved
 * position is updated after each event that succeeds, so a skipped event is not
 * retried once a later one succeeds.
 *
 * Persistence: the stores that `make`, `makeWithConfig` and
 * `makeWithStoresVarargs` create are SQLite files, so `sqlite-jdbc` must be on
 * the runtime classpath and the folders of the files must exist. A store opens
 * its file only when it is first used, so a missing driver or folder shows up
 * as a failure then, not when the engine is created.
 *
 * Create an engine with the factories on the companion object. `make` and
 * `makeWithConfig` give it no event stores, so it has nothing to read; to give
 * it event stores, create it with `makeWithStores` or `makeWithStoresVarargs`,
 * or use `TestEngine` in tests:
 *
 * {{{
 * import zio._
 * import zio.blocks.schema.{Modifier, Schema}
 *
 * case class PersonGreeted(name: String)
 * object PersonGreeted {
 *   implicit val schema: Schema[PersonGreeted] = Schema.derived[PersonGreeted]
 * }
 *
 * case class Greeting(@Modifier.id personId: String, message: String)
 * object Greeting {
 *   implicit val schema: Schema[Greeting]         = Schema.derived[Greeting]
 *   implicit val entityPath: EntityPath[Greeting] = EntityPath.derived[Greeting]
 * }
 *
 * val greetings: Projection[Greeting] = Projection[Greeting]("greetings")
 *   .from("people")
 *   .routeToSelf
 *   .on[PersonGreeted]
 *   .insert((e, ctx) => Greeting(ctx.entityId, "Hello, " + e.name + "!"))
 *
 * // Needs sqlite-jdbc at run time, and the folders events/ and persons/
 * val program: ZIO[Scope, Throwable, Option[Greeting]] =
 *   for {
 *     cache  <- TransactorCache.make()
 *     tx     <- cache.get("events/people.db")
 *     people <- SQLiteEventStore.make[PersonGreeted](tx)
 *     store  <- SQLiteProjectionStore.make[Greeting]("persons/greetings.db", cache)
 *     engine <- ProjectionEngine.makeWithStores(
 *                 List(greetings),
 *                 Map("greetings" -> store), // projection name -> its store
 *                 Map("people" -> people),   // source name -> its event store
 *                 cache
 *               )
 *     _      <- engine.start
 *     _      <- people.append("person-1", PersonGreeted("Ada"))
 *     row    <- engine.query(greetings, "person-1").delay(20.millis).repeatUntil(_.isDefined)
 *   } yield row
 * // ZIO.scoped(program) gives Some(Greeting(person-1,Hello, Ada!))
 * }}}
 *
 * The query polls because the live fiber applies an appended event a moment
 * later.
 *
 * @see
 *   [[https://zioblocks.com/reference/projection/projection-engine/ ProjectionEngine]]
 *
 * @param specs
 *   list of projections this engine manages
 * @param primaryStores
 *   per-spec primary stores keyed by spec name
 * @param eventStores
 *   per-source event stores keyed by source name
 * @param cache
 *   shared [[TransactorCache]] for SQLite connections
 * @param config
 *   the settings the engine was created with
 * @param shardsRef
 *   sharded stores for cross-entity routing
 * @param pendingRebuildRef
 *   specs pending lazy rebuild
 * @param migrationRegistry
 *   registered schema migrations
 * @param evolutionSem
 *   semaphore guarding rebuilds
 */
final class ProjectionEngine private[projection] (
  private val specs: List[Projection[?]],
  private val primaryStores: Map[String, ProjectionStore[?]],
  private val eventStores: Map[String, EventStore[?]],
  private val cache: TransactorCache,
  val config: ProjectionEngineConfig,
  private val shardsRef: Ref[Map[String, Map[String, ProjectionStore[?]]]],
  private val pendingRebuildRef: Ref[Map[String, Boolean]],
  private val migrationRegistry: Ref[Map[String, zio.blocks.schema.migration.Migration[?, ?]]],
  private val evolutionSem: Semaphore
) {

  /**
   * The [[TransactorCache]] that opens the engine's SQLite files: the one
   * `make` and `makeWithConfig` created, or the one given to `makeWithStores`
   * or `makeWithStoresVarargs`.
   *
   * Exposed for tests and for code that needs a connection to the same files.
   */
  def transactorCache: TransactorCache = cache

  /**
   * Registers how the row type of a projection changed, from `Old` to `New`, so
   * that the change can be handled without a full rebuild.
   *
   * When the stored rows are out of date and every action of `migration` adds a
   * top-level field that is an `Option` or a `Maybe` in `New`, the engine adds
   * the new columns with `ALTER TABLE ADD COLUMN` instead of replaying the
   * events. The existing rows read back as `None` or `Maybe.absent` in the new
   * fields, whatever default the migration gives. For any other migration,
   * including one that adds both optional and other fields, it rebuilds the
   * rows from the events as usual.
   *
   * An engine without event stores does neither: it keeps the rows and their
   * schema hash as they are.
   *
   * The engine takes the shortcut only when the migration's source schema
   * matches the schema hash saved with the rows and its target schema matches
   * the current row type; otherwise it rebuilds the rows from the events.
   *
   * Register it before `start`, which is when the schema is checked. That holds
   * with `lazyRebuild` too: `start` ends by forking a background rebuild, which
   * can run before a migration registered later. The migration is kept under
   * the projection's name, so registering another one replaces it.
   *
   * @param spec
   *   the projection the migration applies to
   * @param migration
   *   the migration from `Old` to `New`
   * @tparam Old
   *   the previous row type
   * @tparam New
   *   the current row type
   */
  def registerMigration[Old, New](
    spec: Projection[New],
    migration: zio.blocks.schema.migration.Migration[Old, New]
  ): Task[Unit] =
    migrationRegistry.update(_ + (spec.name -> migration.asInstanceOf[zio.blocks.schema.migration.Migration[?, ?]]))

  private def effectiveSourceNames(spec: Projection[?]): List[String] = {
    val declared = spec.bindings.map(_.sourceName).distinct
    if (declared.isEmpty) List("_default") else declared
  }

  private def lookupEventStore(sourceName: String): Option[EventStore[Any]] =
    eventStores
      .get(sourceName)
      .map(_.asInstanceOf[EventStore[Any]])
      .orElse(eventStores.get("_default").map(_.asInstanceOf[EventStore[Any]]))
      .orElse(eventStores.values.headOption.map(_.asInstanceOf[EventStore[Any]]))

  private def resolvedSourcesForSpec(spec: Projection[?]): List[(String, EventStore[Any])] =
    effectiveSourceNames(spec).flatMap(source => lookupEventStore(source).map(source -> _))

  private def currentHashFor(spec: Projection[?]): String =
    SchemaHash.compute(using spec.schema.asInstanceOf[zio.blocks.schema.Schema[Any]])

  private def checkSchemaAndRebuild(specAny: Projection[?]): Task[Boolean] = {
    val spec  = specAny.asInstanceOf[Projection[Any]]
    val store = primaryStores(spec.name).asInstanceOf[ProjectionStore[Any]]
    val cur   = currentHashFor(specAny)
    store.getSchemaHash.catchAll(_ => ZIO.succeed(None)).flatMap {
      case None =>
        store
          .updateSchemaHash(cur)
          .as(true)
          .catchAll(e =>
            ZIO.logError(s"ProjectionEngine[${spec.name}] schema hash update failed: ${e.getMessage}") *>
              ZIO.succeed(false)
          )
      case Some(stored) if stored == cur =>
        ZIO.succeed(true)
      case Some(_) =>
        if (config.lazyRebuild) {
          pendingRebuildRef.update(_ + (spec.name -> true)).as(true)
        } else {
          val sources = resolvedSourcesForSpec(specAny)
          if (sources.isEmpty) ZIO.succeed(true)
          else
            migrationRegistry.get.flatMap { regs =>
              val migOpt = regs.get(spec.name)
              SchemaEvolution.tryMigrationShortcutForSpec(specAny, store, migOpt, cur).flatMap {
                case true  => ZIO.succeed(true)
                case false => SchemaEvolution.rebuildAll(store, sources, spec, cur).as(true)
              }
            }.catchAll(e =>
              ZIO.logError(s"SchemaEvolution rebuild failed for ${spec.name}: ${e.getMessage}") *> ZIO.succeed(false)
            )
        }
    }
  }

  private def ensureRebuiltIfPending[A](spec: Projection[A]): Task[Unit] =
    pendingRebuildRef.get.map(_.getOrElse(spec.name, false)).flatMap {
      case false => ZIO.unit
      case true  =>
        evolutionSem.withPermit {
          pendingRebuildRef.get.map(_.getOrElse(spec.name, false)).flatMap {
            case false => ZIO.unit
            case true  =>
              val store   = primaryStores(spec.name).asInstanceOf[ProjectionStore[Any]]
              val sources = resolvedSourcesForSpec(spec)
              if (sources.isEmpty) pendingRebuildRef.update(_ - spec.name)
              else {
                val cur = currentHashFor(spec)
                migrationRegistry.get.flatMap { regs =>
                  val migOpt = regs.get(spec.name)
                  SchemaEvolution.tryMigrationShortcutForSpec(spec, store, migOpt, cur).flatMap {
                    case true  => pendingRebuildRef.update(_ - spec.name)
                    case false =>
                      SchemaEvolution.rebuildAll(store, sources, spec.asInstanceOf[Projection[Any]], cur) *>
                        pendingRebuildRef.update(_ - spec.name)
                  }
                }
              }
          }
        }
    }

  private def primaryStoreFor[A](spec: Projection[A]): ProjectionStore[A] =
    primaryStores(spec.name).asInstanceOf[ProjectionStore[A]]

  // Factory for shards: uses same store type as primary (SQLite on JVM, else InMemory)
  private def getOrCreateShard[A](spec: Projection[A], routingKey: String): Task[ProjectionStore[A]] = {
    val specName = spec.name
    shardsRef.get.flatMap { outer =>
      outer.get(specName).flatMap(_.get(routingKey)) match {
        case Some(cached) => ZIO.succeed(cached.asInstanceOf[ProjectionStore[A]])
        case None         =>
          val create: Task[ProjectionStore[A]] = {
            implicit val schema: Schema[A] = spec.schema
            implicit val ep: EntityPath[A] =
              spec.entityPath.getOrElse(EntityPath[A](specName, "id"))
            // If primary is SQLite, create SQLite shard with sanitized path
            val primary = primaryStores.get(specName)
            if (primary.exists(_.isInstanceOf[SQLiteProjectionStore[?]])) {
              val base      = spec.entityPath.map(_.basePath).getOrElse("projections")
              val sanitized = routingKey.replaceAll("[^a-zA-Z0-9_-]", "_").take(64)
              val shardPath = s"$base/${specName}_shard_$sanitized.db"
              SQLiteProjectionStore.make[A](shardPath, cache)
            } else InMemoryProjectionStore.make[A]
          }
          create.flatMap { newStore =>
            shardsRef.update { outer2 =>
              val inner = outer2.getOrElse(specName, Map.empty)
              outer2.updated(specName, inner.updated(routingKey, newStore.asInstanceOf[ProjectionStore[?]]))
            }.as(newStore)
          }
      }
    }
  }

  // Chooses the store for an event: the primary store, or, for a cross-entity projection, the shard of the event's
  // routing key (its entity ID when no `routedBy` function applies to the event). Creating a shard does not open its
  // file, so the fallback to the primary store below is never reached: a shard that cannot be opened makes the action
  // fail, and the event is logged as `apply failed` and skipped
  private def resolveTargetStore[A](
    spec: Projection[A],
    event: Any,
    ctx: ProjectionContext,
    sourceName: String
  ): Task[ProjectionStore[A]] = {
    // Use ctx fallback to ensure parameter is not unused
    val fallbackEntityId = ctx.entityId
    spec.scope match {
      case ProjectionScope.Global =>
        ZIO.succeed(primaryStoreFor(spec))
      case ProjectionScope.CrossEntity(extractor) =>
        val routingKeyAttempt: Option[String] = {
          val fromBinding = spec.bindings.find(_.sourceName == sourceName).flatMap { b =>
            b.routing match {
              case rm: RoutingMode.RoutedBy[?] =>
                Try(rm.asInstanceOf[RoutingMode.RoutedBy[Any]].extractAny(event)).toOption
              case _ => None
            }
          }
          fromBinding.orElse(Try(extractor(event)).toOption).orElse(Some(fallbackEntityId))
        }
        routingKeyAttempt match {
          case Some(key) =>
            getOrCreateShard(spec, key).catchAll { _ =>
              ZIO.succeed(primaryStoreFor(spec))
            }
          case None =>
            ZIO.succeed(primaryStoreFor(spec))
        }
      case _ =>
        // PerEntity or default: use primary
        ZIO.succeed(primaryStoreFor(spec))
    }
  }

  private def applyAction[A](
    store: ProjectionStore[A],
    action: ProjectionAction[A],
    ctx: ProjectionContext
  ): Task[Unit] =
    action match {
      case ProjectionAction.Insert(v)    => store.insert(v)
      case ProjectionAction.Upsert(v)    => store.upsert(v)
      case ProjectionAction.Update(mods) => store.updateFields(ctx.entityId, mods)
      case ProjectionAction.Delete       => store.delete(ctx.entityId)
      case ProjectionAction.Truncate     => store.truncate
      case ProjectionAction.Noop         => ZIO.unit
    }

  private def processBatch[A](
    spec: Projection[A],
    sourceName: String,
    batch: zio.Chunk[EventEnvelope[Any]]
  ): Task[Unit] = {
    val primary = primaryStoreFor(spec)
    // Each event is processed on its own. The source's watermark is set to the seq of each event whose action
    // succeeds, so a failed or unhandled event leaves it where it is, until a later success moves it past that event
    // for good. Each source has its own watermark, since every event store numbers its events from 1.
    ZIO
      .foldLeft(batch)(Option.empty[Long]) { (acc, env) =>
        val ctx                                            = ProjectionContext(env.entityId, env.timestamp, env.seq, Some(env.entityId))
        val handlerTask: Task[Option[ProjectionAction[A]]] =
          ZIO
            .attempt(spec.handle(env.event, ctx, Some(sourceName)))
            .catchAll { e =>
              ZIO.logError(s"ProjectionEngine[${spec.name}] handler failed at seq ${env.seq}: ${e.getMessage}") *>
                ZIO.succeed(None)
            }
        handlerTask.flatMap {
          case None =>
            // No handler or handler error: do NOT advance watermark, keep acc
            ZIO
              .logDebug(
                s"ProjectionEngine[${spec.name}] no handler for event ${env.event.getClass.getSimpleName} at seq ${env.seq}"
              )
              .as(acc)
          case Some(action) =>
            val processOne: Task[Option[Long]] =
              resolveTargetStore(spec, env.event, ctx, sourceName).flatMap { targetStore =>
                // Applying the action and saving the watermark are two separate writes, not one transaction, so a
                // crash between them leaves the event applied but not recorded, and the next start applies it again
                val transactional: Task[Unit] =
                  applyAction(targetStore.asInstanceOf[ProjectionStore[A]], action, ctx).flatMap { _ =>
                    primary.updateLastProcessedSeqFor(sourceName, env.seq)
                  }
                transactional.as(Some(env.seq)).catchAll { e =>
                  ZIO.logError(
                    s"ProjectionEngine[${spec.name}] apply failed at seq ${env.seq}: ${e.getMessage}"
                  ) *> ZIO.succeed(acc)
                }
              }.catchAll { e =>
                ZIO.logError(
                  s"ProjectionEngine[${spec.name}] routing failed at seq ${env.seq}: ${e.getMessage}"
                ) *> ZIO.succeed(acc)
              }
            processOne
        }
      }
      .flatMap {
        case Some(_) => ZIO.unit // watermark already at lastSuccess via per-event updates
        case None    => ZIO.unit // no successful event, watermark stays as before
      }
  }

  /**
   * Starts the engine.
   *
   * It first upgrades any legacy per-source metadata, then checks the schema of
   * each projection and, unless `lazyRebuild` is on, brings stale stores up to
   * date, with the migration shortcut or a full rebuild of every source. Then,
   * for each source of each projection, it applies the events after that
   * source's saved position and starts a fiber that follows the new events.
   * With `lazyRebuild` on, it also starts a fiber that rebuilds the pending
   * projections in the background. A projection whose metadata upgrade or
   * rebuild fails is logged and skipped for catch-up and pre-warm. An engine
   * with no event stores does not migrate legacy metadata, because it cannot
   * replay the rows a destructive multi-source upgrade would clear.
   *
   * Each source reads the event store with its name, or else the one named
   * `"_default"`, or else the first of the map, so a misspelt source name reads
   * another store instead of failing. Each source catches up from its own
   * watermark, kept in the projection's primary store, and is tracked
   * independently even though every event store numbers its events from 1. A
   * source without an event store, which only happens when the engine has no
   * event stores at all, is skipped with a warning. A source that fails with an
   * error is logged and skipped. The fibers run until the enclosing `Scope`
   * closes; there is no separate stop method.
   *
   * @return
   *   a scoped task that completes once every source has caught up and its live
   *   fiber has been started
   */
  def start: ZIO[Scope, Nothing, Unit] =
    for {
      failedMigrations <- Ref.make(Set.empty[String])
      _                <- ZIO.foreachDiscard(specs) { specAny =>
             val spec                = specAny.asInstanceOf[Projection[Any]]
             val store               = primaryStores(spec.name).asInstanceOf[ProjectionStore[Any]]
             val migrate: Task[Unit] =
               if (eventStores.isEmpty)
                 ZIO.logDebug(
                   s"ProjectionEngine[${spec.name}] no event stores - skipping legacy watermark migration"
                 )
               else store.migrateLegacyWatermark(effectiveSourceNames(specAny))
             migrate.foldZIO(
               e =>
                 ZIO.logError(
                   s"ProjectionEngine[${spec.name}] watermark migration failed: ${e.getMessage} - skipping"
                 ) *> failedMigrations.update(_ + spec.name),
               _ =>
                 checkSchemaAndRebuild(specAny).flatMap { ok =>
                   if (ok) ZIO.unit
                   else failedMigrations.update(_ + spec.name)
                 }.orDie
             )
           }
      _ <- ZIO.foreachDiscard(specs) { specAny =>
             failedMigrations.get.flatMap { failed =>
               if (failed.contains(specAny.name)) ZIO.unit
               else {
                 val spec        = specAny.asInstanceOf[Projection[Any]]
                 val sourceNames = effectiveSourceNames(specAny)
                 ZIO.foreachDiscard(sourceNames) { sourceName =>
                   val esOpt: Option[EventStore[Any]] = lookupEventStore(sourceName)

                   esOpt match {
                     case None =>
                       ZIO
                         .logWarning(
                           s"ProjectionEngine[${spec.name}] no EventStore for source '$sourceName' - skipping"
                         )
                         .unit
                     case Some(es) =>
                       val primary =
                         primaryStoreFor(specAny.asInstanceOf[Projection[Any]]).asInstanceOf[ProjectionStore[Any]]
                       // Catch up from this source's own watermark, then subscribe to the hub for live events. Live
                       // events are not filtered by seq. Nothing joins the two: an event appended while catch-up runs
                       // is seen by neither, and is skipped for good once a later event moves the watermark past it;
                       // an event stored before catch-up reads it but published after the subscription is seen by both.
                       val bindTask: ZIO[Scope, Throwable, Unit] =
                         for {
                           initialLast <- primary.getLastProcessedSeqFor(sourceName)
                           _           <- es
                                  .readFrom(initialLast)
                                  .groupedWithin(config.batchSize, config.batchTimeout)
                                  .mapZIO { chunk =>
                                    if (chunk.isEmpty) ZIO.unit
                                    else
                                      processBatch(
                                        spec.asInstanceOf[Projection[Any]],
                                        sourceName,
                                        chunk.asInstanceOf[zio.Chunk[EventEnvelope[Any]]]
                                      )
                                  }
                                  .runDrain
                           queue <- es.subscribe.subscribe
                           _     <- ZStream
                                  .fromQueue(queue)
                                  .mapZIO { env =>
                                    processBatch(
                                      spec.asInstanceOf[Projection[Any]],
                                      sourceName,
                                      zio.Chunk.single(env)
                                    )
                                  }
                                  .runDrain
                                  .forkScoped
                         } yield ()
                       bindTask.catchAll { e =>
                         ZIO.logError(s"ProjectionEngine[${spec.name}] bind failed: ${e.getMessage}") *> ZIO.unit
                       }
                   }
                 }
               }
             }
           }
      _ <- if (!config.lazyRebuild) ZIO.unit
           else
             ZIO
               .foreachDiscard(specs.grouped(config.rebuildParallelism).toList) { batch =>
                 ZIO.foreachDiscard(batch) { specAny =>
                   failedMigrations.get.flatMap { failed =>
                     if (failed.contains(specAny.name)) ZIO.unit
                     else {
                       val spec  = specAny.asInstanceOf[Projection[Any]]
                       val store =
                         primaryStores(spec.name).asInstanceOf[ProjectionStore[Any]]
                       val sources = resolvedSourcesForSpec(specAny)
                       if (sources.isEmpty) ZIO.unit
                       else
                         pendingRebuildRef.get.flatMap(_.get(spec.name) match {
                           case Some(true) =>
                             evolutionSem.withPermit {
                               pendingRebuildRef.get.flatMap(_.get(spec.name) match {
                                 case Some(true) =>
                                   val cur = currentHashFor(specAny)
                                   migrationRegistry.get.flatMap { regs =>
                                     val migOpt = regs.get(spec.name)
                                     SchemaEvolution
                                       .tryMigrationShortcutForSpec(specAny, store, migOpt, cur)
                                       .flatMap {
                                         case true  => pendingRebuildRef.update(_ - spec.name)
                                         case false =>
                                           SchemaEvolution.rebuildAll(store, sources, spec, cur) *>
                                             pendingRebuildRef.update(_ - spec.name)
                                       }
                                   }.catchAll(e =>
                                     ZIO.logError(s"Background rebuild of ${spec.name} failed: ${e.getMessage}")
                                   )
                                 case _ => ZIO.unit
                               })
                             }
                           case _ => ZIO.unit
                         })
                     }
                   }
                 }
               }
               .forkScoped
               .unit
    } yield ()

  // ---------------------------------------------------------------------------
  // Query
  // ---------------------------------------------------------------------------

  /**
   * Queries the projection for the entity with the given id.
   *
   * Ensures any pending lazy rebuild for `spec` is applied before reading. For
   * cross-entity projections, also searches the shards this engine has opened
   * if the primary store has no match. The engine opens a shard when it routes
   * an event to it, so after a restart a row kept in a shard is not found until
   * a new event goes to that shard, which is a known bug.
   *
   * @param spec
   *   the projection to query; it must be one this engine runs, or the task
   *   dies with a `NoSuchElementException`
   * @param entityId
   *   the entity id to look up
   * @tparam A
   *   the row type of the projection
   * @return
   *   the row, or `None` if no store has it
   */
  def query[A](spec: Projection[A], entityId: String): Task[Option[A]] =
    ensureRebuiltIfPending(spec) *>
      primaryStoreFor(spec).findById(entityId).flatMap {
        case some @ Some(_) => ZIO.succeed(some)
        case None           =>
          spec.scope match {
            case ProjectionScope.CrossEntity(_) =>
              shardsRef.get.flatMap { outer =>
                outer.get(spec.name) match {
                  case None        => ZIO.succeed(None)
                  case Some(inner) =>
                    ZIO
                      .foreach(inner.values.toList)(
                        _.asInstanceOf[ProjectionStore[A]].findById(entityId).catchAll(_ => ZIO.succeed(None))
                      )
                      .map(_.collectFirst { case Some(v) => v })
                }
              }
            case _ => ZIO.succeed(None)
          }
      }

  /**
   * Reads the row with the given ID from the projection with the given name, or
   * `None` if there is no such projection or row.
   *
   * Unlike [[query]], it neither applies a pending lazy rebuild nor searches
   * shards, and the caller chooses the result type `A` without it being
   * checked.
   *
   * @param specName
   *   the name of the projection
   * @param entityId
   *   the ID of the row
   * @return
   *   the row, or `None`
   */
  def queryByName[A](specName: String, entityId: String): Task[Option[A]] =
    primaryStores.get(specName) match {
      case Some(store) => store.asInstanceOf[ProjectionStore[A]].findById(entityId)
      case None        => ZIO.succeed(None)
    }

  /**
   * The smallest watermark among the projection's sources, or the watermark of
   * its only source for a single-source projection (the `"_default"` source if
   * it declares none). The watermarks are kept in the projection's primary
   * store, also for a cross-entity projection with shards.
   *
   * For a multi-source projection each source is tracked separately, because
   * every event store numbers its events from 1. For such a projection this
   * returns the lowest per-source number, so `0` as soon as one source has
   * applied no event yet; use [[getLastProcessedSeqFor]] to read one source's
   * watermark. The engine saves the watermark in a write after the row change,
   * so a query can see the new row while this still returns the previous
   * number.
   *
   * @param spec
   *   the projection; it must be one this engine runs, or the call throws a
   *   `NoSuchElementException`
   */
  def getLastProcessedSeq[A](spec: Projection[A]): Task[Long] = {
    val store = primaryStoreFor(spec)
    ZIO.foreach(effectiveSourceNames(spec))(store.getLastProcessedSeqFor).map(_.min)
  }

  /**
   * The watermark of one source of a projection: the sequence number of the
   * last event from `source` that the projection applied, or `0` if none yet.
   * The watermark is kept in the projection's primary store, and [[start]]
   * resumes that source after this number.
   *
   * @param spec
   *   the projection; it must be one this engine runs, or the call throws a
   *   `NoSuchElementException`
   * @param source
   *   the source name, as given to [[Projection#from]]
   */
  def getLastProcessedSeqFor[A](spec: Projection[A], source: String): Task[Long] =
    primaryStoreFor(spec).getLastProcessedSeqFor(source)

  /**
   * The primary store of each projection, keyed by projection name. Shards of
   * cross-entity projections are not included.
   */
  def storesMap: Map[String, ProjectionStore[?]] = primaryStores

  /**
   * The event stores, keyed by source name. It is empty for an engine made with
   * `make` or `makeWithConfig`.
   */
  def eventStoresMap: Map[String, EventStore[?]] = eventStores
}

/** Creates [[ProjectionEngine]]s, and checks names and folders. */
object ProjectionEngine {

  /**
   * Creates a bounded hub for live events, for example to pass to
   * `SQLiteEventStore.makeWithHub`. Publishing suspends when the hub is full,
   * so a slow consumer slows the producer down instead of losing events.
   *
   * @param capacity
   *   the most events the hub holds
   */
  def boundedHub[E](capacity: Int = 4096): UIO[Hub[EventEnvelope[E]]] = Hub.bounded[EventEnvelope[E]](capacity)

  /**
   * Checks that a projection name is safe to use as a file name, and throws
   * `IllegalArgumentException` if it is not. A name must be non-empty and made
   * of letters, digits, `_` and `-`.
   *
   * @param name
   *   the projection name to check
   * @throws java.lang.IllegalArgumentException
   *   if the name is invalid; the message starts with
   *   `requirement failed: invalid name`
   */
  def validateName(name: String): Unit =
    require(
      name.nonEmpty && !name.contains("/") && !name.contains("\\") && !name.contains("..") && name
        .matches("[a-zA-Z0-9_-]+"),
      s"invalid name $name"
    )

  /**
   * Checks that a folder path cannot escape the storage directory, and throws
   * `IllegalArgumentException` if it can. It rejects an empty path,
   * backslashes, `..`, `//`, `:`, NUL, and absolute paths including Windows
   * drive-letter paths such as `C:/data`. A nested relative path such as `a/b`
   * passes.
   *
   * @param path
   *   the folder path to check
   * @throws java.lang.IllegalArgumentException
   *   if the path is rejected
   */
  def validateBasePath(path: String): Unit = {
    require(
      path.nonEmpty && !path.contains("\\") && !path.contains("..") && !path.contains("//") &&
        !path.contains(":") && path.indexOf(0) < 0,
      s"invalid basePath $path"
    )
    // also forbid absolute or traversal segments
    require(!path.startsWith("/") && !path.contains("/../") && !path.endsWith("/.."), s"invalid basePath $path")
  }

  private def validateSpec(spec: Projection[?]): Unit = {
    validateName(spec.name)
    spec.entityPath.foreach { ep =>
      validateBasePath(ep.basePath)
      require(!ep.basePath.contains("\\"), s"invalid basePath ${ep.basePath}")
    }
    // validate @path annotation if present
    spec.entityPath.foreach { _ =>
      // EntityPath derived already checks, but also validate via schema typeId annotation
      val typeId  = spec.schema.reflect.typeId
      val pathAnn = typeId.annotations.collectFirst {
        case ann if ann.name == "path" =>
          ann.args.collectFirst { case zio.blocks.typeid.AnnotationArg.Const(v: String) => v }
      }.flatten
      pathAnn.foreach(validateBasePath)
    }
  }

  /**
   * Creates an engine for the given projections, with the default
   * [[ProjectionEngineConfig]].
   *
   * It checks the projection names and folders, creates a [[TransactorCache]]
   * that is closed with the enclosing `Scope`, and a SQLite store for each
   * projection: `global/<name>.db` for a global projection and
   * `<basePath>/<name>.db` otherwise. The engine has no event stores, so it has
   * nothing to read; to give it some, use `makeWithStores` or
   * `makeWithStoresVarargs` instead.
   *
   * Fails if a name or folder is invalid.
   *
   * @param specs
   *   the projections to run
   */
  def make(specs: Projection[?]*): ZIO[Scope, Throwable, ProjectionEngine] =
    makeWithConfig(ProjectionEngineConfig.default, specs*)

  /**
   * Like [[make]], with the settings `config`.
   *
   * @param config
   *   the settings
   * @param specs
   *   the projections to run
   */
  def makeWithConfig(
    config: ProjectionEngineConfig,
    specs: Projection[?]*
  ): ZIO[Scope, Throwable, ProjectionEngine] =
    for {
      _             <- ZIO.attempt(specs.foreach(validateSpec))
      cache         <- TransactorCache.make()
      shardsRef     <- Ref.make(Map.empty[String, Map[String, ProjectionStore[?]]])
      pendingRef    <- Ref.make(Map.empty[String, Boolean])
      migReg        <- Ref.make(Map.empty[String, zio.blocks.schema.migration.Migration[?, ?]])
      sem           <- Semaphore.make(1)
      primaryStores <- ZIO
                         .foreach(specs.toList) { specAny =>
                           val spec = specAny.asInstanceOf[Projection[Any]]
                           val path = spec.scope match {
                             case ProjectionScope.Global => s"global/${spec.name}.db"
                             case _                      =>
                               spec.entityPath match {
                                 case Some(ep) => s"${ep.basePath}/${spec.name}.db"
                                 case None     => s"projections/${spec.name}.db"
                               }
                           }
                           // validate path components
                           validateBasePath(path.split("/").headOption.getOrElse(path))
                           createStoreForSpec(specAny, path, cache).map(store => spec.name -> store)
                         }
                         .map(_.toMap)
    } yield new ProjectionEngine(
      specs.toList,
      primaryStores,
      Map.empty,
      cache,
      config,
      shardsRef,
      pendingRef,
      migReg,
      sem
    )

  /**
   * Creates an engine from stores you made yourself, instead of creating them.
   * This is how an engine is given event stores to read from, and how
   * `TestEngine` wires its in-memory stores.
   *
   * It neither creates nor opens any store, and `stores` must have an entry for
   * every projection. An invalid projection name or folder is a defect, not a
   * typed error.
   *
   * When the primary store of a cross-entity projection is a
   * [[SQLiteProjectionStore]], the engine creates each shard as
   * `<basePath>/<name>_shard_<key>.db`, relative to the working directory,
   * wherever the primary store's file is. The key is cut to 64 characters, and
   * characters other than letters, digits, `_` and `-` become `_`. With any
   * other primary store, shards are in-memory stores.
   *
   * @param specs
   *   the projections to run
   * @param stores
   *   the primary store of each projection, keyed by projection name
   * @param eventStores
   *   the event store of each source, keyed by the source name given to `from`
   * @param cache
   *   the cache that opens the SQLite files; the engine also opens the shards
   *   of cross-entity projections with it
   * @param config
   *   the settings
   */
  def makeWithStores(
    specs: List[Projection[?]],
    stores: Map[String, ProjectionStore[?]],
    eventStores: Map[String, EventStore[?]],
    cache: TransactorCache,
    config: ProjectionEngineConfig = ProjectionEngineConfig.default
  ): UIO[ProjectionEngine] =
    for {
      _          <- ZIO.attempt(specs.foreach(validateSpec)).orDie
      shardsRef  <- Ref.make(Map.empty[String, Map[String, ProjectionStore[?]]])
      pendingRef <- Ref.make(Map.empty[String, Boolean])
      migReg     <- Ref.make(Map.empty[String, zio.blocks.schema.migration.Migration[?, ?]])
      sem        <- Semaphore.make(1)
    } yield new ProjectionEngine(specs, stores, eventStores, cache, config, shardsRef, pendingRef, migReg, sem)

  /**
   * Like [[makeWithStores]] in that it takes event stores, but it creates the
   * primary stores itself, the way [[make]] does. The projections are passed in
   * a second parameter list.
   *
   * Unlike `makeWithStores`, an invalid projection name or folder fails the
   * task.
   *
   * @param cache
   *   the cache that opens the SQLite files
   * @param eventStores
   *   the event store of each source, keyed by the source name given to `from`
   * @param config
   *   the settings
   * @param specs
   *   the projections to run
   */
  def makeWithStoresVarargs(
    cache: TransactorCache,
    eventStores: Map[String, EventStore[?]],
    config: ProjectionEngineConfig = ProjectionEngineConfig.default
  )(specs: Projection[?]*): Task[ProjectionEngine] =
    for {
      _             <- ZIO.attempt(specs.foreach(validateSpec))
      shardsRef     <- Ref.make(Map.empty[String, Map[String, ProjectionStore[?]]])
      pendingRef    <- Ref.make(Map.empty[String, Boolean])
      migReg        <- Ref.make(Map.empty[String, zio.blocks.schema.migration.Migration[?, ?]])
      sem           <- Semaphore.make(1)
      primaryStores <- ZIO
                         .foreach(specs.toList) { specAny =>
                           val spec = specAny.asInstanceOf[Projection[Any]]
                           val path = spec.scope match {
                             case ProjectionScope.Global => s"global/${spec.name}.db"
                             case _                      =>
                               spec.entityPath match {
                                 case Some(ep) => s"${ep.basePath}/${spec.name}.db"
                                 case None     => s"projections/${spec.name}.db"
                               }
                           }
                           validateBasePath(path.split("/").headOption.getOrElse(path))
                           createStoreForSpec(specAny, path, cache).map(store => spec.name -> store)
                         }
                         .map(_.toMap)
    } yield new ProjectionEngine(
      specs.toList,
      primaryStores,
      eventStores,
      cache,
      config,
      shardsRef,
      pendingRef,
      migReg,
      sem
    )

  private def createStoreForSpec(
    specAny: Projection[?],
    path: String,
    cache: TransactorCache
  ): Task[ProjectionStore[?]] = {
    // Validate store path for traversal (M3)
    validateBasePath(path.split("/").headOption.getOrElse(path))
    require(!path.contains("\\") && !path.contains(".."), s"invalid store path $path")
    val spec                         = specAny.asInstanceOf[Projection[Any]]
    implicit val schema: Schema[Any] = spec.schema.asInstanceOf[Schema[Any]]
    implicit val ep: EntityPath[Any] =
      spec.entityPath.map(_.asInstanceOf[EntityPath[Any]]).getOrElse(EntityPath[Any](spec.name, "id"))
    // JVM: SQLite store (projection is JVM-only per 0976c318); fallback to InMemory on any error
    SQLiteProjectionStore
      .make[Any](path, cache)
      .map(_.asInstanceOf[ProjectionStore[?]])
      .catchAll(_ => createInMemoryForSpec(specAny))
  }

  private def createInMemoryForSpec(specAny: Projection[?]): Task[ProjectionStore[?]] = {
    val spec                         = specAny.asInstanceOf[Projection[Any]]
    implicit val schema: Schema[Any] = spec.schema.asInstanceOf[Schema[Any]]
    implicit val ep: EntityPath[Any] =
      spec.entityPath.map(_.asInstanceOf[EntityPath[Any]]).getOrElse(EntityPath[Any]("projections", "id"))
    InMemoryProjectionStore.make[Any].map(_.asInstanceOf[ProjectionStore[?]])
  }
}
