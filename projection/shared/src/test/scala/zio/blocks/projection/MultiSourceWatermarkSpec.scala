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
import zio.blocks.chunk.Chunk
import zio.blocks.projection.testing.InMemoryProjectionStore
import zio.blocks.schema.{Modifier, Schema, SchemaExpr}
import zio.blocks.schema.migration.Migration
import zio.stream.ZStream
import zio.test.*

import java.time.Instant

object MultiSourceWatermarkSpec extends ZIOSpecDefault {

  // ---------------------------------------------------------------------------
  // Models and events
  // ---------------------------------------------------------------------------

  case class CounterRow(@Modifier.id id: String, aCount: Long, bCount: Long)
  object CounterRow {
    implicit val schema: Schema[CounterRow]         = Schema.derived[CounterRow]
    implicit val entityPath: EntityPath[CounterRow] = EntityPath.derived[CounterRow]
  }

  case class AInc()
  object AInc { implicit val schema: Schema[AInc] = Schema.derived[AInc] }

  case class BInc()
  object BInc { implicit val schema: Schema[BInc] = Schema.derived[BInc] }

  case class Item(@Modifier.id id: String, label: String)
  object Item {
    implicit val schema: Schema[Item]         = Schema.derived[Item]
    implicit val entityPath: EntityPath[Item] = EntityPath.derived[Item]
  }

  case class ItemAdded(group: String, label: String)
  object ItemAdded { implicit val schema: Schema[ItemAdded] = Schema.derived[ItemAdded] }

  case class ItemRenamed(group: String, label: String)
  object ItemRenamed { implicit val schema: Schema[ItemRenamed] = Schema.derived[ItemRenamed] }

  case class GroupCounter(@Modifier.id id: String, count: Long)
  object GroupCounter {
    implicit val schema: Schema[GroupCounter]         = Schema.derived[GroupCounter]
    implicit val entityPath: EntityPath[GroupCounter] = EntityPath.derived[GroupCounter]
  }

  case class GroupInc(group: String)
  object GroupInc { implicit val schema: Schema[GroupInc] = Schema.derived[GroupInc] }

  case class Tagged(@Modifier.id id: String, value: String)
  object Tagged {
    implicit val schema: Schema[Tagged]         = Schema.derived[Tagged]
    implicit val entityPath: EntityPath[Tagged] = EntityPath.derived[Tagged]
  }

  case class TagEvent(value: String)
  object TagEvent { implicit val schema: Schema[TagEvent] = Schema.derived[TagEvent] }

  case class LegacyStats(@Modifier.id id: String, aCount: Long, bCount: Long)
  object LegacyStats {
    implicit val schema: Schema[LegacyStats]         = Schema.derived[LegacyStats]
    implicit val entityPath: EntityPath[LegacyStats] = EntityPath.derived[LegacyStats]
  }

  case class StatsWithNote(@Modifier.id id: String, aCount: Long, bCount: Long, note: Option[String])
  object StatsWithNote {
    implicit val schema: Schema[StatsWithNote]         = Schema.derived[StatsWithNote]
    implicit val entityPath: EntityPath[StatsWithNote] = EntityPath.derived[StatsWithNote]
  }

  private def literal[A: Schema](value: A): SchemaExpr[Any, A] = SchemaExpr.literal(value)

  private def statsProjection: Projection[CounterRow] =
    Projection[CounterRow]("stats")
      .from("srcA")
      .routeToAll
      .on[AInc]
      .aggregate(FieldUpdate.Increment("a_count", 1L))
      .from("srcB")
      .routeToAll
      .on[BInc]
      .aggregate(FieldUpdate.Increment("b_count", 1L))

  private def singleSourceProjection: Projection[CounterRow] =
    Projection[CounterRow]("statsSingle")
      .from("ev")
      .routeToAll
      .on[AInc]
      .aggregate(FieldUpdate.Increment("a_count", 1L))

