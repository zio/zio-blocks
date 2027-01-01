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
import zio.blocks.schema.Schema
import zio.blocks.sql.*

/**
 * A [[ProjectionStore]] kept in a SQLite file. `ProjectionEngine.make` creates
 * one for each projection; with `ProjectionEngine.makeWithStores` you create
 * them yourself.
 *
 * The rows are kept in a table named after `A` in snake_case, such as `counter`
 * for a row type `Counter`, with one column for each field, also in snake_case
 * or named by `@Modifier.rename`, and a unique index on the ID column. The
 * schema hash and the legacy single-source watermark are kept in a table called
 * `_projection_meta`, in a row named after the rows' table. Each source's
 * watermark has its own row in that table, named `<table>:<source>`, with `%`
 * and `:` percent-encoded in both parts (`%25`, `%3A`). Databases written
 * before per-source watermarks existed have only the table row, with one
 * `last_seq`; on `start` the engine upgrades it, attributing it to the single
 * source of a single-source projection (keeping its rows) and, for a
 * multi-source projection, starting every source at `0` and clearing the rows
 * so replay rebuilds them once. The tables are created the first time the store
 * is used, not when it is made.
 *
 * `upsert` uses `INSERT ... ON CONFLICT DO UPDATE`, and falls back to
 * `INSERT OR REPLACE` if SQLite rejects that statement, after printing the
 * error to standard error. `updateFields` checks every field name against the
 * table's columns before it starts, then runs `INSERT OR IGNORE` for the
 * default row and one `UPDATE` for each field update, in one transaction.
 *
 * {{{
 * import zio._
 * import zio.blocks.chunk.Chunk
 * import zio.blocks.schema.{Modifier, Schema}
 *
 * case class ShelfStock(@Modifier.id sku: String, quantity: Long)
 * object ShelfStock {
 *   implicit val schema: Schema[ShelfStock]         = Schema.derived[ShelfStock]
 *   implicit val entityPath: EntityPath[ShelfStock] = EntityPath.derived[ShelfStock]
 * }
 *
 * // Needs sqlite-jdbc at run time, and the folder skus/
 * val program: ZIO[Scope, Throwable, Option[ShelfStock]] =
 *   for {
 *     cache <- TransactorCache.make()
 *     store <- SQLiteProjectionStore.make[ShelfStock]("skus/stock.db", cache)
 *     _     <- store.upsert(ShelfStock("sku-42", 3L))
 *     _     <- store.updateFields("sku-42", Chunk(FieldUpdate.Decrement("quantity", 1L)))
 *     row   <- store.findById("sku-42")
 *   } yield row
 * // ZIO.scoped(program) gives Some(ShelfStock(sku-42,2))
 * }}}
 *
 * A row type with a `java.time.Instant` field cannot be read back: after an
 * `insert`, `findById` fails with `Error parsing time stamp`. That is a known
 * bug of the `sql` module's SQLite mapping of `Instant`.
 *
 * The constructor is private: create a store with `SQLiteProjectionStore.make`.
 *
 * @see
 *   [[https://zioblocks.com/reference/projection/projection-store/ ProjectionStore]]
 *
 * @tparam A
 *   the type of a row, with an [[EntityPath]] that names its ID field
 */
