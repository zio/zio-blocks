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

import zio.blocks.bytes.ByteSink
import zio.blocks.chunk.Chunk
import zio.test._
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Arrays

object ServerSentEventSpec extends ZIOSpecDefault {
  private final case class Payload(value: String)

  private implicit val payloadEncoder: SseDataEncoder[Payload] =
    new SseDataEncoder[Payload] {
      def lines(value: Payload): Chunk[String] = Chunk.single(s"payload:${value.value}")
    }

  def spec = suite("ServerSentEvent")(
    test("Basic: renders only data when event is absent") {
      val event = ServerSentEvent("hello")
      assertTrue(event.render == "data: hello\n\n")
    },
    test("With event: renders event and single-line data") {
      val event = ServerSentEvent("hello", "test")
      assertTrue(event.render == "event: test\ndata: hello\n\n")
    },
    test("With id: renders event type, id, and data") {
      val event = ServerSentEvent("hello", "test").id("1")
      assertTrue(event.render == "event: test\nid: 1\ndata: hello\n\n")
    },
    test("With retry: renders event type, retry, and data") {
      val event = ServerSentEvent("hello", "test").retry(5000)
      assertTrue(event.render == "event: test\nretry: 5000\ndata: hello\n\n")
    },
    test("Multi-line string data: splits on newlines and prefixes each with data:") {
      val event = ServerSentEvent("line1\nline2", "test")
      assertTrue(event.render == "event: test\ndata: line1\ndata: line2\n\n")
    },
    test("CRLF data: strips carriage returns and splits each line once") {
      val event = ServerSentEvent("line1\r\nline2", "test")
      assertTrue(event.render == "event: test\ndata: line1\ndata: line2\n\n")
    },
    test("CR-only data: treats carriage returns as line breaks") {
      val event = ServerSentEvent("line1\rline2", "test")
      assertTrue(event.render == "event: test\ndata: line1\ndata: line2\n\n")
    },
    test("All options: renders event type, id, retry, and data") {
      val event = ServerSentEvent("data", "evt").id("42").retry(3000)
      assertTrue(event.render == "event: evt\nid: 42\nretry: 3000\ndata: data\n\n")
    },
    test("fromOptions supports Option metadata") {
      val event = ServerSentEvent.fromOptions("data", event = Some("evt"), id = Some("42"), retry = Some(3000))
      assertTrue(event.render == "event: evt\nid: 42\nretry: 3000\ndata: data\n\n")
    },
    test("fromOptions omits absent metadata") {
      val event = ServerSentEvent.fromOptions("data", event = None, id = None, retry = None)
      assertTrue(event.render == "data: data\n\n")
    },
    test("Empty string data: renders event type and empty data line") {
      val event = ServerSentEvent("", "test")
      assertTrue(event.render == "event: test\ndata: \n\n")
    },
    test("Empty chunk payload renders a single empty data line") {
      val event = ServerSentEvent(Chunk.empty[String], "test")
      assertTrue(event.render == "event: test\ndata: \n\n")
    },
    test("Chunk payload writes one data line per chunk entry") {
      val event = ServerSentEvent(Chunk("line1", "line2"), "test")
      assertTrue(event.render == "event: test\ndata: line1\ndata: line2\n\n")
    },
    test("Chunk payload splits embedded newlines in each entry") {
      val event = ServerSentEvent(Chunk("line1\nline2", "line3\r\nline4"), "test")
      assertTrue(event.render == "event: test\ndata: line1\ndata: line2\ndata: line3\ndata: line4\n\n")
    },
    test("Custom payload uses SseDataEncoder") {
      val event = ServerSentEvent(Payload("x"), "test")
      assertTrue(event.render == "event: test\ndata: payload:x\n\n")
    },
    test("event with newline is rejected") {
      val result = scala.util.Try(ServerSentEvent("data", "bad\nname"))
      assertTrue(result.isFailure)
    },
    test("id with carriage return is rejected") {
      val result = scala.util.Try(ServerSentEvent("data", "evt").id("bad\rid"))
      assertTrue(result.isFailure)
    },
    test("negative retry is rejected") {
      val result = scala.util.Try(ServerSentEvent("data").retry(-1))
      assertTrue(result.isFailure)
    },
    test("clearEvent removes event metadata") {
      val event = ServerSentEvent("data", "evt").clearEvent
      assertTrue(event.render == "data: data\n\n")
    },
    test("clearRetry removes retry metadata") {
      val event = ServerSentEvent("data", "evt").retry(1000).clearRetry
      assertTrue(event.render == "event: evt\ndata: data\n\n")
    },
    test("ServerSentEvent equality and toString are value-based") {
      val left  = ServerSentEvent("data", "evt").id("1").retry(5)
      val same  = ServerSentEvent.fromOptions("data", event = Some("evt"), id = Some("1"), retry = Some(5))
      val other = ServerSentEvent("other")

      assertTrue(
        left == same,
        left.hashCode == same.hashCode,
        left != other,
        !left.equals("not an event"),
        left.toString == "ServerSentEvent(data=data, event=evt, id=1, retry=5)"
      )
    },
    test("SseDataEncoder.apply returns implicit encoder") {
      assertTrue(SseDataEncoder[Payload].lines(Payload("x")) == Chunk.single("payload:x"))
    },
    test("renderTo writes the same UTF-8 bytes as render for options, CRLF, Unicode and empty data") {
      val events: List[ServerSentEvent[String]] = List(
        ServerSentEvent("hello"),
        ServerSentEvent("hello", "test"),
        ServerSentEvent("hello", "test").id("1"),
        ServerSentEvent("hello", "test").retry(5000),
        ServerSentEvent("data", "evt").id("42").retry(3000),
        ServerSentEvent("zero").retry(0),
        ServerSentEvent("line1\r\nline2\rline3\nline4", "test"),
        ServerSentEvent("café 世界 😀\n第二行", "événement").id("id-😀").retry(5000000000L),
        ServerSentEvent(""),
        ServerSentEvent.fromOptions("data", event = Some("evt"), id = Some("42"), retry = Some(3000))
      )
      val mismatches = events.filter { event =>
        val sink = ByteSink.growing(1)
        event.renderTo(sink)
        !Arrays.equals(sink.toArray, event.render.getBytes(UTF_8))
      }
      assertTrue(mismatches.isEmpty)
    },
    test("renderTo writes through segmented sinks and appends at the current position") {
      val event    = ServerSentEvent("café 世界\nline2", "evt").id("42").retry(3000)
      val expected = event.render.getBytes(UTF_8)
      val chunked  = ByteSink.chunked(3)
      event.renderTo(chunked)
      val chunkedBytes = chunked.result().toArray[Byte]
      val growing      = ByteSink.growing(2)
      growing.write(Array[Byte](1, 2), 0, 2)
      event.renderTo(growing)
      val prefixed         = growing.toArray
      val expectedPrefixed = Array[Byte](1, 2) ++ expected
      assertTrue(
        Arrays.equals(chunkedBytes, expected),
        Arrays.equals(prefixed, expectedPrefixed)
      )
    },
    test("renderTo matches render bytes for chunk and custom payloads") {
      val chunkEvent  = ServerSentEvent(Chunk("line1\nline2", "line3\r\nline4"), "test")
      val customEvent = ServerSentEvent(Payload("x"), "test")
      val chunkSink   = ByteSink.growing(1)
      val customSink  = ByteSink.growing(1)
      chunkEvent.renderTo(chunkSink)
      customEvent.renderTo(customSink)
      assertTrue(
        Arrays.equals(chunkSink.toArray, chunkEvent.render.getBytes(UTF_8)),
        Arrays.equals(customSink.toArray, customEvent.render.getBytes(UTF_8))
      )
    },
    test("built-in String and stringChunk render and renderTo agree on splitting edge cases") {
      val stringCases: List[(String, String)] = List(
        ("a\r\nb\rc\nd", "data: a\ndata: b\ndata: c\ndata: d\n\n"),
        ("trailing\n", "data: trailing\ndata: \n\n"),
        ("\n\na", "data: \ndata: \ndata: a\n\n"),
        ("", "data: \n\n"),
        ("café 世界 😀\n第二行\uD83D\uDE00", "data: café 世界 😀\ndata: 第二行😀\n\n"),
        ("bad\uD800\n\uDC00end", "data: bad\uD800\ndata: \uDC00end\n\n"),
        ("split\uD83D\n\uDE00pair", "data: split\uD83D\ndata: \uDE00pair\n\n"),
        ("valid\uD83D\uDE00pair", "data: valid\uD83D\uDE00pair\n\n")
      )
      val chunkCases: List[(Chunk[String], String)] = List(
        (Chunk("a\r", "\nb"), "data: a\ndata: \ndata: \ndata: b\n\n"),
        (Chunk("line\n"), "data: line\ndata: \n\n"),
        (Chunk("", "", "x"), "data: \ndata: \ndata: x\n\n"),
        (Chunk.empty[String], "data: \n\n"),
        (Chunk("café 😀", "世界\n第二行"), "data: café 😀\ndata: 世界\ndata: 第二行\n\n"),
        (Chunk("bad\uD800", "\uDC00end"), "data: bad\uD800\ndata: \uDC00end\n\n"),
        (Chunk("valid\uD83D", "\uDE00pair"), "data: valid\uD83D\ndata: \uDE00pair\n\n")
      )
      val stringMismatches = stringCases.filter { case (payload, expected) =>
        val event         = ServerSentEvent(payload)
        val sink          = ByteSink.growing(1)
        val chunked       = ByteSink.chunked(2)
        val expectedBytes = expected.getBytes(UTF_8)
        event.renderTo(sink)
        event.renderTo(chunked)
        event.render != expected ||
        !Arrays.equals(sink.toArray, expectedBytes) ||
        !Arrays.equals(chunked.result().toArray[Byte], expectedBytes)
      }
      val chunkMismatches = chunkCases.filter { case (payload, expected) =>
        val event         = ServerSentEvent(payload)
        val sink          = ByteSink.growing(1)
        val chunked       = ByteSink.chunked(2)
        val expectedBytes = expected.getBytes(UTF_8)
        event.renderTo(sink)
        event.renderTo(chunked)
        event.render != expected ||
        !Arrays.equals(sink.toArray, expectedBytes) ||
        !Arrays.equals(chunked.result().toArray[Byte], expectedBytes)
      }
      assertTrue(stringMismatches.isEmpty, chunkMismatches.isEmpty)
    },
    test("custom encoder fallback still invokes lines once per render and renderTo") {
      var calls                                 = 0
      implicit val encoder: SseDataEncoder[Int] = new SseDataEncoder[Int] {
        def lines(value: Int): Chunk[String] = {
          calls += 1
          Chunk("first-" + value, "second")
        }
      }
      val event       = ServerSentEvent(7, "evt").id("9").retry(25)
      val rendered    = event.render
      val afterRender = calls
      val sink        = ByteSink.growing(1)
      event.renderTo(sink)
      val afterRenderTo = calls
      val expected      = "event: evt\nid: 9\nretry: 25\ndata: first-7\ndata: second\n\n"
      assertTrue(
        afterRender == 1,
        afterRenderTo == 2,
        rendered == expected,
        Arrays.equals(sink.toArray, expected.getBytes(UTF_8))
      )
    },
    test("custom encoder line breaks cannot inject SSE fields") {
      final case class Raw(lines: Chunk[String])
      implicit val encoder: SseDataEncoder[Raw] = new SseDataEncoder[Raw] {
        def lines(value: Raw): Chunk[String] = value.lines
      }
      val event = ServerSentEvent(
        Raw(Chunk("first\nevent: pwned", "id: 7\ndata: x\r\nretry: 1")),
        "safe"
      ).id("1").retry(100)
      val expected =
        "event: safe\nid: 1\nretry: 100\ndata: first\ndata: event: pwned\ndata: id: 7\ndata: data: x\ndata: retry: 1\n\n"
      val sink = ByteSink.growing(1)
      event.renderTo(sink)
      assertTrue(
        event.render == expected,
        Arrays.equals(sink.toArray, expected.getBytes(UTF_8))
      )
    },
    test("custom encoder fallback keeps one empty data line when it returns no lines") {
      var calls                                 = 0
      implicit val encoder: SseDataEncoder[Int] = new SseDataEncoder[Int] {
        def lines(value: Int): Chunk[String] = {
          calls += 1
          Chunk.empty[String]
        }
      }
      val event    = ServerSentEvent(1, "evt").id("2").retry(0)
      val rendered = event.render
      val sink     = ByteSink.growing(1)
      event.renderTo(sink)
      val expected = "event: evt\nid: 2\nretry: 0\ndata: \n\n"
      assertTrue(
        calls == 2,
        rendered == expected,
        Arrays.equals(sink.toArray, expected.getBytes(UTF_8))
      )
    },
    test("copy is not available on the public API") {
      typeCheck("""
        import zio.http.ServerSentEvent
        ServerSentEvent("data").copy(retry = zio.blocks.maybe.Maybe.present(1L))
      """).map(result => assertTrue(result.isLeft))
    }
  )
}
