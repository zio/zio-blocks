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

// A store that can tell which columns its table has, so that the migration shortcut can check them. Package private, to
// leave the public API, and with it custom stores, as they are
private[projection] trait TableColumns {

  // The name and the declared SQL type of each column of the table
  private[projection] def tableColumns: Task[List[(String, String)]]
}

/**
 * Where the rows of one read model `A` are kept.
 *
 * A store holds the rows, each under the entity ID read from its ID field (see
 * [[EntityPath]]), and two values the engine keeps next to them: the watermark
 * of each source, which is the sequence number of the last event from that
 * source applied to the rows, and the schema hash, a fingerprint of the shape
 * of `A` that tells the engine when the rows are out of date. A single-source
 * projection has one watermark; [[getLastProcessedSeq]] keeps the original
 * no-source API, and [[getLastProcessedSeqFor]] and
 * [[updateLastProcessedSeqFor]] track each source separately.
 *
 * The engine applies the [[ProjectionAction]] that a handler returns with one
 * of these methods, and reads a row back with `findById`.
 * [[SQLiteProjectionStore]] keeps the rows in a SQLite file, and
 * `testing.InMemoryProjectionStore` keeps them in memory, for tests:
 *
 * {{{
 * import zio._
 * import zio.blocks.chunk.Chunk
 * import zio.blocks.projection.testing.InMemoryProjectionStore
 * import zio.blocks.schema.{Modifier, Schema}
 *
 * case class DailyVisits(@Modifier.id day: String, visits: Long)
 * object DailyVisits {
 *   implicit val schema: Schema[DailyVisits]         = Schema.derived[DailyVisits]
 *   implicit val entityPath: EntityPath[DailyVisits] = EntityPath.derived[DailyVisits]
 * }
 *
 * val visit: Chunk[FieldUpdate] = Chunk(FieldUpdate.Increment("visits", 1L))
 *
 * val program: Task[Option[DailyVisits]] =
 *   for {
 *     store <- InMemoryProjectionStore.make[DailyVisits]
 *     _     <- store.updateFields("2026-11-06", visit) // creates the row
 *     _     <- store.updateFields("2026-11-06", visit)
 *     row   <- store.findById("2026-11-06")
 *   } yield row
 * // Some(DailyVisits(2026-11-06,2))
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/projection/projection-store/ ProjectionStore]]
 *
 * @tparam A
 *   the type of a row: a case class with an ID field
 */
trait ProjectionStore[A] {

  /**
   * Adds `a` as a new row, under the ID read from its ID field.
   *
   * Fails if a row with that ID already exists.
   *
   * @param a
   *   the row to add
   */
  def insert(a: A): Task[Unit]

  /**
   * Adds `a` as a new row, or replaces the row that has the same ID.
   *
   * @param a
   *   the row to add or replace
   */
  def upsert(a: A): Task[Unit]

  /**
   * Applies `updates` to the row with the ID `entityId`, as one change.
   *
   * If there is no such row yet, it is first created with a default value in
   * each column, so that, for example, the first increment of a counter gives
   * `1`. The updates are applied in order.
   *
   * The two stores differ on the edges. [[SQLiteProjectionStore]] gives an
   * `Option` column of a new row the default of its inner type, such as
   * `Some(0)`, and on an unknown column makes the task die with an
   * `IllegalArgumentException` instead of failing, which is a known bug.
   * `InMemoryProjectionStore` ignores an unknown column, and fails on a row
   * type with an `Option` field when the row is missing or the update sets that
   * field, which is a known bug too.
   *
   * @param entityId
   *   the ID of the row to change
   * @param updates
   *   the changes to apply; their field names are column names, in snake_case,
   *   such as `user_count`. An empty chunk does nothing.
   */
  def updateFields(entityId: String, updates: Chunk[FieldUpdate]): Task[Unit]

  /**
   * Removes the row with the ID `entityId`, if there is one.
   *
   * @param entityId
   *   the ID of the row to remove
   */
  def delete(entityId: String): Task[Unit]

  /**
   * Removes every row. The watermark and the schema hash are kept.
   */
  def truncate: Task[Unit]

  /**
   * Reads the row with the ID `entityId`.
   *
   * @param entityId
   *   the ID of the row to read
   * @return
   *   the row, or `None` if there is none
   */
  def findById(entityId: String): Task[Option[A]]

  /**
   * The watermark: the sequence number of the last event applied to the rows,
   * or `0` if none has been applied yet. Kept for single-source projections and
   * for compatibility with stores written before per-source watermarks existed.
   * For a multi-source projection the engine uses [[getLastProcessedSeqFor]].
   */
  def getLastProcessedSeq: Task[Long]

