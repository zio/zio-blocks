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

package zio.blocks.sql

import zio.blocks.maybe.Maybe
import zio.blocks.schema.{As, Schema, SchemaError}
import zio.blocks.schema.derive.DerivationBuilder
import zio.blocks.schema.json.JsonCodec

/**
 * Raised when a non-optional codec reads SQL NULL; optional wrappers map it to
 * empty.
 */
private[sql] final class SqlNullDecodeException(val typeName: String)
    extends IllegalStateException(
      s"Encountered SQL NULL while decoding non-optional $typeName. Use Option[$typeName] or Maybe[$typeName] for nullable columns."
    )

/**
 * Maps a Scala value of type `A` to one or more database columns and back. A
 * `DbCodec` reads a value from a result row ([[DbResultReader]]), binds a value
 * to statement parameters ([[DbParamWriter]]), and turns a value into the
 * [[DbValue]]s that a [[Frag]] carries.
 *
 * `DbCodec.derived` derives a codec from a case class: one column per field,
 * named by [[SqlNameMapper.SnakeCase]] unless the field has `@Modifier.rename`.
 * A field whose type is a case class, a collection, a map or a sealed trait
 * with fields is stored as one JSON column; an enum of case objects is stored
 * as the case name. The built-in codecs for primitives, such as `DbCodec[Int]`,
 * have one column named `value`. `Option` and `Maybe` read SQL `NULL` as `None`
 * and `Maybe.absent`.
 *
 * {{{
 * case class Customer(id: Int, fullName: String, email: Option[String]) derives DbCodec
 *
 * val columns = DbCodec[Customer].columns // Vector(id, full_name, email)
 * val values  = DbCodec[Customer].toDbValues(Customer(1, "Ada Lovelace", None))
 * // Vector(DbInt(1), DbString(Ada Lovelace), DbNull)
 *
 * val xa = JdbcTransactor.fromUrl("jdbc:sqlite::memory:", SqlDialect.SQLite)
 * val rows = xa.connect {
 *   sql"SELECT 2 AS id, 'Alan Turing' AS full_name, NULL AS email".query[Customer]
 * }
 * // List(Customer(2,Alan Turing,None))
 * }}}
 *
 * A non-optional column that holds `NULL` throws `IllegalStateException` while
 * decoding; use a nullable column mapped to `Option` or `Maybe` instead.
 *
 * The positional `readValue` and `writeValue` take a 1-based `startIndex` (the
 * JDBC convention): the column at `startIndex` holds `columns(0)`. `Frag#query`
 * reads by position when the result's columns carry the codec's labels in codec
 * order from column 1, and by label otherwise, so a `SELECT` may list the
 * columns in another order as long as the labels match.
 *
 * @see
 *   [[https://zioblocks.com/reference/sql/db-codec/ DbCodec]]
 */
trait DbCodec[A] {

  /**
   * Returns the column names this codec reads and writes, in order. A record
   * field whose codec has several columns contributes them as
   * `<field>_<column>`.
   */
  def columns: IndexedSeq[String]

  /**
   * Reads a value from the current row, starting at the 1-based column
   * `startIndex`. The default looks up the labels of the next `columnCount`
   * columns and calls the label-based overload; the built-in codecs read by
   * position instead.
   */
  def readValue(reader: DbResultReader, startIndex: Int): A =
    readValue(reader, IndexedSeq.tabulate(columnCount)(offset => reader.columnLabel(startIndex + offset)))

  /**
   * Reads a value from the current row, taking each column by its label:
   * `columnLabels` has one label per entry of `columns`, in the same order.
   */
  def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A

  /**
   * Binds `value` to the statement parameters starting at the 1-based index
   * `startIndex`, one parameter per column.
   */
  def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit

  /** Returns the [[DbValue]]s that bind `value`, one per column. */
  def toDbValues(value: A): IndexedSeq[DbValue]

  /** Returns the number of columns, `columns.size`. */
  def columnCount: Int = columns.size

  /**
   * Returns a representative [[DbValue]] for each column, or `None` to use the
   * schema's default type for that column. DDL generation consults it, so a
   * codec can declare a column type that differs from the schema default (a
   * native array, native JSON, or a driver-specific type).
   */
  def representativeColumns: IndexedSeq[Option[DbValue]] = IndexedSeq.fill(columnCount)(None)

  /**
   * Returns whether each column accepts `NULL`. The default is `false`;
   * `Option` and `Maybe` codecs report `true`.
   */
  def columnNullability: IndexedSeq[Boolean] = IndexedSeq.fill(columnCount)(false)

  /**
   * Returns a codec with the same behavior that declares `dbValue` as the DDL
   * type of its single column. Use it for a driver-specific type whose column
   * is not the schema default, such as a pgvector column.
   */
  final def withRepresentative(dbValue: DbValue): DbCodec[A] = {
    require(columnCount == 1, s"withRepresentative requires a single-column codec (got $columnCount columns)")
    val self = this
    new DbCodec[A] {
      def columns: IndexedSeq[String]                                            = self.columns
      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A =
        self.readValue(reader, columnLabels)
      override def readValue(reader: DbResultReader, startIndex: Int): A =
        self.readValue(reader, startIndex)
      def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit =
        self.writeValue(writer, startIndex, value)
      def toDbValues(value: A): IndexedSeq[DbValue]                   = self.toDbValues(value)
      override def representativeColumns: IndexedSeq[Option[DbValue]] = IndexedSeq(Some(dbValue))
      override def columnNullability: IndexedSeq[Boolean]             = self.columnNullability
    }
  }

  /**
   * Returns a `DbCodec[B]` with the same columns, which reads through `read`
   * and writes through `write`. An exception that either function throws
   * reaches the caller unchanged. Use it for a wrapper type that needs no
   * `Schema`.
   *
   * {{{
   * final case class Sku(code: String)
   *
   * val skuCodec: DbCodec[Sku] = DbCodec[String].transform(Sku(_))(_.code)
   * val columns = skuCodec.columns                 // Vector(value)
   * val values  = skuCodec.toDbValues(Sku("MUG-1")) // Vector(DbString(MUG-1))
   * }}}
   */
  final def transform[B](read: A => B)(write: B => A): DbCodec[B] = {
    val self = this
    new DbCodec[B] {
      val columns: IndexedSeq[String]                                            = self.columns
      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): B =
        read(self.readValue(reader, columnLabels))
      override def readValue(reader: DbResultReader, startIndex: Int): B =
        read(self.readValue(reader, startIndex))
      def writeValue(writer: DbParamWriter, startIndex: Int, value: B): Unit =
        self.writeValue(writer, startIndex, write(value))
      def toDbValues(value: B): IndexedSeq[DbValue] =
        self.toDbValues(write(value))
      override def representativeColumns: IndexedSeq[Option[DbValue]] = self.representativeColumns
      override def columnNullability: IndexedSeq[Boolean]             = self.columnNullability
    }
  }

}

