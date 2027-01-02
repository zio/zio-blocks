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

package zio.blocks.schema.thrift

import org.apache.thrift.TBaseHelper
import org.apache.thrift.protocol._
import scala.annotation.switch
import scala.reflect.ClassTag
import zio.blocks.chunk.ChunkBuilder
import zio.blocks.docs.Doc
import zio.blocks.schema._
import zio.blocks.schema.binding.{Binding, HasBinding, RegisterOffset, Registers}
import zio.blocks.schema.derive.{BindingInstance, Deriver, InstanceOverride}
import zio.blocks.typeid.TypeId
import scala.util.control.NonFatal

/**
 * The deriver that builds a [[ThriftCodec]] from a schema; [[ThriftFormat]]
 * uses it, so `Schema#derive(ThriftFormat)` goes through it. Primitives use the
 * codecs in the `ThriftCodec` companion. A record becomes a Thrift struct whose
 * fields have the ids 1, 2, 3 and so on, in declaration order, followed by a
 * STOP byte; decoding reads the fields in any order and skips unknown ids. A
 * variant, such as a sealed trait, `Option` or `Either`, becomes a struct with
 * one field, whose id is the case's index plus one (`None` is 1, `Some` is 2).
 * A sequence becomes a Thrift `list` and a map a Thrift `map`. A wrapper uses
 * the encoding and Thrift type of the type it wraps, and a `Unit` is an empty
 * Thrift struct, so other Thrift readers can skip both. A `DynamicValue` is a
 * tagged struct whose fields carry the Thrift type of their value; it decodes
 * back with its kind and primitive type intact. A field whose wire type does
 * not match its schema type is skipped, so a missing field uses its default
 * value (or `None` for an `Option`) and a missing required field fails. A
 * non-empty list or map whose element, key or value type on the wire does not
 * match the schema fails, and an empty one may declare any type. In fields,
 * variant cases, elements, keys and values, a `set` is read as a `list` and the
 * `struct` label that versions up to 0.0.58 wrote for wrappers is accepted.
 */
object ThriftCodecDeriver extends Deriver[ThriftCodec] {
  // Existential type aliases for internal use

  /** A placeholder element type for the deriver's internal casts. */
  type Elem

  /** A placeholder map key type for the deriver's internal casts. */
  type Key

  /** A placeholder map value type for the deriver's internal casts. */
  type Value

  /** A placeholder wrapped type for the deriver's internal casts. */
  type Wrapped

  /** A placeholder collection type for the deriver's internal casts. */
  type Col[_]

  /** A placeholder map type for the deriver's internal casts. */
  type Map[_, _]

  /** A placeholder type class for the deriver's internal casts. */
  type TC[_]

  // Deriver implementation
  override def derivePrimitive[A](
    primitiveType: PrimitiveType[A],
    typeId: TypeId[A],
    binding: Binding.Primitive[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  ): Lazy[ThriftCodec[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      Lazy(primitiveType match {
        case _: PrimitiveType.Unit.type      => ThriftCodec.unitCodec
        case _: PrimitiveType.Boolean        => ThriftCodec.booleanCodec
        case _: PrimitiveType.Byte           => ThriftCodec.byteCodec
        case _: PrimitiveType.Short          => ThriftCodec.shortCodec
        case _: PrimitiveType.Int            => ThriftCodec.intCodec
        case _: PrimitiveType.Long           => ThriftCodec.longCodec
        case _: PrimitiveType.Float          => ThriftCodec.floatCodec
        case _: PrimitiveType.Double         => ThriftCodec.doubleCodec
        case _: PrimitiveType.Char           => ThriftCodec.charCodec
        case _: PrimitiveType.String         => ThriftCodec.stringCodec
        case _: PrimitiveType.BigInt         => ThriftCodec.bigIntCodec
        case _: PrimitiveType.BigDecimal     => ThriftCodec.bigDecimalCodec
        case _: PrimitiveType.DayOfWeek      => ThriftCodec.dayOfWeekCodec
        case _: PrimitiveType.Month          => ThriftCodec.monthCodec
        case _: PrimitiveType.Year           => ThriftCodec.yearCodec
        case _: PrimitiveType.MonthDay       => ThriftCodec.monthDayCodec
        case _: PrimitiveType.YearMonth      => ThriftCodec.yearMonthCodec
        case _: PrimitiveType.Period         => ThriftCodec.periodCodec
        case _: PrimitiveType.Duration       => ThriftCodec.durationCodec
        case _: PrimitiveType.Instant        => ThriftCodec.instantCodec
        case _: PrimitiveType.LocalDate      => ThriftCodec.localDateCodec
        case _: PrimitiveType.LocalTime      => ThriftCodec.localTimeCodec
        case _: PrimitiveType.LocalDateTime  => ThriftCodec.localDateTimeCodec
        case _: PrimitiveType.OffsetTime     => ThriftCodec.offsetTimeCodec
        case _: PrimitiveType.OffsetDateTime => ThriftCodec.offsetDateTimeCodec
        case _: PrimitiveType.ZonedDateTime  => ThriftCodec.zonedDateTimeCodec
        case _: PrimitiveType.ZoneId         => ThriftCodec.zoneIdCodec
        case _: PrimitiveType.ZoneOffset     => ThriftCodec.zoneOffsetCodec
        case _: PrimitiveType.Currency       => ThriftCodec.currencyCodec
        case _: PrimitiveType.UUID           => ThriftCodec.uuidCodec
      })
    } else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ThriftCodec[A]]]

