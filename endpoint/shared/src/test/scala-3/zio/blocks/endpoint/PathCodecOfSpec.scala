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

  /**
   * A converting `apply` replaces the synthetic one: its parameter is not the
   * field.
   */
  final case class Euros(total: Long) {
    def euros: Long = total / 100
  }
  object Euros {
    def apply(euros: Long): Euros = new Euros(euros * 100)
  }

  final case class HiddenEuros(private val total: Long) {
    def euros: Long = total / 100
  }
  object HiddenEuros {
    def apply(euros: Long): HiddenEuros = new HiddenEuros(euros * 100)
  }

  /** As [[Euros]], but no accessor is named like the `apply` parameter. */
  final case class Pence(total: Long) {
    def pounds: Long = total / 100
  }
  object Pence {
    def apply(sterling: Long): Pence = new Pence(sterling * 100)
  }

  final case class HiddenPence(private val total: Long) {
    def pounds: Long = total / 100
  }
  object HiddenPence {
    def apply(sterling: Long): HiddenPence = new HiddenPence(sterling * 100)
  }

  /** The private field is the only thing to read. */
  final case class Vault(private val secret: Long)
  object Vault {
    def apply(input: Long): Vault = new Vault(input)
  }

  /** A package-private `val` does not compete with the public accessor. */
  final class Stamped(raw: Long) {
    def get: Long                         = raw
    private[endpoint] val createdAt: Long = 0L
  }
  object Stamped {
    def apply(value: Long): Stamped = new Stamped(value)
  }

  /** A package-private accessor named like the parameter is still the one. */
  final class Marked(raw: Long) {
    def shard: Long                   = raw % 16
    private[endpoint] val value: Long = raw
  }
  object Marked {
    def apply(value: Long): Marked = new Marked(value)
  }

  /** A second `apply` whose parameter is not the field type. */
  final case class Cents(amount: Long) {
    def render: String = s"c$amount"
  }
  object Cents {
    def apply(text: String): Cents = new Cents(text.drop(1).toLong)
  }

  /** A `val` accessor with a free name. */
  final class Label(raw: String) {
    val text: String = raw
  }
  object Label {
    def apply(value: String): Label = new Label(value)
  }

  final class Slot(raw: Long) {
    def shard: Long = raw % 16
    val value: Long = raw
  }
  object Slot {
    def apply(value: Long): Slot = new Slot(value)
  }

  /** A multi-field case class picks the field named like the parameter. */
  final case class Pair(other: Long, value: Long)
  object Pair {
    def apply(value: Long): Pair = Pair(0L, value)
  }

  /** A companion method and an extension, neither carrying the other's name. */
  opaque type Code = Long
  object Code {
    def apply(value: Long): Code        = value
    def successor(code: Code): Long     = code + 1
    extension (c: Code) def value: Long = c
  }

  final class Ticket(raw: Long) {
    def shard: Long  = raw % 16
    val value: Long  = raw
    def bucket: Long = raw % 4
  }
  object Ticket {
    def apply(value: Long): Ticket = new Ticket(value)
  }

  trait HasValue[T] {
    def value: T
  }
  final class Invoice(raw: Long) extends HasValue[Long] {
    def shard: Long = raw % 16
    def value: Long = raw
  }
  object Invoice {
    def apply(value: Long): Invoice = new Invoice(value)
  }

  abstract class Numbered[T](val value: T)
  final class Receipt(raw: Long) extends Numbered[Long](raw) {
    def shard: Long = raw % 16
  }
  object Receipt {
    def apply(value: Long): Receipt = new Receipt(value)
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

  opaque type Version = Int
  object Version {
    def apply(number: Int): Option[Version] = if (number > 0) Some(number) else None
    extension (v: Version) def next: Int    = v + 1
    extension (v: Version) def number: Int  = v
  }

  opaque type Ratio = Long
  object Ratio {
    def apply(value: Long): Ratio       = value
    extension (r: Ratio) def half: Long = r / 2
    extension (r: Ratio) def full: Long = r
  }

  final class Parcel(raw: Long) {
    def shard: Long = raw % 16
    def code: Long  = raw
  }
  object Parcel {
    def apply(value: Long): Parcel = new Parcel(value)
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
      test("a case class with a private field is formatted through that field") {
        val codec = PathCodec.param[HiddenId]("id")
        assertTrue(
          codec.decode(Path("/100")) == Right(HiddenId(100L)),
          codec.format(HiddenId(100L)).map(_.render) == Right("/100")
        )
      },
      test("a converting apply is formatted through the accessor named like its parameter") {
        val codec = PathCodec.param[Euros]("amount")
        assertTrue(
          codec.decode(Path("/5")) == Right(new Euros(500L)),
          codec.format(new Euros(500L)).map(_.render) == Right("/5")
        )
      },
      test("a converting apply over a private field uses the accessor named like its parameter") {
        val codec = PathCodec.param[HiddenEuros]("amount")
        assertTrue(
          codec.decode(Path("/5")) == Right(new HiddenEuros(500L)),
          codec.format(new HiddenEuros(500L)).map(_.render) == Right("/5")
        )
      },
      test("a private field is read when nothing else fits, whatever the apply parameter is called") {
        val codec = PathCodec.param[Vault]("id")
        assertTrue(codec.format(Vault(7L)).map(_.render) == Right("/7"))
      },
      test("a converting apply with no accessor named like its parameter does not compile") {
        val visible: List[scala.compiletime.testing.Error] = typeCheckErrors("""
          zio.blocks.endpoint.PathCodec.param[zio.blocks.endpoint.PathCodecOfFixtures.Pence]("x")
        """)
        val hidden: List[scala.compiletime.testing.Error] = typeCheckErrors("""
          zio.blocks.endpoint.PathCodec.param[zio.blocks.endpoint.PathCodecOfFixtures.HiddenPence]("x")
        """)
        def expected(tpe: String) =
          s"Ambiguous PathCodecOf[zio.blocks.endpoint.PathCodecOfFixtures.$tpe] derivation: several accessors " +
            "return scala.Long and none is named `sterling` like the `apply` parameter: member accessor `total`; " +
            "member accessor `pounds`. Rename the accessor that returns the value given to `apply` to `sterling`, " +
            "make the other accessors private, or provide an explicit given " +
            s"PathCodecOf[zio.blocks.endpoint.PathCodecOfFixtures.$tpe]."
        assertTrue(
          visible.map(_.message) == List(expected("Pence")),
          hidden.map(_.message) == List(expected("HiddenPence"))
        )
      },
      test("a plain class uses the accessor named like the apply parameter") {
        val codec = PathCodec.param[Ticket]("id")
        assertTrue(
          codec.decode(Path("/101")).map(_.value) == Right(101L),
          codec.format(Ticket(101L)).map(_.render) == Right("/101")
        )
      },
      test("a method declared before the named accessor is ignored") {
        val codec = PathCodec.param[Invoice]("id")
        assertTrue(codec.format(Invoice(101L)).map(_.render) == Right("/101"))
      },
      test("an inherited accessor named like the apply parameter wins") {
        val codec = PathCodec.param[Receipt]("id")
        assertTrue(codec.format(Receipt(101L)).map(_.render) == Right("/101"))
      },
      test("an opaque type uses the extension named like the apply parameter") {
        val codec = PathCodec.param[UserId]("id")
        assertTrue(
          codec.decode(Path("/101")).map(UserId.value(_)) == Right(101L),
          codec.format(UserId(101L)).map(_.render) == Right("/101")
        )
      },
      test("an Option smart constructor with several extensions uses the named one") {
        val codec = PathCodec.param[Version]("version")
        assertTrue(
          codec.decode(Path("/3")).map(Version.number(_)) == Right(3),
          codec.decode(Path("/0")).isLeft,
          codec.format(Version(3).get).map(_.render) == Right("/3")
        )
      },
      test("val accessors are found, whether freely named or named like the parameter") {
        val label = PathCodec.param[Label]("label")
        val slot  = PathCodec.param[Slot]("slot")
        val pair  = PathCodec.param[Pair]("pair")
        assertTrue(
          label.format(Label("abc")).map(_.render) == Right("/abc"),
          slot.format(Slot(101L)).map(_.render) == Right("/101"),
          pair.format(Pair(101L)).map(_.render) == Right("/101")
        )
      },
      test("a package-private member counts only when it is named like the apply parameter") {
        val stamped = PathCodec.param[Stamped]("id")
        val marked  = PathCodec.param[Marked]("id")
        assertTrue(
          stamped.format(Stamped(101L)).map(_.render) == Right("/101"),
          marked.format(Marked(101L)).map(_.render) == Right("/101")
        )
      },
      test("a companion method of the same shape does not displace the named extension") {
        val codec = PathCodec.param[Code]("code")
        assertTrue(codec.format(Code(101L)).map(_.render) == Right("/101"))
      },
      test("several apply methods that fit do not compile and are all listed") {
        // The explicit type avoids a "Recursive value errors needs type" error on Scala 3.10.
        val errors: List[scala.compiletime.testing.Error] = typeCheckErrors("""
          zio.blocks.endpoint.PathCodec.param[zio.blocks.endpoint.PathCodecOfFixtures.Cents]("x")
        """)
        assertTrue(
          errors.map(_.message) == List(
            "Ambiguous PathCodecOf[zio.blocks.endpoint.PathCodecOfFixtures.Cents] derivation: " +
              "`apply(scala.Long)` with member accessor `amount`; " +
              "`apply(scala.Predef.String)` with member accessor `render`. " +
              "Provide an explicit given PathCodecOf[zio.blocks.endpoint.PathCodecOfFixtures.Cents] to choose one."
          )
        )
      },
      test("several extensions that fit and none named like the parameter do not compile") {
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
      test("several members that fit and none named like the parameter do not compile") {
        val errors: List[scala.compiletime.testing.Error] = typeCheckErrors("""
          zio.blocks.endpoint.PathCodec.param[zio.blocks.endpoint.PathCodecOfFixtures.Parcel]("x")
        """)
        assertTrue(
          errors.map(_.message) == List(
            "Ambiguous PathCodecOf[zio.blocks.endpoint.PathCodecOfFixtures.Parcel] derivation: several accessors " +
              "return scala.Long and none is named `value` like the `apply` parameter: member accessor `shard`; " +
              "member accessor `code`. Rename the accessor that returns the value given to `apply` to `value`, " +
              "make the other accessors private, or provide an explicit given " +
              "PathCodecOf[zio.blocks.endpoint.PathCodecOfFixtures.Parcel]."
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
        val errors = typeCheckErrors("""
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
        assertTrue(errors.nonEmpty)
      }
    )
}
