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

import java.util.UUID
import scala.compiletime.testing.typeCheckErrors
import zio.http.Path
import zio.test._

/**
 * Opaque fixtures live outside `PathCodecOfSpec` so they are genuinely opaque
 * there; inside their defining scope they are transparent and would just
 * resolve to the primitive instances instead of exercising derivation.
 */
object PathCodecOfFixtures {

  opaque type AccountId = Long
  object AccountId {
    def apply(value: Long): AccountId         = value
    extension (id: AccountId) def value: Long = id
  }

  opaque type TenantId = String
  object TenantId {
    def apply(raw: String): TenantId         = raw
    extension (id: TenantId) def raw: String = id
  }

  opaque type PositiveId = Int
  object PositiveId {
    def apply(value: Int): Either[String, PositiveId] =
      if (value > 0) Right(value) else Left("must be positive")
    extension (id: PositiveId) def value: Int = id
  }

  final case class ShardedId(value: Long) {
    def shard: Long = value % 16
  }

  final case class HiddenId(private val raw: Long) {
    def shard: Long = raw % 16
  }

  /** `PathCodecOfSpec` is outside the scope these two fields are private to. */
  final case class ScopedId(private[PathCodecOfFixtures] val raw: Long) {
    def shard: Long = raw % 16
  }

  final case class ScopedEntry(private[PathCodecOfFixtures] val id: Long, version: Int)
  object ScopedEntry {
    def apply(id: Long): ScopedEntry = new ScopedEntry(id, 1)
  }

  final case class Entry(private val id: Long, version: Int)
  object Entry {
    def apply(id: Long): Entry = new Entry(id, 1)
  }

  /**
   * The private constructor makes the generated `apply(Long)` private, so only
   * `apply(String)` is usable.
   */
  final case class Cents private (amount: Long) {
    def text: String = s"c$amount"
  }
  object Cents {
    def apply(raw: String): Either[String, Cents] =
      raw.stripPrefix("c").toLongOption.map(new Cents(_)).toRight("not an amount")
  }

  /**
   * The generated `apply(Long)` and `apply(String)` are both usable; the
   * field's wins.
   */
  final case class Labelled(value: Long) {
    val label: String = s"id-$value"
  }
  object Labelled {
    def apply(label: String): Labelled = new Labelled(label.stripPrefix("id-").toLong)
  }

  /**
   * The generated `apply(Long)` is package-private and would skip the check.
   */
  final case class Checked private[PathCodecOfFixtures] (value: Long) {
    def text: String = value.toString
  }
  object Checked {
    def apply(raw: String): Either[String, Checked] =
      raw.toLongOption.filter(_ > 0).map(new Checked(_)).toRight("not positive")
  }

  /** A smart constructor whose parameter is not named like the field. */
  final case class Slug(value: String) {
    def shout: String = value.toUpperCase
  }
  object Slug {
    def apply(raw: String): Slug = new Slug(raw.trim)
  }

  /** A `val` accessor with a free name. */
  final class Label(raw: String) {
    val text: String = raw
  }
  object Label {
    def apply(value: String): Label = new Label(value)
  }

  abstract class Numbered[T](val value: T)

  /** The constructor parameter has the name of the inherited accessor. */
  final class Receipt(value: Long) extends Numbered[Long](value) {
    def shard: Long = value % 16
  }
  object Receipt {
    def apply(value: Long): Receipt = new Receipt(value)
  }

  /** As [[Receipt]], with nothing else of the type. */
  final class Stub(value: Long) extends Numbered[Long](value)
  object Stub {
    def apply(value: Long): Stub = new Stub(value)
  }

  opaque type UserId = Long
  object UserId {
    def apply(value: Long): UserId = value
    extension (id: UserId) {
      def shard: Long  = id % 16
      def value: Long  = id
      def bucket: Long = id % 4
    }
  }

  opaque type Ratio = Long
  object Ratio {
    def apply(value: Long): Ratio                            = value
    extension (r: Ratio) def half: Long                      = r / 2
    extension (r: Ratio) def full: Long                      = r
    extension (r: Ratio) private[endpoint] def doubled: Long = r * 2
  }
}

object PathCodecOfSpec extends ZIOSpecDefault {
  import PathCodecOfFixtures.*

  final case class CustomerId(value: UUID)
  final case class OrderId(value: Long) extends AnyVal