  override def deriveRecord[F[_, _], A](
    fields: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Record[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ThriftCodec[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy {
      val recordBinding = binding.asInstanceOf[Binding.Record[A]]
      val isRecursive   = fields.exists(_.value.isInstanceOf[Reflect.Deferred[F, ?]])
      var fieldInfos    =
        if (isRecursive) recursiveRecordCache.get.get(typeId)
        else null
      if (fieldInfos eq null) {
        val len = fields.length
        fieldInfos = new Array[FieldInfo](len)
        if (isRecursive) recursiveRecordCache.get.put(typeId, fieldInfos)
        var offset = 0L
        var idx    = 0
        while (idx < len) {
          val field        = fields(idx)
          val fieldReflect = field.value
          fieldInfos(idx) = new FieldInfo(
            field.name,
            D.instance(fieldReflect.metadata).force,
            offset,
            Reflect.typeTag(fieldReflect),
            getThriftType(fieldReflect),
            fieldReflect.isWrapper,
            fieldReflect.getDefaultValue,
            fieldReflect.isOption
          )
          offset = RegisterOffset.add(Reflect.registerOffset(fieldReflect), offset)
          idx += 1
        }
      }
      new ThriftCodec[A]() {
        private val fields        = fieldInfos
        private val constructor   = recordBinding.constructor
        private val deconstruct   = recordBinding.deconstructor
        private val usedRegisters = constructor.usedRegisters

        def decodeValue(protocol: TProtocol): A = {
          protocol.incrementRecursionDepth()
          try {
            val regs  = Registers(usedRegisters)
            val len   = fields.length
            val seen  = new Array[Boolean](len)
            var field = protocol.readFieldBegin()
            while (field.`type` != TType.STOP) {
              val fieldIdx = field.id - 1
              if (fieldIdx >= 0 && fieldIdx < len) {
                val fieldInfo = fields(fieldIdx)
                if (isReadableAs(field.`type`, fieldInfo.tType, fieldInfo.isWrapper)) {
                  seen(fieldIdx) = true
                  try {
                    val codec  = fieldInfo.codec
                    val offset = fieldInfo.offset
                    fieldInfo.typeTag match {
                      case 0 => regs.setObject(offset, codec.asInstanceOf[ThriftCodec[AnyRef]].decodeValue(protocol))
                      case 1 => regs.setInt(offset, codec.asInstanceOf[ThriftCodec[Int]].decodeValue(protocol))
                      case 2 => regs.setLong(offset, codec.asInstanceOf[ThriftCodec[Long]].decodeValue(protocol))
                      case 3 => regs.setFloat(offset, codec.asInstanceOf[ThriftCodec[Float]].decodeValue(protocol))
                      case 4 => regs.setDouble(offset, codec.asInstanceOf[ThriftCodec[Double]].decodeValue(protocol))
                      case 5 => regs.setBoolean(offset, codec.asInstanceOf[ThriftCodec[Boolean]].decodeValue(protocol))
                      case 6 => regs.setByte(offset, codec.asInstanceOf[ThriftCodec[Byte]].decodeValue(protocol))
                      case 7 => regs.setChar(offset, codec.asInstanceOf[ThriftCodec[Char]].decodeValue(protocol))
                      case 8 => regs.setShort(offset, codec.asInstanceOf[ThriftCodec[Short]].decodeValue(protocol))
                      case _ => codec.asInstanceOf[ThriftCodec[Unit]].decodeValue(protocol)
                    }
                  } catch {
                    case err if NonFatal(err) => error(new DynamicOptic.Node.Field(fieldInfo.name), err)
                  }
                } else if (fieldInfo.isUnit && field.`type` == TType.VOID) {
                  // Older versions wrote Unit with a VOID header and no body
                  seen(fieldIdx) = true
                } else {
                  skipField(protocol, field.`type`)
                }
              } else { // Unknown field - skip it to support schema evolution
                skipField(protocol, field.`type`)
              }
              protocol.readFieldEnd()
              field = protocol.readFieldBegin()
            }
            var checkIdx = 0
            while (checkIdx < len) {
              if (!seen(checkIdx)) {
                val fieldInfo = fields(checkIdx)
                if (fieldInfo.hasDefault) fieldInfo.setDefault(regs)
                else if (fieldInfo.isOption) regs.setObject(fieldInfo.offset, None)
                else if (!fieldInfo.isUnit)
                  error(
                    new DynamicOptic.Node.Field(fieldInfo.name),
                    new RuntimeException("Missing field: " + fieldInfo.name)
                  )
              }
              checkIdx += 1
            }
            constructor.construct(regs, 0)
          } finally protocol.decrementRecursionDepth()
        }

        def encodeValue(value: A, protocol: TProtocol): Unit = {
          val regs = Registers(usedRegisters)
          deconstruct.deconstruct(regs, 0, value)
          val len = fields.length
          var idx = 0
          while (idx < len) {
            val field = fields(idx)
            protocol.writeFieldBegin(new TField(field.name, field.tType, (idx + 1).toShort))
            val codec  = field.codec
            val offset = field.offset
            field.typeTag match {
              case 0 => codec.asInstanceOf[ThriftCodec[AnyRef]].encodeValue(regs.getObject(offset), protocol)
              case 1 => codec.asInstanceOf[ThriftCodec[Int]].encodeValue(regs.getInt(offset), protocol)
              case 2 => codec.asInstanceOf[ThriftCodec[Long]].encodeValue(regs.getLong(offset), protocol)
              case 3 => codec.asInstanceOf[ThriftCodec[Float]].encodeValue(regs.getFloat(offset), protocol)
              case 4 => codec.asInstanceOf[ThriftCodec[Double]].encodeValue(regs.getDouble(offset), protocol)
              case 5 => codec.asInstanceOf[ThriftCodec[Boolean]].encodeValue(regs.getBoolean(offset), protocol)
              case 6 => codec.asInstanceOf[ThriftCodec[Byte]].encodeValue(regs.getByte(offset), protocol)
              case 7 => codec.asInstanceOf[ThriftCodec[Char]].encodeValue(regs.getChar(offset), protocol)
              case 8 => codec.asInstanceOf[ThriftCodec[Short]].encodeValue(regs.getShort(offset), protocol)
              case _ => codec.asInstanceOf[ThriftCodec[Unit]].encodeValue((), protocol)
            }
            idx += 1
          }
          protocol.writeFieldStop()
        }
      }
    }
    else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ThriftCodec[A]]]

  override def deriveVariant[F[_, _], A](
    cases: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Variant[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ThriftCodec[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy {
      val variantBinding = binding.asInstanceOf[Binding.Variant[A]]
      val len            = cases.length
      val codecs         = new Array[ThriftCodec[?]](len)
      var idx            = 0
      while (idx < len) {
        codecs(idx) = D.instance(cases(idx).value.metadata).force
        idx += 1
      }
      new ThriftCodec[A]() {
        private val discriminator = variantBinding.discriminator
        private val caseCodecs    = codecs
        private val tTypes        = cases.map(c => getThriftType(c.value)).toArray
        private val wrappers      = cases.map(_.value.isWrapper).toArray

        def decodeValue(protocol: TProtocol): A = {
          protocol.incrementRecursionDepth()
          try {
            val field   = protocol.readFieldBegin()
            val caseIdx = field.id - 1
            if (caseIdx >= 0 && caseIdx < caseCodecs.length) {
              if (!isReadableAs(field.`type`, tTypes(caseIdx), wrappers(caseIdx))) {
                skipField(protocol, field.`type`)
                protocol.readFieldEnd()
                error(
                  new DynamicOptic.Node.Case(cases(caseIdx).name),
                  new RuntimeException(s"Expected Thrift type ${tTypes(caseIdx)}, got ${field.`type`}")
                )
              }
              try {
                val result = caseCodecs(caseIdx).asInstanceOf[ThriftCodec[A]].decodeValue(protocol)
                protocol.readFieldEnd()
                // Read the STOP field
                val stopField = protocol.readFieldBegin()
                if (stopField.`type` != TType.STOP) {
                  // Skip one extra field for forward compatibility; a second extra field is not skipped
                  skipField(protocol, stopField.`type`)
                  protocol.readFieldEnd()
                  protocol.readFieldBegin() // Expected to be STOP; not checked
                }
                result
              } catch {
                case err if NonFatal(err) => error(new DynamicOptic.Node.Case(cases(caseIdx).name), err)
              }
            } else {
              // Unknown case - skip the field
              skipField(protocol, field.`type`)
              protocol.readFieldEnd()
              error(s"Unknown variant case index: ${caseIdx + 1}")
            }
          } finally protocol.decrementRecursionDepth()
        }

        def encodeValue(value: A, protocol: TProtocol): Unit = {
          val idx = discriminator.discriminate(value)
          protocol.writeFieldBegin(new TField("", tTypes(idx), (idx + 1).toShort))
          caseCodecs(idx).asInstanceOf[ThriftCodec[A]].encodeValue(value, protocol)
          protocol.writeFieldStop()
        }
      }
    }
    else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ThriftCodec[A]]]

  override def deriveSequence[F[_, _], C[_], A](
    element: Reflect[F, A],
    typeId: TypeId[C[A]],
    binding: Binding.Seq[C, A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[C[A]],
    examples: Seq[C[A]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ThriftCodec[C[A]]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      D.instance(element.metadata).map { codec =>
        val seqBinding = binding.asInstanceOf[Binding.Seq[Col, Elem]]
        val tType      = getThriftType(element)
        val isWrapper  = element.isWrapper
        new ThriftCodec[Col[Elem]]() {
          private val constructor     = seqBinding.constructor
          private val deconstructor   = seqBinding.deconstructor
          private val elementCodec    = codec.asInstanceOf[ThriftCodec[Elem]]
          private val elementTType    = tType
          private val elementClassTag = element.typeId.classTag.asInstanceOf[ClassTag[Elem]]

          def decodeValue(protocol: TProtocol): Col[Elem] = {
            val list = protocol.readListBegin()
            val size = list.size
            if (size > 0 && !isReadableAs(list.elemType, elementTType, isWrapper))
              error(typeMismatch("list element", elementTType, list.elemType))
            val builder =
              constructor.newBuilder[Elem](Math.min(size, TBaseHelper.MAX_PREALLOC_SIZE))(using elementClassTag)
            var idx = 0
            try {
              while (idx < size) {
                constructor.add(builder, elementCodec.decodeValue(protocol))
                idx += 1
              }
              constructor.result(builder)
            } catch {
              case err if NonFatal(err) => error(new DynamicOptic.Node.AtIndex(idx), err)
            }
          }

          def encodeValue(value: Col[Elem], protocol: TProtocol): Unit = {
            val size = deconstructor.size(value)
            protocol.writeListBegin(new TList(elementTType, size))
            val it = deconstructor.deconstruct(value)
            while (it.hasNext) {
              elementCodec.encodeValue(it.next(), protocol)
            }
          }
        }
      }
    } else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ThriftCodec[C[A]]]]

  override def deriveMap[F[_, _], M[_, _], K, V](
    key: Reflect[F, K],
    value: Reflect[F, V],
    typeId: TypeId[M[K, V]],
    binding: Binding.Map[M, K, V],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[M[K, V]],
    examples: Seq[M[K, V]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ThriftCodec[M[K, V]]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      D.instance(key.metadata).zip(D.instance(value.metadata)).map { case (codec1, codec2) =>
        val mapBinding   = binding.asInstanceOf[Binding.Map[Map, Key, Value]]
        val keyReflect   = key.asInstanceOf[Reflect[Binding, Key]]
        val valueReflect = value.asInstanceOf[Reflect[Binding, Value]]
        val keyTType     = getThriftType(keyReflect)
        val valueTType   = getThriftType(valueReflect)
        val keyWrapper   = keyReflect.isWrapper
        val valueWrapper = valueReflect.isWrapper
        new ThriftCodec[Map[Key, Value]]() {
          private val constructor   = mapBinding.constructor
          private val deconstructor = mapBinding.deconstructor
          private val keyCodec      = codec1.asInstanceOf[ThriftCodec[Key]]
          private val valueCodec    = codec2.asInstanceOf[ThriftCodec[Value]]

          def decodeValue(protocol: TProtocol): Map[Key, Value] = {
            val map  = protocol.readMapBegin()
            val size = map.size
            if (size > 0) {
              if (!isReadableAs(map.keyType, keyTType, keyWrapper))
                error(typeMismatch("map key", keyTType, map.keyType))
              if (!isReadableAs(map.valueType, valueTType, valueWrapper))
                error(typeMismatch("map value", valueTType, map.valueType))
            }
            val builder = constructor.newObjectBuilder[Key, Value](Math.min(size, TBaseHelper.MAX_PREALLOC_SIZE))
            var idx     = 0
            var k: Key  = null.asInstanceOf[Key]
            try {
              while (idx < size) {
                k = keyCodec.decodeValue(protocol)
                val v = valueCodec.decodeValue(protocol)
                constructor.addObject(builder, k, v)
                k = null.asInstanceOf[Key]
                idx += 1
              }
              constructor.resultObject(builder)
            } catch {
              case err if NonFatal(err) =>
                error(
                  if (k != null) new DynamicOptic.Node.AtMapKey(keyReflect.toDynamicValue(k))
                  else new DynamicOptic.Node.AtIndex(idx),
                  err
                )
            }
          }

          def encodeValue(value: Map[Key, Value], protocol: TProtocol): Unit = {
            val size = deconstructor.size(value)
            protocol.writeMapBegin(new TMap(keyTType, valueTType, size))
            val it = deconstructor.deconstruct(value)
            while (it.hasNext) {
              val kv = it.next()
              keyCodec.encodeValue(deconstructor.getKey(kv), protocol)
              valueCodec.encodeValue(deconstructor.getValue(kv), protocol)
            }
          }
        }
      }
    } else binding.asInstanceOf[BindingInstance[TC, ?, ?]].instance
  }.asInstanceOf[Lazy[ThriftCodec[M[K, V]]]]

  override def deriveDynamic[F[_, _]](
    binding: Binding.Dynamic,
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[DynamicValue],
    examples: Seq[DynamicValue]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ThriftCodec[DynamicValue]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy(dynamicValueCodec)
    else binding.asInstanceOf[BindingInstance[TC, ?, ?]].instance
  }.asInstanceOf[Lazy[ThriftCodec[DynamicValue]]]

  override def deriveWrapper[F[_, _], A, B](
    wrapped: Reflect[F, B],
    typeId: TypeId[A],
    binding: Binding.Wrapper[A, B],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ThriftCodec[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      D.instance(wrapped.metadata).map { codec =>
        val wrapperBinding = binding.asInstanceOf[Binding.Wrapper[A, Wrapped]]
        new ThriftCodec[A] {
          private val wrap         = wrapperBinding.wrap
          private val unwrap       = wrapperBinding.unwrap
          private val wrappedCodec = codec.asInstanceOf[ThriftCodec[Wrapped]]

          def decodeValue(protocol: TProtocol): A =
            try wrap(wrappedCodec.decodeValue(protocol))
            catch {
              case err if NonFatal(err) => error(DynamicOptic.Node.Wrapped, err)
            }

          def encodeValue(value: A, protocol: TProtocol): Unit = wrappedCodec.encodeValue(unwrap(value), protocol)
        }
      }
    } else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ThriftCodec[A]]]

  /**
   * Clears this thread's cache of recursive records, then returns the inherited
   * overrides. `DerivationBuilder#derive` calls it at the start of each
   * derivation.
   */
  override def instanceOverrides: IndexedSeq[InstanceOverride] = {
    recursiveRecordCache.remove()
    super.instanceOverrides
  }

  private def skipField(protocol: TProtocol, tType: Byte): Unit =
    if (tType != TType.VOID) TProtocolUtil.skip(protocol, tType)

  /**
   * Whether a field, variant case, list element, map key or map value labelled
   * `actual` on the wire has the layout of `expected`. A `set` is laid out like
   * a `list`, and versions up to 0.0.58 labelled every wrapper `struct`.
   */
  private def isReadableAs(actual: Byte, expected: Byte, isWrapper: Boolean): Boolean =
    actual == expected ||
      (expected == TType.LIST && actual == TType.SET) ||
      (isWrapper && actual == TType.STRUCT)

  private def typeMismatch(part: String, expected: Byte, actual: Byte): String =
    "Expected Thrift " + part + " type " + expected + ", got " + actual

  private def getThriftType[F[_, _]](reflect: Reflect[F, ?]): Byte =
    if (reflect.isInstanceOf[Reflect.Deferred[F, ?]])
      getThriftType(reflect.asInstanceOf[Reflect.Deferred[F, ?]].value)
    else
      reflect.asWrapperUnknown match {
        case Some(unknown) => getThriftType(unknown.wrapper.wrapped.asInstanceOf[Reflect[F, ?]])
        case None          =>
          if (reflect.isPrimitive) {
            val primitive = reflect.asPrimitive.get
            primitive.primitiveType match {
              case _: PrimitiveType.Unit.type  => TType.STRUCT
              case _: PrimitiveType.Boolean    => TType.BOOL
              case _: PrimitiveType.Byte       => TType.BYTE
              case _: PrimitiveType.Short      => TType.I16
              case _: PrimitiveType.Int        => TType.I32
              case _: PrimitiveType.Long       => TType.I64
              case _: PrimitiveType.Float      => TType.DOUBLE
              case _: PrimitiveType.Double     => TType.DOUBLE
              case _: PrimitiveType.Char       => TType.I16
              case _: PrimitiveType.BigDecimal => TType.STRUCT
              case _: PrimitiveType.DayOfWeek  => TType.BYTE
              case _: PrimitiveType.Month      => TType.BYTE
              case _: PrimitiveType.Year       => TType.I32
              case _: PrimitiveType.ZoneOffset => TType.I32
              case _                           => TType.STRING
            }
          } else if (reflect.isSequence) TType.LIST
          else if (reflect.isMap) TType.MAP
          else TType.STRUCT
      }

  @switch
  private def dynamicValueTType(tag: Int): Byte = tag match {
    case 0  => TType.STRUCT // Unit
    case 1  => TType.BOOL
    case 2  => TType.BYTE
    case 3  => TType.I16
    case 4  => TType.I32
    case 5  => TType.I64
    case 6  => TType.DOUBLE
    case 7  => TType.DOUBLE
    case 8  => TType.I16
    case 9  => TType.STRING
    case 10 => TType.STRING // BigInt binary
    case 11 => TType.STRUCT // BigDecimal struct
    case 12 => TType.BYTE
    case 13 => TType.STRING
    case 14 => TType.STRING
    case 15 => TType.STRING
    case 16 => TType.STRING
    case 17 => TType.STRING
    case 18 => TType.BYTE
    case 19 => TType.STRING
    case 20 => TType.STRING
    case 21 => TType.STRING
    case 22 => TType.STRING
    case 23 => TType.I32
    case 24 => TType.STRING
    case 25 => TType.STRING
    case 26 => TType.I32
    case 27 => TType.STRING
    case 28 => TType.STRING
    case 29 => TType.STRING
    case 30 => TType.LIST   // Record
    case 31 => TType.STRUCT // Variant
    case 32 => TType.LIST   // Sequence
    case 33 => TType.LIST   // Map
    case 34 => TType.STRUCT // Null
    case _  => TType.STRUCT
  }

  // Thread-local cache for recursive type handling
  private val recursiveRecordCache =
    new ThreadLocal[java.util.HashMap[TypeId[?], Array[FieldInfo]]] {
      override def initialValue: java.util.HashMap[TypeId[?], Array[FieldInfo]] = new java.util.HashMap
    }
  private val dynamicValueCodec = new ThriftCodec[DynamicValue]() {
    def decodeValue(protocol: TProtocol): DynamicValue = {
      protocol.incrementRecursionDepth()
      try {
        protocol.readStructBegin()
        val kind = readKind(protocol)
        if (kind < 0 || kind > 34) error("Unknown DynamicValue kind: " + kind)
        val nextField = protocol.readFieldBegin()
        val result    =
          if (kind == 0) new DynamicValue.Primitive(PrimitiveValue.Unit)
          else if (kind == 34) DynamicValue.Null
          else {
            if (nextField.`type` == TType.STOP) error("Missing value field for DynamicValue kind " + kind)
            if (nextField.id != 2.toShort) error("Expected DynamicValue value field, got id " + nextField.id)
            val expected = dynamicValueTType(kind)
            if (nextField.`type` != expected)
              error(
                "Expected Thrift type " + expected + " for DynamicValue kind " + kind +
                  ", got " + nextField.`type`
              )
            val decoded = decodePayload(kind, protocol)
            protocol.readFieldEnd()
            skipRemaining(protocol, protocol.readFieldBegin())
            decoded
          }
        if (kind == 0 || kind == 34) skipRemaining(protocol, nextField)
        protocol.readStructEnd()
        result
      } finally protocol.decrementRecursionDepth()
    }

    def encodeValue(value: DynamicValue, protocol: TProtocol): Unit = {
      protocol.writeStructBegin(new TStruct("DynamicValue"))
      value match {
        case pv: DynamicValue.Primitive => encodePrimitive(pv.value, protocol)
        case r: DynamicValue.Record     =>
          writeKind(30, protocol)
          protocol.writeFieldBegin(new TField("value", TType.LIST, 2))
          val fields = r.fields
          protocol.writeListBegin(new TList(TType.STRUCT, fields.length))
          var idx = 0
          while (idx < fields.length) {
            val (name, dv) = fields(idx)
            protocol.writeStructBegin(new TStruct("Field"))
            protocol.writeFieldBegin(new TField("name", TType.STRING, 1))
            protocol.writeString(name)
            protocol.writeFieldEnd()
            protocol.writeFieldBegin(new TField("value", TType.STRUCT, 2))
            encodeValue(dv, protocol)
            protocol.writeFieldEnd()
            protocol.writeFieldStop()
            protocol.writeStructEnd()
            idx += 1
          }
          protocol.writeListEnd()
          protocol.writeFieldEnd()
        case v: DynamicValue.Variant =>
          writeKind(31, protocol)
          protocol.writeFieldBegin(new TField("value", TType.STRUCT, 2))
          protocol.writeStructBegin(new TStruct("Variant"))
          protocol.writeFieldBegin(new TField("caseName", TType.STRING, 1))
          protocol.writeString(v.caseNameValue)
          protocol.writeFieldEnd()
          protocol.writeFieldBegin(new TField("value", TType.STRUCT, 2))
          encodeValue(v.value, protocol)
          protocol.writeFieldEnd()
          protocol.writeFieldStop()
          protocol.writeStructEnd()
          protocol.writeFieldEnd()
        case s: DynamicValue.Sequence =>
          writeKind(32, protocol)
          protocol.writeFieldBegin(new TField("value", TType.LIST, 2))
          val elements = s.elements
          protocol.writeListBegin(new TList(TType.STRUCT, elements.length))
          var idx = 0
          while (idx < elements.length) {
            encodeValue(elements(idx), protocol)
            idx += 1
          }
          protocol.writeListEnd()
          protocol.writeFieldEnd()
        case m: DynamicValue.Map =>
          writeKind(33, protocol)
          protocol.writeFieldBegin(new TField("value", TType.LIST, 2))
          val entries = m.entries
          protocol.writeListBegin(new TList(TType.STRUCT, entries.length))
          var idx = 0
          while (idx < entries.length) {
            val (k, v) = entries(idx)
            protocol.writeStructBegin(new TStruct("Entry"))
            protocol.writeFieldBegin(new TField("key", TType.STRUCT, 1))
            encodeValue(k, protocol)
            protocol.writeFieldEnd()
            protocol.writeFieldBegin(new TField("value", TType.STRUCT, 2))
            encodeValue(v, protocol)
            protocol.writeFieldEnd()
            protocol.writeFieldStop()
            protocol.writeStructEnd()
            idx += 1
          }
          protocol.writeListEnd()
          protocol.writeFieldEnd()
        case _: DynamicValue.Null.type =>
          writeKind(34, protocol)
      }
      protocol.writeFieldStop()
      protocol.writeStructEnd()
    }

    private def writeKind(tag: Int, protocol: TProtocol): Unit = {
      protocol.writeFieldBegin(new TField("kind", TType.BYTE, 1))
      protocol.writeByte(tag.toByte)
      protocol.writeFieldEnd()
    }

    private def writeValueField(tag: Int, protocol: TProtocol)(write: => Unit): Unit = {
      writeKind(tag, protocol)
      protocol.writeFieldBegin(new TField("value", dynamicValueTType(tag), 2))
      write
      protocol.writeFieldEnd()
    }

    private def encodePrimitive(value: PrimitiveValue, protocol: TProtocol): Unit = value match {
      case _: PrimitiveValue.Unit.type => writeKind(0, protocol)
      case v: PrimitiveValue.Boolean   =>
        writeValueField(1, protocol)(ThriftCodec.booleanCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Byte =>
        writeValueField(2, protocol)(ThriftCodec.byteCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Short =>
        writeValueField(3, protocol)(ThriftCodec.shortCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Int =>
        writeValueField(4, protocol)(ThriftCodec.intCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Long =>
        writeValueField(5, protocol)(ThriftCodec.longCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Float =>
        writeValueField(6, protocol)(ThriftCodec.floatCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Double =>
        writeValueField(7, protocol)(ThriftCodec.doubleCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Char =>
        writeValueField(8, protocol)(ThriftCodec.charCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.String =>
        writeValueField(9, protocol)(ThriftCodec.stringCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.BigInt =>
        writeValueField(10, protocol)(ThriftCodec.bigIntCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.BigDecimal =>
        writeValueField(11, protocol)(ThriftCodec.bigDecimalCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.DayOfWeek =>
        writeValueField(12, protocol)(ThriftCodec.dayOfWeekCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Duration =>
        writeValueField(13, protocol)(ThriftCodec.durationCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Instant =>
        writeValueField(14, protocol)(ThriftCodec.instantCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.LocalDate =>
        writeValueField(15, protocol)(ThriftCodec.localDateCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.LocalDateTime =>
        writeValueField(16, protocol)(ThriftCodec.localDateTimeCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.LocalTime =>
        writeValueField(17, protocol)(ThriftCodec.localTimeCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Month =>
        writeValueField(18, protocol)(ThriftCodec.monthCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.MonthDay =>
        writeValueField(19, protocol)(ThriftCodec.monthDayCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.OffsetDateTime =>
        writeValueField(20, protocol)(ThriftCodec.offsetDateTimeCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.OffsetTime =>
        writeValueField(21, protocol)(ThriftCodec.offsetTimeCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Period =>
        writeValueField(22, protocol)(ThriftCodec.periodCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Year =>
        writeValueField(23, protocol)(ThriftCodec.yearCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.YearMonth =>
        writeValueField(24, protocol)(ThriftCodec.yearMonthCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.ZoneId =>
        writeValueField(25, protocol)(ThriftCodec.zoneIdCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.ZoneOffset =>
        writeValueField(26, protocol)(ThriftCodec.zoneOffsetCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.ZonedDateTime =>
        writeValueField(27, protocol)(ThriftCodec.zonedDateTimeCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.Currency =>
        writeValueField(28, protocol)(ThriftCodec.currencyCodec.encodeValue(v.value, protocol))
      case v: PrimitiveValue.UUID =>
        writeValueField(29, protocol)(ThriftCodec.uuidCodec.encodeValue(v.value, protocol))
    }

    private def readKind(protocol: TProtocol): Int = {
      val field = protocol.readFieldBegin()
      if (field.`type` == TType.STOP) error("Empty DynamicValue struct")
      if (field.id != 1.toShort || field.`type` != TType.BYTE)
        error("Expected DynamicValue kind field (byte, id 1), got type " + field.`type` + " id " + field.id)
      val kind = protocol.readByte() & 0xff
      protocol.readFieldEnd()
      kind
    }

    private def skipRemaining(protocol: TProtocol, first: TField): Unit = {
      var field = first
      while (field.`type` != TType.STOP) {
        skipField(protocol, field.`type`)
        protocol.readFieldEnd()
        field = protocol.readFieldBegin()
      }
    }

    private def decodePayload(kind: Int, protocol: TProtocol): DynamicValue = (kind: @switch) match {
      case 1  => new DynamicValue.Primitive(new PrimitiveValue.Boolean(ThriftCodec.booleanCodec.decodeValue(protocol)))
      case 2  => new DynamicValue.Primitive(new PrimitiveValue.Byte(ThriftCodec.byteCodec.decodeValue(protocol)))
      case 3  => new DynamicValue.Primitive(new PrimitiveValue.Short(ThriftCodec.shortCodec.decodeValue(protocol)))
      case 4  => new DynamicValue.Primitive(new PrimitiveValue.Int(ThriftCodec.intCodec.decodeValue(protocol)))
      case 5  => new DynamicValue.Primitive(new PrimitiveValue.Long(ThriftCodec.longCodec.decodeValue(protocol)))
      case 6  => new DynamicValue.Primitive(new PrimitiveValue.Float(ThriftCodec.floatCodec.decodeValue(protocol)))
      case 7  => new DynamicValue.Primitive(new PrimitiveValue.Double(ThriftCodec.doubleCodec.decodeValue(protocol)))
      case 8  => new DynamicValue.Primitive(new PrimitiveValue.Char(ThriftCodec.charCodec.decodeValue(protocol)))
      case 9  => new DynamicValue.Primitive(new PrimitiveValue.String(ThriftCodec.stringCodec.decodeValue(protocol)))
      case 10 => new DynamicValue.Primitive(new PrimitiveValue.BigInt(ThriftCodec.bigIntCodec.decodeValue(protocol)))
      case 11 =>
        new DynamicValue.Primitive(new PrimitiveValue.BigDecimal(ThriftCodec.bigDecimalCodec.decodeValue(protocol)))
      case 12 =>
        new DynamicValue.Primitive(new PrimitiveValue.DayOfWeek(ThriftCodec.dayOfWeekCodec.decodeValue(protocol)))
      case 13 =>
        new DynamicValue.Primitive(new PrimitiveValue.Duration(ThriftCodec.durationCodec.decodeValue(protocol)))
      case 14 =>
        new DynamicValue.Primitive(new PrimitiveValue.Instant(ThriftCodec.instantCodec.decodeValue(protocol)))
      case 15 =>
        new DynamicValue.Primitive(new PrimitiveValue.LocalDate(ThriftCodec.localDateCodec.decodeValue(protocol)))
      case 16 =>
        new DynamicValue.Primitive(
          new PrimitiveValue.LocalDateTime(ThriftCodec.localDateTimeCodec.decodeValue(protocol))
        )
      case 17 =>
        new DynamicValue.Primitive(new PrimitiveValue.LocalTime(ThriftCodec.localTimeCodec.decodeValue(protocol)))
      case 18 => new DynamicValue.Primitive(new PrimitiveValue.Month(ThriftCodec.monthCodec.decodeValue(protocol)))
      case 19 =>
        new DynamicValue.Primitive(new PrimitiveValue.MonthDay(ThriftCodec.monthDayCodec.decodeValue(protocol)))
      case 20 =>
        new DynamicValue.Primitive(
          new PrimitiveValue.OffsetDateTime(ThriftCodec.offsetDateTimeCodec.decodeValue(protocol))
        )
      case 21 =>
        new DynamicValue.Primitive(new PrimitiveValue.OffsetTime(ThriftCodec.offsetTimeCodec.decodeValue(protocol)))
      case 22 => new DynamicValue.Primitive(new PrimitiveValue.Period(ThriftCodec.periodCodec.decodeValue(protocol)))
      case 23 => new DynamicValue.Primitive(new PrimitiveValue.Year(ThriftCodec.yearCodec.decodeValue(protocol)))
      case 24 =>
        new DynamicValue.Primitive(new PrimitiveValue.YearMonth(ThriftCodec.yearMonthCodec.decodeValue(protocol)))
      case 25 => new DynamicValue.Primitive(new PrimitiveValue.ZoneId(ThriftCodec.zoneIdCodec.decodeValue(protocol)))
      case 26 =>
        new DynamicValue.Primitive(new PrimitiveValue.ZoneOffset(ThriftCodec.zoneOffsetCodec.decodeValue(protocol)))
      case 27 =>
        new DynamicValue.Primitive(
          new PrimitiveValue.ZonedDateTime(ThriftCodec.zonedDateTimeCodec.decodeValue(protocol))
        )
      case 28 =>
        new DynamicValue.Primitive(new PrimitiveValue.Currency(ThriftCodec.currencyCodec.decodeValue(protocol)))
      case 29 => new DynamicValue.Primitive(new PrimitiveValue.UUID(ThriftCodec.uuidCodec.decodeValue(protocol)))
      case 30 =>
        val size    = readStructList(protocol, "Record")
        val builder = ChunkBuilder.make[(String, DynamicValue)]()
        var idx     = 0
        while (idx < size) {
          builder.addOne(decodeRecordField(protocol))
          idx += 1
        }
        protocol.readListEnd()
        new DynamicValue.Record(builder.result())
      case 31 => decodeVariant(protocol)
      case 32 =>
        val size    = readStructList(protocol, "Sequence")
        val builder = ChunkBuilder.make[DynamicValue]()
        var idx     = 0
        while (idx < size) {
          builder.addOne(decodeValue(protocol))
          idx += 1
        }
        protocol.readListEnd()
        new DynamicValue.Sequence(builder.result())
      case 33 =>
        val size    = readStructList(protocol, "Map")
        val builder = ChunkBuilder.make[(DynamicValue, DynamicValue)]()
        var idx     = 0
        while (idx < size) {
          builder.addOne(decodeMapEntry(protocol))
          idx += 1
        }
        protocol.readListEnd()
        new DynamicValue.Map(builder.result())
      case other => error("Unknown DynamicValue kind: " + other)
    }

    private def readStructList(protocol: TProtocol, kind: String): Int = {
      val list = protocol.readListBegin()
      if (list.elemType != TType.STRUCT)
        error("Expected list of struct for DynamicValue " + kind + ", got element type " + list.elemType)
      list.size
    }

    private def decodeRecordField(protocol: TProtocol): (String, DynamicValue) = {
      protocol.readStructBegin()
      var name: String        = null
      var value: DynamicValue = null
      var field               = protocol.readFieldBegin()
      while (field.`type` != TType.STOP) {
        if (field.id == 1.toShort && field.`type` == TType.STRING) name = protocol.readString()
        else if (field.id == 2.toShort && field.`type` == TType.STRUCT) value = decodeValue(protocol)
        else skipField(protocol, field.`type`)
        protocol.readFieldEnd()
        field = protocol.readFieldBegin()
      }
      protocol.readStructEnd()
      if (name eq null) error("Missing DynamicValue record field name")
      if (value eq null) error("Missing DynamicValue record field value for '" + name + "'")
      (name, value)
    }

    private def decodeVariant(protocol: TProtocol): DynamicValue = {
      protocol.readStructBegin()
      var caseName: String    = null
      var value: DynamicValue = null
      var field               = protocol.readFieldBegin()
      while (field.`type` != TType.STOP) {
        if (field.id == 1.toShort && field.`type` == TType.STRING) caseName = protocol.readString()
        else if (field.id == 2.toShort && field.`type` == TType.STRUCT) value = decodeValue(protocol)
        else skipField(protocol, field.`type`)
        protocol.readFieldEnd()
        field = protocol.readFieldBegin()
      }
      protocol.readStructEnd()
      if (caseName eq null) error("Missing DynamicValue variant case name")
      if (value eq null) error("Missing DynamicValue variant value for '" + caseName + "'")
      new DynamicValue.Variant(caseName, value)
    }

    private def decodeMapEntry(protocol: TProtocol): (DynamicValue, DynamicValue) = {
      protocol.readStructBegin()
      var key: DynamicValue   = null
      var value: DynamicValue = null
      var field               = protocol.readFieldBegin()
      while (field.`type` != TType.STOP) {
        if (field.id == 1.toShort && field.`type` == TType.STRUCT) key = decodeValue(protocol)
        else if (field.id == 2.toShort && field.`type` == TType.STRUCT) value = decodeValue(protocol)
        else skipField(protocol, field.`type`)
        protocol.readFieldEnd()
        field = protocol.readFieldBegin()
      }
      protocol.readStructEnd()
      if (key eq null) error("Missing DynamicValue map key")
      if (value eq null) error("Missing DynamicValue map value")
      (key, value)
    }
  }
}

/**
 * The name, codec, register offset, register type tag and Thrift type of one
 * record field.
 */
private class FieldInfo(
  val name: String,
  val codec: ThriftCodec[?],
  val offset: RegisterOffset.RegisterOffset,
  val typeTag: Int,
  val tType: Byte,
  val isWrapper: Boolean,
  defaultValue: Option[?],
  val isOption: Boolean
) {
  def hasDefault: Boolean = defaultValue ne None

  def isUnit: Boolean = typeTag == 9 // Reflect.typeTag returns 9 for Unit

  def setDefault(regs: Registers): Unit = {
    val dv = defaultValue.get
    (typeTag: @switch) match {
      case 0 => regs.setObject(offset, dv.asInstanceOf[AnyRef])
      case 1 => regs.setInt(offset, dv.asInstanceOf[Int])
      case 2 => regs.setLong(offset, dv.asInstanceOf[Long])
      case 3 => regs.setFloat(offset, dv.asInstanceOf[Float])
      case 4 => regs.setDouble(offset, dv.asInstanceOf[Double])
      case 5 => regs.setBoolean(offset, dv.asInstanceOf[Boolean])
      case 6 => regs.setByte(offset, dv.asInstanceOf[Byte])
      case 7 => regs.setChar(offset, dv.asInstanceOf[Char])
      case 8 => regs.setShort(offset, dv.asInstanceOf[Short])
      case _ =>
    }
  }
}