private[sql] trait DbCodecOpaquePriority {

  /**
   * Builds a [[DbCodec]] for a Scala 3 opaque type from the codec of its
   * underlying type. Reading calls the companion's public
   * `apply(underlying): A`, so any check in `apply` runs on every row. Writing
   * uses the value as is when the opaque type is declared as a subtype of its
   * underlying type (`opaque type Sku <: String = String`), and otherwise calls
   * the companion's public `unwrap(a: A): underlying`. A missing companion,
   * `apply` or `unwrap` is a compile error.
   *
   * Summoning `DbCodec[Sku]` without a given in scope resolves to
   * `DbCodec.derived`, not to this method, a known bug in 0.0.56: `derived`
   * reads the underlying value directly and never calls `apply`. Declaring the
   * given yourself fixes `query[Sku]`, but a `Sku` field of a derived row type
   * (`derives DbCodec`, `Table.derived`, `Repo.derived`) still skips `apply`.
   * With the given declared:
   *
   * {{{
   * import scala.util.Try
   *
   * object Ids {
   *   opaque type Sku <: String = String
   *   object Sku {
   *     def apply(value: String): Sku = {
   *       require(value.startsWith("SKU-"), "not a SKU: " + value)
   *       value
   *     }
   *   }
   * }
   * import Ids.Sku
   *
   * given DbCodec[Sku] = DbCodec.derivedOpaque[Sku]
   *
   * val xa = JdbcTransactor.fromUrl("jdbc:sqlite::memory:", SqlDialect.SQLite)
   * val ok  = xa.connect(sql"SELECT 'SKU-7' AS value".query[Sku]) // List(SKU-7)
   * val bad = Try(xa.connect(sql"SELECT 'mug' AS value".query[Sku]))
   * // Failure(java.lang.IllegalArgumentException: requirement failed: not a SKU: mug)
   * }}}
   *
   * An opaque type that is not a subtype of its underlying type needs `unwrap`:
   *
   * {{{
   * object Units {
   *   opaque type Quantity = Int
   *   object Quantity {
   *     def apply(value: Int): Quantity    = value
   *     def unwrap(value: Quantity): Int   = value
   *   }
   * }
   * import Units.Quantity
   *
   * given DbCodec[Quantity] = DbCodec.derivedOpaque[Quantity]
   *
   * val values = DbCodec[Quantity].toDbValues(Quantity(3)) // Vector(DbInt(3))
   * }}}
   *
   * @see
   *   [[https://zioblocks.com/reference/sql/db-codec/ DbCodec]]
   */
  inline given derivedOpaque[A]: DbCodec[A] =
    ${ DbCodecOpaqueMacro.derivedOpaqueImpl[A] }
}

/**
 * Derivation, the built-in codecs for primitives, `Option`, `Maybe` and tuples,
 * and constructors for JSON columns.
 */
object DbCodec extends DbCodecOpaquePriority {
  // Matches java.sql.Types.NULL (0); kept local so shared sources stay free of java.sql.
  private val SqlNullType = 0

  private def decodeJsonb[A](input: String, column: String, index: Option[Int])(using jsonCodec: JsonCodec[A]): A =
    decodeJsonbEither[A](input) match {
      case Right(value) => value
      case Left(err)    => throw jsonbDecodeError(column, index, err)
    }

  private def jsonbDecodeError(column: String, index: Option[Int], err: SchemaError): RuntimeException =
    jsonbDecodeError(column, index, err: Throwable)

  private def jsonbDecodeError(column: String, index: Option[Int], cause: Throwable): RuntimeException = {
    val location = index match {
      case Some(i) => s"column '$column' (index $i)"
      case None    => s"column '$column'"
    }
    new RuntimeException(
      s"JSONB decode error at $location: $cause",
      cause
    )
  }

  private def decodeJsonbWith[A](decode: String => A, input: String, column: String, index: Option[Int]): A =
    try decode(input)
    catch {
      case scala.util.control.NonFatal(e) => throw jsonbDecodeError(column, index, e)
    }

  /** Decodes a JSON column value, returning the decode error as a `Left`. */
  private[sql] def decodeJsonbEither[A](input: String)(using jsonCodec: JsonCodec[A]): Either[SchemaError, A] =
    jsonCodec.decode(input)

  /** Converts a decoded `A` with `conv.into`, used by [[dbCodecFromAs]]. */
  private[sql] def decodeViaAs[A, B](conv: As[A, B], decoded: A): Either[SchemaError, B] =
    conv.into(decoded)

  /** Converts a `B` back with `conv.from`, used by [[dbCodecFromAs]]. */
  private[sql] def encodeViaAs[A, B](conv: As[A, B], value: B): Either[SchemaError, A] =
    conv.from(value)

  private[sql] def unexpectedNull(typeName: String): Nothing =
    throw new SqlNullDecodeException(typeName)

  private def checkedNotNull[A](reader: DbResultReader, value: A, typeName: String): A =
    if (value == null || reader.wasNull) unexpectedNull(typeName) else value

  private def checkedNotWasNull[A](reader: DbResultReader, value: A, typeName: String): A =
    if (reader.wasNull) unexpectedNull(typeName) else value

  private def requireSingleColumnNullable[A](wrapperType: String, inner: DbCodec[A]): Unit =
    if (inner.columnCount != 1)
      throw new UnsupportedOperationException(
        s"DbCodec[$wrapperType] only supports single-column inner codecs (got ${inner.columnCount} columns)."
      )

  /** Returns the `DbCodec[A]` in implicit scope. */
  def apply[A](implicit codec: DbCodec[A]): DbCodec[A] = codec

  /**
   * Returns a `DerivationBuilder` for `A`'s derived schema, so a codec for one
   * field or type can be replaced (`DerivationBuilder#instance`) before
   * `DerivationBuilder#derive` builds the [[DbCodec]].
   *
   * @see
   *   [[https://zioblocks.com/reference/sql/db-codec/ DbCodec]]
   */
  inline def builder[A]: DerivationBuilder[DbCodec, A] =
    Schema.derived[A].deriving(DbCodecDeriver)

  /**
   * Derives a [[DbCodec]] like `derived`, after `configure` has replaced the
   * codecs of some fields or types on the [[builder]].
   *
   * {{{
   * import zio.blocks.typeid.TypeId
   *
   * case class Product(sku: String, tags: List[String])
   *
   * val tagsCodec: DbCodec[List[String]] =
   *   DbCodec[String].transform(_.split(",").toList)(_.mkString(","))
   * val productCodec = DbCodec.derivedWith[Product](
   *   _.instance(TypeId.of[Product], "tags", tagsCodec)
   * )
   * val values = productCodec.toDbValues(Product("MUG-1", List("kitchen", "gift")))
   * // Vector(DbString(MUG-1), DbString(kitchen,gift))
   * }}}
   *
   * @see
   *   [[https://zioblocks.com/reference/sql/db-codec/ DbCodec]]
   */
  inline def derivedWith[A](
    configure: DerivationBuilder[DbCodec, A] => DerivationBuilder[DbCodec, A]
  ): DbCodec[A] =
    configure(builder[A]).derive

