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

package zio.blocks.projection.testing

import zio.*
import zio.blocks.chunk.Chunk
import zio.blocks.projection.{EntityPath, FieldUpdate, ProjectionStore}
import zio.blocks.schema.{DynamicValue, PrimitiveValue, Schema}
import zio.blocks.sql.SqlNameMapper

/**
 * A [[zio.blocks.projection.ProjectionStore]] kept in memory, for tests.
 * `TestEngine` creates one for each projection.
 *
 * The rows are kept in a map from entity ID to row, the per-source watermarks
 * in a `Ref[Map[String, Long]]`, and the legacy single-source watermark and the
 * schema hash in two more `Ref`s. Nothing is written to disk, so everything is
 * lost when the program ends.
 *
 * `insert` fails if the ID is already taken. `updateFields` changes the row as
 * a `DynamicValue`. When there is no row yet, it starts from a default one, in
 * which the ID field holds `entityId` and the other fields hold empty values,
 * such as `0`, `""` or `false`. It accepts a field either by its column name,
 * in snake_case, or by its Scala name, and ignores a name that is neither.
 * `recreateTable` only removes the rows, and `addColumn` does nothing, because
 * a map has no columns.
 *
 * `Option` fields are a known bug: `updateFields` fails, with
 * `Expected a variant`, when it has to create the row of a type with an
 * `Option` field, or when it sets such a field, and `Increment` leaves a `None`
 * field unchanged. A [[zio.blocks.projection.SQLiteProjectionStore]] handles
 * all three.
 *
 * The constructor is private: create a store with
 * `InMemoryProjectionStore.make`.
 *
 * @tparam A
 *   the type of a row, with an [[zio.blocks.projection.EntityPath]] that names
 *   its ID field
 */
