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
import zio.blocks.schema.{Modifier, Schema}
import zio.blocks.sql.*
import zio.test.*

import java.nio.file.{Files, Path}

object SQLiteMultiSourceWatermarkSpec extends ZIOSpecDefault {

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

  private def currentHash[A: Schema]: String = SchemaHash.compute[A]

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private def deleteDir(dir: Path): Unit = {
    val files = dir.toFile.listFiles()
    if (files != null) files.foreach(f => if (f.isDirectory) deleteDir(f.toPath) else { f.delete(); () })
    dir.toFile.delete()
    ()
  }

  private def withTempDir[A](f: Path => Task[A]): Task[A] =
    ZIO.scoped {
      ZIO
        .acquireRelease(ZIO.attempt(Files.createTempDirectory("zb-proj-multisource-")))(dir =>
          ZIO.succeed(deleteDir(dir))
        )
        .flatMap(f)
    }

  private def metaRows(tx: Transactor): List[(String, Long)] =
    tx.connect {
      val con  = summon[DbCon]
      val conn = con.connection
      val ps   = conn.prepareStatement("SELECT name, last_seq FROM _projection_meta ORDER BY name")
      try {
        val rs = ps.executeQuery()
        try {
          val b = List.newBuilder[(String, Long)]
          while (rs.next()) b += (rs.reader.getString(1) -> rs.reader.getLong(2))
          b.result()
        } finally rs.close()
      } finally ps.close()
    }

  private def openEventStore[E: Schema](cache: TransactorCache, path: Path): Task[SQLiteEventStore[E]] =
    cache.get(path.toString).flatMap(tx => SQLiteEventStore.make[E](tx))

  // ---------------------------------------------------------------------------
  // Spec
  // ---------------------------------------------------------------------------