  private final class FailingMigrationStore[A](delegate: ProjectionStore[A]) extends ProjectionStore[A] {
    def insert(a: A): Task[Unit]                                                  = delegate.insert(a)
    def upsert(a: A): Task[Unit]                                                  = delegate.upsert(a)
    def updateFields(id: String, updates: Chunk[FieldUpdate]): Task[Unit]         = delegate.updateFields(id, updates)
    def delete(id: String): Task[Unit]                                            = delegate.delete(id)
    def truncate: Task[Unit]                                                      = delegate.truncate
    def findById(id: String): Task[Option[A]]                                     = delegate.findById(id)
    def getLastProcessedSeq: Task[Long]                                           = delegate.getLastProcessedSeq
    def updateLastProcessedSeq(seq: Long): Task[Unit]                             = delegate.updateLastProcessedSeq(seq)
    def getSchemaHash: Task[Option[String]]                                       = delegate.getSchemaHash
    def updateSchemaHash(hash: String): Task[Unit]                                = delegate.updateSchemaHash(hash)
    override def getLastProcessedSeqFor(source: String): Task[Long]               = delegate.getLastProcessedSeqFor(source)
    override def updateLastProcessedSeqFor(source: String, seq: Long): Task[Unit] =
      delegate.updateLastProcessedSeqFor(source, seq)
    override def migrateLegacyWatermark(sources: List[String]): Task[Unit] =
      ZIO.fail(new RuntimeException("metadata unavailable"))
  }

  private final class FailingWatermarkWriteStore[A](delegate: ProjectionStore[A]) extends ProjectionStore[A] {
    def insert(a: A): Task[Unit]                                                  = delegate.insert(a)
    def upsert(a: A): Task[Unit]                                                  = delegate.upsert(a)
    def updateFields(id: String, updates: Chunk[FieldUpdate]): Task[Unit]         = delegate.updateFields(id, updates)
    def delete(id: String): Task[Unit]                                            = delegate.delete(id)
    def truncate: Task[Unit]                                                      = delegate.truncate
    def findById(id: String): Task[Option[A]]                                     = delegate.findById(id)
    def getLastProcessedSeq: Task[Long]                                           = delegate.getLastProcessedSeq
    def updateLastProcessedSeq(seq: Long): Task[Unit]                             = delegate.updateLastProcessedSeq(seq)
    def getSchemaHash: Task[Option[String]]                                       = delegate.getSchemaHash
    def updateSchemaHash(hash: String): Task[Unit]                                = delegate.updateSchemaHash(hash)
    override def getLastProcessedSeqFor(source: String): Task[Long]               = delegate.getLastProcessedSeqFor(source)
    override def updateLastProcessedSeqFor(source: String, seq: Long): Task[Unit] =
      if (seq > 0L) ZIO.fail(new RuntimeException("watermark write failed"))
      else delegate.updateLastProcessedSeqFor(source, seq)
    override def migrateLegacyWatermark(sources: List[String]): Task[Unit] =
      delegate.migrateLegacyWatermark(sources)
  }

  // ---------------------------------------------------------------------------
  // In-memory EventStore for restart tests (keeps events across engine starts)
  // ---------------------------------------------------------------------------

  private final class InMemEventStore[E](
    hub: Hub[EventEnvelope[E]],
    buffer: Ref[List[EventEnvelope[E]]],
    counter: Ref[Long]
  ) extends EventStore[E] {

    def subscribe: Hub[EventEnvelope[E]] = hub

    def append(entityId: String, event: E): Task[Long] =
      for {
        seq <- counter.updateAndGet(_ + 1)
        env  = EventEnvelope(seq, event.getClass.getSimpleName.stripSuffix("$"), event, Instant.now(), entityId)
        _   <- buffer.update(_ :+ env)
        _   <- hub.publish(env).unit
      } yield seq

    def readFrom(afterSeq: Long, tags: Set[String] = Set.empty): ZStream[Any, Throwable, EventEnvelope[E]] =
      ZStream.unwrap {
        buffer.get.map { list =>
          ZStream.fromIterable(
            list.filter(_.seq > afterSeq).filter(e => tags.isEmpty || tags.contains(e.tag))
          )
        }
      }

    def readAll(tags: Set[String] = Set.empty): ZStream[Any, Throwable, EventEnvelope[E]] =
      readFrom(0L, tags)
  }

