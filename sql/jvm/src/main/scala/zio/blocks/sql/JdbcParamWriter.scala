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

import java.sql.PreparedStatement

/**
 * The [[DbParamWriter]] over a `java.sql.PreparedStatement`. The `java.time`
 * dates and times and `UUID` go through `setObject`, an `Instant` as a UTC
 * `Timestamp`, and a `Duration` as its ISO-8601 text.
 */
private[sql] class JdbcParamWriter(val underlying: PreparedStatement) extends DbParamWriter {

  def setInt(index: Int, value: Int): Unit = underlying.setInt(index, value)

  def setLong(index: Int, value: Long): Unit = underlying.setLong(index, value)

  def setDouble(index: Int, value: Double): Unit = underlying.setDouble(index, value)

  def setFloat(index: Int, value: Float): Unit = underlying.setFloat(index, value)

  def setBoolean(index: Int, value: Boolean): Unit = underlying.setBoolean(index, value)

  def setString(index: Int, value: String): Unit = underlying.setString(index, value)

  override def setJsonb(index: Int, json: String): Unit =
    if (isPostgres) underlying.setObject(index, json, java.sql.Types.OTHER)
    else underlying.setString(index, json)

  private lazy val isPostgres: Boolean =
    try underlying.getConnection.getMetaData.getDatabaseProductName.toLowerCase.contains("postgres")
    catch { case _: Throwable => false }

  def setBigDecimal(index: Int, value: java.math.BigDecimal): Unit = underlying.setBigDecimal(index, value)

  def setBytes(index: Int, value: Array[Byte]): Unit = underlying.setBytes(index, value)

  def setShort(index: Int, value: Short): Unit = underlying.setShort(index, value)

  def setByte(index: Int, value: Byte): Unit = underlying.setByte(index, value)

  def setLocalDate(index: Int, value: java.time.LocalDate): Unit = underlying.setObject(index, value)

  def setLocalDateTime(index: Int, value: java.time.LocalDateTime): Unit = underlying.setObject(index, value)

  def setLocalTime(index: Int, value: java.time.LocalTime): Unit = underlying.setObject(index, value)

  def setInstant(index: Int, value: java.time.Instant): Unit = {
    val utcCal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
    underlying.setTimestamp(index, java.sql.Timestamp.from(value), utcCal)
  }

  def setDuration(index: Int, value: java.time.Duration): Unit = underlying.setString(index, value.toString)

  def setUUID(index: Int, value: java.util.UUID): Unit = underlying.setObject(index, value)

  def setNull(index: Int, sqlType: Int): Unit = underlying.setNull(index, sqlType)

  def setArray(index: Int, elementType: String, elements: IndexedSeq[Any]): Unit = {
    val conn     = underlying.getConnection
    val sqlArray = conn.createArrayOf(elementType, elements.toArray)
    underlying.setArray(index, sqlArray)
  }

  /**
   * Binds a driver-specific value with `Types.OTHER`. PostgreSQL uses this for
   * `PGobject`-based types (jsonb, pgvector, ...), inferring the concrete type
   * from the object itself. The `sqlType` name is metadata for logging/DDL and
   * is validated here so a malformed `Raw` fails early.
   */
  override def setRaw(index: Int, sqlType: String, value: Any): Unit = {
    require(sqlType != null && sqlType.nonEmpty, "DbValue.Raw requires a non-empty SQL type name")
    if (value == null) underlying.setNull(index, java.sql.Types.OTHER)
    else underlying.setObject(index, value, java.sql.Types.OTHER)
  }
}
