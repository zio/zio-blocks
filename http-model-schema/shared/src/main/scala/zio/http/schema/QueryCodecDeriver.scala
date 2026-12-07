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

package zio.http.schema

import zio.blocks.chunk.Chunk
import zio.blocks.schema.SchemaError
import zio.http.{QueryParams, QueryParamsBuilder}

/**
 * The [[zio.blocks.schema.derive.Deriver]] behind `DefaultQueryFormat`. It
 * builds the [[QueryCodec]] of a schema with the field and naming rules that
 * `QueryCodec` lists, and throws `UnsupportedOperationException` when a record
 * has a field it cannot encode, such as a nested record or a `Map`. Pass it to
 * `Schema#deriving` to replace the codec of a type with an `instance` override.
 */
object QueryCodecDeriver
    extends ParamCodecDeriver[QueryParams, QueryParamsBuilder, QueryCodec](
      "QueryCodec",
      (name, raw, cause) => QueryParamError.Malformed(name, ParamPrimitiveCodec.truncateEcho(raw), cause).message
    ) {

  protected def fieldKey(fieldName: String): String = fieldName

  protected def readField(input: QueryParams, key: String): Option[Chunk[String]] =
    input.get(key).toOption

  protected def writeField(output: QueryParamsBuilder, key: String, value: String): Unit =
    output.add(key, value)

  /**
   * Scans the entries for `key` without materializing the values `Chunk`: the
   * same first-value-wins rule as [[QueryParams.get]], with no `Option`
   * allocation.
   */
  override protected def readFieldFirst(input: QueryParams, key: String): String = {
    var i = 0
    while (i < input.size) {
      if (input.keyAt(i) == key) {
        if (input.valueCountAt(i) > 0) return input.valueAt(i, 0)
        else return null
      }
      i += 1
    }
    null
  }

  protected def makeCodec[A](
    encodeFn: (A, QueryParamsBuilder) => Unit,
    decodeFn: QueryParams => Either[SchemaError, A]
  ): QueryCodec[A] =
    new QueryCodec[A] with ParamCodecDeriver.Derived {
      def encode(value: A, output: QueryParamsBuilder): Unit = encodeFn(value, output)
      def decode(input: QueryParams): Either[SchemaError, A] = decodeFn(input)
    }

  protected def makeCustomizedCodec[A](
    encodeFn: (A, QueryParamsBuilder) => Unit,
    decodeFn: QueryParams => Either[SchemaError, A]
  ): QueryCodec[A] =
    new QueryCodec[A] with ParamCodecDeriver.Derived with ParamCodecDeriver.Customized {
      def encode(value: A, output: QueryParamsBuilder): Unit = encodeFn(value, output)
      def decode(input: QueryParams): Either[SchemaError, A] = decodeFn(input)
    }

  protected def freshOutput(): QueryParamsBuilder = QueryParamsBuilder.make()

  protected def finishEntries(output: QueryParamsBuilder): Chunk[(String, String)] = {
    val pairs   = output.build().toList
    val builder = Chunk.newBuilder[(String, String)]
    val it      = pairs.iterator
    while (it.hasNext) builder += it.next()
    builder.result()
  }

  protected def syntheticInput(rawValues: Option[Chunk[String]]): QueryParams = {
    val builder = QueryParamsBuilder.make()
    rawValues.foreach { values =>
      var index = 0
      while (index < values.length) {
        builder.add(topLevelKey, values(index))
        index += 1
      }
    }
    builder.build()
  }

  protected def isTopLevelKey(key: String): Boolean = key == topLevelKey
}
