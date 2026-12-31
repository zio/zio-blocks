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

import zio.blocks.docs.Doc
import zio.blocks.maybe.Maybe
import zio.blocks.schema._
import zio.blocks.schema.binding._
import zio.blocks.schema.derive._
import zio.blocks.typeid.TypeId
import zio.blocks.typeid.AnnotationArg

/**
 * Derives a [[DbCodec]] from a `Schema`, naming each record column with
 * `columnNameMapper` unless the field has `@Modifier.rename`.
 * `DbCodec.derived`, `Table.derived` and `Repo.derived` use the companion
 * object, which maps names with [[SqlNameMapper.SnakeCase]].
 *
 * A primitive gets one column. A record gets one column per field and skips
 * `@Modifier.transient` fields, which read back as their default value. A field
 * whose type is a record is stored as one JSON column, unless the field has
 * `@Modifier.config("sql.inline", "true")` or the enclosing case class has
 * `@Modifier.config("sql.inline_fields", "true")`; then it spreads into
 * `<field>_<subfield>` columns. A sequence, a map, a dynamic value and a sealed
 * trait with fields are stored as JSON; an enum of case objects as the case
 * name. `Option` and `Maybe` accept a single-column inner type only, so a field
 * of type `Option[R]`, where `R` is a case class with several fields, throws
 * instead of being stored as JSON, a known bug in 0.0.56.
 *
 * To give a field a non-default column (a pgvector embedding, a real SQL array,
 * a driver-specific type), override it through the derivation builder:
 * `DbCodec.derivedWith[Row](_.instance(TypeId.of[Row], "field", codec))`, or
 * `instance(typeId, codec)` for every occurrence of a type. The term-name form
 * wins over the type-level form.
 *
 * {{{
 * import zio.blocks.schema.Schema
 *
 * case class Widget(widgetId: Int, widgetName: String)
 * object Widget { implicit val schema: Schema[Widget] = Schema.derived }
 *
 * val snake    = Widget.schema.deriving(DbCodecDeriver).derive.columns
 * // Vector(widget_id, widget_name)
 * val identity = Widget.schema
 *   .deriving(DbCodecDeriver.withColumnNameMapper(SqlNameMapper.Identity))
 *   .derive
 *   .columns
 * // Vector(widgetId, widgetName)
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/sql/db-codec-deriver/ DbCodecDeriver]]
 */
