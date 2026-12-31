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

package zio.blocks.config

import zio.blocks.docs.Doc
import zio.blocks.schema._
import zio.blocks.schema.binding._
import zio.blocks.schema.binding.RegisterOffset.RegisterOffset
import zio.blocks.schema.derive.{BindingInstance, Deriver}
import zio.blocks.typeid.TypeId

import scala.annotation.switch
import scala.reflect.ClassTag
import scala.util.control.NonFatal

/**
 * The default [[ConfigDecoderDeriver]], whose sealed-trait discriminator key is
 * `type`. [[ConfigDecoder.derive]] and `Config.load` use it.
 */
object ConfigDecoderDeriver extends ConfigDecoderDeriver("type")

/**
 * Derives a [[ConfigDecoder]] for any type with a `Schema`. Pass a deriver to
 * `Schema#deriving`, or to the two-argument `Config.load`, to change the key
 * that names the case of a sealed trait.
 *
 * The derived decoders read a value at a dot-separated path as follows:
 *
 *   - A record reads each field at `<path>.<field>`. A missing field of a
 *     primitive type takes its default value, or `None` for an `Option`; a
 *     value that is present but invalid is an error even when the field has a
 *     default. A missing sealed trait, or a missing record with two or more
 *     required fields, is an error even when the field is an `Option` or has a
 *     default, a known bug. A missing sequence or map is empty, so an `Option`
 *     of one is `Some` of an empty collection.
 *   - A primitive parses the string at the path. `Boolean` accepts `true` /
 *     `false`, `1` / `0`, `yes` / `no` and `on` / `off`, ignoring case. Most
 *     `java.time` types use their `parse` methods, so a `Duration` is written
 *     like `PT30S`; `Month` and `DayOfWeek` take their name in any case, and
 *     `ZoneId` and `ZoneOffset` use `of`.
 *   - A sealed trait reads the case name at `<path>.<discriminatorKey>` and
 *     decodes that case at `<path>`.
 *   - A sequence reads `<path>.0`, `<path>.1` and so on, up to the first
 *     missing index. When there is no `<path>.0`, it splits the value at
 *     `<path>` on commas and trims each part. A missing or empty value is an
 *     empty sequence, not an error.
 *   - A map takes each first segment after `<path>.` as a key and decodes the
 *     value under it; a missing map is empty.
 *
 * An `Option` of a record decodes to `None` when exactly one of the record's
 * required keys is missing, even if its other keys are set, and fails when two
 * or more are missing, which includes a missing section when the record has two
 * or more required fields. Both are a known bug.
 *
 * {{{
 * import zio.blocks.schema.Schema
 *
 * sealed trait Auth
 * object Auth {
 *   final case class Token(header: String) extends Auth
 *   case object Anonymous                  extends Auth
 *   implicit val schema: Schema[Auth] = Schema.derived
 * }
 *
 * val decoder = Schema[Auth].deriving(ConfigDecoderDeriver.discriminator("mode")).derive
 * val auth    = decoder.decode(ConfigSource.fromMap(Map("auth.mode" -> "Token", "auth.header" -> "X-Api-Key")), "auth")
 * // Right(Token(X-Api-Key))
 * }}}
 *
 * @param discriminatorKey
 *   the key, under a sealed trait's path, that holds the name of its case
 * @see
 *   [[https://zioblocks.com/reference/config/config-decoder/ ConfigDecoder]]
 */
class ConfigDecoderDeriver(val discriminatorKey: String = "type") extends Deriver[ConfigDecoder] {

  private[config] var secretPathCollector: String => Unit = _ => ()

  /**
   * Returns a deriver whose sealed-trait decoders read the case name at
   * `<path>.<key>` instead of `<path>.<discriminatorKey>`.
   */
  def discriminator(key: String): ConfigDecoderDeriver = new ConfigDecoderDeriver(key)