class InMemoryProjectionStore[A: Schema: EntityPath] private (
  private val mapRef: Ref[Map[String, A]],
  private val seqRef: Ref[Long],
  private val hashRef: Ref[Option[String]],
  private val sourceSeqRef: Ref[Map[String, Long]]
) extends ProjectionStore[A] {

  private val schema: Schema[A]                    = summon[Schema[A]]
  private val entityPath: EntityPath[A]            = summon[EntityPath[A]]
  private val idField: String                      = entityPath.entityIdField
  private val snakeToOriginal: Map[String, String] =
    schema.reflect.asRecord.map { record =>
      record.fields.map(f => SqlNameMapper.SnakeCase(f.name) -> f.name).toMap
    }
      .getOrElse(Map.empty)

  private def dynamicValueToString(dv: DynamicValue): String = dv match {
    case DynamicValue.Primitive(pv) => primitiveToString(pv)
    case DynamicValue.Null          => ""
    case other                      => other.toString
  }

  private def primitiveToString(pv: PrimitiveValue): String = pv match {
    case PrimitiveValue.String(s)         => s
    case PrimitiveValue.Int(v)            => v.toString
    case PrimitiveValue.Long(v)           => v.toString
    case PrimitiveValue.Double(v)         => v.toString
    case PrimitiveValue.Float(v)          => v.toString
    case PrimitiveValue.Boolean(v)        => v.toString
    case PrimitiveValue.Short(v)          => v.toString
    case PrimitiveValue.Byte(v)           => v.toString
    case PrimitiveValue.Char(v)           => v.toString
    case PrimitiveValue.BigInt(v)         => v.toString
    case PrimitiveValue.BigDecimal(v)     => v.toString
    case PrimitiveValue.UUID(v)           => v.toString
    case PrimitiveValue.Instant(v)        => v.toString
    case PrimitiveValue.LocalDate(v)      => v.toString
    case PrimitiveValue.LocalDateTime(v)  => v.toString
    case PrimitiveValue.LocalTime(v)      => v.toString
    case PrimitiveValue.Duration(v)       => v.toString
    case PrimitiveValue.DayOfWeek(v)      => v.toString
    case PrimitiveValue.Month(v)          => v.toString
    case PrimitiveValue.MonthDay(v)       => v.toString
    case PrimitiveValue.OffsetDateTime(v) => v.toString
    case PrimitiveValue.OffsetTime(v)     => v.toString
    case PrimitiveValue.Period(v)         => v.toString
    case PrimitiveValue.Year(v)           => v.toString
    case PrimitiveValue.YearMonth(v)      => v.toString
    case PrimitiveValue.ZoneId(v)         => v.toString
    case PrimitiveValue.ZoneOffset(v)     => v.toString
    case PrimitiveValue.ZonedDateTime(v)  => v.toString
    case PrimitiveValue.Currency(v)       => v.toString
    case _                                => pv.toString
  }

  private def extractId(a: A): String = {
    val dv = schema.toDynamicValue(a)
    dv match {
      case DynamicValue.Record(fields) =>
        fields
          .find(_._1 == idField)
          .map(_._2)
          .map(dynamicValueToString)
          .getOrElse(throw new RuntimeException(s"Id field '$idField' not found in $dv"))
      case _ =>
        throw new RuntimeException(s"Expected Record for $a but got $dv")
    }
  }

  private def anyToDynamicValue(v: Any): DynamicValue = v match {
    case null                         => DynamicValue.Null
    case None                         => DynamicValue.Null
    case Some(x)                      => anyToDynamicValue(x)
    case s: String                    => DynamicValue.Primitive(PrimitiveValue.String(s))
    case i: Int                       => DynamicValue.Primitive(PrimitiveValue.Int(i))
    case l: Long                      => DynamicValue.Primitive(PrimitiveValue.Long(l))
    case d: Double                    => DynamicValue.Primitive(PrimitiveValue.Double(d))
    case f: Float                     => DynamicValue.Primitive(PrimitiveValue.Float(f))
    case b: java.lang.Boolean         => DynamicValue.Primitive(PrimitiveValue.Boolean(b.booleanValue))
    case b: Boolean                   => DynamicValue.Primitive(PrimitiveValue.Boolean(b))
    case by: Byte                     => DynamicValue.Primitive(PrimitiveValue.Byte(by))
    case sh: Short                    => DynamicValue.Primitive(PrimitiveValue.Short(sh))
    case c: Char                      => DynamicValue.Primitive(PrimitiveValue.Char(c))
    case bd: BigDecimal               => DynamicValue.Primitive(PrimitiveValue.BigDecimal(bd))
    case jbd: java.math.BigDecimal    => DynamicValue.Primitive(PrimitiveValue.BigDecimal(BigDecimal(jbd)))
    case bi: BigInt                   => DynamicValue.Primitive(PrimitiveValue.BigInt(bi))
    case jbi: java.math.BigInteger    => DynamicValue.Primitive(PrimitiveValue.BigInt(BigInt(jbi)))
    case inst: java.time.Instant      => DynamicValue.Primitive(PrimitiveValue.Instant(inst))
    case ld: java.time.LocalDate      => DynamicValue.Primitive(PrimitiveValue.LocalDate(ld))
    case ldt: java.time.LocalDateTime => DynamicValue.Primitive(PrimitiveValue.LocalDateTime(ldt))
    case lt: java.time.LocalTime      => DynamicValue.Primitive(PrimitiveValue.LocalTime(lt))
    case dur: java.time.Duration      => DynamicValue.Primitive(PrimitiveValue.Duration(dur))
    case uuid: java.util.UUID         => DynamicValue.Primitive(PrimitiveValue.UUID(uuid))
    case other                        => DynamicValue.Primitive(PrimitiveValue.String(other.toString))
  }

  private def getLong(dv: DynamicValue): Long = dv match {
    case DynamicValue.Primitive(pv) =>
      pv match {
        case PrimitiveValue.Long(v)       => v
        case PrimitiveValue.Int(v)        => v.toLong
        case PrimitiveValue.Short(v)      => v.toLong
        case PrimitiveValue.Byte(v)       => v.toLong
        case PrimitiveValue.Double(v)     => v.toLong
        case PrimitiveValue.Float(v)      => v.toLong
        case PrimitiveValue.BigInt(v)     => v.toLong
        case PrimitiveValue.BigDecimal(v) => v.toLong
        case PrimitiveValue.String(s)     => s.toLongOption.getOrElse(0L)
        case _                            => 0L
      }
    case _ => 0L
  }

  private def convertLongToOriginalType(orig: DynamicValue, value: Long): DynamicValue =
    orig match {
      case DynamicValue.Primitive(pv) =>
        pv match {
          case _: PrimitiveValue.Long       => DynamicValue.Primitive(PrimitiveValue.Long(value))
          case _: PrimitiveValue.Int        => DynamicValue.Primitive(PrimitiveValue.Int(value.toInt))
          case _: PrimitiveValue.Short      => DynamicValue.Primitive(PrimitiveValue.Short(value.toShort))
          case _: PrimitiveValue.Byte       => DynamicValue.Primitive(PrimitiveValue.Byte(value.toByte))
          case _: PrimitiveValue.Double     => DynamicValue.Primitive(PrimitiveValue.Double(value.toDouble))
          case _: PrimitiveValue.Float      => DynamicValue.Primitive(PrimitiveValue.Float(value.toFloat))
          case _: PrimitiveValue.BigInt     => DynamicValue.Primitive(PrimitiveValue.BigInt(BigInt(value)))
          case _: PrimitiveValue.BigDecimal => DynamicValue.Primitive(PrimitiveValue.BigDecimal(BigDecimal(value)))
          case _                            => DynamicValue.Primitive(PrimitiveValue.Long(value))
        }
      case _ => DynamicValue.Primitive(PrimitiveValue.Long(value))
    }

  private def incDV(dv: DynamicValue, by: Long): DynamicValue = dv match {
    case DynamicValue.Primitive(pv) =>
      pv match {
        case PrimitiveValue.Long(v)       => DynamicValue.Primitive(PrimitiveValue.Long(v + by))
        case PrimitiveValue.Int(v)        => DynamicValue.Primitive(PrimitiveValue.Int((v + by).toInt))
        case PrimitiveValue.Short(v)      => DynamicValue.Primitive(PrimitiveValue.Short((v + by).toShort))
        case PrimitiveValue.Byte(v)       => DynamicValue.Primitive(PrimitiveValue.Byte((v + by).toByte))
        case PrimitiveValue.Double(v)     => DynamicValue.Primitive(PrimitiveValue.Double(v + by.toDouble))
        case PrimitiveValue.Float(v)      => DynamicValue.Primitive(PrimitiveValue.Float((v + by).toFloat))
        case PrimitiveValue.BigInt(v)     => DynamicValue.Primitive(PrimitiveValue.BigInt(v + BigInt(by)))
        case PrimitiveValue.BigDecimal(v) => DynamicValue.Primitive(PrimitiveValue.BigDecimal(v + BigDecimal(by)))
        case _                            => DynamicValue.Primitive(PrimitiveValue.Long(by))
      }
    case _ => dv
  }

  private def decDV(dv: DynamicValue, by: Long): DynamicValue = incDV(dv, -by)

  private def applyUpdatesToRecord(
    record: DynamicValue,
    updates: Chunk[FieldUpdate]
  ): Either[zio.blocks.schema.SchemaError, DynamicValue] =
    record match {
      case DynamicValue.Record(fields) =>
        var current = fields
        updates.foreach {
          case FieldUpdate.Set(field, value) =>
            val orig  = snakeToOriginal.getOrElse(field, field)
            val dvVal = anyToDynamicValue(value)
            val idx   = current.indexWhere(_._1 == orig)
            if (idx >= 0) current = current.updated(idx, (orig, dvVal))
            else current = current :+ (orig -> dvVal)
          case FieldUpdate.Increment(field, by) =>
            val orig = snakeToOriginal.getOrElse(field, field)
            val idx  = current.indexWhere(_._1 == orig)
            if (idx >= 0) {
              val cur = current(idx)._2
              val nv  = incDV(cur, by)
              current = current.updated(idx, (orig, nv))
            }
          case FieldUpdate.Decrement(field, by) =>
            val orig = snakeToOriginal.getOrElse(field, field)
            val idx  = current.indexWhere(_._1 == orig)
            if (idx >= 0) {
              val cur = current(idx)._2
              val nv  = decDV(cur, by)
              current = current.updated(idx, (orig, nv))
            }
          case FieldUpdate.Max(field, value) =>
            val orig = snakeToOriginal.getOrElse(field, field)
            val idx  = current.indexWhere(_._1 == orig)
            if (idx >= 0) {
              val cur     = current(idx)._2
              val curLong = getLong(cur)
              if (curLong < value) {
                val nv = convertLongToOriginalType(cur, value)
                current = current.updated(idx, (orig, nv))
              }
            }
          case FieldUpdate.Min(field, value) =>
            val orig = snakeToOriginal.getOrElse(field, field)
            val idx  = current.indexWhere(_._1 == orig)
            if (idx >= 0) {
              val cur     = current(idx)._2
              val curLong = getLong(cur)
              if (curLong > value) {
                val nv = convertLongToOriginalType(cur, value)
                current = current.updated(idx, (orig, nv))
              }
            }
        }
        Right(DynamicValue.Record(current))
      case other =>
        Left(zio.blocks.schema.SchemaError(s"Expected Record but got $other"))
    }

  private def applyUpdatesToA(
    cur: A,
    updates: Chunk[FieldUpdate]
  ): Either[zio.blocks.schema.SchemaError, A] = {
    val dv = schema.toDynamicValue(cur)
    applyUpdatesToRecord(dv, updates).flatMap(schema.fromDynamicValue)
  }

  // ---------------------------------------------------------------------------
  // ProjectionStore implementation
  // ---------------------------------------------------------------------------

  /**
   * Adds `a` under its ID, or fails with a `RuntimeException` (`Entity <id>
   * already exists`) if the ID is taken.
   */
  def insert(a: A): Task[Unit] =
    ZIO.attempt(extractId(a)).flatMap { id =>
      mapRef.modify { m =>
        if (m.contains(id)) (Left(new RuntimeException(s"Entity $id already exists")), m)
        else (Right(()), m + (id -> a))
      }.flatMap {
        case Left(e)  => ZIO.fail(e)
        case Right(_) => ZIO.unit
      }
    }

  /** Adds `a` under its ID, replacing any row with that ID. */
  def upsert(a: A): Task[Unit] =
    ZIO.attempt(extractId(a)).flatMap { id =>
      mapRef.update(_ + (id -> a))
    }

  private def defaultDynamicValueFor(
    reflect: zio.blocks.schema.Reflect[?, ?],
    entityId: String,
    isIdField: Boolean
  ): DynamicValue =
    if (isIdField) {
      DynamicValue.Primitive(PrimitiveValue.String(entityId))
    } else if (reflect.isOption || reflect.isMaybe) {
      DynamicValue.Null
    } else {
      reflect.asPrimitive match {
        case Some(p) =>
          p.primitiveType match {
            case _: zio.blocks.schema.PrimitiveType.Int        => DynamicValue.Primitive(PrimitiveValue.Int(0))
            case _: zio.blocks.schema.PrimitiveType.Long       => DynamicValue.Primitive(PrimitiveValue.Long(0L))
            case _: zio.blocks.schema.PrimitiveType.Short      => DynamicValue.Primitive(PrimitiveValue.Short(0.toShort))
            case _: zio.blocks.schema.PrimitiveType.Byte       => DynamicValue.Primitive(PrimitiveValue.Byte(0.toByte))
            case _: zio.blocks.schema.PrimitiveType.Double     => DynamicValue.Primitive(PrimitiveValue.Double(0d))
            case _: zio.blocks.schema.PrimitiveType.Float      => DynamicValue.Primitive(PrimitiveValue.Float(0f))
            case _: zio.blocks.schema.PrimitiveType.Boolean    => DynamicValue.Primitive(PrimitiveValue.Boolean(false))
            case _: zio.blocks.schema.PrimitiveType.Char       => DynamicValue.Primitive(PrimitiveValue.Char(' '))
            case _: zio.blocks.schema.PrimitiveType.String     => DynamicValue.Primitive(PrimitiveValue.String(""))
            case _: zio.blocks.schema.PrimitiveType.BigDecimal =>
              DynamicValue.Primitive(PrimitiveValue.BigDecimal(BigDecimal(0)))
            case _: zio.blocks.schema.PrimitiveType.BigInt => DynamicValue.Primitive(PrimitiveValue.BigInt(BigInt(0)))
            case _: zio.blocks.schema.PrimitiveType.UUID   =>
              DynamicValue.Primitive(PrimitiveValue.UUID(new java.util.UUID(0L, 0L)))
            case _: zio.blocks.schema.PrimitiveType.Instant =>
              DynamicValue.Primitive(PrimitiveValue.Instant(java.time.Instant.EPOCH))
            case _: zio.blocks.schema.PrimitiveType.LocalDate =>
              DynamicValue.Primitive(PrimitiveValue.LocalDate(java.time.LocalDate.ofEpochDay(0)))
            case _: zio.blocks.schema.PrimitiveType.LocalDateTime =>
              DynamicValue.Primitive(
                PrimitiveValue.LocalDateTime(java.time.LocalDateTime.ofEpochSecond(0, 0, java.time.ZoneOffset.UTC))
              )
            case _: zio.blocks.schema.PrimitiveType.LocalTime =>
              DynamicValue.Primitive(PrimitiveValue.LocalTime(java.time.LocalTime.MIDNIGHT))
            case _: zio.blocks.schema.PrimitiveType.Duration =>
              DynamicValue.Primitive(PrimitiveValue.Duration(java.time.Duration.ZERO))
            case _ => DynamicValue.Primitive(PrimitiveValue.String(""))
          }
        case None =>
          // Wrapper (Id) or enumeration or unknown: try to unwrap
          reflect.asWrapperUnknown match {
            case Some(w) => defaultDynamicValueFor(w.wrapper.wrapped, entityId, isIdField = false)
            case None    =>
              if (reflect.isEnumeration) DynamicValue.Primitive(PrimitiveValue.String(""))
              else DynamicValue.Null
          }
      }
    }

  private def createDefaultForId(entityId: String): Either[zio.blocks.schema.SchemaError, A] =
    schema.reflect.asRecord match {
      case Some(record) =>
        val fields = record.fields.map { f =>
          val isId = f.name == idField
          val dv   = defaultDynamicValueFor(f.value, entityId, isId)
          (f.name, dv)
        }
        schema.fromDynamicValue(DynamicValue.Record(Chunk.fromIterable(fields)))
      case None => Left(zio.blocks.schema.SchemaError(s"Entity $schema is not a record"))
    }

  /**
   * Applies `updates` in order to the row of `entityId`, starting from a
   * default row when there is none. Fails with a `RuntimeException` if the
   * changed row no longer fits the schema, and leaves the row as it was.
   */
  def updateFields(entityId: String, updates: Chunk[FieldUpdate]): Task[Unit] =
    if (updates.isEmpty) ZIO.unit
    else
      mapRef.modify { m =>
        m.get(entityId) match {
          case Some(cur) =>
            applyUpdatesToA(cur, updates) match {
              case Right(next) => (Right(()): Either[Throwable, Unit], m + (entityId -> next))
              case Left(e)     => (Left(new RuntimeException(e.message)): Either[Throwable, Unit], m)
            }
          case None =>
            createDefaultForId(entityId) match {
              case Right(defA) =>
                applyUpdatesToA(defA, updates) match {
                  case Right(next) => (Right(()): Either[Throwable, Unit], m + (entityId -> next))
                  case Left(e)     => (Left(new RuntimeException(e.message)): Either[Throwable, Unit], m)
                }
              case Left(e) => (Left(new RuntimeException(e.message)): Either[Throwable, Unit], m)
            }
        }
      }.flatMap {
        case Right(_) => ZIO.unit
        case Left(e)  => ZIO.fail(e)
      }

  /** Removes the row of `entityId`, if there is one. */
  def delete(entityId: String): Task[Unit] =
    mapRef.update(_ - entityId)

  /** Removes every row, and keeps the watermark and the schema hash. */
  def truncate: Task[Unit] =
    mapRef.set(Map.empty)

  /** Reads the row of `entityId`. */
  def findById(entityId: String): Task[Option[A]] =
    mapRef.get.map(_.get(entityId))

  /** Reads the legacy single-source watermark, `0` in a new store. */
  def getLastProcessedSeq: Task[Long] =
    seqRef.get

  /** Sets the legacy single-source watermark to `seq`. */
  def updateLastProcessedSeq(seq: Long): Task[Unit] =
    seqRef.set(seq)

  /**
   * Reads the watermark of `source`, `0` if that source has not been tracked.
   * While no source has been tracked yet, it falls back to the legacy
   * single-source watermark.
   */
  override def getLastProcessedSeqFor(source: String): Task[Long] =
    sourceSeqRef.get.flatMap { tracked =>
      tracked.get(source) match {
        case Some(seq) => ZIO.succeed(seq)
        case None      => if (tracked.isEmpty) seqRef.get else ZIO.succeed(0L)
      }
    }

  /**
   * Sets the watermark of `source` to `seq`, and mirrors it in the legacy
   * single-source watermark so direct `getLastProcessedSeq` callers keep seeing
   * progress on single-source projections.
   */
  override def updateLastProcessedSeqFor(source: String, seq: Long): Task[Unit] =
    sourceSeqRef.update(_ + (source -> seq)) *> seqRef.set(seq)

  /**
   * Attributes a legacy single-source watermark to the sole source of the
   * projection when no source has been tracked yet. With several sources the
   * legacy value is ambiguous, so each source starts at `0` and the engine
   * replays its events instead of skipping any. When a legacy watermark was
   * set, the rows are cleared too, matching the SQLite upgrade for old
   * multi-source metadata.
   */
  override def migrateLegacyWatermark(sources: List[String]): Task[Unit] = {
    val distinct = sources.distinct
    if (distinct.isEmpty) ZIO.unit
    else
      seqRef.get.flatMap { legacy =>
        sourceSeqRef.get.flatMap { tracked =>
          val existing = distinct.count(tracked.contains)
          // InMemory has no separate legacy-row marker, so a nonzero legacy watermark stands in for one.
          val clearRows = existing == 0 && distinct.size > 1 && legacy != 0L
          (if (clearRows) mapRef.set(Map.empty[String, A]) else ZIO.unit) *> sourceSeqRef.update { current =>
            val stillExisting = distinct.count(current.contains)
            val missing       = distinct.filterNot(current.contains)
            if (missing.isEmpty) current
            else if (stillExisting == 0 && distinct.size == 1) current + (missing.head -> legacy)
            else current ++ missing.map(_ -> 0L)
          }
        }
      }
  }

  /** Reads the schema hash, `None` in a new store. */
  def getSchemaHash: Task[Option[String]] =
    hashRef.get

  /** Sets the schema hash to `hash`. */
  def updateSchemaHash(hash: String): Task[Unit] =
    hashRef.set(Some(hash))
}

