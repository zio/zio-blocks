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

package zio.blocks.schema.msgpack

import zio.blocks.chunk.Chunk
import zio.blocks.docs.Doc
import zio.blocks.schema.binding.{Binding, HasBinding, RegisterOffset, Registers}
import zio.blocks.schema._
import zio.blocks.schema.derive.{BindingInstance, Deriver, InstanceOverride}
import zio.blocks.typeid.TypeId
import java.nio.charset.StandardCharsets
import scala.annotation.switch
import scala.reflect.ClassTag
import scala.util.control.NonFatal

/**
 * Derives a [[MessagePackCodec]] from a schema. [[MessagePackFormat]] uses it,
 * so `Schema#derive(MessagePackFormat)` and
 * `Schema#derive(MessagePackCodecDeriver)` derive codecs the same way. A
 * derived codec lays values out as follows:
 *
 *   - A primitive value: as the codec of its type in the companion object of
 *     [[MessagePackCodec]] writes it.
 *   - A record: a map from field names to field values, in the order of the
 *     fields. Decoding takes the entries in any order and accepts a map that
 *     leaves out fields when each omitted field has a default value (or is an
 *     `Option`, which decodes as `None`). Extra entries fail with a message
 *     such as `Expected at most 2 fields, got: 3`, a repeated key with
 *     `Duplicate field: ...`, an unknown name with `Unknown field: ...`, and a
 *     missing field without a default or `Option` type with
 *     `Missing field: ...`. Decoding fails when nesting exceeds 512 levels.
 *   - An `Option`: an array of no element for `None` and of one element for
 *     `Some`. Nil fails with `Expected array header, got: 192`.
 *   - An `Either`: a map of one entry whose key is `left` or `right`.
 *   - Any other variant, such as a sealed trait: a two-element array holding
 *     the index of the case, an int counted from 0 in the order of the schema's
 *     cases, and the case's own value (an empty map for a case object). Each
 *     variant is one MessagePack value, so other MessagePack readers and the
 *     module's own `DynamicValue` codec keep the enclosing map or array
 *     aligned.
 *   - A sequence: an array. A map: a MessagePack map whose keys the key type's
 *     codec writes, so a `Map[Int, String]` has int keys.
 *   - A wrapper, such as a schema made with `transform`: the wrapped value.
 *   - A `DynamicValue`: a lossless two-element array `[typeTag, value]`, where
 *     `typeTag` names the exact primitive type (`Int`, `Byte`, `Unit`, ...), or
 *     is `Record`, `Variant`, `Sequence`, `Map` or `Null`. Record fields,
 *     variant cases and map entries are encoded as two-element arrays, so every
 *     `DynamicValue` round-trips with its primitive types and kind intact.
 *
 * Decoding errors carry the path to the failing value: `.sensor` for a field,
 * `.at(1)` for an element of a sequence, `.atKey(1)` for the value of a map
 * entry and `.at(0)` for its key (the index of the entry), `.when[Offline]` for
 * a case of a variant (`.when[Some]`, `.when[Left]` and `.when[Right]` for
 * `Option` and `Either`), and `.wrapped` for the inside of a wrapper.
 */
object MessagePackCodecDeriver extends Deriver[MessagePackCodec] {
  import MessagePackCodec._