  /**
   * Returns a one-column codec that stores `A` as JSON text through
   * `jsonCodec`, bound with `setString`. Reading text that `jsonCodec` can't
   * decode throws `RuntimeException("JSONB decode error: ...")`. On PostgreSQL,
   * the driver sends the text as `varchar`, which a `jsonb` column rejects
   * unless the JDBC URL has `stringtype=unspecified`, a known bug in 0.0.56.
   *
   * {{{
   * import zio.blocks.schema.Schema
   * import zio.blocks.schema.json.JsonCodec
   *
   * case class Address(street: String, city: String)
   * object Address { implicit val schema: Schema[Address] = Schema.derived }
   *
   * given JsonCodec[Address] = Address.schema.jsonCodec
   * val values = DbCodec.jsonb[Address].toDbValues(Address("Main St", "Paris"))
   * // Vector(DbString({"street":"Main St","city":"Paris"}))
   * }}}
   */
  def jsonb[A](using jsonCodec: JsonCodec[A]): DbCodec[A] =
    new DbCodec[A] {
      val columns: IndexedSeq[String] = IndexedSeq("value")

      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A = {
        val label = columnLabels.head
        if (reader.isNull(label)) unexpectedNull("jsonb")
        val input = reader.getString(label)
        if (input == null || reader.wasNull) unexpectedNull("jsonb")
        decodeJsonb(input, label, None)
      }

      override def readValue(reader: DbResultReader, startIndex: Int): A = {
        val label = reader.columnLabel(startIndex)
        if (reader.isNull(startIndex)) unexpectedNull("jsonb")
        val input = reader.getString(startIndex)
        if (input == null || reader.wasNull) unexpectedNull("jsonb")
        decodeJsonb(input, label, Some(startIndex))
      }

      def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit =
        writer.setJsonb(startIndex, jsonCodec.encodeToString(value))

      def toDbValues(value: A): IndexedSeq[DbValue] =
        IndexedSeq(DbValue.DbJsonb(jsonCodec.encodeToString(value)))

      override def representativeColumns: IndexedSeq[Option[DbValue]] =
        IndexedSeq(Some(DbValue.DbJsonb("")))
    }

  /**
   * Returns a one-column codec that stores `A` as the text `encode` returns and
   * reads it back with `decode`.
   */
  def jsonb[A](encode: A => String, decode: String => A): DbCodec[A] =
    new DbCodec[A] {
      val columns: IndexedSeq[String] = IndexedSeq("value")

      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A = {
        val label = columnLabels.head
        if (reader.isNull(label)) unexpectedNull("jsonb")
        val input = reader.getString(label)
        if (input == null || reader.wasNull) unexpectedNull("jsonb")
        decodeJsonbWith(decode, input, label, None)
      }

      override def readValue(reader: DbResultReader, startIndex: Int): A = {
        val label = reader.columnLabel(startIndex)
        if (reader.isNull(startIndex)) unexpectedNull("jsonb")
        val input = reader.getString(startIndex)
        if (input == null || reader.wasNull) unexpectedNull("jsonb")
        decodeJsonbWith(decode, input, label, Some(startIndex))
      }

      def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit =
        writer.setJsonb(startIndex, encode(value))

      def toDbValues(value: A): IndexedSeq[DbValue] =
        IndexedSeq(DbValue.DbJsonb(encode(value)))

      override def representativeColumns: IndexedSeq[Option[DbValue]] =
        IndexedSeq(Some(DbValue.DbJsonb("")))
    }

  /**
   * Returns the nullable form of `jsonb`: `None` is stored as SQL `NULL`, and
   * `NULL` reads as `None`.
   */
  def jsonbOption[A](using jsonCodec: JsonCodec[A]): DbCodec[Option[A]] =
    new DbCodec[Option[A]] {
      val columns: IndexedSeq[String] = IndexedSeq("value")

      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Option[A] = {
        val label = columnLabels.head
        if (reader.isNull(label)) None
        else {
          val input = reader.getString(label)
          if (input == null || reader.wasNull) None
          else Some(decodeJsonb(input, label, None))
        }
      }

      override def readValue(reader: DbResultReader, startIndex: Int): Option[A] =
        if (reader.isNull(startIndex)) None
        else {
          val input = reader.getString(startIndex)
          if (input == null || reader.wasNull) None
          else Some(decodeJsonb(input, reader.columnLabel(startIndex), Some(startIndex)))
        }

      def writeValue(writer: DbParamWriter, startIndex: Int, value: Option[A]): Unit =
        value match {
          case Some(v) => writer.setJsonb(startIndex, jsonCodec.encodeToString(v))
          case None    => writer.setNull(startIndex, SqlNullType)
        }

      def toDbValues(value: Option[A]): IndexedSeq[DbValue] =
        value match {
          case Some(v) => IndexedSeq(DbValue.DbJsonb(jsonCodec.encodeToString(v)))
          case None    => IndexedSeq(DbValue.DbNull)
        }

      override def representativeColumns: IndexedSeq[Option[DbValue]] =
        IndexedSeq(Some(DbValue.DbJsonb("")))
      override def columnNullability: IndexedSeq[Boolean] = IndexedSeq(true)
    }

  /**
   * Returns the nullable form of `jsonb(encode, decode)`: `None` is stored as
   * SQL `NULL`, and `NULL` reads as `None`.
   */
  def jsonbOption[A](encode: A => String, decode: String => A): DbCodec[Option[A]] =
    new DbCodec[Option[A]] {
      val columns: IndexedSeq[String] = IndexedSeq("value")

      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Option[A] = {
        val label = columnLabels.head
        if (reader.isNull(label)) None
        else {
          val input = reader.getString(label)
          if (input == null || reader.wasNull) None
          else Some(decodeJsonbWith(decode, input, label, None))
        }
      }

      override def readValue(reader: DbResultReader, startIndex: Int): Option[A] =
        if (reader.isNull(startIndex)) None
        else {
          val input = reader.getString(startIndex)
          if (input == null || reader.wasNull) None
          else Some(decodeJsonbWith(decode, input, reader.columnLabel(startIndex), Some(startIndex)))
        }

      def writeValue(writer: DbParamWriter, startIndex: Int, value: Option[A]): Unit =
        value match {
          case Some(v) => writer.setJsonb(startIndex, encode(v))
          case None    => writer.setNull(startIndex, SqlNullType)
        }

      def toDbValues(value: Option[A]): IndexedSeq[DbValue] =
        value match {
          case Some(v) => IndexedSeq(DbValue.DbJsonb(encode(v)))
          case None    => IndexedSeq(DbValue.DbNull)
        }

      override def representativeColumns: IndexedSeq[Option[DbValue]] =
        IndexedSeq(Some(DbValue.DbJsonb("")))
      override def columnNullability: IndexedSeq[Boolean] = IndexedSeq(true)
    }

