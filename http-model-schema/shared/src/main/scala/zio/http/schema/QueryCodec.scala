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

import zio.http.{QueryParams, QueryParamsBuilder}

/**
 * Encodes a value of type `A` as [[zio.http.QueryParams]] and decodes it back,
 * so a whole case class maps onto a query string in one call. Derive one with
 * `Schema[A].derive(DefaultQueryFormat)`, or extend this class and write
 * `encode` and `decode` by hand.
 *
 * A derived codec writes a record as one parameter per field, named exactly as
 * the field, and matches names exactly when decoding, letter case included. A
 * field can be a primitive, an `Option`, a sequence such as `List` or `Chunk`
 * (one repeated parameter per element), or a wrapper of one of these built with
 * `Schema#transform`. `None` writes nothing, and an absent `Option` or sequence
 * parameter decodes to `None` or an empty sequence. A present but empty value,
 * as in `size=`, is decoded like any other, so an `Option[Int]` field fails on
 * it. A field that is not a sequence reads the first value of its parameter and
 * ignores the rest, and parameters that match no field are ignored. A schema
 * that is not a record uses the single key `value`.
 *
 * `decode` reports failures as a [[zio.blocks.schema.SchemaError]]:
 * `Missing field 'page'` for an absent required parameter, or the
 * [[QueryParamError.Malformed]] message for a value that does not parse. An
 * absent field with a declared default takes that default, including an
 * `Option` or sequence field, and an `Option` or `Maybe` of a sequence decodes
 * all repeated values. Every primitive field encodes and decodes using its
 * canonical string form, including `java.time` types, `java.util.Currency` and
 * `Unit`, and a primitive schema's `Validation` is checked after parsing.
 *
 * Derivation throws `UnsupportedOperationException` for a field of any other
 * shape, such as a nested record, a `Map` or a sealed trait. A top-level
 * `Option` encodes `None` as absent parameters and decodes absent parameters as
 * `None`. A top-level sealed trait, `Map` or `DynamicValue` schema derives, but
 * its codec throws `UnsupportedOperationException` on every `encode` and
 * `decode`.
 *
 * {{{
 * import zio.blocks.schema.Schema
 * import zio.http.QueryParams
 *
 * final case class OrderSearch(status: String, page: Int, size: Option[Int], tags: List[String])
 * object OrderSearch {
 *   implicit val schema: Schema[OrderSearch] = Schema.derived
 * }
 *
 * val codec = Schema[OrderSearch].derive(DefaultQueryFormat)
 *
 * codec.encodeToQueryParams(OrderSearch("open", 2, None, List("gift", "rush"))).encode
 * // status=open&page=2&tags=gift&tags=rush
 * codec.decode(QueryParams.fromEncoded("status=open&page=1&tags=gift"))
 * // Right(OrderSearch(open,1,None,List(gift)))
 * codec.decode(QueryParams.fromEncoded("status=open"))
 * // Left(zio.blocks.schema.SchemaError: Missing field 'page' at: .)
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/http-model/schema-codecs/ HeaderCodec and QueryCodec]]
 */
abstract class QueryCodec[A] extends ParamCodec[QueryParams, QueryParamsBuilder, A] {

  /**
   * Encodes `value` into a new [[zio.http.QueryParams]]. It reuses a per-thread
   * builder when no other call is active on the thread; a nested call made from
   * inside another codec's `encode` gets its own builder, so it cannot clear
   * the outer output.
   */
  final def encodeToQueryParams(value: A): QueryParams = {
    val state = QueryCodec.threadLocalState.get()
    if (state.inUse) {
      val builder = QueryParamsBuilder.make()
      encode(value, builder)
      builder.build()
    } else {
      state.inUse = true
      try {
        val builder = state.builder
        builder.reset()
        encode(value, builder)
        builder.build()
      } finally state.inUse = false
    }
  }
}

/** Holds the per-thread builder that `encodeToQueryParams` reuses. */
object QueryCodec {
  private final class BuilderState {
    val builder: QueryParamsBuilder = QueryParamsBuilder.make()
    var inUse: Boolean              = false
  }

  private val threadLocalState: ThreadLocal[BuilderState] =
    new ThreadLocal[BuilderState] {
      override def initialValue(): BuilderState = new BuilderState
    }
}