  override def derivePrimitive[A](
    primitiveType: PrimitiveType[A],
    typeId: TypeId[A],
    binding: Binding.Primitive[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  ): Lazy[ConfigDecoder[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy {
      new ConfigDecoder[A] {
        def decode(source: ConfigSource, prefix: String): Either[::[ConfigError], A] =
          source
            .get(prefix)
            .fold[Either[::[ConfigError], A]] {
              defaultValue match {
                case Some(v) => new Right(v)
                case None    => new Left(new ::(ConfigError.MissingKey(prefix, source.sourceId), Nil))
              }
            }(cv => parsePrimitive(primitiveType, cv.value, prefix, source.sourceId))
      }
    }
    else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ConfigDecoder[A]]]

  override def deriveRecord[F[_, _], A](
    fields: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Record[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ConfigDecoder[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy {
      val recordBinding = binding.asInstanceOf[Binding.Record[A]]
      val len           = fields.length
      val fieldInfos    = new Array[ConfigFieldInfo](len)
      var offset        = 0L
      var idx           = 0
      while (idx < len) {
        val field        = fields(idx)
        val fieldReflect = field.value
        fieldInfos(idx) = new ConfigFieldInfo(
          name = field.name,
          defaultValue = getDefaultValue(fieldReflect),
          decoder = D.instance(fieldReflect.metadata).force.asInstanceOf[ConfigDecoder[Any]],
          offset = offset,
          typeTag = Reflect.typeTag(fieldReflect),
          isOptional = fieldReflect.typeId.isOption
        )
        offset = RegisterOffset.add(Reflect.registerOffset(fieldReflect), offset)
        idx += 1
      }

      new ConfigDecoder[A] {
        private val constructor = recordBinding.constructor

        def decode(source: ConfigSource, prefix: String): Either[::[ConfigError], A] = {
          val regs   = Registers(constructor.usedRegisters)
          var errors = List.empty[ConfigError]
          var idx    = 0
          while (idx < fieldInfos.length) {
            val fi       = fieldInfos(idx)
            val fieldKey = if (prefix.isEmpty) fi.name else s"$prefix.${fi.name}"
            fi.decoder.decode(source, fieldKey) match {
              case Right(v) =>
                setRegister(regs, fi.offset, fi.typeTag, v)
              case Left(errs) =>
                if (fi.isOptional) {
                  if (errs.forall(_.isInstanceOf[ConfigError.MissingKey])) {
                    regs.setObject(fi.offset, None)
                  } else {
                    errors = errors ::: errs.toList
                  }
                } else {
                  fi.defaultValue match {
                    case Some(v) if errs.forall(_.isInstanceOf[ConfigError.MissingKey]) =>
                      setRegister(regs, fi.offset, fi.typeTag, v)
                    case _ =>
                      errors = errors ::: errs.toList
                  }
                }
            }
            idx += 1
          }
          errors match {
            case Nil          => new Right(constructor.construct(regs, 0L))
            case head :: Nil  => new Left(new ::(head, Nil))
            case head :: tail =>
              val composite = ConfigError.Composite(new ::(head, tail))
              new Left(new ::(composite, Nil))
          }
        }
      }
    }
    else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ConfigDecoder[A]]]

  override def deriveVariant[F[_, _], A](
    cases: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Variant[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ConfigDecoder[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      if (typeId.isOption) {
        D.instance(cases(1).value.asRecord.get.fields(0).value.metadata).map { innerDecoder =>
          new ConfigDecoder[Option[Any]] {
            private val inner = innerDecoder.asInstanceOf[ConfigDecoder[Any]]

            def decode(source: ConfigSource, prefix: String): Either[::[ConfigError], Option[Any]] =
              inner.decode(source, prefix) match {
                case Right(v)   => new Right(Some(v))
                case Left(errs) =>
                  if (errs.forall(_.isInstanceOf[ConfigError.MissingKey])) new Right(None)
                  else new Left(errs)
              }
          }
        }
      } else {
        Lazy {
          val caseDecoders = cases.map { case_ =>
            (case_.name, D.instance(case_.value.metadata).force.asInstanceOf[ConfigDecoder[A]])
          }
          new ConfigDecoder[A] {
            private val decoderMap = caseDecoders.toMap

            def decode(source: ConfigSource, prefix: String): Either[::[ConfigError], A] = {
              val dk      = discriminatorKey
              val typeKey = if (prefix.isEmpty) dk else s"$prefix.$dk"
              source
                .get(typeKey)
                .fold[Either[::[ConfigError], A]] {
                  new Left(new ::(ConfigError.MissingDiscriminatorKey(prefix, dk), Nil))
                } { cv =>
                  val raw = cv.value
                  decoderMap.get(raw) match {
                    case Some(decoder) => decoder.decode(source, prefix)
                    case None          =>
                      new Left(
                        new ::(
                          ConfigError.UnknownDiscriminator(typeKey, raw, decoderMap.keys.toSeq.sorted),
                          Nil
                        )
                      )
                  }
                }
            }
          }
        }
      }
    } else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ConfigDecoder[A]]]

  override def deriveSequence[F[_, _], C[_], A](
    element: Reflect[F, A],
    typeId: TypeId[C[A]],
    binding: Binding.Seq[C, A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[C[A]],
    examples: Seq[C[A]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ConfigDecoder[C[A]]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      val seqBinding = binding.asInstanceOf[Binding.Seq[Col, Elem]]
      D.instance(element.metadata).map { decoder =>
        new ConfigDecoder[Col[Elem]] {
          private val constructor  = seqBinding.constructor
          private val elemDecoder  = decoder.asInstanceOf[ConfigDecoder[Elem]]
          private val elemClassTag = element.typeId.classTag.asInstanceOf[ClassTag[Elem]]

          def decode(source: ConfigSource, prefix: String): Either[::[ConfigError], Col[Elem]] = {
            var errors   = List.empty[ConfigError]
            val builder  = constructor.newBuilder[Elem](8)(using elemClassTag)
            val allKeys  = source.all(prefix)
            var idx      = 0
            var continue = true
            while (continue) {
              val elemKey   = if (prefix.isEmpty) idx.toString else s"$prefix.$idx"
              val hasKey    = source.get(elemKey).fold(false)(_ => true)
              val hasSubKey = allKeys.keysIterator.exists { k =>
                k == elemKey || k.startsWith(elemKey + ".")
              }
              if (hasKey || hasSubKey) {
                elemDecoder.decode(source, elemKey) match {
                  case Right(v)   => constructor.add(builder, v)
                  case Left(errs) => errors = errors ::: errs.toList
                }
                idx += 1
              } else {
                continue = false
              }
            }
            if (idx == 0 && errors.isEmpty) {
              source.get(prefix).fold(()) { cv =>
                if (cv.value.nonEmpty) {
                  val parts   = cv.value.split(",").map(_.trim)
                  var partIdx = 0
                  while (partIdx < parts.length) {
                    val partSource = ConfigSource.fromMap(Map(prefix -> parts(partIdx)), source.sourceId)
                    elemDecoder.decode(partSource, prefix) match {
                      case Right(v)   => constructor.add(builder, v)
                      case Left(errs) => errors = errors ::: errs.toList
                    }
                    partIdx += 1
                  }
                }
              }
            }
            errors match {
              case head :: tail => new Left(new ::(head, tail))
              case Nil          => new Right(constructor.result(builder))
            }
          }
        }
      }
    } else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ConfigDecoder[C[A]]]]

  override def deriveMap[F[_, _], M[_, _], K, V](
    key: Reflect[F, K],
    value: Reflect[F, V],
    typeId: TypeId[M[K, V]],
    binding: Binding.Map[M, K, V],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[M[K, V]],
    examples: Seq[M[K, V]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ConfigDecoder[M[K, V]]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      val mapBinding = binding.asInstanceOf[Binding.Map[Map, Key, Value]]
      D.instance(key.metadata).zip(D.instance(value.metadata)).map { case (keyDec, valDec) =>
        new ConfigDecoder[Map[Key, Value]] {
          private val constructor  = mapBinding.constructor
          private val keyDecoder   = keyDec.asInstanceOf[ConfigDecoder[Key]]
          private val valueDecoder = valDec.asInstanceOf[ConfigDecoder[Value]]

          def decode(source: ConfigSource, prefix: String): Either[::[ConfigError], Map[Key, Value]] = {
            val all       = source.all(prefix)
            var errors    = List.empty[ConfigError]
            val dotPrefix = if (prefix.isEmpty) "" else s"$prefix."
            val subKeys   = all.keys.flatMap { k =>
              val suffix =
                if (dotPrefix.isEmpty) k
                else if (k.startsWith(dotPrefix)) k.drop(dotPrefix.length)
                else ""
              if (suffix.nonEmpty) {
                val dotIdx = suffix.indexOf('.')
                if (dotIdx < 0) Some(suffix) else Some(suffix.substring(0, dotIdx))
              } else None
            }.toSet
            val builder = constructor.newObjectBuilder[Key, Value](subKeys.size)
            subKeys.foreach { subKey =>
              val keySource = ConfigSource.fromMap(Map(prefix -> subKey), source.sourceId)
              keyDecoder.decode(keySource, prefix) match {
                case Right(k) =>
                  val valKey = if (prefix.isEmpty) subKey else s"$prefix.$subKey"
                  valueDecoder.decode(source, valKey) match {
                    case Right(v)   => constructor.addObject(builder, k, v)
                    case Left(errs) => errors = errors ::: errs.toList
                  }
                case Left(errs) => errors = errors ::: errs.toList
              }
            }
            errors match {
              case head :: tail => new Left(new ::(head, tail))
              case Nil          => new Right(constructor.resultObject(builder))
            }
          }
        }
      }
    } else binding.asInstanceOf[BindingInstance[TC, ?, ?]].instance
  }.asInstanceOf[Lazy[ConfigDecoder[M[K, V]]]]

  override def deriveDynamic[F[_, _]](
    binding: Binding.Dynamic,
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[DynamicValue],
    examples: Seq[DynamicValue]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ConfigDecoder[DynamicValue]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy {
      new ConfigDecoder[DynamicValue] {
        def decode(source: ConfigSource, prefix: String): Either[::[ConfigError], DynamicValue] =
          source.get(prefix).fold[Either[::[ConfigError], DynamicValue]](new Right(DynamicValue.Null)) { cv =>
            new Right(new DynamicValue.Primitive(new PrimitiveValue.String(cv.value)))
          }
      }
    }
    else binding.asInstanceOf[BindingInstance[TC, ?, ?]].instance
  }.asInstanceOf[Lazy[ConfigDecoder[DynamicValue]]]

  override def deriveWrapper[F[_, _], A, B](
    wrapped: Reflect[F, B],
    typeId: TypeId[A],
    binding: Binding.Wrapper[A, B],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[ConfigDecoder[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      val wrapperBinding = binding.asInstanceOf[Binding.Wrapper[A, Wrapped]]
      val recordsSecret  = typeId == TypeId.of[Secret]
      D.instance(wrapped.metadata).map { decoder =>
        new ConfigDecoder[A] {
          private val wrap         = wrapperBinding.wrap
          private val innerDecoder = decoder.asInstanceOf[ConfigDecoder[Wrapped]]

          def decode(source: ConfigSource, prefix: String): Either[::[ConfigError], A] =
            innerDecoder.decode(source, prefix) match {
              case Right(v) =>
                try {
                  val wrapped = wrap(v)
                  if (recordsSecret) secretPathCollector(prefix)
                  new Right(wrapped)
                } catch {
                  case err if NonFatal(err) =>
                    new Left(
                      new ::(
                        ConfigError.InvalidValue(prefix, v.toString, typeId.name, source.sourceId, Some(err)),
                        Nil
                      )
                    )
                }
              case l: Left[?, ?] => l.asInstanceOf[Either[::[ConfigError], A]]
            }
        }
      }
    } else binding.asInstanceOf[BindingInstance[TC, ?, A]].instance
  }.asInstanceOf[Lazy[ConfigDecoder[A]]]

  /**
   * Placeholder for the element type of a sequence, used only to type the casts
   * inside the derivation.
   */
  type Elem

  /**
   * Placeholder for the key type of a map, used only to type the casts inside
   * the derivation.
   */
  type Key

  /**
   * Placeholder for the value type of a map, used only to type the casts inside
   * the derivation.
   */
  type Value

  /**
   * Placeholder for the wrapped type of a wrapper, used only to type the casts
   * inside the derivation.
   */
  type Wrapped

  /**
   * Placeholder for a sequence type, used only to type the casts inside the
   * derivation.
   */
  type Col[_]

  /**
   * Placeholder for a map type, used only to type the casts inside the
   * derivation.
   */
  type Map[_, _]

  /**
   * Placeholder for the type class, used only to type the casts inside the
   * derivation.
   */
  type TC[_]

  private def getDefaultValue[F[_, _], A](reflect: Reflect[F, A]): Option[Any] =
    reflect.asInstanceOf[Reflect[Binding, A]].getDefaultValue

  private def setRegister(regs: Registers, offset: RegisterOffset, typeTag: Int, value: Any): Unit =
    (typeTag: @switch) match {
      case 0 => regs.setObject(offset, value.asInstanceOf[AnyRef])
      case 1 => regs.setInt(offset, value.asInstanceOf[Int])
      case 2 => regs.setLong(offset, value.asInstanceOf[Long])
      case 3 => regs.setFloat(offset, value.asInstanceOf[Float])
      case 4 => regs.setDouble(offset, value.asInstanceOf[Double])
      case 5 => regs.setBoolean(offset, value.asInstanceOf[Boolean])
      case 6 => regs.setByte(offset, value.asInstanceOf[Byte])
      case 7 => regs.setChar(offset, value.asInstanceOf[Char])
      case 8 => regs.setShort(offset, value.asInstanceOf[Short])
      case _ => ()
    }

  private def parsePrimitive[A](
    primitiveType: PrimitiveType[A],
    raw: String,
    path: String,
    sourceId: String
  ): Either[::[ConfigError], A] =
    try {
      val value: Any = primitiveType match {
        case _: PrimitiveType.Unit.type => ()
        case _: PrimitiveType.Boolean   => parseBooleanValue(raw)
        case _: PrimitiveType.Byte      => java.lang.Byte.parseByte(raw)
        case _: PrimitiveType.Short     => java.lang.Short.parseShort(raw)
        case _: PrimitiveType.Int       => java.lang.Integer.parseInt(raw)
        case _: PrimitiveType.Long      => java.lang.Long.parseLong(raw)
        case _: PrimitiveType.Float     => java.lang.Float.parseFloat(raw)
        case _: PrimitiveType.Double    => java.lang.Double.parseDouble(raw)
        case _: PrimitiveType.Char      =>
          if (raw.length == 1) raw.charAt(0)
          else throw new IllegalArgumentException(s"Expected single character, got '$raw'")
        case _: PrimitiveType.String         => raw
        case _: PrimitiveType.BigInt         => BigInt(raw)
        case _: PrimitiveType.BigDecimal     => BigDecimal(raw)
        case _: PrimitiveType.UUID           => java.util.UUID.fromString(raw)
        case _: PrimitiveType.Duration       => java.time.Duration.parse(raw)
        case _: PrimitiveType.Instant        => java.time.Instant.parse(raw)
        case _: PrimitiveType.LocalDate      => java.time.LocalDate.parse(raw)
        case _: PrimitiveType.LocalDateTime  => java.time.LocalDateTime.parse(raw)
        case _: PrimitiveType.LocalTime      => java.time.LocalTime.parse(raw)
        case _: PrimitiveType.OffsetDateTime => java.time.OffsetDateTime.parse(raw)
        case _: PrimitiveType.OffsetTime     => java.time.OffsetTime.parse(raw)
        case _: PrimitiveType.ZonedDateTime  => java.time.ZonedDateTime.parse(raw)
        case _: PrimitiveType.ZoneId         => java.time.ZoneId.of(raw)
        case _: PrimitiveType.ZoneOffset     => java.time.ZoneOffset.of(raw)
        case _: PrimitiveType.Period         => java.time.Period.parse(raw)
        case _: PrimitiveType.Year           => java.time.Year.parse(raw)
        case _: PrimitiveType.YearMonth      => java.time.YearMonth.parse(raw)
        case _: PrimitiveType.Month          => java.time.Month.valueOf(raw.toUpperCase(java.util.Locale.ROOT))
        case _: PrimitiveType.MonthDay       => java.time.MonthDay.parse(raw)
        case _: PrimitiveType.DayOfWeek      => java.time.DayOfWeek.valueOf(raw.toUpperCase(java.util.Locale.ROOT))
        case _: PrimitiveType.Currency       => java.util.Currency.getInstance(raw)
      }
      new Right(value.asInstanceOf[A])
    } catch {
      case e if NonFatal(e) =>
        val expected = primitiveType.getClass.getSimpleName.stripSuffix("$")
        new Left(new ::(ConfigError.InvalidValue(path, raw, expected, sourceId, Some(e)), Nil))
    }

  private def parseBooleanValue(raw: String): Boolean = {
    // Accepts the same words as Flag.Reader.booleanReader, ignoring case:
    // true/false, 1/0, yes/no and on/off.
    val lower = raw.toLowerCase(java.util.Locale.ROOT)
    if (lower == "true" || lower == "1" || lower == "yes" || lower == "on") true
    else if (lower == "false" || lower == "0" || lower == "no" || lower == "off") false
    else throw new IllegalArgumentException(s"Cannot parse '$raw' as Boolean")
  }
}

private[config] class ConfigFieldInfo(
  val name: String,
  val defaultValue: Option[Any],
  val decoder: ConfigDecoder[Any],
  val offset: RegisterOffset,
  val typeTag: Int,
  val isOptional: Boolean
)
