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

package zio.blocks.config.hocon

/**
 * A sealed trait representing a HOCON value node.
 */
sealed trait HoconValue

/**
 * The [[HoconValue]] cases and [[HoconValue.flatten]].
 */
object HoconValue {

  /**
   * A HOCON object, with its fields by key.
   */
  final case class Obj(fields: Map[String, HoconValue]) extends HoconValue

  /**
   * A HOCON array.
   */
  final case class Arr(elements: Seq[HoconValue]) extends HoconValue

  /**
   * A HOCON string.
   */
  final case class Str(value: String) extends HoconValue

  /**
   * A HOCON number, held as a `Double`.
   */
  final case class Num(value: Double) extends HoconValue

  /**
   * A HOCON boolean.
   */
  final case class Bool(value: Boolean) extends HoconValue

  /**
   * The HOCON `null`; `flatten` leaves it out.
   */
  case object Null extends HoconValue

  /**
   * Flatten a HoconValue into a map of dot-separated key-value pairs. Objects
   * are recursively flattened. Arrays are indexed numerically (e.g. "arr.0",
   * "arr.1"). Null values are omitted.
   */
  def flatten(value: HoconValue): Map[String, String] = {
    val builder = scala.collection.mutable.Map.empty[String, String]
    flattenRec(value, "", builder)
    builder.toMap
  }

  private def flattenRec(
    value: HoconValue,
    prefix: String,
    builder: scala.collection.mutable.Map[String, String]
  ): Unit =
    value match {
      case Obj(fields) =>
        fields.foreach { case (key, v) =>
          val newKey = if (prefix.isEmpty) key else s"$prefix.$key"
          flattenRec(v, newKey, builder)
        }
      case Arr(elements) =>
        elements.zipWithIndex.foreach { case (v, idx) =>
          val newKey = if (prefix.isEmpty) idx.toString else s"$prefix.$idx"
          flattenRec(v, newKey, builder)
        }
      case Str(s) => builder(prefix) = s
      case Num(n) =>
        val s = if (n == n.toLong && !n.isInfinite) n.toLong.toString else n.toString
        builder(prefix) = s
      case Bool(b) => builder(prefix) = b.toString
      case Null    => ()
    }

  /**
   * Deep-merge two HoconValues. When both are Obj, fields are merged
   * recursively with the right side winning on conflicts. Otherwise the right
   * side replaces the left.
   */
  def deepMerge(left: HoconValue, right: HoconValue): HoconValue =
    (left, right) match {
      case (Obj(lf), Obj(rf)) =>
        val merged = rf.foldLeft(lf) { case (acc, (k, rv)) =>
          acc.get(k) match {
            case Some(lv) => acc.updated(k, deepMerge(lv, rv))
            case None     => acc.updated(k, rv)
          }
        }
        Obj(merged)
      case (_, r) => r
    }
}