  /**
   * Builds a `DbCodec[Array[A]]` backed by a native SQL array column.
   *
   * Reads use [[DbResultReader.getArrayObjects]] and decode every element with
   * `elementCodec`; writes use `DbParamWriter.setArray` with `sqlElementType`
   * (for example `"varchar"`, `"integer"`, or `"uuid"`). A SQL `NULL` array
   * decodes to `null`. A `NULL` element decoded by a non-optional element codec
   * throws; use `Option[...]` as the element codec for arrays that may contain
   * `NULL`. The element codec must occupy exactly one column.
   *
   * The derived codec for a sequence field falls back to JSONB; use this
   * factory when the column really is a SQL array:
   *
   * {{{
   * val tagsCodec: DbCodec[Array[String]] =
   *   DbCodec.arrayOf(DbCodec[String], "varchar")
   * }}}
   *
   * @param elementCodec
   *   codec for a single element; must be single-column
   * @param sqlElementType
   *   dialect element type name passed to `Connection.createArrayOf`
   */
  def arrayOf[A](elementCodec: DbCodec[A], sqlElementType: String)(using
    scala.reflect.ClassTag[A]
  ): DbCodec[Array[A]] = {
    if (elementCodec.columnCount != 1)
      throw new UnsupportedOperationException(
        s"DbCodec.arrayOf requires a single-column element codec (got ${elementCodec.columnCount} columns)."
      )
    new DbCodec[Array[A]] {
      val columns: IndexedSeq[String] = elementCodec.columns

      private def decode(elements: Array[AnyRef]): Array[A] =
        if (elements == null) null
        else {
          val out = Array.ofDim[A](elements.length)
          var i   = 0
          while (i < elements.length) {
            out(i) = elementCodec.readValue(new ScalarReader(elements(i)), 1)
            i += 1
          }
          out
        }

      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Array[A] =
        decode(reader.getArrayObjects(columnLabels.head))

      override def readValue(reader: DbResultReader, startIndex: Int): Array[A] =
        decode(reader.getArrayObjects(startIndex))

      def writeValue(writer: DbParamWriter, startIndex: Int, value: Array[A]): Unit =
        if (value == null) writer.setNull(startIndex, SqlNullType)
        else
          writer.setArray(startIndex, sqlElementType, value.toIndexedSeq.map(a => singleElementObject(elementCodec, a)))

      def toDbValues(value: Array[A]): IndexedSeq[DbValue] =
        if (value == null) IndexedSeq(DbValue.DbNull)
        else
          IndexedSeq(DbValue.DbArray(sqlElementType, value.toIndexedSeq.map(a => singleElementObject(elementCodec, a))))

      override def representativeColumns: IndexedSeq[Option[DbValue]] =
        IndexedSeq(Some(DbValue.DbArray(sqlElementType, IndexedSeq.empty)))
    }
  }

  private def singleElementObject[A](codec: DbCodec[A], value: A): Any = {
    val values = codec.toDbValues(value)
    if (values.size != 1)
      throw new IllegalArgumentException(
        s"DbCodec.arrayOf element codec produced ${values.size} values; exactly one is required."
      )
    dbValueObject(values.head)
  }

  private[sql] def dbValueObject(value: DbValue): Any = value match {
    case DbValue.DbNull             => null
    case DbValue.DbInt(v)           => v
    case DbValue.DbLong(v)          => v
    case DbValue.DbDouble(v)        => v
    case DbValue.DbFloat(v)         => v
    case DbValue.DbBoolean(v)       => v
    case DbValue.DbString(v)        => v
    case DbValue.DbJsonb(v)         => v
    case DbValue.DbBigDecimal(v)    => v.bigDecimal
    case DbValue.DbBytes(v)         => v
    case DbValue.DbShort(v)         => v
    case DbValue.DbByte(v)          => v
    case DbValue.DbChar(v)          => v.toString
    case DbValue.DbLocalDate(v)     => v
    case DbValue.DbLocalDateTime(v) => v
    case DbValue.DbLocalTime(v)     => v
    case DbValue.DbInstant(v)       => v
    case DbValue.DbDuration(v)      => v
    case DbValue.DbUUID(v)          => v
    case DbValue.DbArray(_, elems)  => elems.toArray
    case DbValue.Raw(_, v)          => v
  }

  /**
   * Adapts one already-decoded SQL array element to [[DbResultReader]] so the
   * element codec's normal `readValue` logic (including custom codecs) can
   * decode it. Values are boxed JVM objects as returned by the driver.
   */
  private final class ScalarReader(value: Any) extends DbResultReader {
    private def unsupported(method: String): Nothing = {
      val cls = if (value == null) "null" else value.getClass.getName
      throw new UnsupportedOperationException(s"Cannot decode SQL array element as $method (element class: $cls)")
    }

    private def nullElement(method: String): Nothing =
      throw new IllegalStateException(
        s"Encountered SQL NULL array element while decoding with $method. Use Option[...] as the element codec for arrays that may contain NULL."
      )

    private def text: String = value match {
      case null      => null
      case s: String => s
      case v         => v.toString
    }

    def getInt(index: Int): Int = value match {
      case n: java.lang.Number => n.intValue
      case s: String           => s.toInt
      case null                => nullElement("getInt")
      case _                   => unsupported("getInt")
    }
    def getInt(label: String): Int = getInt(1)

    def getLong(index: Int): Long = value match {
      case n: java.lang.Number => n.longValue
      case s: String           => s.toLong
      case null                => nullElement("getLong")
      case _                   => unsupported("getLong")
    }
    def getLong(label: String): Long = getLong(1)

    def getDouble(index: Int): Double = value match {
      case n: java.lang.Number => n.doubleValue
      case s: String           => s.toDouble
      case null                => nullElement("getDouble")
      case _                   => unsupported("getDouble")
    }
    def getDouble(label: String): Double = getDouble(1)

    def getFloat(index: Int): Float = value match {
      case n: java.lang.Number => n.floatValue
      case s: String           => s.toFloat
      case null                => nullElement("getFloat")
      case _                   => unsupported("getFloat")
    }
    def getFloat(label: String): Float = getFloat(1)

    def getBoolean(index: Int): Boolean = value match {
      case b: java.lang.Boolean => b.booleanValue
      case n: java.lang.Number  => n.intValue != 0
      case s: String            => s.toBoolean
      case null                 => nullElement("getBoolean")
      case _                    => unsupported("getBoolean")
    }
    def getBoolean(label: String): Boolean = getBoolean(1)

    def getString(index: Int): String    = if (value == null) nullElement("getString") else text
    def getString(label: String): String = if (value == null) nullElement("getString") else text

    def getBigDecimal(index: Int): java.math.BigDecimal = value match {
      case bd: java.math.BigDecimal => bd
      case bd: scala.BigDecimal     => bd.bigDecimal
      case n: java.lang.Number      => new java.math.BigDecimal(n.toString)
      case s: String                => new java.math.BigDecimal(s)
      case null                     => nullElement("getBigDecimal")
      case _                        => unsupported("getBigDecimal")
    }
    def getBigDecimal(label: String): java.math.BigDecimal = getBigDecimal(1)

    def getBytes(index: Int): Array[Byte] = value match {
      case a: Array[Byte] => a
      case null           => nullElement("getBytes")
      case _              => unsupported("getBytes")
    }
    def getBytes(label: String): Array[Byte] = getBytes(1)

    def getShort(index: Int): Short = value match {
      case n: java.lang.Number => n.shortValue
      case s: String           => s.toShort
      case null                => nullElement("getShort")
      case _                   => unsupported("getShort")
    }
    def getShort(label: String): Short = getShort(1)

    def getByte(index: Int): Byte = value match {
      case n: java.lang.Number => n.byteValue
      case s: String           => s.toByte
      case null                => nullElement("getByte")
      case _                   => unsupported("getByte")
    }
    def getByte(label: String): Byte = getByte(1)

