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

package zio.blocks.schema

import zio.blocks.schema.binding.{Binding, BindingType}
import zio.blocks.schema.json.JsonWriter
import zio.blocks.typeid.{TypeId, TypeRepr}

/**
 * One of the scalar types that a [[Reflect.Primitive]] node stands for: `Unit`,
 * `Boolean`, the numeric types, `Char`, `String`, the `java.time` types,
 * `java.util.Currency` and `java.util.UUID`. Each case converts its type to and
 * from [[DynamicValue]] and carries a [[Validation]] of its values.
 *
 * `DynamicSchema#check` and the `http-model-schema` query/header codecs check
 * the validation; `fromDynamicValue` and `Reflect#fromDynamicValue` accept
 * values that break it, as do the other schema codecs.
 *
 * @see
 *   [[https://zioblocks.com/reference/schema/reflect/ Reflect]]
 */
sealed trait PrimitiveType[A] {

  /** Returns the binding of a primitive node of this type. */
  def binding: Binding[BindingType.Primitive, A] = new Binding.Primitive[A]

  /**
   * Converts `value` into an `A`, or returns an `ExpectationMismatch` error
   * such as `Expected Int`. `value` must be a `DynamicValue.Primitive`. The
   * numeric types and `Char` also accept a primitive value of one of the other
   * numeric types or `Char` when converting it to this type and back gives the
   * same value; every other type accepts only its own [[PrimitiveValue]] case.
   * Because the JVM conversions saturate or wrap, a few lossy conversions pass
   * that check: a `Float` or `Double` of `2^63` decodes as `Long.MaxValue`, a
   * `Float` of `2^31` as `Int.MaxValue`, `Int.MaxValue` as the `Float` `2^31`,
   * `Long.MaxValue` as the `Float` or `Double` `2^63`, a `Char` of 32768 or
   * more as a negative `Short` (65408 or more as a negative `Byte`), and a
   * negative `Byte` or `Short` as a `Char` of 65408 or 32768 or more (`-1` as
   * `Char.MaxValue`). The validation is not checked.
   *
   * {{{
   * val year = PrimitiveType.Int(Validation.None)
   *
   * val fromLong = year.fromDynamicValue(
   *   DynamicValue.Primitive(PrimitiveValue.Long(2021L))
   * ) // Right(2021)
   * val fromDouble = year.fromDynamicValue(
   *   DynamicValue.Primitive(PrimitiveValue.Double(2021.5))
   * ) // Left(zio.blocks.schema.SchemaError: Expected Int at: .)
   * }}}
   */
  def fromDynamicValue(value: DynamicValue): Either[SchemaError, A] = fromDynamicValue(value, Nil)

  private[schema] def fromDynamicValue(value: DynamicValue, trace: List[DynamicOptic.Node]): Either[SchemaError, A]

  /**
   * Wraps `value` in a `DynamicValue.Primitive` of the matching
   * [[PrimitiveValue]] case.
   */
  def toDynamicValue(value: A): DynamicValue

  /** Returns the type ID of `A`. */
  def typeId: TypeId[A]

  /**
   * Returns the validation of the values of this type, `Validation.None` when
   * there is none.
   */
  def validation: Validation[A]
}

/**
 * Sub-trait of PrimitiveType for numeric types that support arithmetic
 * operations. Provides access to the Scala Numeric type class for the
 * underlying type.
 *
 * This trait is sealed within the PrimitiveType hierarchy - all implementations
 * are the numeric case classes (Byte, Short, Int, Long, Float, Double, BigInt,
 * BigDecimal).
 */
sealed trait NumericPrimitiveType[A] extends PrimitiveType[A] {

  /** Returns the `Numeric` instance of `A`. */
  def numeric: Numeric[A]

  /**
   * Returns a schema whose node is a primitive node of this type, with its
   * validation.
   */
  def schema: Schema[A] = new Schema(
    new Reflect.Primitive(
      this,
      typeId,
      binding
    )
  )

  /** Returns the tag of this numeric type in [[DynamicSchemaExpr]]. */
  def toTag: DynamicSchemaExpr.NumericTypeTag
}

/** The primitive types, one case per Scala or Java type. */
object PrimitiveType {