class SQLiteProjectionStore[A: Schema: EntityPath] private (
  path: String,
  cache: TransactorCache,
  private val initFlag: Ref[Boolean],
  private val initSem: Semaphore
) extends ProjectionStore[A]
    with TableColumns {

  private def quoted(s: String): String = "\"" + s.replace("\"", "\"\"") + "\""

  private val entityPath = summon[EntityPath[A]]
  private val table      = Table.derived[A]
  private val tblName    = table.name
  private val codec      = table.codec
  private val idColumn   = summon[Schema[A]].reflect.asRecord
    .flatMap(_.fields.find(_.name == entityPath.entityIdField))
    .fold(SqlNameMapper.SnakeCase(entityPath.entityIdField))(SchemaEvolution.columnName)

  validateColumnName(idColumn)
  require(
    table.columns.contains(idColumn),
    s"ID column '$idColumn' not found in table '$tblName' columns: ${table.columns.mkString(", ")}"
  )

  private val allCols        = table.columns.map(quoted).mkString(", ")
  private val quotedTblName  = quoted(tblName)
  private val quotedIdColumn = quoted(idColumn)
  private val metaTable      = "_projection_meta"
  private val metaKey        = tblName

  private val validatedIdColumn = idColumn
  private val validatedTblName  = tblName

  private def encodeMetaPart(part: String): String = {
    val sb = new StringBuilder(part.length)
    var i  = 0
    while (i < part.length) {
      part.charAt(i) match {
        case '%' => sb.append("%25")
        case ':' => sb.append("%3A")
        case c   => sb.append(c)
      }
      i += 1
    }
    sb.toString
  }

  private def metaKeyFor(source: String): String =
    s"${encodeMetaPart(tblName)}:${encodeMetaPart(source)}"

  private def ensureMetaTable(conn: DbConnection): Unit = {
    val metaSql =
      "CREATE TABLE IF NOT EXISTS _projection_meta (name TEXT PRIMARY KEY, last_seq INTEGER NOT NULL DEFAULT 0, schema_hash TEXT, updated_at INTEGER NOT NULL)"
    val ps = conn.prepareStatement(metaSql)
    try ps.executeUpdate()
    finally ps.close()
  }

  private def validateField(field: String): Unit =
    if (!table.columns.contains(field))
      throw new IllegalArgumentException(s"unknown field '$field' not in ${table.columns.mkString(",")}")
    else if (!field.matches("[a-zA-Z_][a-zA-Z0-9_]*"))
      throw new IllegalArgumentException(s"invalid field name '$field'")

  private def validateColumnName(name: String): Unit =
    require(name.matches("[a-zA-Z_][a-zA-Z0-9_]*"), s"invalid column name $name")

  private def ensureTables: Task[Unit] =
    initFlag.get.flatMap {
      case true  => ZIO.unit
      case false =>
        initSem.withPermit {
          initFlag.get.flatMap {
            case true  => ZIO.unit
            case false =>
              for {
                tx <- cache.get(path)
                _  <- ZIO.attemptBlocking {
                       tx.connect {
                         val con        = summon[DbCon]
                         val conn       = con.connection
                         val createFrag = table.createTable(SqlDialect.SQLite)
                         val createSql  = createFrag.sql(SqlDialect.SQLite)
                         val ps1        = conn.prepareStatement(createSql)
                         try ps1.executeUpdate()
                         finally ps1.close()
                         ensureMetaTable(conn)
                         // A table from before an ID column rename lacks the column until a rebuild recreates it, and
                         // SQLite would index the quoted name as a constant
                         val ps2 =
                           conn.prepareStatement("SELECT 1 FROM pragma_table_info(?) WHERE name = ? COLLATE NOCASE")
                         val hasIdColumn =
                           try {
                             ps2.paramWriter.setString(1, validatedTblName)
                             ps2.paramWriter.setString(2, validatedIdColumn)
                             val rs = ps2.executeQuery()
                             try rs.next()
                             finally rs.close()
                           } finally ps2.close()
                         if (hasIdColumn) {
                           val idxSql =
                             s"CREATE UNIQUE INDEX IF NOT EXISTS idx_${validatedTblName}_${validatedIdColumn} ON $quotedTblName ($quotedIdColumn)"
                           val ps3 = conn.prepareStatement(idxSql)
                           try ps3.executeUpdate()
                           finally ps3.close()
                         }
                       }
                     }
                _ <- initFlag.set(true)
              } yield ()
          }
        }
    }

  private def writeDbValue(writer: DbParamWriter, idx: Int, v: DbValue): Unit =
    v match {
      case DbValue.DbNull             => writer.setNull(idx, 0)
      case DbValue.DbInt(x)           => writer.setInt(idx, x)
      case DbValue.DbLong(x)          => writer.setLong(idx, x)
      case DbValue.DbDouble(x)        => writer.setDouble(idx, x)
      case DbValue.DbFloat(x)         => writer.setFloat(idx, x)
      case DbValue.DbBoolean(x)       => writer.setBoolean(idx, x)
      case DbValue.DbString(x)        => writer.setString(idx, x)
      case DbValue.DbJsonb(x)         => writer.setString(idx, x)
      case DbValue.DbBigDecimal(x)    => writer.setBigDecimal(idx, x.bigDecimal)
      case DbValue.DbBytes(x)         => writer.setBytes(idx, x)
      case DbValue.DbShort(x)         => writer.setShort(idx, x)
      case DbValue.DbByte(x)          => writer.setByte(idx, x)
      case DbValue.DbChar(x)          => writer.setString(idx, x.toString)
      case DbValue.DbLocalDate(x)     => writer.setLocalDate(idx, x)
      case DbValue.DbLocalDateTime(x) => writer.setLocalDateTime(idx, x)
      case DbValue.DbLocalTime(x)     => writer.setLocalTime(idx, x)
      case DbValue.DbInstant(x)       => writer.setInstant(idx, x)
      case DbValue.DbDuration(x)      => writer.setDuration(idx, x)
      case DbValue.DbUUID(x)          => writer.setUUID(idx, x)
      case DbValue.DbArray(t, elems)  => writer.setArray(idx, t, elems)
      case DbValue.Raw(t, x)          => writer.setRaw(idx, t, x)
    }

  private def writeAny(writer: DbParamWriter, idx: Int, v: Any): Unit =
    v match {
      case null    => writer.setNull(idx, 0)
      case None    => writer.setNull(idx, 0)
      case Some(x) => writeAny(writer, idx, x)

      case s: String                    => writer.setString(idx, s)
      case i: Int                       => writer.setInt(idx, i)
      case l: Long                      => writer.setLong(idx, l)
      case d: Double                    => writer.setDouble(idx, d)
      case f: Float                     => writer.setFloat(idx, f)
      case b: Boolean                   => writer.setBoolean(idx, b)
      case bd: BigDecimal               => writer.setBigDecimal(idx, bd.bigDecimal)
      case jbd: java.math.BigDecimal    => writer.setBigDecimal(idx, jbd)
      case arr: Array[Byte]             => writer.setBytes(idx, arr)
      case sh: Short                    => writer.setShort(idx, sh)
      case by: Byte                     => writer.setByte(idx, by)
      case c: Char                      => writer.setString(idx, c.toString)
      case inst: java.time.Instant      => writer.setInstant(idx, inst)
      case ld: java.time.LocalDate      => writer.setLocalDate(idx, ld)
      case ldt: java.time.LocalDateTime => writer.setLocalDateTime(idx, ldt)
      case lt: java.time.LocalTime      => writer.setLocalTime(idx, lt)
      case dur: java.time.Duration      => writer.setDuration(idx, dur)
      case uuid: java.util.UUID         => writer.setUUID(idx, uuid)
      case other                        => writer.setString(idx, other.toString)
    }

  /**
   * Inserts `a` as a new row. A row with the same ID fails the task with a
   * `SQLiteException` from the unique index.
   */
  def insert(a: A): Task[Unit] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con          = summon[DbCon]
            val conn         = con.connection
            val values       = codec.toDbValues(a)
            val placeholders = List.fill(values.size)("?").mkString(", ")
            val sql          = s"INSERT INTO $quotedTblName ($allCols) VALUES ($placeholders)"
            val ps           = conn.prepareStatement(sql)
            try {
              val pw = ps.paramWriter
              var i  = 0
              while (i < values.size) {
                writeDbValue(pw, i + 1, values(i))
                i += 1
              }
              ps.executeUpdate()
              ()
            } finally ps.close()
          }
        }
      }

  /** Inserts `a`, or replaces every column of the row with the same ID. */
  def upsert(a: A): Task[Unit] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con          = summon[DbCon]
            val conn         = con.connection
            val values       = codec.toDbValues(a)
            val placeholders = List.fill(values.size)("?").mkString(", ")
            val nonIdCols    = table.columns.filter(_ != validatedIdColumn)
            val excludedSets = nonIdCols.map(col => s"${quoted(col)}=excluded.${quoted(col)}").mkString(", ")
            val sql          =
              if (excludedSets.nonEmpty)
                s"INSERT INTO $quotedTblName ($allCols) VALUES ($placeholders) ON CONFLICT($quotedIdColumn) DO UPDATE SET $excludedSets"
              else
                s"INSERT OR REPLACE INTO $quotedTblName ($allCols) VALUES ($placeholders)"
            try {
              val ps = conn.prepareStatement(sql)
              try {
                val pw = ps.paramWriter
                var i  = 0
                while (i < values.size) {
                  writeDbValue(pw, i + 1, values(i))
                  i += 1
                }
                ps.executeUpdate()
                ()
              } finally ps.close()
            } catch {
              case e: java.sql.SQLException =>
                // Log original and fallback only for SQLException (not all Throwables)
                java.lang.System.err
                  .println(s"upsert ON CONFLICT failed: ${e.getMessage}, falling back to INSERT OR REPLACE")
                val fallback = s"INSERT OR REPLACE INTO $quotedTblName ($allCols) VALUES ($placeholders)"
                val ps2      = conn.prepareStatement(fallback)
                try {
                  val pw = ps2.paramWriter
                  var i  = 0
                  while (i < values.size) {
                    writeDbValue(pw, i + 1, values(i))
                    i += 1
                  }
                  ps2.executeUpdate()
                  ()
                } finally ps2.close()
            }
          }
        }
      }

  /**
   * Applies `updates` in one transaction, after creating the row with the
   * column defaults if it is missing: `0`, `""`, `false`, and for an `Option`
   * column the default of its inner type. A field name that is not a column
   * makes the task die with an `IllegalArgumentException`, a known bug.
   */
  def updateFields(entityId: String, updates: Chunk[FieldUpdate]): Task[Unit] =
    if (updates.isEmpty) ZIO.unit
    else
      ensureTables *>
        cache.get(path).flatMap { tx =>
          // Validate fields before transaction (fail fast on bad input)
          updates.foreach {
            case FieldUpdate.Set(f, _)       => validateField(f)
            case FieldUpdate.Increment(f, _) => validateField(f)
            case FieldUpdate.Decrement(f, _) => validateField(f)
            case FieldUpdate.Max(f, _)       => validateField(f)
            case FieldUpdate.Min(f, _)       => validateField(f)
          }
          ZIO.attemptBlocking {
            tx.transact {
              val con  = summon[DbTx]
              val conn = con.connection
              // Ensure row exists before atomic updates: INSERT OR IGNORE with defaults for all columns
              val placeholderAll = List.fill(table.columns.size)("?").mkString(", ")
              val ensureSql      = s"INSERT OR IGNORE INTO $quotedTblName ($allCols) VALUES ($placeholderAll)"
              val psEnsure       = conn.prepareStatement(ensureSql)
              try {
                val pw = psEnsure.paramWriter
                var i  = 0
                while (i < table.columnsMeta.size) {
                  val meta = table.columnsMeta(i)
                  if (meta.name == validatedIdColumn) pw.setString(i + 1, entityId)
                  else writeDbValue(pw, i + 1, meta.dbValue)
                  i += 1
                }
                psEnsure.executeUpdate()
                ()
              } finally psEnsure.close()
              updates.foreach {
                case FieldUpdate.Set(field, value) =>
                  val col = quoted(field)
                  val sql = s"UPDATE $quotedTblName SET $col = ? WHERE $quotedIdColumn = ?"
                  val ps  = conn.prepareStatement(sql)
                  try {
                    val pw = ps.paramWriter
                    writeAny(pw, 1, value)
                    pw.setString(2, entityId)
                    ps.executeUpdate()
                    ()
                  } finally ps.close()
                case FieldUpdate.Increment(field, by) =>
                  val col = quoted(field)
                  val sql =
                    s"UPDATE $quotedTblName SET $col = COALESCE($col, 0) + ? WHERE $quotedIdColumn = ?"
                  val ps = conn.prepareStatement(sql)
                  try {
                    val pw = ps.paramWriter
                    pw.setLong(1, by)
                    pw.setString(2, entityId)
                    ps.executeUpdate()
                    ()
                  } finally ps.close()
                case FieldUpdate.Decrement(field, by) =>
                  val col = quoted(field)
                  val sql =
                    s"UPDATE $quotedTblName SET $col = COALESCE($col, 0) - ? WHERE $quotedIdColumn = ?"
                  val ps = conn.prepareStatement(sql)
                  try {
                    val pw = ps.paramWriter
                    pw.setLong(1, by)
                    pw.setString(2, entityId)
                    ps.executeUpdate()
                    ()
                  } finally ps.close()
                case FieldUpdate.Max(field, value) =>
                  val col = quoted(field)
                  val sql =
                    s"UPDATE $quotedTblName SET $col = MAX(COALESCE($col, ?), ?) WHERE $quotedIdColumn = ?"
                  val ps = conn.prepareStatement(sql)
                  try {
                    val pw = ps.paramWriter
                    pw.setLong(1, value)
                    pw.setLong(2, value)
                    pw.setString(3, entityId)
                    ps.executeUpdate()
                    ()
                  } finally ps.close()
                case FieldUpdate.Min(field, value) =>
                  val col = quoted(field)
                  val sql =
                    s"UPDATE $quotedTblName SET $col = MIN(COALESCE($col, ?), ?) WHERE $quotedIdColumn = ?"
                  val ps = conn.prepareStatement(sql)
                  try {
                    val pw = ps.paramWriter
                    pw.setLong(1, value)
                    pw.setLong(2, value)
                    pw.setString(3, entityId)
                    ps.executeUpdate()
                    ()
                  } finally ps.close()
              }
            }
          }
        }

  /** Deletes the row with the ID `entityId`; a missing row is not an error. */
  def delete(entityId: String): Task[Unit] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con  = summon[DbCon]
            val conn = con.connection
            val sql  = s"DELETE FROM $quotedTblName WHERE $quotedIdColumn = ?"
            val ps   = conn.prepareStatement(sql)
            try {
              ps.paramWriter.setString(1, entityId)
              ps.executeUpdate()
              ()
            } finally ps.close()
          }
        }
      }

  /** Deletes every row, and keeps the `_projection_meta` row. */
  def truncate: Task[Unit] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con  = summon[DbCon]
            val conn = con.connection
            val sql  = s"DELETE FROM $quotedTblName"
            val ps   = conn.prepareStatement(sql)
            try ps.executeUpdate()
            finally ps.close()
            ()
          }
        }
      }

  /** Reads the row with the ID `entityId`. */
  def findById(entityId: String): Task[Option[A]] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con  = summon[DbCon]
            val conn = con.connection
            val sql  = s"SELECT $allCols FROM $quotedTblName WHERE $quotedIdColumn = ?"
            val ps   = conn.prepareStatement(sql)
            try {
              ps.paramWriter.setString(1, entityId)
              val rs = ps.executeQuery()
              try {
                if (rs.next()) Some(codec.readValue(rs.reader, 1))
                else None
              } finally rs.close()
            } finally ps.close()
          }
        }
      }

  /**
   * Reads the legacy single-source watermark from `_projection_meta`, or `0` if
   * it has no row.
   */
  def getLastProcessedSeq: Task[Long] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con  = summon[DbCon]
            val conn = con.connection
            val sql  = s"SELECT last_seq FROM $metaTable WHERE name = ?"
            val ps   = conn.prepareStatement(sql)
            try {
              ps.paramWriter.setString(1, metaKey)
              val rs = ps.executeQuery()
              try {
                if (rs.next()) rs.reader.getLong(1)
                else 0L
              } finally rs.close()
            } finally ps.close()
          }
        }
      }

  /**
   * Saves the legacy single-source watermark in `_projection_meta`, with the
   * current time.
   */
  def updateLastProcessedSeq(seq: Long): Task[Unit] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con  = summon[DbCon]
            val conn = con.connection
            val now  = java.lang.System.currentTimeMillis()
            // ON CONFLICT atomic upsert (no UPDATE-then-INSERT race)
            val sql =
              s"INSERT INTO $metaTable (name, last_seq, updated_at) VALUES (?, ?, ?) ON CONFLICT(name) DO UPDATE SET last_seq=excluded.last_seq, updated_at=excluded.updated_at"
            val ps = conn.prepareStatement(sql)
            try {
              val pw = ps.paramWriter
              pw.setString(1, metaKey)
              pw.setLong(2, seq)
              pw.setLong(3, now)
              ps.executeUpdate()
              ()
            } finally ps.close()
          }
        }
      }

  /**
   * Reads the watermark of `source` from its `<table>:<source>` row in
   * `_projection_meta`, or `0` if it has no row. Before any per-source row
   * exists for the table, it falls back to the legacy `<table>` row's
   * `last_seq`, so a database written before per-source watermarks existed
   * still reports its stored position before [[migrateLegacyWatermark]] runs.
   */
  override def getLastProcessedSeqFor(source: String): Task[Long] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con                                   = summon[DbCon]
            val conn                                  = con.connection
            def selectSeq(name: String): Option[Long] = {
              val ps = conn.prepareStatement(s"SELECT last_seq FROM $metaTable WHERE name = ?")
              try {
                ps.paramWriter.setString(1, name)
                val rs = ps.executeQuery()
                try {
                  if (rs.next()) Some(rs.reader.getLong(1))
                  else None
                } finally rs.close()
              } finally ps.close()
            }
            def hasAnySourceRow: Boolean = {
              val rawPrefix = encodeMetaPart(tblName) + ":"
              val escaped   = rawPrefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
              val ps        = conn.prepareStatement(s"SELECT 1 FROM $metaTable WHERE name LIKE ? ESCAPE '\\' LIMIT 1")
              try {
                ps.paramWriter.setString(1, escaped + "%")
                val rs = ps.executeQuery()
                try rs.next()
                finally rs.close()
              } finally ps.close()
            }
            selectSeq(metaKeyFor(source)) match {
              case Some(seq) => seq
              case None      => if (hasAnySourceRow) 0L else selectSeq(metaKey).getOrElse(0L)
            }
          }
        }
      }

  /**
   * Saves the watermark of `source` in its `<table>:<source>` row, and mirrors
   * it in the legacy table row so direct `getLastProcessedSeq` callers keep
   * seeing progress on single-source projections.
   */
  override def updateLastProcessedSeqFor(source: String, seq: Long): Task[Unit] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.transact {
            val con  = summon[DbTx]
            val conn = con.connection
            val now  = java.lang.System.currentTimeMillis()
            val sql  =
              s"INSERT INTO $metaTable (name, last_seq, updated_at) VALUES (?, ?, ?) ON CONFLICT(name) DO UPDATE SET last_seq=excluded.last_seq, updated_at=excluded.updated_at"
            def upsert(name: String): Unit = {
              val ps = conn.prepareStatement(sql)
              try {
                val pw = ps.paramWriter
                pw.setString(1, name)
                pw.setLong(2, seq)
                pw.setLong(3, now)
                ps.executeUpdate()
                ()
              } finally ps.close()
            }
            upsert(metaKeyFor(source))
            upsert(metaKey)
          }
        }
      }

  /**
   * Upgrades metadata written before per-source watermarks existed. With one
   * source, the legacy table row's `last_seq` is copied to the source's row if
   * it does not exist yet. With several sources, the shared value cannot be
   * attributed: every missing source row is written as `0`, so events below the
   * old shared number are replayed instead of skipped. When a legacy row exists
   * and no source row did, the existing rows are cleared so replaying every
   * source from `0` rebuilds them once instead of applying events on top of the
   * old shared-watermark state.
   */
  override def migrateLegacyWatermark(sources: List[String]): Task[Unit] = {
    val distinct = sources.distinct
    if (distinct.isEmpty) ZIO.unit
    else
      ensureTables *>
        cache.get(path).flatMap { tx =>
          ZIO.attemptBlocking {
            tx.transact {
              val con                                   = summon[DbTx]
              val conn                                  = con.connection
              val now                                   = java.lang.System.currentTimeMillis()
              def selectSeq(name: String): Option[Long] = {
                val ps = conn.prepareStatement(s"SELECT last_seq FROM $metaTable WHERE name = ?")
                try {
                  ps.paramWriter.setString(1, name)
                  val rs = ps.executeQuery()
                  try {
                    if (rs.next()) Some(rs.reader.getLong(1))
                    else None
                  } finally rs.close()
                } finally ps.close()
              }
              def insertIfMissing(name: String, lastSeq: Long): Unit = {
                val ps =
                  conn.prepareStatement(
                    s"INSERT OR IGNORE INTO $metaTable (name, last_seq, updated_at) VALUES (?, ?, ?)"
                  )
                try {
                  val pw = ps.paramWriter
                  pw.setString(1, name)
                  pw.setLong(2, lastSeq)
                  pw.setLong(3, now)
                  ps.executeUpdate()
                  ()
                } finally ps.close()
              }
              val existing = distinct.flatMap(s => selectSeq(metaKeyFor(s)).map(s -> _)).toMap
              val missing  = distinct.filterNot(existing.contains)
              if (missing.nonEmpty) {
                val legacySeq = selectSeq(metaKey)
                if (existing.isEmpty && distinct.size == 1) {
                  insertIfMissing(metaKeyFor(missing.head), legacySeq.getOrElse(0L))
                } else {
                  missing.foreach(s => insertIfMissing(metaKeyFor(s), 0L))
                  if (existing.isEmpty && distinct.size > 1 && legacySeq.isDefined) {
                    val ps = conn.prepareStatement(s"DELETE FROM $quotedTblName")
                    try ps.executeUpdate()
                    finally ps.close()
                  }
                }
              }
            }
          }
        }
  }

  /** Reads the schema hash from `_projection_meta`. */
  def getSchemaHash: Task[Option[String]] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con  = summon[DbCon]
            val conn = con.connection
            val sql  = s"SELECT schema_hash FROM $metaTable WHERE name = ?"
            val ps   = conn.prepareStatement(sql)
            try {
              ps.paramWriter.setString(1, metaKey)
              val rs = ps.executeQuery()
              try {
                if (rs.next()) {
                  val v = rs.reader.getString(1)
                  if (rs.reader.wasNull || v == null) None else Some(v)
                } else None
              } finally rs.close()
            } finally ps.close()
          }
        }
      }

  /**
   * Saves the schema hash in `_projection_meta`, keeping the watermark, or `0`
   * when the row is new.
   */
  def updateSchemaHash(hash: String): Task[Unit] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con  = summon[DbCon]
            val conn = con.connection
            val now  = java.lang.System.currentTimeMillis()
            val sql  =
              s"INSERT INTO $metaTable (name, last_seq, schema_hash, updated_at) VALUES (?, 0, ?, ?) ON CONFLICT(name) DO UPDATE SET schema_hash=excluded.schema_hash, updated_at=excluded.updated_at"
            val ps = conn.prepareStatement(sql)
            try {
              val pw = ps.paramWriter
              pw.setString(1, metaKey)
              pw.setString(2, hash)
              pw.setLong(3, now)
              ps.executeUpdate()
              ()
            } finally ps.close()
          }
        }
      }

  /**
   * Drops the rows' table and creates it again, with its index, for the current
   * shape of `A`. The watermark and the schema hash are kept.
   */
  override def recreateTable(): Task[Unit] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con  = summon[DbCon]
            val conn = con.connection
            // Drop existing table if exists, then recreate via Table.derived DDL + index + meta
            val dropSql = s"DROP TABLE IF EXISTS $quotedTblName"
            val psDrop  = conn.prepareStatement(dropSql)
            try psDrop.executeUpdate()
            finally psDrop.close()
            // Recreate
            val createFrag = table.createTable(SqlDialect.SQLite)
            val createSql  = createFrag.sql(SqlDialect.SQLite)
            val ps1        = conn.prepareStatement(createSql)
            try ps1.executeUpdate()
            finally ps1.close()
            val idxSql =
              s"CREATE UNIQUE INDEX IF NOT EXISTS idx_${validatedTblName}_${validatedIdColumn} ON $quotedTblName ($quotedIdColumn)"
            val ps3 = conn.prepareStatement(idxSql)
            try ps3.executeUpdate()
            finally ps3.close()
          }
        }
      }

  private[projection] def tableColumns: Task[List[(String, String)]] =
    ensureTables *>
      cache.get(path).flatMap { tx =>
        ZIO.attemptBlocking {
          tx.connect {
            val con    = summon[DbCon]
            val conn   = con.connection
            val pragma = conn.prepareStatement(s"PRAGMA table_info($quotedTblName)")
            try {
              val rs = pragma.executeQuery()
              try {
                val columns = List.newBuilder[(String, String)]
                // name is column 2, type is column 3
                while (rs.next()) columns += ((rs.reader.getString(2), rs.reader.getString(3)))
                columns.result()
              } finally rs.close()
            } finally pragma.close()
          }
        }
      }

  /**
   * Adds the column with `ALTER TABLE ... ADD COLUMN`, unless the table has it
   * already. Fails with an `IllegalArgumentException` if the name is not made
   * of ASCII letters, digits and `_`, or starts with a digit, or if `sqlType`
   * is not a SQL type name with optional precision/scale and `[]` suffix
   * without constraints or SQL clauses.
   */
  override def addColumn(columnName: String, sqlType: String): Task[Unit] =
    ZIO.attempt {
      validateColumnName(columnName)
      SqlIdentifier.validateSqlType("column type", sqlType)
    }.flatMap { validatedType =>
      ensureTables *>
        cache.get(path).flatMap { tx =>
          ZIO.attemptBlocking {
            tx.connect {
              val con  = summon[DbCon]
              val conn = con.connection
              // Check if column already exists via PRAGMA table_info
              val pragma = conn.prepareStatement(s"PRAGMA table_info($quotedTblName)")
              try {
                val rs = pragma.executeQuery()
                try {
                  var exists = false
                  while (rs.next()) {
                    val colName = rs.reader.getString(2) // name is column 2
                    if (colName == columnName) exists = true
                  }
                  if (!exists) {
                    val addSql = s"ALTER TABLE $quotedTblName ADD COLUMN ${quoted(columnName)} $validatedType"
                    val psAdd  = conn.prepareStatement(addSql)
                    try psAdd.executeUpdate()
                    finally psAdd.close()
                  }
                } finally rs.close()
              } finally pragma.close()
              ()
            }
          }
        }
    }
}