    def getLocalDate(index: Int): java.time.LocalDate = value match {
      case d: java.time.LocalDate => d
      case s: String              => java.time.LocalDate.parse(s)
      case null                   => nullElement("getLocalDate")
      case _                      => unsupported("getLocalDate")
    }
    def getLocalDate(label: String): java.time.LocalDate = getLocalDate(1)

    def getLocalDateTime(index: Int): java.time.LocalDateTime = value match {
      case d: java.time.LocalDateTime => d
      case s: String                  => java.time.LocalDateTime.parse(s)
      case null                       => nullElement("getLocalDateTime")
      case _                          => unsupported("getLocalDateTime")
    }
    def getLocalDateTime(label: String): java.time.LocalDateTime = getLocalDateTime(1)

    def getLocalTime(index: Int): java.time.LocalTime = value match {
      case t: java.time.LocalTime => t
      case s: String              => java.time.LocalTime.parse(s)
      case null                   => nullElement("getLocalTime")
      case _                      => unsupported("getLocalTime")
    }
    def getLocalTime(label: String): java.time.LocalTime = getLocalTime(1)

    def getInstant(index: Int): java.time.Instant = value match {
      case i: java.time.Instant => i
      case s: String            => java.time.Instant.parse(s)
      case null                 => nullElement("getInstant")
      case _                    => unsupported("getInstant")
    }
    def getInstant(label: String): java.time.Instant = getInstant(1)

    def getDuration(index: Int): java.time.Duration = value match {
      case d: java.time.Duration => d
      case s: String             => java.time.Duration.parse(s)
      case null                  => nullElement("getDuration")
      case _                     => unsupported("getDuration")
    }
    def getDuration(label: String): java.time.Duration = getDuration(1)

    def getUUID(index: Int): java.util.UUID = value match {
      case u: java.util.UUID => u
      case s: String         => java.util.UUID.fromString(s)
      case null              => nullElement("getUUID")
      case _                 => unsupported("getUUID")
    }
    def getUUID(label: String): java.util.UUID = getUUID(1)

    def columnLabel(index: Int): String         = "value"
    def hasColumn(label: String): Boolean       = label == "value"
    def wasNull: Boolean                        = value == null
    override def isNull(index: Int): Boolean    = value == null
    override def isNull(label: String): Boolean = value == null
  }

  /**
   * Derives a `DbCodec[A]` with [[DbCodecDeriver]], which names columns with
   * [[SqlNameMapper.SnakeCase]]. It prefers a `Schema[A]` in scope and
   * otherwise derives one with `Schema.derived`, so a generic type with a
   * `Schema` works and `A` needs no `Schema` for the `derives DbCodec` clause.
   *
   * {{{
   * case class OrderLine(orderId: Int, productSku: String, quantity: Int) derives DbCodec
   *
   * val columns = DbCodec[OrderLine].columns // Vector(order_id, product_sku, quantity)
   * }}}
   *
   * @see
   *   [[https://zioblocks.com/reference/sql/db-codec/ DbCodec]]
   */
  inline given derived[A]: DbCodec[A] = {
    val schema = scala.compiletime.summonFrom {
      case s: Schema[A] => s
      case _            => Schema.derived[A]
    }
    schema.deriving(DbCodecDeriver).derive
  }

  /**
   * Combines the codecs of a tuple's elements. Column `i` is named `_i`, or
   * `_i_<column>` for an element with several columns.
   *
   * Decoding a joined row as a tuple of row types goes by column label, so when
   * two of them have a column with the same name, such as `id`, every element
   * reads the first column with that name, a known bug in 0.0.56.
   *
   * {{{
   * val columns = DbCodec[(Int, String)].columns // Vector(_1, _2)
   * }}}
   */
  inline given tupleCodec[T <: Tuple]: DbCodec[T] =
    ${ DbCodecTupleMacro.tupleCodecImpl[T] }

  /**
   * Reads SQL `NULL` as `None` and writes `None` as `NULL`; otherwise defers to
   * `inner`. Throws `UnsupportedOperationException` when `inner` does not have
   * exactly one column.
   */
  given optionCodec[A](using inner: DbCodec[A]): DbCodec[Option[A]] = new DbCodec[Option[A]] {
    requireSingleColumnNullable("Option[A]", inner)

    val columns: IndexedSeq[String] = inner.columns

    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Option[A] =
      if (reader.isNull(columnLabels.head)) None
      else {
        try {
          val value = inner.readValue(reader, columnLabels)
          // Post-read fallback: readers without a null bitmap (default isNull)
          // preserve decode-then-wasNull behavior.
          if (reader.wasNull) None else Some(value)
        } catch {
          case _: SqlNullDecodeException if reader.wasNull => None
        }
      }

    override def readValue(reader: DbResultReader, startIndex: Int): Option[A] =
      if (reader.isNull(startIndex)) None
      else {
        try {
          val value = inner.readValue(reader, startIndex)
          if (reader.wasNull) None else Some(value)
        } catch {
          case _: SqlNullDecodeException if reader.wasNull => None
        }
      }

    def writeValue(writer: DbParamWriter, startIndex: Int, value: Option[A]): Unit =
      value match {
        case Some(v) => inner.writeValue(writer, startIndex, v)
        case None    => writer.setNull(startIndex, SqlNullType)
      }

    def toDbValues(value: Option[A]): IndexedSeq[DbValue] =
      value match {
        case Some(v) => inner.toDbValues(v)
        case None    => IndexedSeq(DbValue.DbNull)
      }

    override def representativeColumns: IndexedSeq[Option[DbValue]] = inner.representativeColumns
    override def columnNullability: IndexedSeq[Boolean]             = inner.columnNullability.map(_ => true)
  }

  /**
   * Reads SQL `NULL` as `Maybe.absent` and writes it as `NULL`, like
   * [[optionCodec]], with the same single-column rule.
   */
  given maybeCodec[A](using inner: DbCodec[A]): DbCodec[Maybe[A]] = new DbCodec[Maybe[A]] {
    requireSingleColumnNullable("Maybe[A]", inner)

    val columns: IndexedSeq[String] = inner.columns

    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Maybe[A] =
      if (reader.isNull(columnLabels.head)) Maybe.absent
      else {
        try {
          val value = inner.readValue(reader, columnLabels)
          if (reader.wasNull) Maybe.absent else Maybe.unsafeWrap(value)
        } catch {
          case _: SqlNullDecodeException if reader.wasNull => Maybe.absent
        }
      }

    override def readValue(reader: DbResultReader, startIndex: Int): Maybe[A] =
      if (reader.isNull(startIndex)) Maybe.absent
      else {
        try {
          val value = inner.readValue(reader, startIndex)
          if (reader.wasNull) Maybe.absent else Maybe.unsafeWrap(value)
        } catch {
          case _: SqlNullDecodeException if reader.wasNull => Maybe.absent
        }
      }

    def writeValue(writer: DbParamWriter, startIndex: Int, value: Maybe[A]): Unit = {
      val v = Maybe.unsafeGet(value)
      if (v == null) writer.setNull(startIndex, SqlNullType)
      else inner.writeValue(writer, startIndex, v.asInstanceOf[A])
    }

    def toDbValues(value: Maybe[A]): IndexedSeq[DbValue] = {
      val v = Maybe.unsafeGet(value)
      if (v == null) IndexedSeq(DbValue.DbNull)
      else inner.toDbValues(v.asInstanceOf[A])
    }

    override def representativeColumns: IndexedSeq[Option[DbValue]] = inner.representativeColumns
    override def columnNullability: IndexedSeq[Boolean]             = inner.columnNullability.map(_ => true)
  }