class DbCodecDeriver(
  columnNameMapper: SqlNameMapper = SqlNameMapper.SnakeCase
) extends Deriver[DbCodec] {

  private val SqlNullType = 0

  private def unexpectedNull(typeName: String): Nothing =
    throw new SqlNullDecodeException(typeName)

  private def checkedNotNull[A](reader: DbResultReader, value: A, typeName: String): A =
    if (value == null || reader.wasNull) unexpectedNull(typeName) else value

  private def toBoundReflect[F0[_, _], A0](
    reflect: Reflect[F0, A0]
  )(implicit hasBinding: HasBinding[F0]): Reflect.Bound[A0] = {
    val transformer = new ReflectTransformer.OnlyMetadata[F0, Binding] {
      def transformMetadata[K, B](f: F0[K, B]): Lazy[Binding[K, B]] = Lazy(hasBinding.binding(f))
    }
    reflect.transform[Binding](DynamicOptic.root, transformer).force
  }

  private def jsonbCodec[A0](schema: Schema[A0]): DbCodec[A0] =
    DbCodec.jsonb[A0](using schema.jsonCodec)

  /**
   * Returns the built-in one-column codec for a primitive type; `Unit` has no
   * columns. Throws `UnsupportedOperationException` for a primitive it does not
   * support.
   */
  override def derivePrimitive[A](
    primitiveType: PrimitiveType[A],
    typeId: TypeId[A],
    binding: Binding.Primitive[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  ): Lazy[DbCodec[A]] = Lazy {
    primitiveType match {
      case PrimitiveType.Unit             => unitCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Boolean       => booleanCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Byte          => byteCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Short         => shortCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Int           => intCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Long          => longCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Float         => floatCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Double        => doubleCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Char          => charCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.String        => stringCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.BigDecimal    => bigDecimalCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Duration      => durationCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.Instant       => instantCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.LocalDate     => localDateCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.LocalDateTime =>
        localDateTimeCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.LocalTime => localTimeCodec.asInstanceOf[DbCodec[A]]
      case _: PrimitiveType.UUID      => uuidCodec.asInstanceOf[DbCodec[A]]
      case other                      =>
        throw new UnsupportedOperationException(
          s"DbCodec does not support primitive type: ${other.getClass.getSimpleName}"
        )
    }
  }

  /**
   * Builds the codec of a record, one column per field, as the class
   * documentation describes.
   */
  override def deriveRecord[F[_, _], A](
    fields: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Record[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[DbCodec[A]] =
    Lazy {
      val recordBinding = binding
      val constructor   = recordBinding.constructor
      val deconstructor = recordBinding.deconstructor
      val len           = fields.length

      val fieldNames     = new Array[String](len)
      val fieldCodecs    = new Array[DbCodec[Any]](len)
      val fieldTransient = new Array[Boolean](len)

      val reflects = new Array[Reflect[F, ?]](len)
      var idx      = 0
      while (idx < len) {
        reflects(idx) = fields(idx).value
        idx += 1
      }
      val registers: IndexedSeq[Register[Any]] =
        scala.collection.immutable.ArraySeq.unsafeWrapArray(
          Reflect.Record.registers(reflects.asInstanceOf[Array[Reflect[F, ?]]])
        )

      val inlineAllRecordFields = modifiers.exists {
        case m: Modifier.config => m.key == "sql.inline_fields" && m.value == "true"
        case _                  => false
      }

      idx = 0
      while (idx < len) {
        val field       = fields(idx)
        val isTransient = field.modifiers.exists(_.isInstanceOf[Modifier.transient])
        fieldTransient(idx) = isTransient

        if (!isTransient) {
          val renamed = field.modifiers.collectFirst { case m: Modifier.rename => m.name }
          fieldNames(idx) = renamed.getOrElse(columnNameMapper(field.name))

          val isFieldInline = field.modifiers.exists {
            case m: Modifier.config => m.key == "sql.inline" && m.value == "true"
            case _                  => false
          }
          val isRecordField = field.value.isRecord
          val shouldInline  = isRecordField && (isFieldInline || inlineAllRecordFields)

          if (isRecordField && !shouldInline && !D.isOverridden(field.value.metadata)) {
            val boundReflect = toBoundReflect(field.value)
            fieldCodecs(idx) = jsonbCodec(new Schema(boundReflect)).asInstanceOf[DbCodec[Any]]
          } else {
            fieldCodecs(idx) = D.instance(field.value.metadata).force.asInstanceOf[DbCodec[Any]]
          }
        }
        idx += 1
      }

      val activeFieldIndices: Array[Int] = (0 until len).filter(i => !fieldTransient(i)).toArray
      val allColumns: IndexedSeq[String] = {
        val builder = IndexedSeq.newBuilder[String]
        var fi      = 0
        while (fi < activeFieldIndices.length) {
          val i         = activeFieldIndices(fi)
          val codec     = fieldCodecs(i)
          val fieldName = fieldNames(i)
          if (codec.columnCount == 1) {
            builder += fieldName
          } else {
            val cols = codec.columns
            var ci   = 0
            while (ci < cols.length) {
              builder += fieldName + "_" + cols(ci)
              ci += 1
            }
          }
          fi += 1
        }
        builder.result()
      }

      // Starting column offset of each active field within `allColumns`, computed
      // once at construction: field column counts are static, so label slicing
      // below needs no per-row offset arithmetic.
      val fieldLabelOffsets: Array[Int] = {
        val offsets = new Array[Int](activeFieldIndices.length)
        var acc     = 0
        var fi      = 0
        while (fi < activeFieldIndices.length) {
          offsets(fi) = acc
          acc += fieldCodecs(activeFieldIndices(fi)).columnCount
          fi += 1
        }
        offsets
      }

      new DbCodec[A] {
        val columns: IndexedSeq[String] = allColumns

        override val representativeColumns: IndexedSeq[Option[DbValue]] = {
          val b  = IndexedSeq.newBuilder[Option[DbValue]]
          var fi = 0
          while (fi < activeFieldIndices.length) {
            b ++= fieldCodecs(activeFieldIndices(fi)).representativeColumns
            fi += 1
          }
          b.result()
        }

        override val columnNullability: IndexedSeq[Boolean] = {
          val b  = IndexedSeq.newBuilder[Boolean]
          var fi = 0
          while (fi < activeFieldIndices.length) {
            b ++= fieldCodecs(activeFieldIndices(fi)).columnNullability
            fi += 1
          }
          b.result()
        }

        // Per-schema pool: each derived record codec gets its own ThreadLocal so
        // nested (inlined) record decodes reuse distinct registers. If a decode
        // ever re-enters this codec (recursive schema), the pooled instance is in
        // use and a fresh one is allocated instead.
        private val regsPool: ThreadLocal[Registers] = new ThreadLocal[Registers] {
          override def initialValue(): Registers = Registers(constructor.usedRegisters)
        }

        override def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A = {
          // When the supplied labels sit at result positions 1..columnCount in
          // order, decode positionally via the index-based overload — no per-row
          // label slicing. Falls back to label-based field decoding when the
          // caller supplied reordered or renamed labels, which is the only path
          // that still slices.
          var aligned = columnLabels.length == columnCount
          var i       = 0
          while (aligned && i < columnCount) {
            aligned = reader.hasColumn(columnLabels(i)) && reader.columnLabel(i + 1) == columnLabels(i)
            i += 1
          }
          if (aligned) readValue(reader, 1) else readByLabels(reader, columnLabels)
        }

        private def readByLabels(reader: DbResultReader, columnLabels: IndexedSeq[String]): A = {
          val regs = borrowRegs()
          // Fresh slices per call, partitioned by the precomputed
          // `fieldLabelOffsets`: field fi owns
          // `columnLabels.slice(offset(fi), offset(fi) + columnCount(fi))`.
          // Never cached: slicing is cheap and a cache would pin a whole labels
          // array per thread.
          val slices = new Array[IndexedSeq[String]](activeFieldIndices.length)
          var si     = 0
          while (si < activeFieldIndices.length) {
            val count  = fieldCodecs(activeFieldIndices(si)).columnCount
            val offset = fieldLabelOffsets(si)
            slices(si) = columnLabels.slice(offset, offset + count)
            si += 1
          }
          try {
            var fi = 0
            while (fi < activeFieldIndices.length) {
              val i          = activeFieldIndices(fi)
              val codec      = fieldCodecs(i)
              val fieldValue = codec.readValue(reader, slices(fi))
              registers(i).set(regs, 0, fieldValue)
              fi += 1
            }
            var ti = 0
            while (ti < len) {
              if (fieldTransient(ti)) {
                fields(ti).value.getDefaultValue(using F) match {
                  case Some(dv) => registers(ti).set(regs, 0, dv)
                  case None     =>
                }
              }
              ti += 1
            }
            constructor.construct(regs, 0)
          } finally regs.endUse()
        }

        override def readValue(reader: DbResultReader, startIndex: Int): A = {
          val regs = borrowRegs()
          try {
            var colIdx = startIndex
            var fi     = 0
            while (fi < activeFieldIndices.length) {
              val i          = activeFieldIndices(fi)
              val codec      = fieldCodecs(i)
              val fieldValue = codec.readValue(reader, colIdx)
              registers(i).set(regs, 0, fieldValue)
              colIdx += codec.columnCount
              fi += 1
            }
            var ti = 0
            while (ti < len) {
              if (fieldTransient(ti)) {
                fields(ti).value.getDefaultValue(using F) match {
                  case Some(dv) => registers(ti).set(regs, 0, dv)
                  case None     =>
                }
              }
              ti += 1
            }
            constructor.construct(regs, 0)
          } finally regs.endUse()
        }

        @inline
        private def borrowRegs(): Registers = {
          val pooled = regsPool.get()
          if (pooled.isInUse) Registers(constructor.usedRegisters)
          else {
            pooled.startUse()
            pooled
          }
        }

        def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit = {
          val regs = Registers(deconstructor.usedRegisters)
          deconstructor.deconstruct(regs, 0, value)
          var colIdx = startIndex
          var fi     = 0
          while (fi < activeFieldIndices.length) {
            val i     = activeFieldIndices(fi)
            val codec = fieldCodecs(i)
            codec.writeValue(writer, colIdx, registers(i).get(regs, 0))
            colIdx += codec.columnCount
            fi += 1
          }
        }

        def toDbValues(value: A): IndexedSeq[DbValue] = {
          val regs = Registers(deconstructor.usedRegisters)
          deconstructor.deconstruct(regs, 0, value)
          val builder = IndexedSeq.newBuilder[DbValue]
          var fi      = 0
          while (fi < activeFieldIndices.length) {
            val i     = activeFieldIndices(fi)
            val codec = fieldCodecs(i)
            builder ++= codec.toDbValues(registers(i).get(regs, 0))
            fi += 1
          }
          builder.result()
        }
      }
    }

  /**
   * Reuses the codec of the wrapped type, wrapping each value read and
   * unwrapping each value written.
   */
  override def deriveWrapper[F[_, _], A, B](
    wrapped: Reflect[F, B],
    typeId: TypeId[A],
    binding: Binding.Wrapper[A, B],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[DbCodec[A]] =
    D.instance(wrapped.metadata).map { wrappedCodec =>
      val wc = wrappedCodec.asInstanceOf[DbCodec[B]]
      new DbCodec[A] {
        val columns: IndexedSeq[String] = wc.columns

        override def representativeColumns: IndexedSeq[Option[DbValue]] = wc.representativeColumns
        override def columnNullability: IndexedSeq[Boolean]             = wc.columnNullability

        def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A =
          binding.wrap(wc.readValue(reader, columnLabels))

        override def readValue(reader: DbResultReader, startIndex: Int): A =
          binding.wrap(wc.readValue(reader, startIndex))

        def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit =
          wc.writeValue(writer, startIndex, binding.unwrap(value))

        def toDbValues(value: A): IndexedSeq[DbValue] =
          wc.toDbValues(binding.unwrap(value))
      }
    }

  /**
   * Builds the codec of a variant: `Option` and `Maybe` read `NULL` as empty,
   * an enum of case objects is stored as its case name, and any other variant
   * is stored as JSON.
   */
  override def deriveVariant[F[_, _], A](
    cases: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Variant[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[DbCodec[A]] = Lazy {
    if (isOptionalType(typeId, cases)) {
      val someCase   = cases(1)
      val someRecord = someCase.value.asRecord.get
      val innerField = someRecord.fields(0)
      val innerCodec = D.instance(innerField.value.metadata).force.asInstanceOf[DbCodec[Any]]

      if (innerCodec.columnCount > 1) {
        throw new UnsupportedOperationException(
          s"Option[A] where A has ${innerCodec.columnCount} columns is not supported. " +
            "Option is only supported for single-column types."
        )
      }

      new DbCodec[A] {
        val columns: IndexedSeq[String] = innerCodec.columns

        override def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A =
          if (reader.isNull(columnLabels.head)) optionalEmpty(typeId).asInstanceOf[A]
          else {
            try {
              val innerValue  = innerCodec.readValue(reader, columnLabels)
              val result: Any = optionalValue(typeId, innerValue, reader.wasNull)
              result.asInstanceOf[A]
            } catch {
              case _: SqlNullDecodeException if reader.wasNull => optionalEmpty(typeId).asInstanceOf[A]
            }
          }

        // Note: wasNull reflects the last column read by the inner codec.
        // For single-column types (the common case), this is correct.
        // For multi-column inner types, wasNull only reflects the last column,
        // so a NULL in an earlier column may not be detected.
        override def readValue(reader: DbResultReader, startIndex: Int): A =
          if (reader.isNull(startIndex)) optionalEmpty(typeId).asInstanceOf[A]
          else {
            try {
              val innerValue  = innerCodec.readValue(reader, startIndex)
              val result: Any = optionalValue(typeId, innerValue, reader.wasNull)
              result.asInstanceOf[A]
            } catch {
              case _: SqlNullDecodeException if reader.wasNull => optionalEmpty(typeId).asInstanceOf[A]
            }
          }

        def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit =
          optionalPayload(typeId, value) match {
            case Some(v) => innerCodec.writeValue(writer, startIndex, v)
            case None    =>
              var i = 0
              while (i < innerCodec.columnCount) {
                writer.setNull(startIndex + i, SqlNullType)
                i += 1
              }
          }

        def toDbValues(value: A): IndexedSeq[DbValue] =
          optionalPayload(typeId, value) match {
            case Some(v) => innerCodec.toDbValues(v)
            case None    =>
              val builder = IndexedSeq.newBuilder[DbValue]
              var i       = 0
              while (i < innerCodec.columnCount) {
                builder += DbValue.DbNull
                i += 1
              }
              builder.result()
          }
      }
    } else if (isSimpleEnum(cases)) {
      val discr                    = binding.discriminator
      val constructorByName        = buildConstructorMap(cases)
      val caseNames: Array[String] = collectCaseNames(cases)
      val caseNamesJoined          = caseNames.mkString(", ")

      new DbCodec[A] {
        val columns: IndexedSeq[String] = IndexedSeq("value")

        override def representativeColumns: IndexedSeq[Option[DbValue]] =
          IndexedSeq(Some(DbValue.DbString("")))

        override def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): A = {
          val name = checkedNotNull(reader, reader.getString(columnLabels.head), typeId.name)
          constructorByName.get(name) match {
            case Some(ctor) => ctor.construct(null, 0).asInstanceOf[A]
            case None       =>
              throw new IllegalArgumentException(
                s"Unknown enum variant '${name}'. Expected one of: ${caseNamesJoined}"
              )
          }
        }

        override def readValue(reader: DbResultReader, startIndex: Int): A = {
          val name = checkedNotNull(reader, reader.getString(startIndex), typeId.name)
          constructorByName.get(name) match {
            case Some(ctor) => ctor.construct(null, 0).asInstanceOf[A]
            case None       =>
              throw new IllegalArgumentException(
                s"Unknown enum variant '${name}'. Expected one of: ${caseNamesJoined}"
              )
          }
        }

        def writeValue(writer: DbParamWriter, startIndex: Int, value: A): Unit =
          writer.setString(startIndex, enumName(discr, cases, value))

        def toDbValues(value: A): IndexedSeq[DbValue] =
          IndexedSeq(DbValue.DbString(enumName(discr, cases, value)))
      }
    } else {
      val boundCases = cases.map { term =>
        Term(term.name, toBoundReflect(term.value), term.doc, term.modifiers)
      }.asInstanceOf[IndexedSeq[Term[Binding, A, ? <: A]]]
      val boundReflect = Reflect.Variant[Binding, A](boundCases, typeId, binding, doc, modifiers)
      jsonbCodec(new Schema[A](boundReflect))
    }
  }

  /** Stores a sequence as one JSON column. */
  override def deriveSequence[F[_, _], C[_], A](
    element: Reflect[F, A],
    typeId: TypeId[C[A]],
    binding: Binding.Seq[C, A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[C[A]],
    examples: Seq[C[A]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[DbCodec[C[A]]] =
    Lazy {
      val boundElement = toBoundReflect(element)
      val boundReflect = Reflect.Sequence[Binding, A, C](boundElement, typeId, binding, doc, modifiers)
      jsonbCodec(new Schema[C[A]](boundReflect))
    }

  /** Stores a map as one JSON column. */
  override def deriveMap[F[_, _], M[_, _], K, V](
    key: Reflect[F, K],
    value: Reflect[F, V],
    typeId: TypeId[M[K, V]],
    binding: Binding.Map[M, K, V],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[M[K, V]],
    examples: Seq[M[K, V]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[DbCodec[M[K, V]]] =
    Lazy {
      val boundKey     = toBoundReflect(key)
      val boundValue   = toBoundReflect(value)
      val boundReflect = Reflect.Map[Binding, K, V, M](boundKey, boundValue, typeId, binding, doc, modifiers)
      jsonbCodec(new Schema[M[K, V]](boundReflect))
    }

  /** Stores a `DynamicValue` as one JSON column. */
  override def deriveDynamic[F[_, _]](
    binding: Binding.Dynamic,
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[DynamicValue],
    examples: Seq[DynamicValue]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[DbCodec[DynamicValue]] =
    Lazy {
      val boundReflect = Reflect.Dynamic[Binding](binding, doc = doc, modifiers = modifiers)
      jsonbCodec(new Schema[DynamicValue](boundReflect))
    }

  private def isOptionalType[F[_, _], A](
    typeId: TypeId[A],
    cases: IndexedSeq[Term[F, A, ?]]
  ): Boolean =
    (typeId.owner == zio.blocks.typeid.Owner.fromPackagePath("scala") &&
      typeId.name == "Option" &&
      cases.length == 2 &&
      cases(1).name == "Some") ||
      (typeId.isMaybe && cases.length == 2 && cases(1).name == "Present")

  private def optionalValue[A](typeId: TypeId[A], innerValue: Any, wasNull: Boolean): Any =
    if (wasNull) optionalEmpty(typeId)
    else if (typeId.isMaybe) innerValue
    else Some(innerValue)

  private def optionalEmpty[A](typeId: TypeId[A]): Any =
    if (typeId.isMaybe) Maybe.absent
    else None

  private def optionalPayload[A](typeId: TypeId[A], value: A): Option[Any] =
    if (typeId.isMaybe) {
      val maybe = value.asInstanceOf[Maybe[Any]]
      if (maybe.isAbsent) None else Some(maybe.asInstanceOf[Any])
    } else {
      value.asInstanceOf[Option[Any]]
    }

  private def isSimpleEnum[F[_, _], A](cases: IndexedSeq[Term[F, A, ?]]): Boolean =
    cases.forall { case_ =>
      val caseReflect = case_.value
      caseReflect.asRecord.exists(_.fields.isEmpty) ||
      (caseReflect.isVariant && caseReflect.asVariant.exists(v => isSimpleEnum(v.cases)))
    }

  private def buildConstructorMap[F[_, _], A](
    cases: IndexedSeq[Term[F, A, ?]]
  )(implicit F: HasBinding[F]): Map[String, Constructor[?]] = {
    val builder = Map.newBuilder[String, Constructor[?]]
    collectConstructors(cases, builder)
    builder.result()
  }

  private def renamedCaseName[F[_, _], A](term: Term[F, A, ?]): Option[String] =
    term.modifiers.collectFirst { case m: Modifier.rename => m.name }
      .orElse(term.value.asRecord.flatMap(_.modifiers.collectFirst { case m: Modifier.rename => m.name }))
      .orElse(
        term.value.typeId.annotations.collectFirst {
          case annotation
              if annotation.fullName == "zio.blocks.schema.Modifier.rename" ||
                annotation.fullName == "zio.blocks.schema.Modifier$rename" =>
            annotation.args.collectFirst { case AnnotationArg.Const(name: String) => name }
        }.flatten
      )

  private def collectConstructors[F[_, _], A](
    cases: IndexedSeq[Term[F, A, ?]],
    builder: scala.collection.mutable.Builder[(String, Constructor[?]), Map[String, Constructor[?]]]
  )(implicit F: HasBinding[F]): Unit = {
    var idx = 0
    while (idx < cases.length) {
      val case_       = cases(idx)
      val caseReflect = case_.value
      if (caseReflect.isVariant) {
        val nestedVariant = caseReflect.asVariant.get
        collectConstructors(
          nestedVariant.cases.asInstanceOf[IndexedSeq[Term[F, A, ?]]],
          builder
        )
      } else {
        val recordBinding = F.binding(caseReflect.asRecord.get.recordBinding)
        val constructor   = recordBinding.asInstanceOf[Binding.Record[Any]].constructor
        val renamed       = renamedCaseName(case_)
        val caseName      = renamed.getOrElse(case_.name)
        builder += (caseName -> constructor)
      }
      idx += 1
    }
  }

  private def collectCaseNames[F[_, _], A](cases: IndexedSeq[Term[F, A, ?]]): Array[String] = {
    val builder                                 = Array.newBuilder[String]
    def go(cs: IndexedSeq[Term[F, A, ?]]): Unit = {
      var idx = 0
      while (idx < cs.length) {
        val case_       = cs(idx)
        val caseReflect = case_.value
        if (caseReflect.isVariant) {
          go(caseReflect.asVariant.get.cases.asInstanceOf[IndexedSeq[Term[F, A, ?]]])
        } else {
          val renamed  = renamedCaseName(case_)
          val caseName = renamed.getOrElse(case_.name)
          builder += caseName
        }
        idx += 1
      }
    }
    go(cases)
    builder.result()
  }

  private def enumName[F[_, _], A](
    discr: Discriminator[A],
    cases: IndexedSeq[Term[F, A, ?]],
    value: A
  )(implicit F: HasBinding[F]): String = {
    val idx   = discr.discriminate(value)
    val case_ = cases(idx)
    if (case_.value.isVariant) {
      val nestedVariant = case_.value.asVariant.get.asInstanceOf[Reflect.Variant[F, A]]
      val nestedDiscr   = F.binding(nestedVariant.variantBinding).asInstanceOf[Binding.Variant[A]].discriminator
      enumName(nestedDiscr, nestedVariant.cases.asInstanceOf[IndexedSeq[Term[F, A, ?]]], value)
    } else {
      val renamed  = renamedCaseName(case_)
      val caseName = renamed.getOrElse(case_.name)
      caseName
    }
  }

  private val unitCodec: DbCodec[Unit] = new DbCodec[Unit] {
    val columns: IndexedSeq[String]                                               = IndexedSeq.empty
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Unit = ()
    override def readValue(reader: DbResultReader, startIndex: Int): Unit         = ()
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Unit): Unit     = ()
    def toDbValues(value: Unit): IndexedSeq[DbValue]                              = IndexedSeq.empty
    override def columnCount: Int                                                 = 0
  }

  // Primitive codecs shared with the `DbCodec` companion (single source of
  // behavior: the companion givens carry the positional `readValue` overrides,
  // so derivation inherits them). Codecs with no companion equivalent
  // (char, duration, temporals, uuid, unit) keep their local definitions below.
  private val booleanCodec: DbCodec[Boolean]           = DbCodec.booleanCodec
  private val byteCodec: DbCodec[Byte]                 = DbCodec.byteCodec
  private val shortCodec: DbCodec[Short]               = DbCodec.shortCodec
  private val intCodec: DbCodec[Int]                   = DbCodec.intCodec
  private val longCodec: DbCodec[Long]                 = DbCodec.longCodec
  private val floatCodec: DbCodec[Float]               = DbCodec.floatCodec
  private val doubleCodec: DbCodec[Double]             = DbCodec.doubleCodec
  private val stringCodec: DbCodec[String]             = DbCodec.stringCodec
  private val bigDecimalCodec: DbCodec[BigDecimal]     = DbCodec.bigDecimalCodec
  private val instantCodec: DbCodec[java.time.Instant] = DbCodec.instantCodec

  private val charCodec: DbCodec[Char] = new DbCodec[Char] {
    val columns: IndexedSeq[String]                                               = IndexedSeq("value")
    def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): Char =
      decodeChar(checkedNotNull(reader, reader.getString(columnLabels.head), "Char"))
    override def readValue(reader: DbResultReader, startIndex: Int): Char =
      decodeChar(checkedNotNull(reader, reader.getString(startIndex), "Char"))
    def writeValue(writer: DbParamWriter, startIndex: Int, value: Char): Unit =
      writer.setString(startIndex, value.toString)
    def toDbValues(value: Char): IndexedSeq[DbValue] =
      IndexedSeq(DbValue.DbChar(value))
  }

  /**
   * Returns the first character of a `CHAR(1)` value. SQL `NULL` and the empty
   * string throw `IllegalStateException`.
   */
  private def decodeChar(s: String): Char =
    if (s == null) unexpectedNull("Char")
    else if (s.isEmpty)
      throw new IllegalStateException(
        "Encountered empty string while decoding non-optional Char. Use Option[Char] or Maybe[Char] for nullable columns."
      )
    else s.charAt(0)

  private val durationCodec: DbCodec[java.time.Duration] =
    new DbCodec[java.time.Duration] {
      val columns: IndexedSeq[String]                                                             = IndexedSeq("value")
      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): java.time.Duration =
        checkedNotNull(reader, reader.getDuration(columnLabels.head), "Duration")
      override def readValue(reader: DbResultReader, startIndex: Int): java.time.Duration =
        checkedNotNull(reader, reader.getDuration(startIndex), "Duration")
      def writeValue(writer: DbParamWriter, startIndex: Int, value: java.time.Duration): Unit =
        writer.setDuration(startIndex, value)
      def toDbValues(value: java.time.Duration): IndexedSeq[DbValue] =
        IndexedSeq(DbValue.DbDuration(value))
    }

  private val localDateCodec: DbCodec[java.time.LocalDate] =
    new DbCodec[java.time.LocalDate] {
      val columns: IndexedSeq[String]                                                              = IndexedSeq("value")
      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): java.time.LocalDate =
        checkedNotNull(reader, reader.getLocalDate(columnLabels.head), "LocalDate")
      override def readValue(reader: DbResultReader, startIndex: Int): java.time.LocalDate =
        checkedNotNull(reader, reader.getLocalDate(startIndex), "LocalDate")
      def writeValue(writer: DbParamWriter, startIndex: Int, value: java.time.LocalDate): Unit =
        writer.setLocalDate(startIndex, value)
      def toDbValues(value: java.time.LocalDate): IndexedSeq[DbValue] =
        IndexedSeq(DbValue.DbLocalDate(value))
    }

  private val localDateTimeCodec: DbCodec[java.time.LocalDateTime] =
    new DbCodec[java.time.LocalDateTime] {
      val columns: IndexedSeq[String]                                                                  = IndexedSeq("value")
      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): java.time.LocalDateTime =
        checkedNotNull(reader, reader.getLocalDateTime(columnLabels.head), "LocalDateTime")
      override def readValue(reader: DbResultReader, startIndex: Int): java.time.LocalDateTime =
        checkedNotNull(reader, reader.getLocalDateTime(startIndex), "LocalDateTime")
      def writeValue(writer: DbParamWriter, startIndex: Int, value: java.time.LocalDateTime): Unit =
        writer.setLocalDateTime(startIndex, value)
      def toDbValues(value: java.time.LocalDateTime): IndexedSeq[DbValue] =
        IndexedSeq(DbValue.DbLocalDateTime(value))
    }

  private val localTimeCodec: DbCodec[java.time.LocalTime] =
    new DbCodec[java.time.LocalTime] {
      val columns: IndexedSeq[String]                                                              = IndexedSeq("value")
      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): java.time.LocalTime =
        checkedNotNull(reader, reader.getLocalTime(columnLabels.head), "LocalTime")
      override def readValue(reader: DbResultReader, startIndex: Int): java.time.LocalTime =
        checkedNotNull(reader, reader.getLocalTime(startIndex), "LocalTime")
      def writeValue(writer: DbParamWriter, startIndex: Int, value: java.time.LocalTime): Unit =
        writer.setLocalTime(startIndex, value)
      def toDbValues(value: java.time.LocalTime): IndexedSeq[DbValue] =
        IndexedSeq(DbValue.DbLocalTime(value))
    }

  private val uuidCodec: DbCodec[java.util.UUID] =
    new DbCodec[java.util.UUID] {
      val columns: IndexedSeq[String]                                                         = IndexedSeq("value")
      def readValue(reader: DbResultReader, columnLabels: IndexedSeq[String]): java.util.UUID =
        checkedNotNull(reader, reader.getUUID(columnLabels.head), "UUID")
      override def readValue(reader: DbResultReader, startIndex: Int): java.util.UUID =
        checkedNotNull(reader, reader.getUUID(startIndex), "UUID")
      def writeValue(writer: DbParamWriter, startIndex: Int, value: java.util.UUID): Unit =
        writer.setUUID(startIndex, value)
      def toDbValues(value: java.util.UUID): IndexedSeq[DbValue] =
        IndexedSeq(DbValue.DbUUID(value))
    }
}

/** The deriver that maps column names with [[SqlNameMapper.SnakeCase]]. */
object DbCodecDeriver extends DbCodecDeriver(SqlNameMapper.SnakeCase) {

  /** Returns a deriver that maps column names with `mapper`. */
  def withColumnNameMapper(mapper: SqlNameMapper): DbCodecDeriver =
    new DbCodecDeriver(mapper)
}
