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

package zio.blocks.endpoint

/**
 * Evidence that a single path segment can be decoded as `A` and rendered back.
 *
 * Instances exist for `Boolean`, `Int`, `Long`, `String` and `java.util.UUID`.
 * A single-field case class, an `AnyVal` wrapper, or an opaque type is derived
 * automatically when its companion provides the conventional pair:
 *
 *   - `apply(x: X): A` (or `Either[String, A]` / `Option[A]`), and
 *   - an accessor `a.xxx: X` (a member or an extension method),
 *
 * where `PathCodecOf[X]` exists. A case class with a single field of type `X`
 * is always read through that field, public or private. Otherwise the accessor
 * named like the `apply` parameter is used, or else the only one that fits;
 * several fits do not compile. A private case field, and an inherited,
 * `private[pkg]` or `protected[pkg]` member, count only when named like the
 * parameter. Two `apply` methods that each have an accessor do not compile.
 *
 * So a converting `apply` of the field's own type (say `apply(euros: Long)`
 * storing cents) is formatted with the raw field. Provide a given `PathCodecOf`
 * for such a type.
 *
 * Use [[PathCodec.param]] to build a named codec:
 *
 * {{{
 * final case class CustomerId(value: java.util.UUID)
 *
 * val customer = PathCodec.param[CustomerId]("customerId")
 * }}}
 *
 * For a domain type with validation, provide an explicit instance from its wire
 * representation:
 *
 * {{{
 * final class Email private (val value: String)
 * object Email {
 *   def parse(value: String): Either[String, Email] =
 *     if (value.contains("@")) Right(new Email(value)) else Left("invalid email")
 *
 *   given PathCodecOf[Email] =
 *     PathCodecOf.instance[Email, String](
 *       PathCodecOf.string,
 *       parse,
 *       email => Right(email.value)
 *     )
 * }
 * }}}
 */
trait PathCodecOf[A] {

  /**
   * Builds a codec that captures one path segment under `name` as `A`.
   */
  def apply[N <: String & Singleton](name: N): PathCodec[A] { type PathVars = PathVar[N, A] }
}

object PathCodecOf extends PathCodecOfLowPriority {

  /** A boolean segment. */
  given bool: PathCodecOf[Boolean] =
    new PathCodecOf[Boolean] {
      def apply[N <: String & Singleton](name: N): PathCodec[Boolean] { type PathVars = PathVar[N, Boolean] } =
        PathCodec.bool(name)
    }

  /** An `Int` segment. */
  given int: PathCodecOf[Int] =
    new PathCodecOf[Int] {
      def apply[N <: String & Singleton](name: N): PathCodec[Int] { type PathVars = PathVar[N, Int] } =
        PathCodec.int(name)
    }

  /** A `Long` segment. */
  given long: PathCodecOf[Long] =
    new PathCodecOf[Long] {
      def apply[N <: String & Singleton](name: N): PathCodec[Long] { type PathVars = PathVar[N, Long] } =
        PathCodec.long(name)
    }

  /** A `String` segment. */
  given string: PathCodecOf[String] =
    new PathCodecOf[String] {
      def apply[N <: String & Singleton](name: N): PathCodec[String] { type PathVars = PathVar[N, String] } =
        PathCodec.string(name)
    }

  /** A `java.util.UUID` segment. */
  given uuid: PathCodecOf[java.util.UUID] =
    new PathCodecOf[java.util.UUID] {
      def apply[N <: String & Singleton](
        name: N
      ): PathCodec[java.util.UUID] { type PathVars = PathVar[N, java.util.UUID] } =
        PathCodec.uuid(name)
    }

  /**
   * Builds an instance for `A` from a codec of its wire representation `X` plus
   * the two directions of the mapping. Used by derivation; public so macro
   * expansions can call it from user code.
   */
  def instance[A, X](
    underlying: PathCodecOf[X],
    decode: X => Either[String, A],
    encode: A => Either[String, X]
  ): PathCodecOf[A] =
    new PathCodecOf[A] {
      def apply[N <: String & Singleton](name: N): PathCodec[A] { type PathVars = PathVar[N, A] } =
        underlying
          .apply[N](name)
          .transformOrFail(decode)(encode)
          .asInstanceOf[PathCodec[A] { type PathVars = PathVar[N, A] }]
    }
}

/**
 * Low-priority automatic derivation: explicit givens (including the primitive
 * instances above) always win.
 */
trait PathCodecOfLowPriority {

  /**
   * Derives an instance for a single-field wrapper or an opaque type whose
   * companion has a matching `apply`/accessor pair. Fails to compile with a
   * precise message when no such pair exists or when the fit is ambiguous.
   */
  inline given derived[A]: PathCodecOf[A] = ${ PathCodecOfMacros.derive[A] }
}