  /**
   * Saves `seq` as the watermark. Kept for single-source projections and for
   * compatibility with stores written before per-source watermarks existed. The
   * engine calls [[updateLastProcessedSeqFor]] after it applies an event.
   *
   * @param seq
   *   the sequence number of the last event applied to the rows
   */
  def updateLastProcessedSeq(seq: Long): Task[Unit]

  /**
   * The watermark of one source of a projection: the sequence number of the
   * last event from `source` applied to the rows, or `0` if none has been
   * applied yet. The engine reads it at startup, to continue each source
   * independently after that event.
   *
   * The default delegates to [[getLastProcessedSeq]], so existing custom stores
   * keep compiling, but cannot track sources separately. Override it, together
   * with [[updateLastProcessedSeqFor]] and [[migrateLegacyWatermark]], to track
   * each source independently.
   *
   * @param source
   *   the source name, as given to [[Projection#from]]
   */
  @scala.annotation.nowarn("msg=unused")
  def getLastProcessedSeqFor(source: String): Task[Long] =
    getLastProcessedSeq

  /**
   * Saves `seq` as the watermark of `source`, the source of the event that was
   * just applied.
   *
   * The default delegates to [[updateLastProcessedSeq]]. A store that overrides
   * it should keep [[getLastProcessedSeq]] reporting the watermark of the last
   * updated source, for backward compatibility with single-source callers.
   *
   * @param source
   *   the source name, as given to [[Projection#from]]
   * @param seq
   *   the sequence number of the last event from `source` applied to the rows
   */
  @scala.annotation.nowarn("msg=unused")
  def updateLastProcessedSeqFor(source: String, seq: Long): Task[Unit] =
    updateLastProcessedSeq(seq)

  /**
   * Called by [[ProjectionEngine]] on `start`, before schema checks and
   * catch-up, with the distinct source names of the projection.
   *
   * It lets a store upgrade metadata written before per-source watermarks
   * existed. A store with only one watermark can attribute it to the single
   * source of a single-source projection, but not when the projection has
   * several sources; copying the shared value to all of them would skip events
   * again, so a multi-source upgrade starts every source from `0` and discards
   * the rows the migrated store held so replay rebuilds them once.
   *
   * The default does nothing.
   *
   * @param sources
   *   the distinct source names of the projection
   */
  @scala.annotation.nowarn("msg=unused")
  def migrateLegacyWatermark(sources: List[String]): Task[Unit] =
    ZIO.unit

  /**
   * The schema hash saved with the rows, or `None` if none has been saved yet,
   * as in a new store.
   */
  def getSchemaHash: Task[Option[String]]

  /**
   * Saves `hash` as the schema hash of the rows. The engine calls it once the
   * rows match the current shape of `A`, and a full rebuild first calls it with
   * `"rebuilding"`, before it touches the rows. A store must keep whatever
   * string it is given.
   *
   * @param hash
   *   the fingerprint of the shape of `A`, from [[SchemaHash]], or
   *   `"rebuilding"`
   */
  def updateSchemaHash(hash: String): Task[Unit]

  /**
   * Starts the rows over for a new shape of `A`. A full rebuild calls it before
   * it replays the events.
   *
   * The default only removes the rows with `truncate`.
   * [[SQLiteProjectionStore]] drops the table and creates it again for the
   * current shape of `A`. If it fails, the rebuild fails and the new schema
   * hash is not saved.
   */
  def recreateTable(): Task[Unit] = truncate

  /**
   * Adds the column `columnName`, if the rows do not have it yet. The migration
   * shortcut calls it for each field that a migration adds.
   *
   * It must succeed when the column is already there, because the shortcut runs
   * again if the process stopped before the schema hash was saved. If it fails,
   * the hash is not saved and the engine does a full rebuild instead, which
   * starts with [[recreateTable]].
   *
   * The default does nothing. [[SQLiteProjectionStore]] fails if the name is
   * not made of ASCII letters, digits and `_`, or starts with a digit, and
   * otherwise runs `ALTER TABLE ... ADD COLUMN` when the column is missing.
   *
   * @param columnName
   *   the name of the column: the field name in snake_case, or the name from
   *   `@Modifier.rename`
   * @param sqlType
   *   the SQL type of the column, such as `TEXT`
   */
  def addColumn(columnName: String, sqlType: String): Task[Unit] =
    // reference params to satisfy -Wunused
    if (columnName.isEmpty && sqlType.isEmpty) ZIO.unit else ZIO.unit
}