  /**
   * The codec for `Int`: one column named `value`. Reading SQL `NULL` throws.
   */
  given intCodec: DbCodec[Int] = new DbCodec[Int] {
    val columns: IndexedSeq[String]                                              = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Int =
      checkedNotWasNull(reader, reader.getInt(columnLabels.head), "Int")
    override def readValue(reader: DbResultReader, startIndex: Int): Int =
      checkedNotWasNull(reader, reader.getInt(startIndex), "Int")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Int): Unit = writer.setInt(startIndex, value)
    def toDbValues(value: Int): IndexedSeq[DbValue]                          = IndexedSeq(DbValue.DbInt(value))
  }

  /**
   * The codec for `Long`: one column named `value`. Reading SQL `NULL` throws.
   */
  given longCodec: DbCodec[Long] = new DbCodec[Long] {
    val columns: IndexedSeq[String]                                               = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Long =
      checkedNotWasNull(reader, reader.getLong(columnLabels.head), "Long")
    override def readValue(reader: DbResultReader, startIndex: Int): Long =
      checkedNotWasNull(reader, reader.getLong(startIndex), "Long")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Long): Unit = writer.setLong(startIndex, value)
    def toDbValues(value: Long): IndexedSeq[DbValue]                          = IndexedSeq(DbValue.DbLong(value))
  }

  /**
   * The codec for `String`: one column named `value`. Reading SQL `NULL`
   * throws.
   */
  given stringCodec: DbCodec[String] = new DbCodec[String] {
    val columns: IndexedSeq[String]                                                 = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): String =
      checkedNotNull(reader, reader.getString(columnLabels.head), "String")
    override def readValue(reader: DbResultReader, startIndex: Int): String =
      checkedNotNull(reader, reader.getString(startIndex), "String")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: String): Unit = writer.setString(startIndex, value)
    def toDbValues(value: String): IndexedSeq[DbValue]                          = IndexedSeq(DbValue.DbString(value))
  }

  /**
   * The codec for `Boolean`: one column named `value`. Reading SQL `NULL`
   * throws.
   */
  given booleanCodec: DbCodec[Boolean] = new DbCodec[Boolean] {
    val columns: IndexedSeq[String]                                                  = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Boolean =
      checkedNotWasNull(reader, reader.getBoolean(columnLabels.head), "Boolean")
    override def readValue(reader: DbResultReader, startIndex: Int): Boolean =
      checkedNotWasNull(reader, reader.getBoolean(startIndex), "Boolean")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Boolean): Unit = writer.setBoolean(startIndex, value)
    def toDbValues(value: Boolean): IndexedSeq[DbValue]                          = IndexedSeq(DbValue.DbBoolean(value))
  }

  /**
   * The codec for `Double`: one column named `value`. Reading SQL `NULL`
   * throws.
   */
  given doubleCodec: DbCodec[Double] = new DbCodec[Double] {
    val columns: IndexedSeq[String]                                                 = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Double =
      checkedNotWasNull(reader, reader.getDouble(columnLabels.head), "Double")
    override def readValue(reader: DbResultReader, startIndex: Int): Double =
      checkedNotWasNull(reader, reader.getDouble(startIndex), "Double")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Double): Unit = writer.setDouble(startIndex, value)
    def toDbValues(value: Double): IndexedSeq[DbValue]                          = IndexedSeq(DbValue.DbDouble(value))
  }

  /**
   * The codec for `Float`: one column named `value`. Reading SQL `NULL` throws.
   */
  given floatCodec: DbCodec[Float] = new DbCodec[Float] {
    val columns: IndexedSeq[String]                                                = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Float =
      checkedNotWasNull(reader, reader.getFloat(columnLabels.head), "Float")
    override def readValue(reader: DbResultReader, startIndex: Int): Float =
      checkedNotWasNull(reader, reader.getFloat(startIndex), "Float")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Float): Unit = writer.setFloat(startIndex, value)
    def toDbValues(value: Float): IndexedSeq[DbValue]                          = IndexedSeq(DbValue.DbFloat(value))
  }

  /**
   * The codec for `Short`: one column named `value`. Reading SQL `NULL` throws.
   */
  given shortCodec: DbCodec[Short] = new DbCodec[Short] {
    val columns: IndexedSeq[String]                                                = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Short =
      checkedNotWasNull(reader, reader.getShort(columnLabels.head), "Short")
    override def readValue(reader: DbResultReader, startIndex: Int): Short =
      checkedNotWasNull(reader, reader.getShort(startIndex), "Short")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Short): Unit = writer.setShort(startIndex, value)
    def toDbValues(value: Short): IndexedSeq[DbValue]                          = IndexedSeq(DbValue.DbShort(value))
  }

  /**
   * The codec for `Byte`: one column named `value`. Reading SQL `NULL` throws.
   */
  given byteCodec: DbCodec[Byte] = new DbCodec[Byte] {
    val columns: IndexedSeq[String]                                               = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Byte =
      checkedNotWasNull(reader, reader.getByte(columnLabels.head), "Byte")
    override def readValue(reader: DbResultReader, startIndex: Int): Byte =
      checkedNotWasNull(reader, reader.getByte(startIndex), "Byte")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Byte): Unit = writer.setByte(startIndex, value)
    def toDbValues(value: Byte): IndexedSeq[DbValue]                          = IndexedSeq(DbValue.DbByte(value))
  }

  /**
   * The codec for `BigDecimal`: one column named `value`. Reading SQL `NULL`
   * throws.
   */
  given bigDecimalCodec: DbCodec[BigDecimal] = new DbCodec[BigDecimal] {
    val columns: IndexedSeq[String]                                                     = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): BigDecimal =
      scala.BigDecimal(checkedNotNull(reader, reader.getBigDecimal(columnLabels.head), "BigDecimal"))
    override def readValue(reader: DbResultReader, startIndex: Int): BigDecimal =
      scala.BigDecimal(checkedNotNull(reader, reader.getBigDecimal(startIndex), "BigDecimal"))
    def writeValue(writer: DbParamWriter, startIndex: Int, value: BigDecimal): Unit =
      writer.setBigDecimal(startIndex, value.bigDecimal)
    def toDbValues(value: BigDecimal): IndexedSeq[DbValue] = IndexedSeq(DbValue.DbBigDecimal(value))
  }

  /**
   * The codec for `java.time.Instant`: one column named `value`. Reading SQL
   * `NULL` throws. The JDBC backend binds it as a UTC timestamp. On SQLite, a
   * `TEXT` column, which `Table#createTable` declares for an `Instant`, can't
   * be read back, a known bug in 0.0.56.
   */
  given instantCodec: DbCodec[java.time.Instant] = new DbCodec[java.time.Instant] {
    val columns: IndexedSeq[String]                                                            = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): java.time.Instant =
      checkedNotNull(reader, reader.getInstant(columnLabels.head), "Instant")
    override def readValue(reader: DbResultReader, startIndex: Int): java.time.Instant =
      checkedNotNull(reader, reader.getInstant(startIndex), "Instant")
    def writeValue(writer: DbParamWriter, startIndex: Int, value: java.time.Instant): Unit =
      writer.setInstant(startIndex, value)
    def toDbValues(value: java.time.Instant): IndexedSeq[DbValue] =
      IndexedSeq(DbValue.DbInstant(value))
  }

  /**
   * Builds a `DbCodec[B]` from a `DbCodec[A]` and an `As[A, B]`: reading
   * converts with `As#into`, writing with `As#from`, and a `Left` from either
   * throws `IllegalStateException`.
   *
   * Summoning `DbCodec[B]` resolves to `derived` whenever `derived` can derive
   * `B`, as it can for an opaque type, so this given is skipped and the `As`
   * checks don't run, a known bug in 0.0.56. Declaring the given yourself fixes
   * `query[B]`, but a `B` field of a derived row type still skips the `As`.
   * With the given declared:
   *
   * {{{
   * import scala.util.Try
   * import zio.blocks.schema.{As, SchemaError}
   *
   * object Codes {
   *   opaque type Coupon = String
   *   object Coupon {
   *     given As[String, Coupon] = new As[String, Coupon] {
   *       def into(s: String): Either[SchemaError, Coupon] =
   *         if (s.startsWith("C-")) Right(s) else Left(SchemaError("not a coupon: " + s))
   *       def from(c: Coupon): Either[SchemaError, String] = Right(c)
   *     }
   *   }
   * }
   * import Codes.Coupon
   *
   * given DbCodec[Coupon] = DbCodec.dbCodecFromAs[String, Coupon]
   *
   * val xa  = JdbcTransactor.fromUrl("jdbc:sqlite::memory:", SqlDialect.SQLite)
   * val bad = Try(xa.connect(sql"SELECT 'SPRING' AS value".query[Coupon]))
   * // Failure(java.lang.IllegalStateException: DbCodec decode via As failed:
   * //   zio.blocks.schema.SchemaError: not a coupon: SPRING)
   * }}}
   *
   * For a type without an `As`, use [[DbCodec#transform]].
   *
   * @see
   *   [[https://zioblocks.com/reference/sql/db-codec/ DbCodec]]
   */
  given dbCodecFromAs[A, B](using conv: As[A, B], base: DbCodec[A]): DbCodec[B] =
    base.transform(decoded =>
      decodeViaAs(conv, decoded) match {
        case Right(b) => b
        case Left(e)  => throw new IllegalStateException(s"DbCodec decode via As failed: $e")
      }
    )(value =>
      encodeViaAs(conv, value) match {
        case Right(a) => a
        case Left(e)  => throw new IllegalStateException(s"DbCodec encode via As failed: $e")
      }
    )
}