  override def derivePrimitive[A](
    primitiveType: PrimitiveType[A],
    typeId: TypeId[A],
    binding: Binding.Primitive[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  ): Lazy[MessagePackCodec[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      Lazy(primitiveType match {
        case _: PrimitiveType.Unit.type      => unitCodec
        case _: PrimitiveType.Boolean        => booleanCodec
        case _: PrimitiveType.Byte           => byteCodec
        case _: PrimitiveType.Short          => shortCodec
        case _: PrimitiveType.Int            => intCodec
        case _: PrimitiveType.Long           => longCodec
        case _: PrimitiveType.Float          => floatCodec
        case _: PrimitiveType.Double         => doubleCodec
        case _: PrimitiveType.Char           => charCodec
        case _: PrimitiveType.String         => stringCodec
        case _: PrimitiveType.BigInt         => bigIntCodec
        case _: PrimitiveType.BigDecimal     => bigDecimalCodec
        case _: PrimitiveType.DayOfWeek      => dayOfWeekCodec
        case _: PrimitiveType.Duration       => durationCodec
        case _: PrimitiveType.Instant        => instantCodec
        case _: PrimitiveType.LocalDate      => localDateCodec
        case _: PrimitiveType.LocalDateTime  => localDateTimeCodec
        case _: PrimitiveType.LocalTime      => localTimeCodec
        case _: PrimitiveType.Month          => monthCodec
        case _: PrimitiveType.MonthDay       => monthDayCodec
        case _: PrimitiveType.OffsetDateTime => offsetDateTimeCodec
        case _: PrimitiveType.OffsetTime     => offsetTimeCodec
        case _: PrimitiveType.Period         => periodCodec
        case _: PrimitiveType.Year           => yearCodec
        case _: PrimitiveType.YearMonth      => yearMonthCodec
        case _: PrimitiveType.ZoneId         => zoneIdCodec
        case _: PrimitiveType.ZoneOffset     => zoneOffsetCodec
        case _: PrimitiveType.ZonedDateTime  => zonedDateTimeCodec
        case _: PrimitiveType.Currency       => currencyCodec
        case _: PrimitiveType.UUID           => uuidCodec
      })
    } else binding.asInstanceOf[BindingInstance[MessagePackCodec, ?, A]].instance
  }.asInstanceOf[Lazy[MessagePackCodec[A]]]

  override def deriveRecord[F[_, _], A](
    fields: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Record[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[MessagePackCodec[A]] =
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy {
      val recordBinding = binding.asInstanceOf[Binding.Record[A]]
      val len           = fields.length
      val isRecursive   = fields.exists(_.value.isInstanceOf[Reflect.Deferred[F, ?]])
      var infos         =
        if (isRecursive) recursiveRecordCache.get.get(typeId)
        else null
      val deriveCodecs = infos eq null
      if (deriveCodecs) {
        infos = new Array[FieldInfo](len)
        var idx = 0
        while (idx < len) {
          val field        = fields(idx)
          val fieldName    = field.name
          val fieldReflect = field.value
          val info         = new FieldInfo(
            DynamicOptic.Node.Field(fieldName),
            idx,
            Reflect.typeTag(fieldReflect),
            getDefaultValue(fieldReflect),
            fieldReflect.isOption
          )
          info.setName(fieldName)
          infos(idx) = info
          idx += 1
        }
        if (isRecursive) recursiveRecordCache.get.put(typeId, infos)
      }
      var offset: RegisterOffset.RegisterOffset = 0L
      var idx                                   = 0
      while (idx < len) {
        val field     = fields(idx)
        val fieldInfo = infos(idx)
        if (deriveCodecs) {
          val fieldReflect = field.value
          val codec        = D.instance(fieldReflect.metadata).force
          fieldInfo.setCodec(codec)
          fieldInfo.setOffset(offset)
          offset = RegisterOffset.add(Reflect.registerOffset(fieldReflect), offset)
        }
        idx += 1
      }
      val fieldNameMap = if (len > 4) {
        val map    = new java.util.HashMap[String, java.lang.Integer](len)
        var mapIdx = 0
        while (mapIdx < len) {
          map.put(infos(mapIdx).name, mapIdx)
          mapIdx += 1
        }
        map
      } else null
      new MessagePackCodec[A] {
        private val deconstructor = recordBinding.deconstructor
        private val constructor   = recordBinding.constructor
        private val fieldInfos    = infos
        private val fieldLookup   = fieldNameMap
        private val usedRegisters = constructor.usedRegisters

        def decodeValue(in: MessagePackReader): A = {
          in.enterNested()
          try {
            val fieldLen = fieldInfos.length
            val regs     = Registers(usedRegisters)
            val mapSize  = in.readMapHeader()
            if (mapSize > fieldLen) error(s"Expected at most $fieldLen fields, got: $mapSize")
            val seen = new Array[Boolean](fieldLen)
            var idx  = 0
            while (idx < mapSize) {
              val fieldName = in.readString()
              val fieldIdx  = if (fieldLookup != null) {
                val mapIdx = fieldLookup.get(fieldName)
                if (mapIdx == null) error(s"Unknown field: $fieldName")
                mapIdx.intValue()
              } else {
                var i     = 0
                var found = -1
                while (i < fieldLen && found < 0) {
                  if (fieldInfos(i).name == fieldName) found = i
                  i += 1
                }
                if (found < 0) error(s"Unknown field: $fieldName")
                found
              }
              if (seen(fieldIdx)) error(s"Duplicate field: $fieldName")
              seen(fieldIdx) = true
              val fieldInfo = fieldInfos(fieldIdx)
              try fieldInfo.readValue(in, regs, 0)
              catch {
                case err if NonFatal(err) => error(fieldInfo.span, err)
              }
              idx += 1
            }
            var missingIdx = 0
            while (missingIdx < fieldLen) {
              if (!seen(missingIdx)) fieldInfos(missingIdx).setMissingValue(regs, 0)
              missingIdx += 1
            }
            constructor.construct(regs, 0)
          } finally in.exitNested()
        }

        def encodeValue(value: A, out: MessagePackWriter): Unit = {
          val fieldLen = fieldInfos.length
          val regs     = Registers(usedRegisters)
          deconstructor.deconstruct(regs, 0, value)
          out.writeMapHeader(fieldLen)
          var idx = 0
          while (idx < fieldLen) {
            val fieldInfo = fieldInfos(idx)
            fieldInfo.writeEncodedName(out)
            fieldInfo.writeValue(out, regs, 0)
            idx += 1
          }
        }
      }
    }
    else binding.asInstanceOf[BindingInstance[MessagePackCodec, ?, A]].instance

  override def deriveVariant[F[_, _], A](
    cases: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Variant[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[MessagePackCodec[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      val variantBinding = binding.asInstanceOf[Binding.Variant[A]]
      if (typeId.isOption) {
        val someRecord  = cases(1).value.asRecord.get
        val someBinding = someRecord.recordBinding
          .asInstanceOf[BindingInstance[TC, ?, ?]]
          .binding
          .asInstanceOf[Binding.Record[A]]
        val valueReflect = someRecord.fields(0).value
        D.instance(valueReflect.metadata).map { valueCodec =>
          new MessagePackCodec[A] {
            private val discriminator = variantBinding.discriminator
            private val constructor   = someBinding.constructor
            private val deconstructor = someBinding.deconstructor
            private val codec         = valueCodec
            private val typeTag       = Reflect.typeTag(valueReflect)
            private val usedRegisters = constructor.usedRegisters

            def decodeValue(in: MessagePackReader): A = {
              in.enterNested()
              try {
                val arrLen = in.readArrayHeader()
                if (arrLen == 0) None
                else if (arrLen == 1) {
                  val regs = Registers(usedRegisters)
                  try {
                    val innerValue = codec.decodeValue(in)
                    (typeTag: @switch) match {
                      case 0 => regs.setObject(0, innerValue.asInstanceOf[AnyRef])
                      case 1 => regs.setInt(0, innerValue.asInstanceOf[Int])
                      case 2 => regs.setLong(0, innerValue.asInstanceOf[Long])
                      case 3 => regs.setFloat(0, innerValue.asInstanceOf[Float])
                      case 4 => regs.setDouble(0, innerValue.asInstanceOf[Double])
                      case 5 => regs.setBoolean(0, innerValue.asInstanceOf[Boolean])
                      case 6 => regs.setByte(0, innerValue.asInstanceOf[Byte])
                      case 7 => regs.setChar(0, innerValue.asInstanceOf[Char])
                      case 8 => regs.setShort(0, innerValue.asInstanceOf[Short])
                      case _ =>
                    }
                    constructor.construct(regs, 0)
                  } catch {
                    case err if NonFatal(err) => error(new DynamicOptic.Node.Case("Some"), err)
                  }
                } else error(s"Expected Option array of 0 or 1, got: $arrLen")
              } finally in.exitNested()
            }.asInstanceOf[A]

            def encodeValue(value: A, out: MessagePackWriter): Unit = {
              val idx = discriminator.discriminate(value)
              if (idx == 0) out.writeArrayHeader(0)
              else {
                out.writeArrayHeader(1)
                val regs = Registers(usedRegisters)
                deconstructor.deconstruct(regs, 0, value)
                (typeTag: @switch) match {
                  case 0 => codec.asInstanceOf[MessagePackCodec[AnyRef]].encodeValue(regs.getObject(0), out)
                  case 1 => codec.asInstanceOf[MessagePackCodec[Int]].encodeValue(regs.getInt(0), out)
                  case 2 => codec.asInstanceOf[MessagePackCodec[Long]].encodeValue(regs.getLong(0), out)
                  case 3 => codec.asInstanceOf[MessagePackCodec[Float]].encodeValue(regs.getFloat(0), out)
                  case 4 => codec.asInstanceOf[MessagePackCodec[Double]].encodeValue(regs.getDouble(0), out)
                  case 5 => codec.asInstanceOf[MessagePackCodec[Boolean]].encodeValue(regs.getBoolean(0), out)
                  case 6 => codec.asInstanceOf[MessagePackCodec[Byte]].encodeValue(regs.getByte(0), out)
                  case 7 => codec.asInstanceOf[MessagePackCodec[Char]].encodeValue(regs.getChar(0), out)
                  case 8 => codec.asInstanceOf[MessagePackCodec[Short]].encodeValue(regs.getShort(0), out)
                  case _ => codec.asInstanceOf[MessagePackCodec[Unit]].encodeValue((), out)
                }
              }
            }
          }
        }
      } else if (typeId.isEither) {
        val leftValueReflect  = cases(0).value.asRecord.get.fields(0).value
        val rightValueReflect = cases(1).value.asRecord.get.fields(0).value
        D.instance(leftValueReflect.metadata).zip(D.instance(rightValueReflect.metadata)).map {
          case (leftValueCodec, rightValueCodec) =>
            new MessagePackCodec[A] {
              private val discriminator = variantBinding.discriminator
              private val leftCodec     = leftValueCodec.asInstanceOf[MessagePackCodec[Any]]
              private val rightCodec    = rightValueCodec.asInstanceOf[MessagePackCodec[Any]]

              def decodeValue(in: MessagePackReader): A = {
                in.enterNested()
                try {
                  val mapSize = in.readMapHeader()
                  if (mapSize != 1) error(s"Expected Either map of 1, got: $mapSize")
                  val key = in.readString()
                  if (key == "left") {
                    try new Left(leftCodec.decodeValue(in)).asInstanceOf[A]
                    catch {
                      case err if NonFatal(err) => error(new DynamicOptic.Node.Case("Left"), err)
                    }
                  } else if (key == "right") {
                    try new Right(rightCodec.decodeValue(in)).asInstanceOf[A]
                    catch {
                      case err if NonFatal(err) => error(new DynamicOptic.Node.Case("Right"), err)
                    }
                  } else error(s"Expected 'left' or 'right', got: $key")
                } finally in.exitNested()
              }

              def encodeValue(value: A, out: MessagePackWriter): Unit = {
                val idx = discriminator.discriminate(value)
                out.writeMapHeader(1)
                if (idx == 0) {
                  out.writeString("left")
                  leftCodec.encodeValue(value.asInstanceOf[Left[?, ?]].value, out)
                } else {
                  out.writeString("right")
                  rightCodec.encodeValue(value.asInstanceOf[Right[?, ?]].value, out)
                }
              }
            }
        }
      } else
        Lazy {
          val len    = cases.length
          val codecs = new Array[MessagePackCodec[?]](len)
          var idx    = 0
          while (idx < len) {
            codecs(idx) = D.instance(cases(idx).value.metadata).force
            idx += 1
          }
          new MessagePackCodec[A] {
            private val discriminator = variantBinding.discriminator
            private val caseCodecs    = codecs

            def decodeValue(in: MessagePackReader): A = {
              in.enterNested()
              try {
                val len = in.readArrayHeader()
                if (len != 2) error(s"Expected variant array of 2, got: $len")
                val idx = in.readIntValue()
                if (idx >= 0 && idx < caseCodecs.length) {
                  try caseCodecs(idx).asInstanceOf[MessagePackCodec[A]].decodeValue(in)
                  catch {
                    case err if NonFatal(err) => error(new DynamicOptic.Node.Case(cases(idx).name), err)
                  }
                } else error(s"Expected variant index from 0 to ${caseCodecs.length - 1}, got $idx")
              } finally in.exitNested()
            }

            def encodeValue(value: A, out: MessagePackWriter): Unit = {
              val idx = discriminator.discriminate(value)
              out.writeArrayHeader(2)
              out.writeInt(idx)
              caseCodecs(idx).asInstanceOf[MessagePackCodec[A]].encodeValue(value, out)
            }
          }
        }
    } else binding.asInstanceOf[BindingInstance[MessagePackCodec, ?, A]].instance
  }.asInstanceOf[Lazy[MessagePackCodec[A]]]

  override def deriveSequence[F[_, _], C[_], A](
    element: Reflect[F, A],
    typeId: TypeId[C[A]],
    binding: Binding.Seq[C, A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[C[A]],
    examples: Seq[C[A]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[MessagePackCodec[C[A]]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      val seqBinding = binding.asInstanceOf[Binding.Seq[Col, Elem]]
      D.instance(element.metadata).map { codec =>
        new MessagePackCodec[Col[Elem]] {
          private val deconstructor                     = seqBinding.deconstructor
          private val constructor                       = seqBinding.constructor
          private val elementCodec                      = codec.asInstanceOf[MessagePackCodec[Elem]]
          private implicit val classTag: ClassTag[Elem] = element.typeId.classTag.asInstanceOf[ClassTag[Elem]]

          def decodeValue(in: MessagePackReader): Col[Elem] = {
            in.enterNested()
            try {
              val size    = in.readArrayHeader()
              val builder = constructor.newBuilder[Elem](Math.min(size, InitialContainerCapacity))
              var idx     = 0
              while (idx < size) {
                try constructor.add(builder, elementCodec.decodeValue(in))
                catch {
                  case err if NonFatal(err) => error(new DynamicOptic.Node.AtIndex(idx), err)
                }
                idx += 1
              }
              constructor.result[Elem](builder)
            } finally in.exitNested()
          }

          def encodeValue(value: Col[Elem], out: MessagePackWriter): Unit = {
            val size = deconstructor.size(value)
            out.writeArrayHeader(size)
            val it = deconstructor.deconstruct(value)
            while (it.hasNext) elementCodec.encodeValue(it.next(), out)
          }
        }
      }
    } else binding.asInstanceOf[BindingInstance[MessagePackCodec, ?, C[A]]].instance
  }.asInstanceOf[Lazy[MessagePackCodec[C[A]]]]

  override def deriveMap[F[_, _], M[_, _], K, V](
    key: Reflect[F, K],
    value: Reflect[F, V],
    typeId: TypeId[M[K, V]],
    binding: Binding.Map[M, K, V],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[M[K, V]],
    examples: Seq[M[K, V]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[MessagePackCodec[M[K, V]]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      val mapBinding = binding.asInstanceOf[Binding.Map[Map, Key, Value]]
      D.instance(key.metadata).zip(D.instance(value.metadata)).map { case (codec1, codec2) =>
        new MessagePackCodec[Map[Key, Value]] {
          private val deconstructor = mapBinding.deconstructor
          private val constructor   = mapBinding.constructor
          private val keyCodec      = codec1.asInstanceOf[MessagePackCodec[Key]]
          private val valueCodec    = codec2.asInstanceOf[MessagePackCodec[Value]]
          private val keyReflect    = key.asInstanceOf[Reflect.Bound[Key]]

          def decodeValue(in: MessagePackReader): Map[Key, Value] = {
            in.enterNested()
            try {
              val size    = in.readMapHeader()
              val builder = constructor.newObjectBuilder[Key, Value](Math.min(size, InitialContainerCapacity))
              var idx     = 0
              while (idx < size) {
                val k =
                  try keyCodec.decodeValue(in)
                  catch {
                    case err if NonFatal(err) => error(new DynamicOptic.Node.AtIndex(idx), err)
                  }
                val v =
                  try valueCodec.decodeValue(in)
                  catch {
                    case err if NonFatal(err) =>
                      error(new DynamicOptic.Node.AtMapKey(keyReflect.toDynamicValue(k)), err)
                  }
                constructor.addObject(builder, k, v)
                idx += 1
              }
              constructor.resultObject[Key, Value](builder)
            } finally in.exitNested()
          }

          def encodeValue(value: Map[Key, Value], out: MessagePackWriter): Unit = {
            val size = deconstructor.size(value)
            out.writeMapHeader(size)
            val it = deconstructor.deconstruct(value)
            while (it.hasNext) {
              val kv = it.next()
              keyCodec.encodeValue(deconstructor.getKey(kv), out)
              valueCodec.encodeValue(deconstructor.getValue(kv), out)
            }
          }
        }
      }
    } else binding.asInstanceOf[BindingInstance[MessagePackCodec, ?, M[K, V]]].instance
  }.asInstanceOf[Lazy[MessagePackCodec[M[K, V]]]]

  override def deriveDynamic[F[_, _]](
    binding: Binding.Dynamic,
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[DynamicValue],
    examples: Seq[DynamicValue]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[MessagePackCodec[DynamicValue]] =
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy(dynamicValueCodec)
    else binding.asInstanceOf[BindingInstance[MessagePackCodec, ?, DynamicValue]].instance

  /**
   * Derives the codec of a wrapper type, such as a schema made with
   * `transform`: it writes the wrapped value with the wrapped type's codec and
   * adds `.wrapped` to the path of a decoding error.
   */
  def deriveWrapper[F[_, _], A, B](
    wrapped: Reflect[F, B],
    typeId: TypeId[A],
    binding: Binding.Wrapper[A, B],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[MessagePackCodec[A]] =
    if (binding.isInstanceOf[Binding[?, ?]]) {
      val wrapperBinding = binding.asInstanceOf[Binding.Wrapper[A, B]]
      D.instance(wrapped.metadata).map { codec =>
        new MessagePackCodec[A] {
          private val wrap         = wrapperBinding.wrap
          private val unwrap       = wrapperBinding.unwrap
          private val wrappedCodec = codec

          def decodeValue(in: MessagePackReader): A =
            try wrap(wrappedCodec.decodeValue(in))
            catch {
              case err if NonFatal(err) => error(DynamicOptic.Node.Wrapped, err)
            }

          def encodeValue(value: A, out: MessagePackWriter): Unit = wrappedCodec.encodeValue(unwrap(value), out)
        }
      }
    } else binding.asInstanceOf[BindingInstance[MessagePackCodec, ?, A]].instance

  override def instanceOverrides: IndexedSeq[InstanceOverride] = {
    recursiveRecordCache.remove()
    super.instanceOverrides
  }

  /**
   * Stands for an element type in the casts inside derived codecs; not meant
   * for user code.
   */
  type Elem

  /**
   * Stands for a map key type in the casts inside derived codecs; not meant for
   * user code.
   */
  type Key

  /**
   * Stands for a map value type in the casts inside derived codecs; not meant
   * for user code.
   */
  type Value

  /**
   * Stands for a collection type in the casts inside derived codecs; not meant
   * for user code.
   */
  type Col[_]

  /**
   * Stands for a map type in the casts inside derived codecs; not meant for
   * user code.
   */
  type Map[_, _]

  /**
   * Stands for a type class in the casts inside derived codecs; not meant for
   * user code.
   */
  type TC[_]

  private val InitialContainerCapacity = 16

  /**
   * The next size of a full array of `size` elements that will hold `declared`
   * of them. Arrays grow as elements are read, so that nested containers cannot
   * each allocate for the length that their header claims.
   */
  private def grownCapacity(size: Int, declared: Int): Int = Math.min(size.toLong << 1, declared.toLong).toInt

  private def getDefaultValue[F[_, _], A](fieldReflect: Reflect[F, A]): Option[?] =
    fieldReflect.asInstanceOf[Reflect[Binding, A]].getDefaultValue

  private val recursiveRecordCache =
    new ThreadLocal[java.util.HashMap[TypeId[?], Array[FieldInfo]]] {
      override def initialValue: java.util.HashMap[TypeId[?], Array[FieldInfo]] = new java.util.HashMap
    }

  private val dynamicValueCodec: MessagePackCodec[DynamicValue] =
    new MessagePackCodec[DynamicValue] {
      def decodeValue(in: MessagePackReader): DynamicValue = decodeDynamic(in)

      def encodeValue(value: DynamicValue, out: MessagePackWriter): Unit = encodeDynamic(value, out)

      private def decodeDynamic(in: MessagePackReader): DynamicValue = {
        in.enterNested()
        try {
          val pairLen = in.readArrayHeader()
          if (pairLen != 2) error(s"Expected DynamicValue array of 2, got: $pairLen")
          val tag = in.readString()
          tag match {
            case "Record" =>
              val len = in.readArrayHeader()
              if (len > in.remaining / 2) error(s"Record length $len exceeds remaining bytes ${in.remaining}")
              in.enterNested()
              try {
                var fields = new Array[(String, DynamicValue)](Math.min(len, InitialContainerCapacity))
                var i      = 0
                while (i < len) {
                  val fieldLen = in.readArrayHeader()
                  if (fieldLen != 2) error(s"Expected DynamicValue field array of 2, got: $fieldLen")
                  val name  = in.readString()
                  val value = decodeDynamic(in)
                  if (i == fields.length) fields = java.util.Arrays.copyOf(fields, grownCapacity(i, len))
                  fields(i) = (name, value)
                  i += 1
                }
                new DynamicValue.Record(Chunk.fromArray(fields))
              } finally in.exitNested()
            case "Variant" =>
              val len = in.readArrayHeader()
              if (len != 2) error(s"Expected DynamicValue variant array of 2, got: $len")
              val caseName = in.readString()
              val value    = decodeDynamic(in)
              new DynamicValue.Variant(caseName, value)
            case "Sequence" =>
              val len = in.readArrayHeader()
              if (len > in.remaining) error(s"Sequence length $len exceeds remaining bytes ${in.remaining}")
              in.enterNested()
              try {
                var elements = new Array[DynamicValue](Math.min(len, InitialContainerCapacity))
                var i        = 0
                while (i < len) {
                  val element = decodeDynamic(in)
                  if (i == elements.length) elements = java.util.Arrays.copyOf(elements, grownCapacity(i, len))
                  elements(i) = element
                  i += 1
                }
                new DynamicValue.Sequence(Chunk.fromArray(elements))
              } finally in.exitNested()
            case "Map" =>
              val len = in.readArrayHeader()
              if (len > in.remaining / 2) error(s"Map length $len exceeds remaining bytes ${in.remaining}")
              in.enterNested()
              try {
                var entries = new Array[(DynamicValue, DynamicValue)](Math.min(len, InitialContainerCapacity))
                var i       = 0
                while (i < len) {
                  val entryLen = in.readArrayHeader()
                  if (entryLen != 2) error(s"Expected DynamicValue entry array of 2, got: $entryLen")
                  val entry = (decodeDynamic(in), decodeDynamic(in))
                  if (i == entries.length) entries = java.util.Arrays.copyOf(entries, grownCapacity(i, len))
                  entries(i) = entry
                  i += 1
                }
                new DynamicValue.Map(Chunk.fromArray(entries))
              } finally in.exitNested()
            case "Null" =>
              in.readNil()
              DynamicValue.Null
            case other =>
              new DynamicValue.Primitive(decodePrimitive(other, in))
          }
        } finally in.exitNested()
      }

      private def decodePrimitive(tag: String, in: MessagePackReader): PrimitiveValue = tag match {
        case "Unit" =>
          in.readNil()
          PrimitiveValue.Unit
        case "Boolean"        => new PrimitiveValue.Boolean(in.readBoolean())
        case "Byte"           => new PrimitiveValue.Byte(byteCodec.decodeValue(in))
        case "Short"          => new PrimitiveValue.Short(shortCodec.decodeValue(in))
        case "Int"            => new PrimitiveValue.Int(intCodec.decodeValue(in))
        case "Long"           => new PrimitiveValue.Long(longCodec.decodeValue(in))
        case "Float"          => new PrimitiveValue.Float(floatCodec.decodeValue(in))
        case "Double"         => new PrimitiveValue.Double(doubleCodec.decodeValue(in))
        case "Char"           => new PrimitiveValue.Char(charCodec.decodeValue(in))
        case "String"         => new PrimitiveValue.String(stringCodec.decodeValue(in))
        case "BigInt"         => new PrimitiveValue.BigInt(bigIntCodec.decodeValue(in))
        case "BigDecimal"     => new PrimitiveValue.BigDecimal(bigDecimalCodec.decodeValue(in))
        case "DayOfWeek"      => new PrimitiveValue.DayOfWeek(dayOfWeekCodec.decodeValue(in))
        case "Duration"       => new PrimitiveValue.Duration(durationCodec.decodeValue(in))
        case "Instant"        => new PrimitiveValue.Instant(instantCodec.decodeValue(in))
        case "LocalDate"      => new PrimitiveValue.LocalDate(localDateCodec.decodeValue(in))
        case "LocalDateTime"  => new PrimitiveValue.LocalDateTime(localDateTimeCodec.decodeValue(in))
        case "LocalTime"      => new PrimitiveValue.LocalTime(localTimeCodec.decodeValue(in))
        case "Month"          => new PrimitiveValue.Month(monthCodec.decodeValue(in))
        case "MonthDay"       => new PrimitiveValue.MonthDay(monthDayCodec.decodeValue(in))
        case "OffsetDateTime" => new PrimitiveValue.OffsetDateTime(offsetDateTimeCodec.decodeValue(in))
        case "OffsetTime"     => new PrimitiveValue.OffsetTime(offsetTimeCodec.decodeValue(in))
        case "Period"         => new PrimitiveValue.Period(periodCodec.decodeValue(in))
        case "Year"           => new PrimitiveValue.Year(yearCodec.decodeValue(in))
        case "YearMonth"      => new PrimitiveValue.YearMonth(yearMonthCodec.decodeValue(in))
        case "ZoneId"         => new PrimitiveValue.ZoneId(zoneIdCodec.decodeValue(in))
        case "ZoneOffset"     => new PrimitiveValue.ZoneOffset(zoneOffsetCodec.decodeValue(in))
        case "ZonedDateTime"  => new PrimitiveValue.ZonedDateTime(zonedDateTimeCodec.decodeValue(in))
        case "Currency"       => new PrimitiveValue.Currency(currencyCodec.decodeValue(in))
        case "UUID"           => new PrimitiveValue.UUID(uuidCodec.decodeValue(in))
        case other            => error(s"Unknown DynamicValue type: $other")
      }

      private def writeTagged(out: MessagePackWriter, tag: String)(payload: => Unit): Unit = {
        out.writeArrayHeader(2)
        out.writeString(tag)
        payload
      }

      private def encodeDynamic(value: DynamicValue, out: MessagePackWriter): Unit = value match {
        case p: DynamicValue.Primitive => encodePrimitive(p.value, out)
        case r: DynamicValue.Record    =>
          writeTagged(out, "Record") {
            val fields = r.fields
            val len    = fields.length
            out.writeArrayHeader(len)
            var i = 0
            while (i < len) {
              val (k, v) = fields(i)
              out.writeArrayHeader(2)
              out.writeString(k)
              encodeDynamic(v, out)
              i += 1
            }
          }
        case v: DynamicValue.Variant =>
          writeTagged(out, "Variant") {
            out.writeArrayHeader(2)
            out.writeString(v.caseNameValue)
            encodeDynamic(v.value, out)
          }
        case s: DynamicValue.Sequence =>
          writeTagged(out, "Sequence") {
            val elements = s.elements
            val len      = elements.length
            out.writeArrayHeader(len)
            var i = 0
            while (i < len) {
              encodeDynamic(elements(i), out)
              i += 1
            }
          }
        case m: DynamicValue.Map =>
          writeTagged(out, "Map") {
            val entries = m.entries
            val len     = entries.length
            out.writeArrayHeader(len)
            var i = 0
            while (i < len) {
              val kv = entries(i)
              out.writeArrayHeader(2)
              encodeDynamic(kv._1, out)
              encodeDynamic(kv._2, out)
              i += 1
            }
          }
        case _: DynamicValue.Null.type =>
          writeTagged(out, "Null")(out.writeNil())
      }

      private def encodePrimitive(p: PrimitiveValue, out: MessagePackWriter): Unit = p match {
        case _: PrimitiveValue.Unit.type  => writeTagged(out, "Unit")(out.writeNil())
        case v: PrimitiveValue.Boolean    => writeTagged(out, "Boolean")(booleanCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Byte       => writeTagged(out, "Byte")(byteCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Short      => writeTagged(out, "Short")(shortCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Int        => writeTagged(out, "Int")(intCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Long       => writeTagged(out, "Long")(longCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Float      => writeTagged(out, "Float")(floatCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Double     => writeTagged(out, "Double")(doubleCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Char       => writeTagged(out, "Char")(charCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.String     => writeTagged(out, "String")(stringCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.BigInt     => writeTagged(out, "BigInt")(bigIntCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.BigDecimal =>
          writeTagged(out, "BigDecimal")(bigDecimalCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.DayOfWeek     => writeTagged(out, "DayOfWeek")(dayOfWeekCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Duration      => writeTagged(out, "Duration")(durationCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Instant       => writeTagged(out, "Instant")(instantCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.LocalDate     => writeTagged(out, "LocalDate")(localDateCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.LocalDateTime =>
          writeTagged(out, "LocalDateTime")(localDateTimeCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.LocalTime      => writeTagged(out, "LocalTime")(localTimeCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Month          => writeTagged(out, "Month")(monthCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.MonthDay       => writeTagged(out, "MonthDay")(monthDayCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.OffsetDateTime =>
          writeTagged(out, "OffsetDateTime")(offsetDateTimeCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.OffsetTime =>
          writeTagged(out, "OffsetTime")(offsetTimeCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Period        => writeTagged(out, "Period")(periodCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Year          => writeTagged(out, "Year")(yearCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.YearMonth     => writeTagged(out, "YearMonth")(yearMonthCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.ZoneId        => writeTagged(out, "ZoneId")(zoneIdCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.ZoneOffset    => writeTagged(out, "ZoneOffset")(zoneOffsetCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.ZonedDateTime =>
          writeTagged(out, "ZonedDateTime")(zonedDateTimeCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.Currency => writeTagged(out, "Currency")(currencyCodec.encodeValue(v.value, out))
        case v: PrimitiveValue.UUID     => writeTagged(out, "UUID")(uuidCodec.encodeValue(v.value, out))
      }
    }
}

private class FieldInfo(
  val span: DynamicOptic.Node.Field,
  val idx: Int,
  val typeTag: Int,
  defaultValue: Option[?],
  isOption: Boolean
) {
  private var codec: MessagePackCodec[?]            = null
  private var _name: String                         = null
  private var offset: RegisterOffset.RegisterOffset = 0
  private var encodedName: Array[Byte]              = null

  def name: String = _name

  def setName(name: String): Unit = {
    this._name = name
    val utf8 = name.getBytes(StandardCharsets.UTF_8)
    val len  = utf8.length
    encodedName = if (len <= 31) {
      val arr = new Array[Byte](1 + len)
      arr(0) = (0xa0 | len).toByte // fixstr header
      System.arraycopy(utf8, 0, arr, 1, len)
      arr
    } else if (len <= 0xff) {
      val arr = new Array[Byte](2 + len)
      arr(0) = 0xd9.toByte // str8
      arr(1) = len.toByte
      System.arraycopy(utf8, 0, arr, 2, len)
      arr
    } else if (len <= 0xffff) {
      val arr = new Array[Byte](3 + len)
      arr(0) = 0xda.toByte // str16
      arr(1) = (len >> 8).toByte
      arr(2) = len.toByte
      System.arraycopy(utf8, 0, arr, 3, len)
      arr
    } else {
      val arr = new Array[Byte](5 + len)
      arr(0) = 0xdb.toByte // str32
      arr(1) = (len >> 24).toByte
      arr(2) = (len >> 16).toByte
      arr(3) = (len >> 8).toByte
      arr(4) = len.toByte
      System.arraycopy(utf8, 0, arr, 5, len)
      arr
    }
  }

  def writeEncodedName(out: MessagePackWriter): Unit = out.writeRaw(encodedName)

  def setCodec(codec: MessagePackCodec[?]): Unit = this.codec = codec

  def setOffset(offset: RegisterOffset.RegisterOffset): Unit = this.offset = offset

  def setMissingValue(regs: Registers, top: RegisterOffset.RegisterOffset): Unit = {
    val offset =
      if (top == 0L) this.offset
      else RegisterOffset.add(this.offset, top)
    if (defaultValue ne None) {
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
    } else if (isOption) regs.setObject(offset, None)
    else throw MessagePackCodecError(span :: Nil, s"Missing field: $_name")
  }

  def readValue(in: MessagePackReader, regs: Registers, top: RegisterOffset.RegisterOffset): Unit = {
    val offset =
      if (top == 0L) this.offset
      else RegisterOffset.add(this.offset, top)
    (typeTag: @switch) match {
      case 0 => regs.setObject(offset, codec.asInstanceOf[MessagePackCodec[AnyRef]].decodeValue(in))
      case 1 => regs.setInt(offset, codec.asInstanceOf[MessagePackCodec[Int]].decodeValue(in))
      case 2 => regs.setLong(offset, codec.asInstanceOf[MessagePackCodec[Long]].decodeValue(in))
      case 3 => regs.setFloat(offset, codec.asInstanceOf[MessagePackCodec[Float]].decodeValue(in))
      case 4 => regs.setDouble(offset, codec.asInstanceOf[MessagePackCodec[Double]].decodeValue(in))
      case 5 => regs.setBoolean(offset, codec.asInstanceOf[MessagePackCodec[Boolean]].decodeValue(in))
      case 6 => regs.setByte(offset, codec.asInstanceOf[MessagePackCodec[Byte]].decodeValue(in))
      case 7 => regs.setChar(offset, codec.asInstanceOf[MessagePackCodec[Char]].decodeValue(in))
      case 8 => regs.setShort(offset, codec.asInstanceOf[MessagePackCodec[Short]].decodeValue(in))
      case _ => codec.asInstanceOf[MessagePackCodec[Unit]].decodeValue(in)
    }
  }

  def writeValue(out: MessagePackWriter, regs: Registers, top: RegisterOffset.RegisterOffset): Unit = {
    val offset =
      if (top == 0L) this.offset
      else RegisterOffset.add(this.offset, top)
    (typeTag: @switch) match {
      case 0 => codec.asInstanceOf[MessagePackCodec[AnyRef]].encodeValue(regs.getObject(offset), out)
      case 1 => codec.asInstanceOf[MessagePackCodec[Int]].encodeValue(regs.getInt(offset), out)
      case 2 => codec.asInstanceOf[MessagePackCodec[Long]].encodeValue(regs.getLong(offset), out)
      case 3 => codec.asInstanceOf[MessagePackCodec[Float]].encodeValue(regs.getFloat(offset), out)
      case 4 => codec.asInstanceOf[MessagePackCodec[Double]].encodeValue(regs.getDouble(offset), out)
      case 5 => codec.asInstanceOf[MessagePackCodec[Boolean]].encodeValue(regs.getBoolean(offset), out)
      case 6 => codec.asInstanceOf[MessagePackCodec[Byte]].encodeValue(regs.getByte(offset), out)
      case 7 => codec.asInstanceOf[MessagePackCodec[Char]].encodeValue(regs.getChar(offset), out)
      case 8 => codec.asInstanceOf[MessagePackCodec[Short]].encodeValue(regs.getShort(offset), out)
      case _ => codec.asInstanceOf[MessagePackCodec[Unit]].encodeValue((), out)
    }
  }
}