  /**
   * The primitive type of `Unit`, without validation. It decodes only
   * `PrimitiveValue.Unit`.
   */
  case object Unit extends PrimitiveType[scala.Unit] {

    /** Returns `Validation.None`: `Unit` has no validation. */
    def validation: Validation[scala.Unit] = Validation.None

    /** Returns `DynamicValue.Primitive(PrimitiveValue.Unit)`. */
    def toDynamicValue(value: scala.Unit): DynamicValue = new DynamicValue.Primitive(PrimitiveValue.Unit)

    /** Returns `TypeId.unit`, the type ID of `scala.Unit`. */
    def typeId: TypeId[scala.Unit] = TypeId.unit

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Unit] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.Unit) => new Right(())
        case _                                           => new Left(SchemaError.expectationMismatch(trace, "Expected Unit"))
      }
  }

  /**
   * The primitive type of `Boolean`. Only `Validation.None` is useful as its
   * `validation`: under any other validation, `DynamicSchema#check` rejects
   * every value.
   */
  case class Boolean(validation: Validation[scala.Boolean]) extends PrimitiveType[scala.Boolean] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Boolean(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.Boolean): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.Boolean(value))

    /** Returns `TypeId.boolean`, the type ID of `scala.Boolean`. */
    def typeId: TypeId[scala.Boolean] = TypeId.boolean

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Boolean] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.Boolean(b)) => new Right(b)
        case _                                                 => new Left(SchemaError.expectationMismatch(trace, "Expected Boolean"))
      }
  }

  /**
   * The primitive type of `Byte`. Its `validation` can be a
   * `Validation.Numeric`, such as `Positive` or `Range`.
   */
  case class Byte(validation: Validation[scala.Byte]) extends NumericPrimitiveType[scala.Byte] {

    /**
     * Returns the standard `Numeric[scala.Byte]` instance from the Scala
     * library.
     */
    def numeric: Numeric[scala.Byte] = implicitly[Numeric[scala.Byte]]

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Byte(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.Byte): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Byte(value))

    /** Returns `TypeId.byte`, the type ID of `scala.Byte`. */
    def typeId: TypeId[scala.Byte] = TypeId.byte

    /** Returns `DynamicSchemaExpr.NumericTypeTag.ByteTag`. */
    def toTag: DynamicSchemaExpr.NumericTypeTag = DynamicSchemaExpr.NumericTypeTag.ByteTag

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Byte] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.Byte(b)    => return new Right(b)
            case PrimitiveValue.Short(s)   => if (s.toByte.toShort == s) return new Right(s.toByte)
            case PrimitiveValue.Char(ch)   => if (ch.toByte.toChar == ch) return new Right(ch.toByte)
            case PrimitiveValue.Int(i)     => if (i.toByte.toInt == i) return new Right(i.toByte)
            case PrimitiveValue.Float(f)   => if (f.toByte.toFloat == f) return new Right(f.toByte)
            case PrimitiveValue.Long(l)    => if (l.toByte.toLong == l) return new Right(l.toByte)
            case PrimitiveValue.Double(d)  => if (d.toByte.toDouble == d) return new Right(d.toByte)
            case PrimitiveValue.BigInt(bi) =>
              val b = bi.toByte
              if (scala.BigInt(b) == bi) return new Right(b)
            case PrimitiveValue.BigDecimal(bd) =>
              val b = bd.toByte
              if (scala.BigDecimal(b) == bd) return new Right(b)
            case _ =>
          }
        case _ =>
      }
      new Left(SchemaError.expectationMismatch(trace, "Expected Byte"))
    }
  }

  /**
   * The primitive type of `Short`. Its `validation` can be a
   * `Validation.Numeric`, such as `Positive` or `Range`.
   */
  case class Short(validation: Validation[scala.Short]) extends NumericPrimitiveType[scala.Short] {

    /**
     * Returns the standard `Numeric[scala.Short]` instance from the Scala
     * library.
     */
    def numeric: Numeric[scala.Short] = implicitly[Numeric[scala.Short]]

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Short(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.Short): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Short(value))

    /** Returns `TypeId.short`, the type ID of `scala.Short`. */
    def typeId: TypeId[scala.Short] = TypeId.short

    /** Returns `DynamicSchemaExpr.NumericTypeTag.ShortTag`. */
    def toTag: DynamicSchemaExpr.NumericTypeTag = DynamicSchemaExpr.NumericTypeTag.ShortTag

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Short] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.Short(s)   => return new Right(s)
            case PrimitiveValue.Byte(b)    => return new Right(b.toShort)
            case PrimitiveValue.Char(ch)   => if (ch.toShort.toChar == ch) return new Right(ch.toShort)
            case PrimitiveValue.Int(i)     => if (i.toShort.toInt == i) return new Right(i.toShort)
            case PrimitiveValue.Float(f)   => if (f.toShort.toFloat == f) return new Right(f.toShort)
            case PrimitiveValue.Long(l)    => if (l.toShort.toLong == l) return new Right(l.toShort)
            case PrimitiveValue.Double(d)  => if (d.toShort.toDouble == d) return new Right(d.toShort)
            case PrimitiveValue.BigInt(bi) =>
              val sh = bi.toShort
              if (scala.BigInt(sh) == bi) return new Right(sh)
            case PrimitiveValue.BigDecimal(bd) =>
              val sh = bd.toShort
              if (scala.BigDecimal(sh) == bd) return new Right(sh)
            case _ =>
          }
        case _ =>
      }
      new Left(SchemaError.expectationMismatch(trace, "Expected Short"))
    }
  }

  /**
   * The primitive type of `Int`. Its `validation` can be a
   * `Validation.Numeric`, such as `Positive` or `Range`.
   */
  case class Int(validation: Validation[scala.Int]) extends NumericPrimitiveType[scala.Int] {

    /**
     * Returns the standard `Numeric[scala.Int]` instance from the Scala
     * library.
     */
    def numeric: Numeric[scala.Int] = implicitly[Numeric[scala.Int]]

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Int(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.Int): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Int(value))

    /** Returns `TypeId.int`, the type ID of `scala.Int`. */
    def typeId: TypeId[scala.Int] = TypeId.int

    /** Returns `DynamicSchemaExpr.NumericTypeTag.IntTag`. */
    def toTag: DynamicSchemaExpr.NumericTypeTag = DynamicSchemaExpr.NumericTypeTag.IntTag

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Int] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.Int(i)     => return new Right(i)
            case PrimitiveValue.Byte(b)    => return new Right(b.toInt)
            case PrimitiveValue.Short(s)   => return new Right(s.toInt)
            case PrimitiveValue.Char(ch)   => return new Right(ch.toInt)
            case PrimitiveValue.Float(f)   => if (f.toInt.toFloat == f) return new Right(f.toInt)
            case PrimitiveValue.Long(l)    => if (l.toInt.toLong == l) return new Right(l.toInt)
            case PrimitiveValue.Double(d)  => if (d.toInt.toDouble == d) return new Right(d.toInt)
            case PrimitiveValue.BigInt(bi) =>
              val i = bi.toInt
              if (scala.BigInt(i) == bi) return new Right(i)
            case PrimitiveValue.BigDecimal(bd) =>
              val i = bd.toInt
              if (scala.BigDecimal(i) == bd) return new Right(i)
            case _ =>
          }
        case _ =>
      }
      new Left(SchemaError.expectationMismatch(trace, "Expected Int"))
    }
  }

  /**
   * The primitive type of `Long`. Its `validation` can be a
   * `Validation.Numeric`, such as `Positive` or `Range`.
   */
  case class Long(validation: Validation[scala.Long]) extends NumericPrimitiveType[scala.Long] {

    /**
     * Returns the standard `Numeric[scala.Long]` instance from the Scala
     * library.
     */
    def numeric: Numeric[scala.Long] = implicitly[Numeric[scala.Long]]

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Long(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.Long): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Long(value))

    /** Returns `TypeId.long`, the type ID of `scala.Long`. */
    def typeId: TypeId[scala.Long] = TypeId.long

    /** Returns `DynamicSchemaExpr.NumericTypeTag.LongTag`. */
    def toTag: DynamicSchemaExpr.NumericTypeTag = DynamicSchemaExpr.NumericTypeTag.LongTag

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Long] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.Long(l)    => return new Right(l)
            case PrimitiveValue.Byte(b)    => return new Right(b.toLong)
            case PrimitiveValue.Short(s)   => return new Right(s.toLong)
            case PrimitiveValue.Char(ch)   => return new Right(ch.toLong)
            case PrimitiveValue.Int(i)     => return new Right(i.toLong)
            case PrimitiveValue.Float(f)   => if (f.toLong.toFloat == f) return new Right(f.toLong)
            case PrimitiveValue.Double(d)  => if (d.toLong.toDouble == d) return new Right(d.toLong)
            case PrimitiveValue.BigInt(bi) =>
              val l = bi.toLong
              if (scala.BigInt(l) == bi) return new Right(l)
            case PrimitiveValue.BigDecimal(bd) =>
              val l = bd.toLong
              if (scala.BigDecimal(l) == bd) return new Right(l)
            case _ =>
          }
        case _ =>
      }
      new Left(SchemaError.expectationMismatch(trace, "Expected Long"))
    }
  }

  /**
   * The primitive type of `Float`. Its `validation` can be a
   * `Validation.Numeric`, such as `Positive` or `Range`.
   */
  case class Float(validation: Validation[scala.Float]) extends NumericPrimitiveType[scala.Float] {

    /**
     * Returns the standard `Numeric[scala.Float]` instance from the Scala
     * library.
     */
    def numeric: Numeric[scala.Float] = implicitly[Numeric[scala.Float]]

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Float(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.Float): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Float(value))

    /** Returns `TypeId.float`, the type ID of `scala.Float`. */
    def typeId: TypeId[scala.Float] = TypeId.float

    /** Returns `DynamicSchemaExpr.NumericTypeTag.FloatTag`. */
    def toTag: DynamicSchemaExpr.NumericTypeTag = DynamicSchemaExpr.NumericTypeTag.FloatTag

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Float] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.Float(f)   => return new Right(f)
            case PrimitiveValue.Byte(b)    => return new Right(b.toFloat)
            case PrimitiveValue.Short(s)   => return new Right(s.toFloat)
            case PrimitiveValue.Char(ch)   => return new Right(ch.toFloat)
            case PrimitiveValue.Int(i)     => if (i.toFloat.toInt == i) return new Right(i.toFloat)
            case PrimitiveValue.Double(d)  => if (d.toFloat.toDouble == d) return new Right(d.toFloat)
            case PrimitiveValue.Long(l)    => if (l.toFloat.toLong == l) return new Right(l.toFloat)
            case PrimitiveValue.BigInt(bi) =>
              val f = scala.BigDecimal(bi).toFloat
              if (JsonWriter.toBigDecimal(f).toBigInt == bi) return new Right(f)
            case PrimitiveValue.BigDecimal(bd) =>
              val f = bd.toFloat
              if (scala.BigDecimal(f) == bd) return new Right(f)
            case _ =>
          }
        case _ =>
      }
      Left(SchemaError.expectationMismatch(trace, "Expected Float"))
    }
  }

  /**
   * The primitive type of `Double`. Its `validation` can be a
   * `Validation.Numeric`, such as `Positive` or `Range`.
   */
  case class Double(validation: Validation[scala.Double]) extends NumericPrimitiveType[scala.Double] {

    /**
     * Returns the standard `Numeric[scala.Double]` instance from the Scala
     * library.
     */
    def numeric: Numeric[scala.Double] = implicitly[Numeric[scala.Double]]

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Double(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.Double): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Double(value))

    /** Returns `TypeId.double`, the type ID of `scala.Double`. */
    def typeId: TypeId[scala.Double] = TypeId.double

    /** Returns `DynamicSchemaExpr.NumericTypeTag.DoubleTag`. */
    def toTag: DynamicSchemaExpr.NumericTypeTag = DynamicSchemaExpr.NumericTypeTag.DoubleTag

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Double] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.Double(d)  => return new Right(d)
            case PrimitiveValue.Byte(b)    => return new Right(b.toDouble)
            case PrimitiveValue.Short(s)   => return new Right(s.toDouble)
            case PrimitiveValue.Char(ch)   => return new Right(ch.toDouble)
            case PrimitiveValue.Int(i)     => return new Right(i.toDouble)
            case PrimitiveValue.Float(f)   => return new Right(f.toDouble)
            case PrimitiveValue.Long(l)    => if (l.toDouble.toLong == l) return new Right(l.toDouble)
            case PrimitiveValue.BigInt(bi) =>
              val d = scala.BigDecimal(bi).toDouble
              if (JsonWriter.toBigDecimal(d).toBigInt == bi) return new Right(d)
            case PrimitiveValue.BigDecimal(bd) =>
              val d = bd.toDouble
              if (scala.BigDecimal(d) == bd) return new Right(d)
            case _ =>
          }
        case _ =>
      }
      new Left(SchemaError.expectationMismatch(trace, "Expected Double"))
    }
  }

  /**
   * The primitive type of `Char`. Only `Validation.None` is useful as its
   * `validation`: under any other validation, `DynamicSchema#check` rejects
   * every value.
   */
  case class Char(validation: Validation[scala.Char]) extends PrimitiveType[scala.Char] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Char(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.Char): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Char(value))

    /** Returns `TypeId.char`, the type ID of `scala.Char`. */
    def typeId: TypeId[scala.Char] = TypeId.char

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.Char] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.Char(ch)   => return new Right(ch)
            case PrimitiveValue.Byte(b)    => if (b.toChar.toByte == b) return new Right(b.toChar)
            case PrimitiveValue.Short(s)   => if (s.toChar.toShort == s) return new Right(s.toChar)
            case PrimitiveValue.Int(i)     => if (i.toChar.toInt == i) return new Right(i.toChar)
            case PrimitiveValue.Long(l)    => if (l.toChar.toLong == l) return new Right(l.toChar)
            case PrimitiveValue.Float(f)   => if (f.toChar.toFloat == f) return new Right(f.toChar)
            case PrimitiveValue.Double(d)  => if (d.toChar.toDouble == d) return new Right(d.toChar)
            case PrimitiveValue.BigInt(bi) =>
              val ch = bi.toChar
              if (scala.BigInt(ch) == bi) return new Right(ch)
            case PrimitiveValue.BigDecimal(bd) =>
              val ch = bd.toInt.toChar
              if (scala.BigDecimal(ch) == bd) return new Right(ch)
            case _ =>
          }
        case _ =>
      }
      new Left(SchemaError.expectationMismatch(trace, "Expected Char"))
    }
  }

  /**
   * The primitive type of `String`. Its `validation` can be a
   * `Validation.String`, such as `NonEmpty` or `Length`.
   */
  case class String(validation: Validation[Predef.String]) extends PrimitiveType[Predef.String] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.String(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: Predef.String): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.String(value))

    /** Returns `TypeId.string`, the type ID of `Predef.String`. */
    def typeId: TypeId[Predef.String] = TypeId.string

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, Predef.String] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.String(s)) => new Right(s)
        case _                                                => new Left(SchemaError.expectationMismatch(trace, "Expected String"))
      }
  }

  /**
   * The primitive type of `scala.BigInt`. Its `validation` can be a
   * `Validation.Numeric`, such as `Positive` or `Range`.
   */
  case class BigInt(validation: Validation[scala.BigInt]) extends NumericPrimitiveType[scala.BigInt] {

    /**
     * Returns the standard `Numeric[scala.BigInt]` instance from the Scala
     * library.
     */
    def numeric: Numeric[scala.BigInt] = implicitly[Numeric[scala.BigInt]]

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.BigInt(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: scala.BigInt): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.BigInt(value))

    /** Returns `TypeId.bigInt`, the type ID of `scala.BigInt`. */
    def typeId: TypeId[scala.BigInt] = TypeId.bigInt

    /** Returns `DynamicSchemaExpr.NumericTypeTag.BigIntTag`. */
    def toTag: DynamicSchemaExpr.NumericTypeTag = DynamicSchemaExpr.NumericTypeTag.BigIntTag

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.BigInt] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.BigInt(bi) => return new Right(bi)
            case PrimitiveValue.Byte(b)    => return new Right(scala.BigInt(b))
            case PrimitiveValue.Short(s)   => return new Right(scala.BigInt(s))
            case PrimitiveValue.Char(ch)   => return new Right(scala.BigInt(ch))
            case PrimitiveValue.Int(i)     => return new Right(scala.BigInt(i))
            case PrimitiveValue.Long(l)    => return new Right(scala.BigInt(l))
            case PrimitiveValue.Float(f)   =>
              if (java.lang.Float.isFinite(f)) {
                val bi = JsonWriter.toBigDecimal(f).toBigInt
                if (bi.toFloat == f) return new Right(bi)
              }
            case PrimitiveValue.Double(d) =>
              if (java.lang.Double.isFinite(d)) {
                val bi = JsonWriter.toBigDecimal(d).toBigInt
                if (bi.toDouble == d) return new Right(bi)
              }
            case PrimitiveValue.BigDecimal(bd) =>
              val bi = bd.toBigInt
              if (scala.BigDecimal(bi) == bd) return new Right(bi)
            case _ =>
          }
        case _ =>
      }
      new Left(SchemaError.expectationMismatch(trace, "Expected BigInt"))
    }
  }

  /**
   * The primitive type of `scala.BigDecimal`. Its `validation` can be a
   * `Validation.Numeric`, such as `Positive` or `Range`.
   */
  case class BigDecimal(validation: Validation[scala.BigDecimal]) extends NumericPrimitiveType[scala.BigDecimal] {

    /**
     * Returns the standard `Numeric[scala.BigDecimal]` instance from the Scala
     * library.
     */
    def numeric: Numeric[scala.BigDecimal] = implicitly[Numeric[scala.BigDecimal]]

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.BigDecimal(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: scala.BigDecimal): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.BigDecimal(value))

    /** Returns `TypeId.bigDecimal`, the type ID of `scala.BigDecimal`. */
    def typeId: TypeId[scala.BigDecimal] = TypeId.bigDecimal

    /** Returns `DynamicSchemaExpr.NumericTypeTag.BigDecimalTag`. */
    def toTag: DynamicSchemaExpr.NumericTypeTag = DynamicSchemaExpr.NumericTypeTag.BigDecimalTag

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, scala.BigDecimal] = {
      value match {
        case DynamicValue.Primitive(pv) =>
          pv match {
            case PrimitiveValue.BigDecimal(bd) => return new Right(bd)
            case PrimitiveValue.Byte(b)        => return new Right(scala.BigDecimal(b))
            case PrimitiveValue.Char(ch)       => return new Right(scala.BigDecimal(ch))
            case PrimitiveValue.Short(s)       => return new Right(scala.BigDecimal(s))
            case PrimitiveValue.Int(i)         => return new Right(scala.BigDecimal(i))
            case PrimitiveValue.Float(f)       =>
              if (java.lang.Float.isFinite(f)) return new Right(JsonWriter.toBigDecimal(f))
            case PrimitiveValue.Long(l)   => return new Right(scala.BigDecimal(l))
            case PrimitiveValue.Double(d) =>
              if (java.lang.Double.isFinite(d)) return new Right(JsonWriter.toBigDecimal(d))
            case PrimitiveValue.BigInt(bi) => return new Right(scala.BigDecimal(bi))
            case _                         =>
          }
        case _ =>
      }
      new Left(SchemaError.expectationMismatch(trace, "Expected BigDecimal"))
    }
  }

  /**
   * The primitive type of `java.time.DayOfWeek`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class DayOfWeek(validation: Validation[java.time.DayOfWeek]) extends PrimitiveType[java.time.DayOfWeek] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.DayOfWeek(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.DayOfWeek): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.DayOfWeek(value))

    /** Returns `TypeId.dayOfWeek`, the type ID of `java.time.DayOfWeek`. */
    def typeId: TypeId[java.time.DayOfWeek] = TypeId.dayOfWeek

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.DayOfWeek] = value match {
      case DynamicValue.Primitive(PrimitiveValue.DayOfWeek(d)) => new Right(d)
      case _                                                   => new Left(SchemaError.expectationMismatch(trace, "Expected DayOfWeek"))
    }
  }

  /**
   * The primitive type of `java.time.Duration`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class Duration(validation: Validation[java.time.Duration]) extends PrimitiveType[java.time.Duration] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.Duration(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.Duration): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.Duration(value))

    /** Returns `TypeId.duration`, the type ID of `java.time.Duration`. */
    def typeId: TypeId[java.time.Duration] = TypeId.duration

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.Duration] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.Duration(d)) => new Right(d)
        case _                                                  => new Left(SchemaError.expectationMismatch(trace, "Expected Duration"))
      }
  }

  /**
   * The primitive type of `java.time.Instant`. Only `Validation.None` is useful
   * as its `validation`: under any other validation, `DynamicSchema#check`
   * rejects every value.
   */
  case class Instant(validation: Validation[java.time.Instant]) extends PrimitiveType[java.time.Instant] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Instant(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: java.time.Instant): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.Instant(value))

    /** Returns `TypeId.instant`, the type ID of `java.time.Instant`. */
    def typeId: TypeId[java.time.Instant] = TypeId.instant

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.Instant] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.Instant(i)) => new Right(i)
        case _                                                 => new Left(SchemaError.expectationMismatch(trace, "Expected Instant"))
      }
  }

  /**
   * The primitive type of `java.time.LocalDate`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class LocalDate(validation: Validation[java.time.LocalDate]) extends PrimitiveType[java.time.LocalDate] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.LocalDate(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.LocalDate): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.LocalDate(value))

    /** Returns `TypeId.localDate`, the type ID of `java.time.LocalDate`. */
    def typeId: TypeId[java.time.LocalDate] = TypeId.localDate

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.LocalDate] = value match {
      case DynamicValue.Primitive(PrimitiveValue.LocalDate(d)) => new Right(d)
      case _                                                   => new Left(SchemaError.expectationMismatch(trace, "Expected LocalDate"))
    }
  }

  /**
   * The primitive type of `java.time.LocalDateTime`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class LocalDateTime(validation: Validation[java.time.LocalDateTime])
      extends PrimitiveType[java.time.LocalDateTime] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.LocalDateTime(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.LocalDateTime): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.LocalDateTime(value))

    /**
     * Returns `TypeId.localDateTime`, the type ID of `java.time.LocalDateTime`.
     */
    def typeId: TypeId[java.time.LocalDateTime] = TypeId.localDateTime

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.LocalDateTime] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.LocalDateTime(d)) => new Right(d)
        case _                                                       => new Left(SchemaError.expectationMismatch(trace, "Expected LocalDateTime"))
      }
  }

  /**
   * The primitive type of `java.time.LocalTime`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class LocalTime(validation: Validation[java.time.LocalTime]) extends PrimitiveType[java.time.LocalTime] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.LocalTime(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.LocalTime): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.LocalTime(value))

    /** Returns `TypeId.localTime`, the type ID of `java.time.LocalTime`. */
    def typeId: TypeId[java.time.LocalTime] = TypeId.localTime

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.LocalTime] = value match {
      case DynamicValue.Primitive(PrimitiveValue.LocalTime(t)) => new Right(t)
      case _                                                   => new Left(SchemaError.expectationMismatch(trace, "Expected LocalTime"))
    }
  }

  /**
   * The primitive type of `java.time.Month`. Only `Validation.None` is useful
   * as its `validation`: under any other validation, `DynamicSchema#check`
   * rejects every value.
   */
  case class Month(validation: Validation[java.time.Month]) extends PrimitiveType[java.time.Month] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Month(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: java.time.Month): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.Month(value))

    /** Returns `TypeId.month`, the type ID of `java.time.Month`. */
    def typeId: TypeId[java.time.Month] = TypeId.month

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.Month] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.Month(m)) => new Right(m)
        case _                                               => new Left(SchemaError.expectationMismatch(trace, "Expected Month"))
      }
  }

  /**
   * The primitive type of `java.time.MonthDay`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class MonthDay(validation: Validation[java.time.MonthDay]) extends PrimitiveType[java.time.MonthDay] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.MonthDay(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.MonthDay): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.MonthDay(value))

    /** Returns `TypeId.monthDay`, the type ID of `java.time.MonthDay`. */
    def typeId: TypeId[java.time.MonthDay] = TypeId.monthDay

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.MonthDay] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.MonthDay(m)) => new Right(m)
        case _                                                  => new Left(SchemaError.expectationMismatch(trace, "Expected MonthDay"))
      }
  }

  /**
   * The primitive type of `java.time.OffsetDateTime`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class OffsetDateTime(validation: Validation[java.time.OffsetDateTime])
      extends PrimitiveType[java.time.OffsetDateTime] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.OffsetDateTime(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.OffsetDateTime): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.OffsetDateTime(value))

    /**
     * Returns `TypeId.offsetDateTime`, the type ID of
     * `java.time.OffsetDateTime`.
     */
    def typeId: TypeId[java.time.OffsetDateTime] = TypeId.offsetDateTime

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.OffsetDateTime] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.OffsetDateTime(d)) => new Right(d)
        case _                                                        => new Left(SchemaError.expectationMismatch(trace, "Expected OffsetDateTime"))
      }
  }

  /**
   * The primitive type of `java.time.OffsetTime`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class OffsetTime(validation: Validation[java.time.OffsetTime]) extends PrimitiveType[java.time.OffsetTime] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.OffsetTime(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.OffsetTime): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.OffsetTime(value))

    /** Returns `TypeId.offsetTime`, the type ID of `java.time.OffsetTime`. */
    def typeId: TypeId[java.time.OffsetTime] = TypeId.offsetTime

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.OffsetTime] = value match {
      case DynamicValue.Primitive(PrimitiveValue.OffsetTime(t)) => new Right(t)
      case _                                                    => new Left(SchemaError.expectationMismatch(trace, "Expected OffsetTime"))
    }
  }

  /**
   * The primitive type of `java.time.Period`. Only `Validation.None` is useful
   * as its `validation`: under any other validation, `DynamicSchema#check`
   * rejects every value.
   */
  case class Period(validation: Validation[java.time.Period]) extends PrimitiveType[java.time.Period] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Period(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: java.time.Period): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.Period(value))

    /** Returns `TypeId.period`, the type ID of `java.time.Period`. */
    def typeId: TypeId[java.time.Period] = TypeId.period

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.Period] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.Period(p)) => new Right(p)
        case _                                                => new Left(SchemaError.expectationMismatch(trace, "Expected Period"))
      }
  }

  /**
   * The primitive type of `java.time.Year`. Only `Validation.None` is useful as
   * its `validation`: under any other validation, `DynamicSchema#check` rejects
   * every value.
   */
  case class Year(validation: Validation[java.time.Year]) extends PrimitiveType[java.time.Year] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.Year(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: java.time.Year): DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Year(value))

    /** Returns `TypeId.year`, the type ID of `java.time.Year`. */
    def typeId: TypeId[java.time.Year] = TypeId.year

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.Year] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.Year(y)) => new Right(y)
        case _                                              => new Left(SchemaError.expectationMismatch(trace, "Expected Year"))
      }
  }

  /**
   * The primitive type of `java.time.YearMonth`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class YearMonth(validation: Validation[java.time.YearMonth]) extends PrimitiveType[java.time.YearMonth] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.YearMonth(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.YearMonth): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.YearMonth(value))

    /** Returns `TypeId.yearMonth`, the type ID of `java.time.YearMonth`. */
    def typeId: TypeId[java.time.YearMonth] = TypeId.yearMonth

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.YearMonth] = value match {
      case DynamicValue.Primitive(PrimitiveValue.YearMonth(y)) => new Right(y)
      case _                                                   => new Left(SchemaError.expectationMismatch(trace, "Expected YearMonth"))
    }
  }

  /**
   * The primitive type of `java.time.ZoneId`. Only `Validation.None` is useful
   * as its `validation`: under any other validation, `DynamicSchema#check`
   * rejects every value.
   */
  case class ZoneId(validation: Validation[java.time.ZoneId]) extends PrimitiveType[java.time.ZoneId] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.ZoneId(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: java.time.ZoneId): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.ZoneId(value))

    /** Returns `TypeId.zoneId`, the type ID of `java.time.ZoneId`. */
    def typeId: TypeId[java.time.ZoneId] = TypeId.zoneId

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.ZoneId] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.ZoneId(z)) => new Right(z)
        case _                                                => new Left(SchemaError.expectationMismatch(trace, "Expected ZoneId"))
      }
  }

  /**
   * The primitive type of `java.time.ZoneOffset`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class ZoneOffset(validation: Validation[java.time.ZoneOffset]) extends PrimitiveType[java.time.ZoneOffset] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.ZoneOffset(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.ZoneOffset): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.ZoneOffset(value))

    /** Returns `TypeId.zoneOffset`, the type ID of `java.time.ZoneOffset`. */
    def typeId: TypeId[java.time.ZoneOffset] = TypeId.zoneOffset

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.ZoneOffset] = value match {
      case DynamicValue.Primitive(PrimitiveValue.ZoneOffset(z)) => new Right(z)
      case _                                                    => new Left(SchemaError.expectationMismatch(trace, "Expected ZoneOffset"))
    }
  }

  /**
   * The primitive type of `java.time.ZonedDateTime`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class ZonedDateTime(validation: Validation[java.time.ZonedDateTime])
      extends PrimitiveType[java.time.ZonedDateTime] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.ZonedDateTime(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.time.ZonedDateTime): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.ZonedDateTime(value))

    /**
     * Returns `TypeId.zonedDateTime`, the type ID of `java.time.ZonedDateTime`.
     */
    def typeId: TypeId[java.time.ZonedDateTime] = TypeId.zonedDateTime

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.time.ZonedDateTime] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.ZonedDateTime(z)) => new Right(z)
        case _                                                       => new Left(SchemaError.expectationMismatch(trace, "Expected ZonedDateTime"))
      }
  }

  /**
   * The primitive type of `java.util.UUID`. Only `Validation.None` is useful as
   * its `validation`: under any other validation, `DynamicSchema#check` rejects
   * every value.
   */
  case class UUID(validation: Validation[java.util.UUID]) extends PrimitiveType[java.util.UUID] {

    /**
     * Wraps `value` in `DynamicValue.Primitive(PrimitiveValue.UUID(value))`,
     * without checking `validation`.
     */
    def toDynamicValue(value: java.util.UUID): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.UUID(value))

    /** Returns `TypeId.uuid`, the type ID of `java.util.UUID`. */
    def typeId: TypeId[java.util.UUID] = TypeId.uuid

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.util.UUID] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.UUID(u)) => new Right(u)
        case _                                              => new Left(SchemaError.expectationMismatch(trace, "Expected UUID"))
      }
  }

  /**
   * The primitive type of `java.util.Currency`. Only `Validation.None` is
   * useful as its `validation`: under any other validation,
   * `DynamicSchema#check` rejects every value.
   */
  case class Currency(validation: Validation[java.util.Currency]) extends PrimitiveType[java.util.Currency] {

    /**
     * Wraps `value` in
     * `DynamicValue.Primitive(PrimitiveValue.Currency(value))`, without
     * checking `validation`.
     */
    def toDynamicValue(value: java.util.Currency): DynamicValue =
      new DynamicValue.Primitive(new PrimitiveValue.Currency(value))

    /** Returns `TypeId.currency`, the type ID of `java.util.Currency`. */
    def typeId: TypeId[java.util.Currency] = TypeId.currency

    private[schema] def fromDynamicValue(
      value: DynamicValue,
      trace: List[DynamicOptic.Node]
    ): Either[SchemaError, java.util.Currency] =
      value match {
        case DynamicValue.Primitive(PrimitiveValue.Currency(c)) => new Right(c)
        case _                                                  => new Left(SchemaError.expectationMismatch(trace, "Expected Currency"))
      }
  }

  /**
   * Returns the primitive type, without validation, of `typeId` when it is an
   * opaque type or type alias whose underlying type is a primitive type, or is
   * itself the type ID of a primitive type. Returns `None` otherwise, and for
   * `null`. [[Reflect.Wrapper]] uses it to find the primitive type behind an
   * opaque type.
   */
  def fromTypeId[A](typeId: TypeId[A]): Option[PrimitiveType[A]] = {
    if (typeId eq null) return None
    val underlyingRepr: Option[TypeRepr] =
      if (typeId.isOpaque) typeId.representation
      else if (typeId.isAlias) typeId.aliasedTo
      else None

    underlyingRepr
      .flatMap(typeReprToPrimitiveType)
      .orElse(primitiveTypeByFullName(typeId.fullName)) // typeId may itself be a primitive
      .asInstanceOf[Option[PrimitiveType[A]]]
  }

  private[this] def typeReprToPrimitiveType(repr: TypeRepr): Option[PrimitiveType[?]] = repr match {
    case TypeRepr.Ref(id) => primitiveTypeByFullName(id.fullName).orElse(fromTypeId(id.asInstanceOf[TypeId[Any]]))
    case _                => None
  }

  private[this] def primitiveTypeByFullName(fullName: Predef.String): Option[PrimitiveType[?]] =
    if (fullName == "scala.Unit") Some(PrimitiveType.Unit)
    else if (fullName == "scala.Boolean") Some(PrimitiveType.Boolean(Validation.None))
    else if (fullName == "scala.Byte") Some(PrimitiveType.Byte(Validation.None))
    else if (fullName == "scala.Short") Some(PrimitiveType.Short(Validation.None))
    else if (fullName == "scala.Int") Some(PrimitiveType.Int(Validation.None))
    else if (fullName == "scala.Long") Some(PrimitiveType.Long(Validation.None))
    else if (fullName == "scala.Float") Some(PrimitiveType.Float(Validation.None))
    else if (fullName == "scala.Double") Some(PrimitiveType.Double(Validation.None))
    else if (fullName == "scala.Char") Some(PrimitiveType.Char(Validation.None))
    else if (fullName == "java.lang.String") Some(PrimitiveType.String(Validation.None))
    else if (fullName == "scala.BigInt") Some(PrimitiveType.BigInt(Validation.None))
    else if (fullName == "scala.BigDecimal") Some(PrimitiveType.BigDecimal(Validation.None))
    else if (fullName == "java.util.UUID") Some(PrimitiveType.UUID(Validation.None))
    else if (fullName == "java.util.Currency") Some(PrimitiveType.Currency(Validation.None))
    else if (fullName == "java.time.DayOfWeek") Some(PrimitiveType.DayOfWeek(Validation.None))
    else if (fullName == "java.time.Duration") Some(PrimitiveType.Duration(Validation.None))
    else if (fullName == "java.time.Instant") Some(PrimitiveType.Instant(Validation.None))
    else if (fullName == "java.time.LocalDate") Some(PrimitiveType.LocalDate(Validation.None))
    else if (fullName == "java.time.LocalDateTime") Some(PrimitiveType.LocalDateTime(Validation.None))
    else if (fullName == "java.time.LocalTime") Some(PrimitiveType.LocalTime(Validation.None))
    else if (fullName == "java.time.Month") Some(PrimitiveType.Month(Validation.None))
    else if (fullName == "java.time.MonthDay") Some(PrimitiveType.MonthDay(Validation.None))
    else if (fullName == "java.time.OffsetDateTime") Some(PrimitiveType.OffsetDateTime(Validation.None))
    else if (fullName == "java.time.OffsetTime") Some(PrimitiveType.OffsetTime(Validation.None))
    else if (fullName == "java.time.Period") Some(PrimitiveType.Period(Validation.None))
    else if (fullName == "java.time.Year") Some(PrimitiveType.Year(Validation.None))
    else if (fullName == "java.time.YearMonth") Some(PrimitiveType.YearMonth(Validation.None))
    else if (fullName == "java.time.ZoneId") Some(PrimitiveType.ZoneId(Validation.None))
    else if (fullName == "java.time.ZoneOffset") Some(PrimitiveType.ZoneOffset(Validation.None))
    else if (fullName == "java.time.ZonedDateTime") Some(PrimitiveType.ZonedDateTime(Validation.None))
    else None
}
