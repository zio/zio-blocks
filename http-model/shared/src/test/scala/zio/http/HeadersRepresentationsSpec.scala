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

package zio.http

import java.util.Locale

import zio.test._
import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe

object HeadersRepresentationsSpec extends HttpModelBaseSpec {

  private def eager(pairs: (String, String)*): Headers =
    Headers(pairs*)

  private def overlay(pairs: (String, String)*): Headers =
    pairs.toList match {
      case Nil             => Headers.empty
      case (name, v) :: tl =>
        tl.foldLeft[Headers](new Overlay(Headers.empty, name.toLowerCase(Locale.ROOT), v)) {
          case (headers, (nextName, nextValue)) => headers.add(nextName, nextValue)
        }
    }

  private def slicedEither(pairs: (String, String)*): Either[String, Headers] = {
    val size         = pairs.length
    val nameOffsets  = new Array[Int](size)
    val nameLengths  = new Array[Int](size)
    val valueOffsets = new Array[Int](size)
    val valueLengths = new Array[Int](size)
    val buffer       = scala.collection.mutable.ArrayBuffer.empty[Byte]

    var i = 0
    pairs.foreach { case (name, value) =>
      val nameBytes  = name.getBytes("UTF-8")
      val valueBytes = value.getBytes("UTF-8")
      nameOffsets(i) = buffer.length
      nameLengths(i) = nameBytes.length
      buffer ++= nameBytes
      valueOffsets(i) = buffer.length
      valueLengths(i) = valueBytes.length
      buffer ++= valueBytes
      i += 1
    }

    Headers.fromSlices(
      IArray.unsafeFromArray(buffer.toArray),
      IArray.unsafeFromArray(nameOffsets),
      IArray.unsafeFromArray(nameLengths),
      IArray.unsafeFromArray(valueOffsets),
      IArray.unsafeFromArray(valueLengths)
    )
  }

  private def sliced(pairs: (String, String)*): Headers =
    slicedEither(pairs*) match {
      case Right(headers) => headers
      case Left(error)    => throw new AssertionError(s"fromSlices failed: $error")
    }

  private def slicedEitherOf(name: String, value: String): Either[String, Headers] = {
    val nameBytes  = name.getBytes("UTF-8")
    val valueBytes = value.getBytes("UTF-8")
    Headers.fromSlices(
      IArray.unsafeFromArray(nameBytes ++ valueBytes),
      IArray(0),
      IArray(nameBytes.length),
      IArray(nameBytes.length),
      IArray(valueBytes.length)
    )
  }

  private def assertSamePairs(left: Headers, right: Headers): TestResult =
    assertTrue(
      left.size == right.size,
      left.toList == right.toList,
      left.toChunk == right.toChunk,
      left == right,
      right == left,
      left.hashCode == right.hashCode
    )

  private val MixedCaseTenantCodec: Header.Codec[String] = new Header.Codec[String] {
    def name: String                              = "X-Tenant-Id"
    def parse(value: String): String | ParseError = value
    def render(value: String): String             = value
  }