  def spec: Spec[TestEnvironment, Any] = suite("SQLiteMultiSourceWatermarkSpec")(
    suite("multi-source SQLite restart")(
      test("restart resumes each source from its own watermark and applies lower-sequence events of another source") {
        withTempDir { dir =>
          ZIO.scoped {
            for {
              cache   <- TransactorCache.make()
              esA     <- openEventStore[AInc](cache, dir.resolve("events-a.db"))
              esB     <- openEventStore[BInc](cache, dir.resolve("events-b.db"))
              path     = dir.resolve("stats.db").toString
              store   <- SQLiteProjectionStore.make[CounterRow](path, cache)
              spec     = statsProjection
              _       <- ZIO.foreachDiscard(1 to 3)(_ => esA.append("agg", AInc()))
              engine1 <- ProjectionEngine.makeWithStores(
                           List(spec),
                           Map(spec.name -> store),
                           Map("srcA"    -> (esA: EventStore[?]), "srcB" -> (esB: EventStore[?])),
                           cache
                         )
              _    <- ZIO.scoped(engine1.start)
              row1 <- store.findById("agg")
              wa1  <- store.getLastProcessedSeqFor("srcA")
              wb1  <- store.getLastProcessedSeqFor("srcB")
              // While stopped, append events to B whose sequence numbers are below A's watermark (3).
              _       <- ZIO.foreachDiscard(1 to 2)(_ => esB.append("agg", BInc()))
              engine2 <- ProjectionEngine.makeWithStores(
                           List(spec),
                           Map(spec.name -> store),
                           Map("srcA"    -> (esA: EventStore[?]), "srcB" -> (esB: EventStore[?])),
                           cache
                         )
              _    <- ZIO.scoped(engine2.start)
              row2 <- store.findById("agg")
              wa2  <- engine2.getLastProcessedSeqFor(spec, "srcA")
              wb2  <- engine2.getLastProcessedSeqFor(spec, "srcB")
              min  <- engine2.getLastProcessedSeq(spec)
              tx   <- cache.get(path)
              rows  = metaRows(tx)
            } yield assertTrue(
              row1.exists(r => r.aCount == 3L && r.bCount == 0L),
              wa1 == 3L,
              wb1 == 0L,
              row2.exists(r => r.aCount == 3L && r.bCount == 2L),
              wa2 == 3L,
              wb2 == 2L,
              min == 2L,
              rows.exists { case (n, s) => n.endsWith(":srcA") && s == 3L },
              rows.exists { case (n, s) => n.endsWith(":srcB") && s == 2L },
              rows.exists { case (n, _) => !n.contains(":") }
            )
          }
        }
      },
      test("events arriving on several sources while stopped all apply after restart") {
        withTempDir { dir =>
          ZIO.scoped {
            for {
              cache <- TransactorCache.make()
              esA   <- openEventStore[AInc](cache, dir.resolve("events-a.db"))
              esB   <- openEventStore[BInc](cache, dir.resolve("events-b.db"))
              store <- SQLiteProjectionStore.make[CounterRow](dir.resolve("stats.db").toString, cache)
              spec   = statsProjection
              _     <- ZIO.foreachDiscard(1 to 2)(_ => esA.append("agg", AInc()))
              _     <- esB.append("agg", BInc())
              e1    <- ProjectionEngine.makeWithStores(
                      List(spec),
                      Map(spec.name -> store),
                      Map("srcA"    -> (esA: EventStore[?]), "srcB" -> (esB: EventStore[?])),
                      cache
                    )
              _    <- ZIO.scoped(e1.start)
              row1 <- store.findById("agg")
              _    <- ZIO.foreachDiscard(1 to 2)(_ => esA.append("agg", AInc()))
              _    <- ZIO.foreachDiscard(1 to 2)(_ => esB.append("agg", BInc()))
              e2   <- ProjectionEngine.makeWithStores(
                      List(spec),
                      Map(spec.name -> store),
                      Map("srcA"    -> (esA: EventStore[?]), "srcB" -> (esB: EventStore[?])),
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
        }
      }
    ),
    suite("SQLite full rebuild")(
      test("replays every source and restores per-source watermarks") {
        withTempDir { dir =>
          ZIO.scoped {
            for {
              cache  <- TransactorCache.make()
              esA    <- openEventStore[AInc](cache, dir.resolve("events-a.db"))
              esB    <- openEventStore[BInc](cache, dir.resolve("events-b.db"))
              store  <- SQLiteProjectionStore.make[CounterRow](dir.resolve("stats.db").toString, cache)
              spec    = statsProjection
              _      <- ZIO.foreachDiscard(1 to 2)(_ => esA.append("agg", AInc()))
              _      <- esB.append("agg", BInc())
              _      <- store.upsert(CounterRow("agg", 99L, 99L))
              _      <- store.updateSchemaHash("stale-schema-hash")
              engine <- ProjectionEngine.makeWithStores(
                          List(spec),
                          Map(spec.name -> store),
                          Map("srcA"    -> (esA: EventStore[?]), "srcB" -> (esB: EventStore[?])),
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
        }
      }
    ),
    suite("old _projection_meta upgrade path")(
      test("an existing single-source database resumes after the legacy shared watermark") {
        withTempDir { dir =>
          ZIO.scoped {
            for {
              cache <- TransactorCache.make()
              es    <- openEventStore[AInc](cache, dir.resolve("events.db"))
              path   = dir.resolve("single.db").toString
              store <- SQLiteProjectionStore.make[CounterRow](path, cache)
              spec   = singleSourceProjection
              _     <- ZIO.foreachDiscard(1 to 5)(_ => es.append("agg", AInc()))
              // Simulate a database written before per-source watermarks existed:
              // one legacy base row with last_seq = 3 and the current schema hash.
              _      <- store.upsert(CounterRow("agg", 3L, 0L))
              _      <- store.updateSchemaHash(currentHash[CounterRow])
              _      <- store.updateLastProcessedSeq(3L)
              tx     <- cache.get(path)
              before  = metaRows(tx)
              engine <- ProjectionEngine.makeWithStores(
                          List(spec),
                          Map(spec.name -> store),
                          Map("ev"      -> (es: EventStore[?])),
                          cache
                        )
              _      <- engine.start
              row    <- store.findById("agg")
              seqEv  <- engine.getLastProcessedSeqFor(spec, "ev")
              legacy <- store.getLastProcessedSeq
              hash   <- store.getSchemaHash
              after   = metaRows(tx)
            } yield assertTrue(
              before.size == 1,
              before.exists { case (n, s) => !n.contains(":") && s == 3L },
              before.forall { case (n, _) => !n.contains(":") },
              // Resumed after 3: events 4 and 5 increment the existing 3 to 5.
              row.exists(_.aCount == 5L),
              seqEv == 5L,
              legacy == 5L,
              hash.contains(currentHash[CounterRow]),
              after.exists { case (n, s) => n.endsWith(":ev") && s == 5L }
            )
          }
        }
      },
      test("an old multi-source database with an unattributable shared watermark replays every source from zero") {
        withTempDir { dir =>
          ZIO.scoped {
            for {
              cache <- TransactorCache.make()
              esA   <- openEventStore[AInc](cache, dir.resolve("events-a.db"))
              esB   <- openEventStore[BInc](cache, dir.resolve("events-b.db"))
              store <- SQLiteProjectionStore.make[CounterRow](dir.resolve("stats.db").toString, cache)
              spec   = statsProjection
              _     <- ZIO.foreachDiscard(1 to 2)(_ => esA.append("agg", AInc()))
              _     <- esB.append("agg", BInc())
              // Old format with shared watermark 2, which is above B's only event seq 1,
              // and rows already holding the state that watermark produced.
              _      <- store.upsert(CounterRow("agg", 1L, 0L))
              _      <- store.updateSchemaHash(currentHash[CounterRow])
              _      <- store.updateLastProcessedSeq(2L)
              engine <- ProjectionEngine.makeWithStores(
                          List(spec),
                          Map(spec.name -> store),
                          Map("srcA"    -> (esA: EventStore[?]), "srcB" -> (esB: EventStore[?])),
                          cache
                        )
              _   <- engine.start
              row <- store.findById("agg")
              wa  <- engine.getLastProcessedSeqFor(spec, "srcA")
              wb  <- engine.getLastProcessedSeqFor(spec, "srcB")
            } yield assertTrue(
              row.exists(r => r.aCount == 2L && r.bCount == 1L),
              wa == 2L,
              wb == 1L
            )
          }
        }
      },
      test("query-only engine start preserves legacy multi-source rows and metadata") {
        withTempDir { dir =>
          ZIO.scoped {
            for {
              cache  <- TransactorCache.make()
              path    = dir.resolve("stats.db").toString
              store  <- SQLiteProjectionStore.make[CounterRow](path, cache)
              spec    = statsProjection
              _      <- store.upsert(CounterRow("agg", 1L, 0L))
              _      <- store.updateSchemaHash(currentHash[CounterRow])
              _      <- store.updateLastProcessedSeq(2L)
              engine <- ProjectionEngine.makeWithStores(List(spec), Map(spec.name -> store), Map.empty, cache)
              _      <- engine.start
              row    <- store.findById("agg")
              seqA   <- engine.getLastProcessedSeqFor(spec, "srcA")
              legacy <- store.getLastProcessedSeq
              tx     <- cache.get(path)
              rows    = metaRows(tx)
            } yield assertTrue(
              row.contains(CounterRow("agg", 1L, 0L)),
              seqA == 2L,
              legacy == 2L,
              rows.size == 1
            )
          }
        }
      },
      test("SQLiteProjectionStore tracks per-source watermarks and migrates legacy rows") {
        withTempDir { dir =>
          ZIO.scoped {
            for {
              cache  <- TransactorCache.make()
              store1 <- SQLiteProjectionStore.make[CounterRow](dir.resolve("store1.db").toString, cache)
              _      <- store1.migrateLegacyWatermark(List.empty)
              a0     <- store1.getLastProcessedSeqFor("a")
              b0     <- store1.getLastProcessedSeqFor("b")
              _      <- store1.updateSchemaHash("keep-me")
              _      <- store1.updateLastProcessedSeqFor("a", 5L)
              a1     <- store1.getLastProcessedSeqFor("a")
              b1     <- store1.getLastProcessedSeqFor("b")
              legacy <- store1.getLastProcessedSeq
              hash   <- store1.getSchemaHash
              _      <- store1.migrateLegacyWatermark(List("a", "b", "c"))
              a2     <- store1.getLastProcessedSeqFor("a")
              c2     <- store1.getLastProcessedSeqFor("c")

              store2 <- SQLiteProjectionStore.make[CounterRow](dir.resolve("store2.db").toString, cache)
              _      <- store2.updateLastProcessedSeq(7L)
              _      <- store2.migrateLegacyWatermark(List("ev"))
              ev     <- store2.getLastProcessedSeqFor("ev")

              store3 <- SQLiteProjectionStore.make[CounterRow](dir.resolve("store3.db").toString, cache)
              _      <- store3.updateLastProcessedSeq(9L)
              // Before any per-source row exists, reads fall back to the legacy row.
              pre <- store3.getLastProcessedSeqFor("s1")
              _   <- store3.migrateLegacyWatermark(List("s1", "s2"))
              s1  <- store3.getLastProcessedSeqFor("s1")
              s2  <- store3.getLastProcessedSeqFor("s2")

              store4 <- SQLiteProjectionStore.make[CounterRow](dir.resolve("store4.db").toString, cache)
              _      <- store4.updateLastProcessedSeqFor("a:b%c", 1L)
              _      <- store4.updateLastProcessedSeqFor("a%3Ab%25c", 2L)
              encA   <- store4.getLastProcessedSeqFor("a:b%c")
              encB   <- store4.getLastProcessedSeqFor("a%3Ab%25c")
              tx4    <- cache.get(dir.resolve("store4.db").toString)
              rows4   = metaRows(tx4)
            } yield assertTrue(
              a0 == 0L,
              b0 == 0L,
              a1 == 5L,
              b1 == 0L,
              legacy == 5L,
              hash.contains("keep-me"),
              a2 == 5L,
              c2 == 0L,
              ev == 7L,
              pre == 9L,
              s1 == 0L,
              s2 == 0L,
              encA == 1L,
              encB == 2L,
              rows4.exists { case (n, s) => n.endsWith(":a%3Ab%25c") && s == 1L },
              rows4.exists { case (n, s) => n.endsWith(":a%253Ab%2525c") && s == 2L }
            )
          }
        }
      }
    )
  )
}