/** Creates [[InMemoryProjectionStore]]s. */
object InMemoryProjectionStore {

  /**
   * Creates an empty store: no rows, a watermark of `0`, and no schema hash.
   */
  def make[A: Schema: EntityPath]: Task[InMemoryProjectionStore[A]] =
    for {
      map       <- Ref.make(Map.empty[String, A])
      seq       <- Ref.make(0L)
      hash      <- Ref.make(Option.empty[String])
      sourceSeq <- Ref.make(Map.empty[String, Long])
    } yield new InMemoryProjectionStore[A](map, seq, hash, sourceSeq)

  /**
   * Creates a store that already holds rows, a legacy single-source watermark
   * and a schema hash, for a test that starts from a known state.
   *
   * @param map
   *   the rows, keyed by entity ID
   * @param seq
   *   the legacy single-source watermark
   * @param hash
   *   the schema hash, or `None`
   */
  def makeWithRefs[A: Schema: EntityPath](
    map: Map[String, A] = Map.empty[String, A],
    seq: Long = 0L,
    hash: Option[String] = None
  ): Task[InMemoryProjectionStore[A]] =
    makeWithRefs(map, seq, hash, Map.empty[String, Long])

  /**
   * Creates a store that also seeds per-source watermarks, for a test that
   * starts from a known multi-source state.
   *
   * @param map
   *   the rows, keyed by entity ID
   * @param seq
   *   the legacy single-source watermark
   * @param hash
   *   the schema hash, or `None`
   * @param sourceSeqs
   *   the per-source watermarks, keyed by source name
   */
  def makeWithRefs[A: Schema: EntityPath](
    map: Map[String, A],
    seq: Long,
    hash: Option[String],
    sourceSeqs: Map[String, Long]
  ): Task[InMemoryProjectionStore[A]] =
    for {
      mapRef       <- Ref.make(map)
      seqRef       <- Ref.make(seq)
      hashRef      <- Ref.make(hash)
      sourceSeqRef <- Ref.make(sourceSeqs)
    } yield new InMemoryProjectionStore[A](mapRef, seqRef, hashRef, sourceSeqRef)
}