  def spec: Spec[TestEnvironment, Any] = suite("HeadersRepresentations")(
    suite("overlay vs eager")(
      test("size, toList, equality and hashCode agree") {
        val pairs = List("Set-Cookie" -> "a=1", "Host" -> "example.com", "set-cookie" -> "b=2")
        assertSamePairs(eager(pairs*), overlay(pairs*))
      },
      test("rawGet returns the first match and rawGetLast the last") {
        val pairs = List("Set-Cookie" -> "a=1", "Host" -> "example.com", "set-cookie" -> "b=2")
        val e     = eager(pairs*)
        val o     = overlay(pairs*)
        assertTrue(
          e.rawGet("SET-COOKIE") == Maybe.present("a=1"),
          o.rawGet("SET-COOKIE") == Maybe.present("a=1"),
          e.rawGetLast("set-cookie") == Maybe.present("b=2"),
          o.rawGetLast("set-cookie") == Maybe.present("b=2"),
          e.rawGet("missing") == Maybe.absent,
          o.rawGet("missing") == Maybe.absent,
          e.rawGetLast("missing") == Maybe.absent,
          o.rawGetLast("missing") == Maybe.absent
        )
      },
      test("rawGetAll returns every match in insertion order") {
        val pairs = List("set-cookie" -> "a=1", "host" -> "example.com", "SET-COOKIE" -> "b=2")
        val e     = eager(pairs*)
        val o     = overlay(pairs*)
        assertTrue(
          e.rawGetAll("set-cookie") == Chunk("a=1", "b=2"),
          o.rawGetAll("set-cookie") == Chunk("a=1", "b=2"),
          e.rawGetAll("missing").isEmpty,
          o.rawGetAll("missing").isEmpty
        )
      },
      test("has and contains are case-insensitive and agree with eager") {
        val e = eager("Content-Type" -> "text/html")
        val o = overlay("Content-Type" -> "text/html")
        assertTrue(
          e.has("CONTENT-TYPE"),
          o.has("CONTENT-TYPE"),
          e.contains("content-type"),
          o.contains("content-type"),
          !e.has("accept"),
          !o.has("accept")
        )
      },
      test("typed get returns the first parseable match") {
        val pairs = List("content-length" -> "100", "content-length" -> "oops", "content-length" -> "300")
        val e     = eager(pairs*)
        val o     = overlay(pairs*)
        assertTrue(
          e.get(Header.ContentLength) == Maybe.present(Header.ContentLength(100L)),
          o.get(Header.ContentLength) == Maybe.present(Header.ContentLength(100L)),
          o.getLast(Header.ContentLength) == Maybe.present(Header.ContentLength(300L))
        )
      },
      test("typed getAll returns all parseable matches") {
        val pairs = List("content-length" -> "100", "content-length" -> "oops", "content-length" -> "300")
        val o     = overlay(pairs*)
        assertTrue(
          o.getAll(Header.ContentLength) == Chunk(Header.ContentLength(100L), Header.ContentLength(300L))
        )
      },
      test("set replaces matches and appends the new value last") {
        val o = overlay("a" -> "1", "b" -> "2", "A" -> "3")
        assertSamePairs(o.set("a", "9"), eager("a" -> "1", "b" -> "2", "A" -> "3").set("a", "9"))
        assertTrue(o.set("a", "9").toList == List("b" -> "2", "a" -> "9"))
      },
      test("remove drops every match and preserves order") {
        val pairs = List("a" -> "1", "b" -> "2", "A" -> "3")
        assertSamePairs(overlay(pairs*).remove("a"), eager(pairs*).remove("a"))
        assertTrue(overlay(pairs*).remove("a").toList == List("b" -> "2"))
      },
      test("++ concatenates both sides") {
        val pairs = List("a" -> "1", "b" -> "2", "A" -> "3")
        val o     = overlay(pairs*)
        assertSamePairs(o ++ eager("c" -> "4"), eager(pairs*) ++ eager("c" -> "4"))
        assertSamePairs(eager("c" -> "4") ++ o, eager("c" -> "4") ++ eager(pairs*))
      },
      test("toString materialises the same rendering as eager") {
        val e = eager("content-type" -> "text/html", "host" -> "example.com")
        val o = overlay("content-type" -> "text/html", "host" -> "example.com")
        assertTrue(o.toString == e.toString)
      }
    ),
    suite("slices")(
      test("matches eager for 0 headers") {
        assertSamePairs(sliced(), eager())
      },
      test("matches eager for 1 header") {
        assertSamePairs(sliced("X-Trace" -> "abc"), eager("X-Trace" -> "abc"))
      },
      test("matches eager for 8 headers with mixed name case") {
        val pairs =
          (1 to 8).toList.map(i => (if (i % 3 == 0) s"X-Header-$i" else s"x-header-$i") -> s"value-$i")
        assertSamePairs(sliced(pairs*), eager(pairs*))
      },
      test("matches eager for 32 headers") {
        val pairs = (1 to 32).toList.map(i => s"x-header-$i" -> s"value-$i")
        assertSamePairs(sliced(pairs*), eager(pairs*))
      },
      test("lowecase, mixed and uppercase lookups agree") {
        val s = sliced("Content-Type" -> "text/html", "X-Trace" -> "abc", "HOST" -> "example.com")
        assertTrue(
          s.rawGet("content-type") == Maybe.present("text/html"),
          s.rawGet("CONTENT-TYPE") == Maybe.present("text/html"),
          s.rawGet("Content-Type") == Maybe.present("text/html"),
          s.rawGet("x-trace") == Maybe.present("abc"),
          s.rawGet("X-TRACE") == Maybe.present("abc"),
          s.rawGet("host") == Maybe.present("example.com"),
          s.has("HOST"),
          s.has("host")
        )
      },
      test("decodes UTF-8 values") {
        val value = "héllo-世界-🚀"
        val s     = sliced("x-utf8" -> value)
        assertTrue(
          s.rawGet("x-utf8") == Maybe.present(value),
          s.toList == List("x-utf8" -> value)
        )
      },
      test("supports empty values") {
        val s = sliced("x-empty" -> "")
        assertTrue(
          s.rawGet("x-empty") == Maybe.present(""),
          s.toList == List("x-empty" -> "")
        )
      },
      test("supports one-byte names") {
        val s = sliced("a" -> "1", "b" -> "2")
        assertTrue(
          s.size == 2,
          s.rawGet("a") == Maybe.present("1"),
          s.rawGet("b") == Maybe.present("2")
        )
      },
      test("handles duplicate names with first-match, last and all") {
        val s = sliced("set-cookie" -> "a=1", "set-cookie" -> "b=2")
        assertTrue(
          s.rawGet("set-cookie") == Maybe.present("a=1"),
          s.rawGetLast("set-cookie") == Maybe.present("b=2"),
          s.rawGetAll("set-cookie") == Chunk("a=1", "b=2")
        )
      },
      test("typed get parses and caches the matched value") {
        val s = sliced("Content-Length" -> "42")
        assertTrue(
          s.get(Header.ContentLength) == Maybe.present(Header.ContentLength(42L)),
          s.get(Header.ContentLength) == Maybe.present(Header.ContentLength(42L))
        )
      },
      test("typed getAll returns every parseable match") {
        val s = sliced("content-length" -> "100", "content-length" -> "oops", "content-length" -> "300")
        assertTrue(
          s.getAll(Header.ContentLength) == Chunk(Header.ContentLength(100L), Header.ContentLength(300L))
        )
      },
      test("add returns an overlay that still reads slices") {
        val s = sliced("a" -> "1").add("b", "2")
        assertTrue(
          s.size == 2,
          s.rawGet("a") == Maybe.present("1"),
          s.rawGet("b") == Maybe.present("2"),
          s.toList == List("a" -> "1", "b" -> "2")
        )
      }
    ),
    suite("fromSlices validation")(
      test("rejects an invalid name") {
        assertTrue(
          slicedEitherOf("bad name", "v").isLeft,
          slicedEitherOf("bad@name", "v").isLeft,
          slicedEitherOf("bad\rname", "v").isLeft
        )
      },
      test("rejects an empty name") {
        assertTrue(slicedEitherOf("", "v") == Left("Header name cannot be empty"))
      },
      test("rejects CR and LF in values") {
        assertTrue(
          slicedEitherOf("x-test", "ok\rInjected: yes") == Left("Header value cannot contain CR or LF"),
          slicedEitherOf("x-test", "ok\nInjected: yes") == Left("Header value cannot contain CR or LF")
        )
      },
      test("rejects NUL and other control characters in values") {
        assertTrue(
          slicedEitherOf("x-test", "ok\u0000hidden") == Left("Header value cannot contain control characters"),
          slicedEitherOf("x-test", "ok\u0001hidden") == Left("Header value cannot contain control characters"),
          slicedEitherOf("x-test", "ok\u007fhidden") == Left("Header value cannot contain control characters"),
          slicedEitherOf("x-test", "ok\thidden").isRight
        )
      },
      test("rejects mismatched offset arrays") {
        val bytes = IArray.unsafeFromArray("a".getBytes("UTF-8"))
        assertTrue(
          Headers.fromSlices(bytes, IArray(0), IArray.empty[Int], IArray(0), IArray(0)).isLeft,
          Headers.fromSlices(bytes, IArray(0), IArray(1), IArray.empty[Int], IArray(0)).isLeft,
          Headers.fromSlices(bytes, IArray(0), IArray(1), IArray(0), IArray.empty[Int]).isLeft
        )
      },
      test("rejects out-of-bounds slices") {
        val bytes = IArray.unsafeFromArray("ab".getBytes("UTF-8"))
        assertTrue(
          Headers.fromSlices(bytes, IArray(-1), IArray(1), IArray(1), IArray(0)).isLeft,
          Headers.fromSlices(bytes, IArray(0), IArray(3), IArray(1), IArray(0)).isLeft,
          Headers.fromSlices(bytes, IArray(0), IArray(1), IArray(2), IArray(4)).isLeft
        )
      }
    ),
    suite("codec names")(
      test("a codec whose name is not lower-case matches every representation") {
        val pairs = List("x-tenant-id" -> "42")
        assertTrue(
          eager(pairs*).get(MixedCaseTenantCodec) == Maybe.present("42"),
          overlay(pairs*).get(MixedCaseTenantCodec) == Maybe.present("42"),
          sliced(pairs*).get(MixedCaseTenantCodec) == Maybe.present("42")
        )
      }
    ),
    suite("lookup branches")(
      test("get reads the overlay entry when the parent has no match") {
        val o = overlay("a" -> "1", "content-length" -> "5")
        assertTrue(
          o.get(Header.ContentLength) == Maybe.present(Header.ContentLength(5L)),
          o.get(Header.ContentLength) == Maybe.present(Header.ContentLength(5L)),
          o.getLast(Header.ContentLength) == Maybe.present(Header.ContentLength(5L)),
          o.getAll(Header.ContentLength) == Chunk(Header.ContentLength(5L))
        )
      },
      test("get returns absent when neither the parent nor the overlay names the codec") {
        val o = overlay("a" -> "1", "b" -> "2")
        assertTrue(o.get(Header.ETag) == Maybe.absent, o.getAll(Header.ETag).isEmpty)
      },
      test("overlay typedAt reads a parent entry by index") {
        val o = new Overlay(eager("content-length" -> "5"), "b", "2")
        assertTrue(o.typedAt(0, Header.ContentLength) == Maybe.present(Header.ContentLength(5L)))
      },
      test("overlay lookups keep first-match order when the overlay shadows a parent entry") {
        val o = overlay("set-cookie" -> "a=1", "set-cookie" -> "b=2")
        assertTrue(
          o.rawGet("set-cookie") == Maybe.present("a=1"),
          o.rawGetLast("set-cookie") == Maybe.present("b=2"),
          o.rawGetAll("set-cookie") == Chunk("a=1", "b=2"),
          o.has("set-cookie")
        )
      },
      test("overlay has finds a parent entry that is not its own name") {
        val o = overlay("a" -> "1", "b" -> "2")
        assertTrue(o.has("a"), o.has("b"), !o.has("c"))
      },
      test("slices get scans past non-matching and malformed entries") {
        val beforeMatch        = sliced("a" -> "1", "content-length" -> "5")
        val malformedThenValid = sliced("content-length" -> "oops", "content-length" -> "5")
        assertTrue(
          beforeMatch.get(Header.ContentLength) == Maybe.present(Header.ContentLength(5L)),
          malformedThenValid.get(Header.ContentLength) == Maybe.present(Header.ContentLength(5L)),
          sliced("a" -> "1").get(Header.ContentLength) == Maybe.absent
        )
      },
      test("slices raw lookups scan past non-matching entries") {
        val s = sliced("x-trace" -> "a", "host" -> "b")
        assertTrue(
          s.rawGet("host") == Maybe.present("b"),
          s.rawGetLast("x-trace") == Maybe.present("a"),
          sliced("a" -> "1").rawGetLast("missing") == Maybe.absent,
          sliced("a" -> "1").rawGetAll("missing").isEmpty,
          !sliced("a" -> "1").has("missing"),
          s.has("host")
        )
      },
      test("slices getAll skips non-matching entries") {
        assertTrue(sliced("a" -> "1").getAll(Header.ContentLength).isEmpty)
      },
      test("a malformed typed value is absent in every representation") {
        val malformed = "oops"
        assertTrue(
          eager("content-length" -> malformed).get(Header.ContentLength) == Maybe.absent,
          overlay("content-length" -> malformed).get(Header.ContentLength) == Maybe.absent,
          sliced("content-length" -> malformed).get(Header.ContentLength) == Maybe.absent
        )
      },
      test("a malformed entry is skipped for a later valid one in every representation") {
        val pairs = List("content-length" -> "oops", "content-length" -> "7")
        assertTrue(
          eager(pairs*).get(Header.ContentLength) == Maybe.present(Header.ContentLength(7L)),
          overlay(pairs*).get(Header.ContentLength) == Maybe.present(Header.ContentLength(7L)),
          sliced(pairs*).get(Header.ContentLength) == Maybe.present(Header.ContentLength(7L))
        )
      },
      test("Maybe results distinguish present and absent for every lookup") {
        val h = Headers("content-length" -> "1", "content-length" -> "2")
        assertTrue(
          h.get(Header.ContentLength) == Maybe.present(Header.ContentLength(1L)),
          h.getLast(Header.ContentLength) == Maybe.present(Header.ContentLength(2L)),
          h.rawGet("content-length") == Maybe.present("1"),
          h.rawGetLast("content-length") == Maybe.present("2"),
          Headers.empty.get(Header.ContentLength) == Maybe.absent,
          Headers.empty.getLast(Header.ContentLength) == Maybe.absent,
          Headers.empty.rawGet("content-length") == Maybe.absent,
          Headers.empty.rawGetLast("content-length") == Maybe.absent
        )
      },
      test("a codec parse reports success and ParseError") {
        assertTrue(
          Header.ContentLength.parse("5") == Header.ContentLength(5L),
          Header.ContentLength.parse("oops") == ParseError("Invalid content-length: oops")
        )
      },
      test("fromSlices rejects negative value offsets and lengths") {
        val bytes = IArray.unsafeFromArray("ab".getBytes("UTF-8"))
        assertTrue(
          Headers.fromSlices(bytes, IArray(0), IArray(1), IArray(-1), IArray(0)).isLeft,
          Headers.fromSlices(bytes, IArray(0), IArray(1), IArray(1), IArray(-1)).isLeft
        )
      },
      test("HeadersBuilder reset clears the buffer for reuse") {
        val builder = HeadersBuilder.make(1)
        builder.add("a", "1")
        builder.add("b", "2")
        builder.reset()
        builder.add("c", "3")
        assertTrue(builder.build().toList == List("c" -> "3"))
      }
    ),
    suite("property")(
      test("eager-built and overlay-built headers from the same adds are equal") {
        val nameGen  = Gen.fromIterable(List("a", "b", "content-type", "x-trace-id", "set-cookie"))
        val valueGen = Gen.fromIterable(List("", "1", "text/html", "a=b", "price=10 USD"))
        check(Gen.listOf(nameGen.zip(valueGen))) { pairs =>
          val eagerHeaders   = Headers(pairs*)
          val overlayHeaders = pairs match {
            case Nil             => Headers.empty
            case (name, v) :: tl =>
              tl.foldLeft[Headers](new Overlay(Headers.empty, name.toLowerCase(Locale.ROOT), v)) {
                case (headers, (nextName, nextValue)) => headers.add(nextName, nextValue)
              }
          }
          assertSamePairs(eagerHeaders, overlayHeaders)
        }
      }
    )
  )
}