  private final class FailingReadAllStore[E](
    delegate: EventStore[E],
    emitBeforeFailure: Int
  ) extends EventStore[E] {
    def subscribe: Hub[EventEnvelope[E]]                                                       = delegate.subscribe
    def append(entityId: String, event: E): Task[Long]                                         = delegate.append(entityId, event)
    def readFrom(afterSeq: Long, tags: Set[String]): ZStream[Any, Throwable, EventEnvelope[E]] =
      ZStream.fail(new RuntimeException("source unavailable"))
    def readAll(tags: Set[String]): ZStream[Any, Throwable, EventEnvelope[E]] =
      delegate.readAll(tags).take(emitBeforeFailure.toLong) ++ ZStream.fail(new RuntimeException("interrupted rebuild"))
  }

  private def makeEventStore[E]: UIO[InMemEventStore[E]] =
    for {
      hub     <- Hub.unbounded[EventEnvelope[E]]
      buffer  <- Ref.make(List.empty[EventEnvelope[E]])
      counter <- Ref.make(0L)
    } yield new InMemEventStore[E](hub, buffer, counter)

  private def currentHash[A: Schema]: String = SchemaHash.compute[A]

  // ---------------------------------------------------------------------------
  // Spec
  // ---------------------------------------------------------------------------

  def spec: Spec[TestEnvironment, Any] = suite("MultiSourceWatermarkSpec")(
    suite("multi-source watermarks")(
      test("restart resumes each source from its own watermark and applies lower-sequence events of another source") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[CounterRow]
            a     <- makeEventStore[AInc]
            b     <- makeEventStore[BInc]
            spec   = statsProjection
            _     <- ZIO.foreachDiscard(1 to 3)(_ => a.append("agg", AInc()))
            _     <- ZIO.scoped {
                   for {
                     engine <- ProjectionEngine.makeWithStores(
                                 List(spec),
                                 Map(spec.name -> store),
                                 Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                                 cache
                               )
                     _ <- engine.start
                   } yield ()
                 }
            row1 <- store.findById("agg")
            wa1  <- store.getLastProcessedSeqFor("srcA")
            wb1  <- store.getLastProcessedSeqFor("srcB")
            // While stopped, append events to B whose sequence numbers are below A's watermark (3).
            _  <- ZIO.foreachDiscard(1 to 2)(_ => b.append("agg", BInc()))
            e2 <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> store),
                    Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                    cache
                  )
            _    <- ZIO.scoped(e2.start)
            row2 <- store.findById("agg")
            wa2  <- e2.getLastProcessedSeqFor(spec, "srcA")
            wb2  <- e2.getLastProcessedSeqFor(spec, "srcB")
            min  <- e2.getLastProcessedSeq(spec)
          } yield assertTrue(
            row1.exists(r => r.aCount == 3L && r.bCount == 0L),
            wa1 == 3L,
            wb1 == 0L,
            row2.exists(r => r.aCount == 3L && r.bCount == 2L),
            wa2 == 3L,
            wb2 == 2L,
            min == 2L
          )
        }
      },
      test("events arriving on several sources while stopped all apply after restart") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[CounterRow]
            a     <- makeEventStore[AInc]
            b     <- makeEventStore[BInc]
            spec   = statsProjection
            _     <- ZIO.foreachDiscard(1 to 2)(_ => a.append("agg", AInc()))
            _     <- b.append("agg", BInc())
            _     <- ZIO.scoped(
                   ProjectionEngine
                     .makeWithStores(
                       List(spec),
                       Map(spec.name -> store),
                       Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                       cache
                     )
                     .flatMap(_.start)
                 )
            row1 <- store.findById("agg")
            // While stopped: more events on both sources.
            _  <- ZIO.foreachDiscard(1 to 2)(_ => a.append("agg", AInc()))
            _  <- ZIO.foreachDiscard(1 to 2)(_ => b.append("agg", BInc()))
            e2 <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> store),
                    Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                    cache
                  )
            _    <- ZIO.scoped(e2.start)
            row2 <- store.findById("agg")
            wa   <- e2.getLastProcessedSeqFor(spec, "srcA")
            wb   <- e2.getLastProcessedSeqFor(spec, "srcB")
          } yield assertTrue(
            row1.exists(r => r.aCount == 2L && r.bCount == 1L),
            row2.exists(r => r.aCount == 4L && r.bCount == 3L),
            wa == 4L,
            wb == 3L
          )
        }
      },
      test("failed legacy migration skips catch-up instead of replaying from zero") {
        ZIO.scoped {
          for {
            cache  <- TransactorCache.make()
            base   <- InMemoryProjectionStore.make[CounterRow]
            store   = new FailingMigrationStore[CounterRow](base)
            ev     <- makeEventStore[AInc]
            spec    = singleSourceProjection
            _      <- ev.append("agg", AInc())
            engine <- ProjectionEngine.makeWithStores(
                        List(spec),
                        Map(spec.name -> (store: ProjectionStore[CounterRow])),
                        Map("ev"      -> (ev: EventStore[?])),
                        cache
                      )
            _   <- engine.start
            row <- base.findById("agg")
            seq <- base.getLastProcessedSeqFor("ev")
          } yield assertTrue(row.isEmpty, seq == 0L)
        }
      }
    ),
    suite("full rebuild with multiple sources")(
      test("schema change replays every source and restores per-source watermarks") {
        ZIO.scoped {
          for {
            cache  <- TransactorCache.make()
            store  <- InMemoryProjectionStore.make[CounterRow]
            a      <- makeEventStore[AInc]
            b      <- makeEventStore[BInc]
            spec    = statsProjection
            _      <- ZIO.foreachDiscard(1 to 2)(_ => a.append("agg", AInc()))
            _      <- b.append("agg", BInc())
            _      <- store.upsert(CounterRow("agg", 99L, 99L))
            _      <- store.updateSchemaHash("stale-schema-hash")
            engine <- ProjectionEngine.makeWithStores(
                        List(spec),
                        Map(spec.name -> store),
                        Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                        cache
                      )
            _    <- engine.start
            row  <- store.findById("agg")
            wa   <- engine.getLastProcessedSeqFor(spec, "srcA")
            wb   <- engine.getLastProcessedSeqFor(spec, "srcB")
            hash <- store.getSchemaHash
          } yield assertTrue(
            row.exists(r => r.aCount == 2L && r.bCount == 1L),
            wa == 2L,
            wb == 1L,
            hash.contains(currentHash[CounterRow])
          )
        }
      },
      test("failure during rebuild persists the last applied sequence per source") {
        ZIO.scoped {
          for {
            store <- InMemoryProjectionStore.make[CounterRow]
            a     <- makeEventStore[AInc]
            b     <- makeEventStore[BInc]
            spec   = statsProjection
            _     <- ZIO.foreachDiscard(1 to 2)(_ => a.append("agg", AInc()))
            _     <- ZIO.foreachDiscard(1 to 2)(_ => b.append("agg", BInc()))
            // Let the interrupted rebuild apply one event of B before failing.
            _ <- SchemaEvolution.rebuildAll(
                   store,
                   List("srcA" -> (a: EventStore[?]), "srcB" -> (new FailingReadAllStore[BInc](b, 1): EventStore[?])),
                   spec,
                   currentHash[CounterRow]
                 )
            row1  <- store.findById("agg")
            wa1   <- store.getLastProcessedSeqFor("srcA")
            wb1   <- store.getLastProcessedSeqFor("srcB")
            hash1 <- store.getSchemaHash
            _     <- SchemaEvolution.rebuildAll(
                   store,
                   List("srcA" -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                   spec,
                   currentHash[CounterRow]
                 )
            row2 <- store.findById("agg")
            wa2  <- store.getLastProcessedSeqFor("srcA")
            wb2  <- store.getLastProcessedSeqFor("srcB")
          } yield assertTrue(
            row1.exists(r => r.aCount == 2L && r.bCount == 1L),
            wa1 == 2L,
            wb1 == 1L,
            hash1.contains(currentHash[CounterRow]),
            row2.exists(r => r.aCount == 2L && r.bCount == 2L),
            wa2 == 2L,
            wb2 == 2L
          )
        }
      },
      test("engine restart after a failed rebuild resumes without replaying applied events") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[CounterRow]
            a     <- makeEventStore[AInc]
            b     <- makeEventStore[BInc]
            spec   = statsProjection
            _     <- ZIO.foreachDiscard(1 to 2)(_ => a.append("agg", AInc()))
            _     <- ZIO.foreachDiscard(1 to 2)(_ => b.append("agg", BInc()))
            _     <- store.upsert(CounterRow("agg", 99L, 99L))
            _     <- store.updateSchemaHash("stale-schema-hash")
            e1    <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> store),
                    Map(
                      "srcA" -> (a: EventStore[?]),
                      "srcB" -> (new FailingReadAllStore[BInc](b, 1): EventStore[?])
                    ),
                    cache
                  )
            _     <- ZIO.scoped(e1.start)
            row1  <- store.findById("agg")
            wa1   <- store.getLastProcessedSeqFor("srcA")
            wb1   <- store.getLastProcessedSeqFor("srcB")
            hash1 <- store.getSchemaHash
            e2    <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> store),
                    Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                    cache
                  )
            _    <- ZIO.scoped(e2.start)
            row2 <- store.findById("agg")
            wa2  <- e2.getLastProcessedSeqFor(spec, "srcA")
            wb2  <- e2.getLastProcessedSeqFor(spec, "srcB")
          } yield assertTrue(
            row1.exists(r => r.aCount == 2L && r.bCount == 1L),
            wa1 == 2L,
            wb1 == 1L,
            hash1.contains(currentHash[CounterRow]),
            row2.exists(r => r.aCount == 2L && r.bCount == 2L),
            wa2 == 2L,
            wb2 == 2L
          )
        }
      },
      test("failed watermark write during rebuild does not save the new schema hash and skips catch-up") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            base  <- InMemoryProjectionStore.make[CounterRow]
            store  = new FailingWatermarkWriteStore[CounterRow](base)
            a     <- makeEventStore[AInc]
            b     <- makeEventStore[BInc]
            spec   = statsProjection
            _     <- ZIO.foreachDiscard(1 to 2)(_ => a.append("agg", AInc()))
            _     <- b.append("agg", BInc())
            _     <- base.upsert(CounterRow("agg", 99L, 99L))
            _     <- base.updateSchemaHash("stale-schema-hash")
            e1    <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> (store: ProjectionStore[CounterRow])),
                    Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                    cache
                  )
            _     <- ZIO.scoped(e1.start)
            hash1 <- base.getSchemaHash
            row1  <- base.findById("agg")
            e2    <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> base),
                    Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                    cache
                  )
            _     <- ZIO.scoped(e2.start)
            hash2 <- base.getSchemaHash
            row2  <- base.findById("agg")
            wa    <- e2.getLastProcessedSeqFor(spec, "srcA")
            wb    <- e2.getLastProcessedSeqFor(spec, "srcB")
          } yield assertTrue(
            hash1.contains("rebuilding"),
            row1.exists(_.aCount == 2L),
            hash2.contains(currentHash[CounterRow]),
            row2.exists(r => r.aCount == 2L && r.bCount == 1L),
            wa == 2L,
            wb == 1L
          )
        }
      },
      test("lazyRebuild multi-source replays every source when the first query runs") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[CounterRow]
            a     <- makeEventStore[AInc]
            b     <- makeEventStore[BInc]
            spec   = statsProjection
            _     <- ZIO.foreachDiscard(1 to 2)(_ => a.append("agg", AInc()))
            _     <- b.append("agg", BInc())
            _     <- store.upsert(CounterRow("agg", 99L, 99L))
            _     <- store.updateSchemaHash("stale-schema-hash")
            // Holds the background rebuild until the rows from before it are read
            gate <- Promise.make[Nothing, Unit]
            held  = new SchemaEvolutionSpec.AddColumnStore[CounterRow](
                     store,
                     (_, _) => ZIO.unit,
                     beforeRecreate = gate.await
                   )
            engine <- ProjectionEngine.makeWithStores(
                        List(spec),
                        Map(spec.name -> held),
                        Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                        cache,
                        ProjectionEngineConfig.default.copy(lazyRebuild = true)
                      )
            _    <- engine.start
            row0 <- store.findById("agg")
            _    <- gate.succeed(())
            row1 <- engine.query(spec, "agg")
            wa   <- engine.getLastProcessedSeqFor(spec, "srcA")
            wb   <- engine.getLastProcessedSeqFor(spec, "srcB")
          } yield assertTrue(
            row0.exists(r => r.aCount == 101L && r.bCount == 100L),
            row1.exists(r => r.aCount == 2L && r.bCount == 1L),
            wa == 2L,
            wb == 1L
          )
        }
      },
      test("migration shortcut preserves per-source watermarks and existing rows") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[StatsWithNote]
            a     <- makeEventStore[AInc]
            b     <- makeEventStore[BInc]
            spec   = Projection[StatsWithNote]("statsWithNote")
                     .from("srcA")
                     .routeToAll
                     .on[AInc]
                     .aggregate(FieldUpdate.Increment("a_count", 1L))
                     .from("srcB")
                     .routeToAll
                     .on[BInc]
                     .aggregate(FieldUpdate.Increment("b_count", 1L))
            _      <- store.upsert(StatsWithNote("agg", 3L, 1L, Some("old")))
            _      <- store.updateSchemaHash(currentHash[LegacyStats])
            _      <- store.updateLastProcessedSeqFor("srcA", 3L)
            _      <- store.updateLastProcessedSeqFor("srcB", 1L)
            engine <- ProjectionEngine.makeWithStores(
                        List(spec),
                        Map(spec.name -> store),
                        Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                        cache
                      )
            _ <- engine.registerMigration(
                   spec,
                   Migration
                     .newBuilder[LegacyStats, StatsWithNote]
                     .addField(_.note, literal(Option.empty[String]))
                     .build
                 )
            _    <- engine.start
            row  <- store.findById("agg")
            wa   <- engine.getLastProcessedSeqFor(spec, "srcA")
            wb   <- engine.getLastProcessedSeqFor(spec, "srcB")
            hash <- store.getSchemaHash
          } yield assertTrue(
            row.contains(StatsWithNote("agg", 3L, 1L, Some("old"))),
            wa == 3L,
            wb == 1L,
            hash.contains(currentHash[StatsWithNote])
          )
        }
      },
      test("engine without event stores does not clear legacy multi-source rows") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.makeWithRefs[CounterRow](
                       Map("agg" -> CounterRow("agg", 5L, 5L)),
                       9L,
                       Some(currentHash[CounterRow])
                     )
            spec    = statsProjection
            engine <- ProjectionEngine.makeWithStores(List(spec), Map(spec.name -> store), Map.empty, cache)
            _      <- engine.start
            row    <- store.findById("agg")
            legacy <- store.getLastProcessedSeq
          } yield assertTrue(
            row.contains(CounterRow("agg", 5L, 5L)),
            legacy == 9L
          )
        }
      },
      test("rebuildAll with no sources changes nothing") {
        for {
          store <- InMemoryProjectionStore.make[CounterRow]
          _     <- store.upsert(CounterRow("agg", 7L, 7L))
          _     <- store.updateSchemaHash("old-hash")
          _     <- SchemaEvolution.rebuildAll(store, Nil, statsProjection, currentHash[CounterRow])
          row   <- store.findById("agg")
          hash  <- store.getSchemaHash
        } yield assertTrue(
          row.contains(CounterRow("agg", 7L, 7L)),
          hash.contains("old-hash")
        )
      }
    ),
    suite("single-source regression")(
      test("single source resumes from its watermark and keeps legacy getLastProcessedSeq in sync") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[CounterRow]
            ev    <- makeEventStore[AInc]
            spec   = singleSourceProjection
            _     <- ev.append("agg", AInc())
            _     <- ZIO.scoped(
                   ProjectionEngine
                     .makeWithStores(
                       List(spec),
                       Map(spec.name -> store),
                       Map("ev"      -> (ev: EventStore[?])),
                       cache
                     )
                     .flatMap(_.start)
                 )
            row1    <- store.findById("agg")
            legacy1 <- store.getLastProcessedSeq
            _       <- ev.append("agg", AInc())
            engine  <- ProjectionEngine.makeWithStores(
                        List(spec),
                        Map(spec.name -> store),
                        Map("ev"      -> (ev: EventStore[?])),
                        cache
                      )
            _       <- engine.start
            row2    <- store.findById("agg")
            seq     <- engine.getLastProcessedSeq(spec)
            legacy2 <- store.getLastProcessedSeq
          } yield assertTrue(
            row1.exists(_.aCount == 1L),
            legacy1 == 1L,
            row2.exists(_.aCount == 2L),
            seq == 2L,
            legacy2 == 2L
          )
        }
      }
    ),
    suite("cross-entity projections")(
      test("route rows into shards and track per-source watermarks") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[Item]
            a     <- makeEventStore[ItemAdded]
            b     <- makeEventStore[ItemRenamed]
            spec   = Projection[Item]("items")
                     .from("srcA")
                     .routedBy[ItemAdded](_.group)
                     .on[ItemAdded]
                     .insert((e, ctx) => Item(ctx.entityId, e.label))
                     .from("srcB")
                     .routedBy[ItemRenamed](_.group)
                     .on[ItemRenamed]
                     .insert((e, ctx) => Item(ctx.entityId, e.label))
            _      <- a.append("itemA", ItemAdded("group-1", "first"))
            _      <- b.append("itemB", ItemRenamed("group-2", "second"))
            engine <- ProjectionEngine.makeWithStores(
                        List(spec),
                        Map(spec.name -> store),
                        Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                        cache
                      )
            _     <- engine.start
            itemA <- engine.query(spec, "itemA")
            itemB <- engine.query(spec, "itemB")
            wa    <- engine.getLastProcessedSeqFor(spec, "srcA")
            wb    <- engine.getLastProcessedSeqFor(spec, "srcB")
          } yield assertTrue(
            itemA.exists(_.label == "first"),
            itemB.exists(_.label == "second"),
            wa == 1L,
            wb == 1L
          )
        }
      },
      test("per-source watermark resumes a cross-entity projection across restart") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[GroupCounter]
            a     <- makeEventStore[GroupInc]
            spec   = Projection[GroupCounter]("groupCounters")
                     .from("srcA")
                     .routedBy[GroupInc](_.group)
                     .on[GroupInc]
                     .aggregate(FieldUpdate.Increment("count", 1L))
            _  <- a.append("item", GroupInc("g1"))
            e1 <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> store),
                    Map("srcA"    -> (a: EventStore[?])),
                    cache
                  )
            _    <- ZIO.scoped(e1.start)
            row1 <- e1.query(spec, "item")
            _    <- a.append("item", GroupInc("g1"))
            e2   <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> store),
                    Map("srcA"    -> (a: EventStore[?])),
                    cache
                  )
            _    <- ZIO.scoped(e2.start)
            row2 <- e2.query(spec, "item")
            seq  <- e2.getLastProcessedSeqFor(spec, "srcA")
          } yield assertTrue(
            row1.exists(_.count == 1L),
            // If seq 1 had been replayed into the new shard, the count would be 2.
            row2.exists(_.count == 1L),
            seq == 2L
          )
        }
      }
    ),
    suite("source-specific handler dispatch")(
      test("two sources handling the same event class run their own handler") {
        ZIO.scoped {
          for {
            cache <- TransactorCache.make()
            store <- InMemoryProjectionStore.make[Tagged]
            a     <- makeEventStore[TagEvent]
            b     <- makeEventStore[TagEvent]
            spec   = Projection[Tagged]("tagged")
                     .from("srcA")
                     .routeToSelf
                     .on[TagEvent]
                     .update(_.value)((e, _) => "A:" + e.value)
                     .from("srcB")
                     .routeToSelf
                     .on[TagEvent]
                     .update(_.value)((e, _) => "B:" + e.value)
            _      <- a.append("fromA", TagEvent("x"))
            _      <- b.append("fromB", TagEvent("y"))
            engine <- ProjectionEngine.makeWithStores(
                        List(spec),
                        Map(spec.name -> store),
                        Map("srcA"    -> (a: EventStore[?]), "srcB" -> (b: EventStore[?])),
                        cache
                      )
            _    <- engine.start
            rowA <- engine.query(spec, "fromA")
            rowB <- engine.query(spec, "fromB")
          } yield assertTrue(
            rowA.exists(_.value == "A:x"),
            rowB.exists(_.value == "B:y")
          )
        }
      },
      test("handle with a source searches every binding with that source name") {
        val spec = Projection[Tagged]("taggedDuplicateSource")
          .from("src")
          .routeToSelf
          .on[TagEvent]
          .update(_.value)((e, _) => "first:" + e.value)
          .from("src")
          .routeToSelf
          .on[ItemAdded]
          .update(_.value)((e, _) => e.label)
        val action  = spec.handle(ItemAdded("g", "second"), ProjectionContext("id", Instant.EPOCH, 1L), Some("src"))
        val correct = action.exists {
          case ProjectionAction.Update(updates) => updates == Chunk(FieldUpdate.Set("value", "second"))
          case _                                => false
        }
        assertTrue(correct)
      }
    ),
    suite("InMemoryProjectionStore per-source metadata")(
      test("tracks sources independently, mirrors legacy watermark, and migrates legacy state") {
        for {
          store   <- InMemoryProjectionStore.makeWithRefs[CounterRow](seq = 7L)
          beforeA <- store.getLastProcessedSeqFor("srcA")
          _       <- store.migrateLegacyWatermark(List("srcA"))
          afterA  <- store.getLastProcessedSeqFor("srcA")
          _       <- store.updateLastProcessedSeqFor("srcA", 10L)
          _       <- store.updateLastProcessedSeqFor("srcB", 3L)
          a       <- store.getLastProcessedSeqFor("srcA")
          b       <- store.getLastProcessedSeqFor("srcB")
          legacy  <- store.getLastProcessedSeq
          _       <- store.migrateLegacyWatermark(List("srcA", "srcB", "srcC"))
          a2      <- store.getLastProcessedSeqFor("srcA")
          b2      <- store.getLastProcessedSeqFor("srcB")
          c2      <- store.getLastProcessedSeqFor("srcC")
          d       <- store.getLastProcessedSeqFor("srcD")
          _       <- store.migrateLegacyWatermark(List.empty)
          empty   <- store.getLastProcessedSeqFor("srcC")
        } yield assertTrue(
          beforeA == 7L,
          afterA == 7L,
          a == 10L,
          b == 3L,
          legacy == 3L,
          a2 == 10L,
          b2 == 3L,
          c2 == 0L,
          d == 0L,
          empty == 0L
        )
      },
      test("migrating a legacy watermark with several sources starts every source at zero") {
        for {
          store <- InMemoryProjectionStore.makeWithRefs[CounterRow](seq = 9L)
          _     <- store.migrateLegacyWatermark(List("srcA", "srcB"))
          a     <- store.getLastProcessedSeqFor("srcA")
          b     <- store.getLastProcessedSeqFor("srcB")
        } yield assertTrue(a == 0L, b == 0L)
      },
      test("makeWithRefs seeds per-source watermarks and migration aligns renamed lone source") {
        for {
          seeded <- InMemoryProjectionStore.makeWithRefs[CounterRow](
                      Map.empty,
                      0L,
                      None,
                      Map("srcA" -> 4L, "srcB" -> 2L)
                    )
          a       <- seeded.getLastProcessedSeqFor("srcA")
          b       <- seeded.getLastProcessedSeqFor("srcB")
          renamed <- InMemoryProjectionStore.makeWithRefs[CounterRow](
                       Map.empty,
                       8L,
                       None,
                       Map("oldSource" -> 5L)
                     )
          _       <- renamed.migrateLegacyWatermark(List("newSource"))
          newSeq  <- renamed.getLastProcessedSeqFor("newSource")
          cleared <- InMemoryProjectionStore.makeWithRefs[CounterRow](
                       Map("agg" -> CounterRow("agg", 5L, 5L)),
                       9L,
                       None,
                       Map.empty
                     )
          _      <- cleared.migrateLegacyWatermark(List("srcA", "srcB"))
          row    <- cleared.findById("agg")
          aClear <- cleared.getLastProcessedSeqFor("srcA")
          bClear <- cleared.getLastProcessedSeqFor("srcB")
        } yield assertTrue(
          a == 4L,
          b == 2L,
          newSeq == 8L,
          row.isEmpty,
          aClear == 0L,
          bClear == 0L
        )
      }
    )
  )
}