/**
 * Reads column values from the current row of a result set. A [[DbCodec]] reads
 * through it, and the JDBC backend supplies one for each result set.
 *
 * Every `index` is 1-based (the JDBC convention). The label overloads read a
 * column by name, so a codec can decode columns in any order. After a `get*`
 * call, `wasNull` tells whether that value was SQL `NULL`.
 *
 * @see
 *   [[https://zioblocks.com/reference/sql/db-result-reader/ DbResultReader]]
 */
trait DbResultReader {

  /** Reads the 1-based column `index` of the current row as an `Int`. */
  def getInt(index: Int): Int

  /** Reads the column labelled `label` in the current row as an `Int`. */
  def getInt(label: String): Int

  /** Reads the 1-based column `index` of the current row as a `Long`. */
  def getLong(index: Int): Long

  /** Reads the column labelled `label` in the current row as a `Long`. */
  def getLong(label: String): Long

  /** Reads the 1-based column `index` of the current row as a `Double`. */
  def getDouble(index: Int): Double

  /** Reads the column labelled `label` in the current row as a `Double`. */
  def getDouble(label: String): Double

  /** Reads the 1-based column `index` of the current row as a `Float`. */
  def getFloat(index: Int): Float

  /** Reads the column labelled `label` in the current row as a `Float`. */
  def getFloat(label: String): Float

  /** Reads the 1-based column `index` of the current row as a `Boolean`. */
  def getBoolean(index: Int): Boolean

  /** Reads the column labelled `label` in the current row as a `Boolean`. */
  def getBoolean(label: String): Boolean

  /** Reads the 1-based column `index` of the current row as a `String`. */
  def getString(index: Int): String

  /** Reads the column labelled `label` in the current row as a `String`. */
  def getString(label: String): String

  /**
   * Reads the 1-based column `index` of the current row as a
   * `java.math.BigDecimal`.
   */
  def getBigDecimal(index: Int): java.math.BigDecimal

  /**
   * Reads the column labelled `label` in the current row as a
   * `java.math.BigDecimal`.
   */
  def getBigDecimal(label: String): java.math.BigDecimal

  /** Reads the 1-based column `index` of the current row as a byte array. */
  def getBytes(index: Int): Array[Byte]

  /** Reads the column labelled `label` in the current row as a byte array. */
  def getBytes(label: String): Array[Byte]

  /** Reads the 1-based column `index` of the current row as a `Short`. */
  def getShort(index: Int): Short

  /** Reads the column labelled `label` in the current row as a `Short`. */
  def getShort(label: String): Short

  /** Reads the 1-based column `index` of the current row as a `Byte`. */
  def getByte(index: Int): Byte

  /** Reads the column labelled `label` in the current row as a `Byte`. */
  def getByte(label: String): Byte

  /** Reads the 1-based column `index` of the current row as a `LocalDate`. */
  def getLocalDate(index: Int): java.time.LocalDate

  /** Reads the column labelled `label` in the current row as a `LocalDate`. */
  def getLocalDate(label: String): java.time.LocalDate

  /**
   * Reads the 1-based column `index` of the current row as a `LocalDateTime`.
   */
  def getLocalDateTime(index: Int): java.time.LocalDateTime

  /**
   * Reads the column labelled `label` in the current row as a `LocalDateTime`.
   */
  def getLocalDateTime(label: String): java.time.LocalDateTime

  /** Reads the 1-based column `index` of the current row as a `LocalTime`. */
  def getLocalTime(index: Int): java.time.LocalTime

  /** Reads the column labelled `label` in the current row as a `LocalTime`. */
  def getLocalTime(label: String): java.time.LocalTime

  /** Reads the 1-based column `index` of the current row as an `Instant`. */
  def getInstant(index: Int): java.time.Instant

  /** Reads the column labelled `label` in the current row as an `Instant`. */
  def getInstant(label: String): java.time.Instant

  /** Reads the 1-based column `index` of the current row as a `Duration`. */
  def getDuration(index: Int): java.time.Duration

  /** Reads the column labelled `label` in the current row as a `Duration`. */
  def getDuration(label: String): java.time.Duration

  /** Reads the 1-based column `index` of the current row as a `UUID`. */
  def getUUID(index: Int): java.util.UUID

  /** Reads the column labelled `label` in the current row as a `UUID`. */
  def getUUID(label: String): java.util.UUID