/** Creates [[SQLiteProjectionStore]]s. */
object SQLiteProjectionStore {

  /**
   * Creates a store for `A` in the SQLite file at `path`.
   *
   * Nothing is written yet: the tables are created the first time the store is
   * used. The folder of `path` must exist, because SQLite does not create
   * folders.
   *
   * @param path
   *   the database file, such as `users/user_profiles.db`
   * @param cache
   *   the cache that gives the store the `Transactor` of the file
   */
  def make[A: Schema: EntityPath](path: String, cache: TransactorCache): Task[SQLiteProjectionStore[A]] =
    for {
      flag  <- Ref.make(false)
      sem   <- Semaphore.make(1)
      store <- ZIO.attempt(new SQLiteProjectionStore[A](path, cache, flag, sem))
    } yield store

  /**
   * Like `make`, but runs the effect at once on the default ZIO runtime and
   * returns the store directly, for tests that need one outside a ZIO program.
   *
   * @param path
   *   the database file, such as `users/user_profiles.db`
   * @param cache
   *   the cache that gives the store the `Transactor` of the file
   */
  def makeSync[A: Schema: EntityPath](path: String, cache: TransactorCache): SQLiteProjectionStore[A] = {
    import zio.Unsafe
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe
        .run(
          for {
            flag  <- Ref.make(false)
            sem   <- Semaphore.make(1)
            store <- ZIO.attempt(new SQLiteProjectionStore[A](path, cache, flag, sem))
          } yield store
        )
        .getOrThrow()
    }
  }
}