  final class NonEmpty private (raw: String) {
    def value: String = raw
  }
  object NonEmpty {
    def apply(value: String): NonEmpty =
      if (value.nonEmpty) new NonEmpty(value) else throw new IllegalArgumentException("empty")
  }

  private val uuid        = UUID.fromString("550e8400-e29b-41d4-a716-446655440000")
  private val customer    = PathCodec.param[CustomerId]("customerId")
  private val order       = PathCodec.param[OrderId]("orderId")
  private val account     = PathCodec.param[AccountId]("accountId")
  private val tenant      = PathCodec.param[TenantId]("tenantId")
  private val positive    = PathCodec.param[PositiveId]("positiveId")
  private val nonEmpty    = PathCodec.param[NonEmpty]("name")
  private val transformed = PathCodec.uuid("customerId").transform(CustomerId(_))(_.value)
  private val combined    = (PathCodec.int("a") / PathCodec.int("b")).transform(identity)(identity)

  def spec: Spec[Any, Nothing] =
    suite("PathCodecOf / PathCodec.param")(
      test("primitive param carries the literal name and type") {
        val codec = PathCodec.param[Int]("id")
        summon[codec.PathVars =:= PathVar["id", Int]]
        assertTrue(codec.decode(Path("/42")) == Right(42), codec.format(42).map(_.render) == Right("/42"))
      },
      test("single-field case class derives from apply + field accessor") {
        summon[customer.PathVars =:= PathVar["customerId", CustomerId]]
        assertTrue(
          customer.decode(Path(s"/$uuid")) == Right(CustomerId(uuid)),
          customer.format(CustomerId(uuid)).map(_.render) == Right(s"/$uuid")
        )
      },
      test("AnyVal wrapper derives from apply + field accessor") {
        assertTrue(
          order.decode(Path("/7")) == Right(OrderId(7)),
          order.format(OrderId(7)).map(_.render) == Right("/7")
        )
      },
      test("opaque type derives from apply + extension accessor") {
        assertTrue(
          account.decode(Path("/9")).map(a => AccountId.value(a)) == Right(9L),
          account.format(AccountId(9L)).map(_.render) == Right("/9")
        )
      },
      test("any accessor name works") {
        assertTrue(
          tenant.decode(Path("/acme")).map(t => TenantId.raw(t)) == Right("acme"),
          tenant.format(TenantId("acme")).map(_.render) == Right("/acme")
        )
      },
      test("fallible apply becomes a parse failure") {
        assertTrue(
          positive.decode(Path("/5")).map(p => PositiveId.value(p)) == Right(5),
          positive.decode(Path("/0")).isLeft,
          positive.format(PositiveId(5).toOption.get).map(_.render) == Right("/5")
        )
      },
      test("throwing apply becomes a parse failure") {
        assertTrue(
          nonEmpty.decode(Path("/bob")).map(_.value) == Right("bob"),
          nonEmpty.decode(Path("/")).isLeft
        )
      },
      test("transform retypes a single capture in the registry") {
        summon[transformed.PathVars =:= PathVar["customerId", CustomerId]]
        assertTrue(
          transformed.decode(Path(s"/$uuid")) == Right(CustomerId(uuid)),
          transformed.format(CustomerId(uuid)).map(_.render) == Right(s"/$uuid")
        )
      },
      test("transform of a multi-capture path keeps the source registry") {
        summon[combined.PathVars =:= (PathVar["a", Int], PathVar["b", Int])]
        assertTrue(combined.decode(Path("/1/2")) == Right((1, 2)))
      },
      test("a case class is formatted through its field, not another method of the same type") {
        val codec = PathCodec.param[ShardedId]("id")
        assertTrue(
          codec.decode(Path("/100")) == Right(ShardedId(100L)),
          codec.format(ShardedId(100L)).map(_.render) == Right("/100")
        )
      },
      test("a case class is formatted through a private or package-private field") {
        val codec       = PathCodec.param[HiddenId]("id")
        val scoped      = PathCodec.param[ScopedId]("id")
        val entry       = PathCodec.param[Entry]("id")
        val scopedEntry = PathCodec.param[ScopedEntry]("id")
        assertTrue(
          codec.decode(Path("/100")) == Right(HiddenId(100L)),
          codec.format(HiddenId(100L)).map(_.render) == Right("/100"),
          scoped.format(ScopedId(100L)).map(_.render) == Right("/100"),
          entry.format(Entry(100L)).map(_.render) == Right("/100"),
          scopedEntry.format(ScopedEntry(100L)).map(_.render) == Right("/100")
        )
      },
      test("a case class field is used whatever the apply parameter is called and whatever other apply fits") {
        val codec    = PathCodec.param[Slug]("slug")
        val labelled = PathCodec.param[Labelled]("id")
        assertTrue(
          codec.decode(Path("/news")) == Right(new Slug("news")),
          codec.format(new Slug("news")).map(_.render) == Right("/news"),
          labelled.decode(Path("/101")) == Right(new Labelled(101L)),
          labelled.decode(Path("/id-101")).isLeft,
          labelled.format(new Labelled(101L)).map(_.render) == Right("/101")
        )
      },
      test("an opaque type uses the extension named like the apply parameter") {
        val codec = PathCodec.param[UserId]("id")
        assertTrue(
          codec.decode(Path("/101")).map(UserId.value(_)) == Right(101L),
          codec.format(UserId(101L)).map(_.render) == Right("/101")
        )
      },
      test("an inherited accessor named like the apply parameter wins") {
        val codec = PathCodec.param[Receipt]("id")
        val stub  = PathCodec.param[Stub]("id")
        assertTrue(
          codec.format(Receipt(101L)).map(_.render) == Right("/101"),
          stub.format(Stub(101L)).map(_.render) == Right("/101")
        )
      },
      test("a freely named val or def of the apply parameter's type is used when the case field has another type") {
        val label = PathCodec.param[Label]("label")
        val cents = PathCodec.param[Cents]("amount")
        assertTrue(
          label.format(Label("abc")).map(_.render) == Right("/abc"),
          cents.decode(Path("/c5")) == Cents("c5"),
          Cents("c5").flatMap(cents.format(_)).map(_.render) == Right("/c5")
        )
      },
      test("a package-private apply is not preferred over a validating public one") {
        val errors: List[scala.compiletime.testing.Error] = typeCheckErrors("""
          zio.blocks.endpoint.PathCodec.param[zio.blocks.endpoint.PathCodecOfFixtures.Checked]("x")
        """)
        assertTrue(errors.exists(_.message.startsWith("Ambiguous PathCodecOf")))
      },
      test("several accessors that fit and none named like the parameter do not compile") {
        // The explicit type avoids a "Recursive value errors needs type" error on Scala 3.10.
        val errors: List[scala.compiletime.testing.Error] = typeCheckErrors("""
          zio.blocks.endpoint.PathCodec.param[zio.blocks.endpoint.PathCodecOfFixtures.Ratio]("x")
        """)
        assertTrue(
          errors.map(_.message) == List(
            "Ambiguous PathCodecOf[zio.blocks.endpoint.PathCodecOfFixtures.Ratio] derivation: several accessors " +
              "return scala.Long and none is named `value` like the `apply` parameter: extension accessor `half`; " +
              "extension accessor `full`. Rename the accessor that returns the value given to `apply` to `value`, " +
              "make the other accessors private, or provide an explicit given " +
              "PathCodecOf[zio.blocks.endpoint.PathCodecOfFixtures.Ratio]."
          )
        )
      },
      test("a type with no apply/accessor fit does not compile") {
        val errors = typeCheckErrors("""
          import zio.blocks.endpoint._
          final class NoFit(val value: String)
          val codec = PathCodec.param[NoFit]("x")
        """)
        assertTrue(errors.nonEmpty)
      },
      test("an apply without an accessor does not compile") {
        val errors = typeCheckErrors("""
          import zio.blocks.endpoint._
          object Fixture {
            opaque type NoAccessor = String
            object NoAccessor {
              def apply(value: String): NoAccessor = value
            }
          }
          import Fixture.*
          val codec = PathCodec.param[NoAccessor]("x")
        """)
        assertTrue(errors.nonEmpty)
      },
      test("multiple apply/accessor fits do not compile") {
        val errors: List[scala.compiletime.testing.Error] = typeCheckErrors("""
          import zio.blocks.endpoint._
          object Fixture {
            opaque type Ambiguous = String
            object Ambiguous {
              def apply(value: String): Ambiguous = value
              def apply(value: Int): Ambiguous = value.toString
              extension (a: Ambiguous) def raw: String = a
              extension (a: Ambiguous) def num: Int = a.length
            }
          }
          import Fixture.*
          val codec = PathCodec.param[Ambiguous]("x")
        """)
        assertTrue(errors.exists(_.message.startsWith("Ambiguous PathCodecOf")))
      }
    )
}