  /**
   * Reads the array column at the given 1-based `index` as a flat
   * `Array[String]`.
   *
   * @return
   *   the column's elements; a SQL `NULL` array decodes to `null`
   * @throws UnsupportedOperationException
   *   by default — only backends with native array support override this
   */
  def getArray(index: Int): Array[String] =
    throw new UnsupportedOperationException("DbResultReader does not support getArray(index)")

  /**
   * Reads the array column named `label` as a flat `Array[String]`.
   *
   * @return
   *   the column's elements; a SQL `NULL` array decodes to `null`
   * @throws UnsupportedOperationException
   *   by default — only backends with native array support override this
   */
  def getArray(label: String): Array[String] =
    throw new UnsupportedOperationException("DbResultReader does not support getArray(label)")

  /**
   * Reads the array column at the given 1-based `index` as untyped JVM element
   * objects.
   *
   * This is the read path used by [[DbCodec.arrayOf]]. The default adapts
   * [[getArray]] (string elements) for backwards compatibility; backends with
   * native array support should override it to return the driver's element
   * objects (for example boxed `Integer` and `String` values from JDBC).
   *
   * @return
   *   the column's elements; a SQL `NULL` array decodes to `null`
   */
  def getArrayObjects(index: Int): Array[AnyRef] = {
    val values = getArray(index)
    if (values == null) null
    else {
      val out = new Array[AnyRef](values.length)
      var i   = 0
      while (i < values.length) {
        out(i) = values(i)
        i += 1
      }
      out
    }
  }

  /**
   * Label-based variant of [[getArrayObjects]].
   *
   * @return
   *   the column's elements; a SQL `NULL` array decodes to `null`
   */
  def getArrayObjects(label: String): Array[AnyRef] = {
    val values = getArray(label)
    if (values == null) null
    else {
      val out = new Array[AnyRef](values.length)
      var i   = 0
      while (i < values.length) {
        out(i) = values(i)
        i += 1
      }
      out
    }
  }

  /** Returns the label of the 1-based column `index`. */
  def columnLabel(index: Int): String

  /** Returns `true` if the result has a column labelled `label`. */
  def hasColumn(label: String): Boolean

  /** Returns `true` if the last value read was SQL `NULL`. */
  def wasNull: Boolean

  /**
   * Returns `true` if the column at the given 1-based `index` contains SQL NULL
   * in the current row, or `false` when the default implementation cannot tell
   * before the column is read.
   *
   * The JDBC backend answers from the per-row null record for a column already
   * read and probes the column with `getObject` and `wasNull` otherwise, so
   * Option/Maybe codecs can return empty before an inner codec sees `NULL`. A
   * wire-protocol backend reads NULL flags from the row header. The default
   * reports `false`; Option/Maybe codecs then fall back to the post-read
   * `wasNull` check.
   *
   * @param index
   *   the 1-based column position
   * @return
   *   `true` if the column is NULL; `false` when it is non-null or not known
   *   before decoding
   */
  def isNull(index: Int): Boolean = false

  /**
   * Label-based variant of [[isNull]].
   *
   * @param label
   *   the result-set column label
   * @return
   *   `true` if the named column is NULL; `false` when it is non-null or not
   *   known before decoding (see [[isNull(index:Int)]])
   */
  def isNull(label: String): Boolean = false
}

/**
 * Binds parameter values to a prepared statement. A [[DbCodec]] writes through
 * it, and the JDBC backend supplies one for each prepared statement.
 *
 * Every `index` is 1-based (the JDBC convention). `setNull` binds SQL `NULL`.
 *
 * @see
 *   [[https://zioblocks.com/reference/sql/db-param-writer/ DbParamWriter]]
 */
trait DbParamWriter {

  /** Binds an `Int` to the 1-based parameter `index`. */
  def setInt(index: Int, value: Int): Unit

  /** Binds a `Long` to the 1-based parameter `index`. */
  def setLong(index: Int, value: Long): Unit

  /** Binds a `Double` to the 1-based parameter `index`. */
  def setDouble(index: Int, value: Double): Unit

  /** Binds a `Float` to the 1-based parameter `index`. */
  def setFloat(index: Int, value: Float): Unit

  /** Binds a `Boolean` to the 1-based parameter `index`. */
  def setBoolean(index: Int, value: Boolean): Unit

  /** Binds a `String` to the 1-based parameter `index`. */
  def setString(index: Int, value: String): Unit

  /**
   * Binds a JSON document to the 1-based parameter `index` as the dialect's
   * native JSON type. Implementations with no native type fall back to
   * `setString`.
   */
  def setJsonb(index: Int, json: String): Unit = setString(index, json)

  /** Binds a `java.math.BigDecimal` to the 1-based parameter `index`. */
  def setBigDecimal(index: Int, value: java.math.BigDecimal): Unit

  /** Binds a byte array to the 1-based parameter `index`. */
  def setBytes(index: Int, value: Array[Byte]): Unit

  /** Binds a `Short` to the 1-based parameter `index`. */
  def setShort(index: Int, value: Short): Unit

  /** Binds a `Byte` to the 1-based parameter `index`. */
  def setByte(index: Int, value: Byte): Unit

  /** Binds a `LocalDate` to the 1-based parameter `index`. */
  def setLocalDate(index: Int, value: java.time.LocalDate): Unit

  /** Binds a `LocalDateTime` to the 1-based parameter `index`. */
  def setLocalDateTime(index: Int, value: java.time.LocalDateTime): Unit

  /** Binds a `LocalTime` to the 1-based parameter `index`. */
  def setLocalTime(index: Int, value: java.time.LocalTime): Unit

  /** Binds an `Instant` to the 1-based parameter `index`. */
  def setInstant(index: Int, value: java.time.Instant): Unit

  /** Binds a `Duration` to the 1-based parameter `index`. */
  def setDuration(index: Int, value: java.time.Duration): Unit

  /** Binds a `UUID` to the 1-based parameter `index`. */
  def setUUID(index: Int, value: java.util.UUID): Unit

  /**
   * Binds SQL `NULL` to the 1-based parameter `index`; `sqlType` is a
   * `java.sql.Types` code.
   */
  def setNull(index: Int, sqlType: Int): Unit

  /**
   * Binds `elements` as an SQL array whose elements have the type
   * `elementType`.
   */
  def setArray(index: Int, elementType: String, elements: IndexedSeq[Any]): Unit

  /**
   * Binds a driver-specific value produced by [[DbValue.Raw]].
   *
   * `sqlType` is the dialect-specific SQL type name carried by the `Raw` value
   * (for example `"vector"` or `"jsonb"`). JDBC implementations bind `value`
   * with `PreparedStatement.setObject(index, value, Types.OTHER)` so the value
   * stays parameterized; drivers that understand `Types.OTHER` infer the
   * concrete type from the object.
   *
   * The default throws [[UnsupportedOperationException]] so existing custom
   * writers keep compiling. Only the backends that can bind driver-specific
   * objects need to override it.
   */
  def setRaw(index: Int, sqlType: String, value: Any): Unit =
    throw new UnsupportedOperationException(
      s"DbParamWriter does not support raw driver-specific binding for SQL type '$sqlType'"
    )
}
