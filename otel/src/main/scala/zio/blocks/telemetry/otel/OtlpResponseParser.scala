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

package zio.blocks.telemetry.otel

import java.nio.charset.StandardCharsets
import scala.util.control.NoStackTrace

/**
 * Reads the `partialSuccess` object from an OTLP/HTTP JSON success response
 * without a JSON dependency. The scan is bounded in body size and nesting
 * depth, and any malformed or oversized body yields `None` so a response that
 * failed to parse is still treated as an ordinary success.
 *
 * The response shape differs only in the rejected-count key: `rejectedSpans`,
 * `rejectedLogRecords` or `rejectedDataPoints`.
 */
private[otel] object OtlpResponseParser {
  private[otel] val MaxBodyBytes = 64 * 1024
  private val MaxDepth           = 32

  private val rejectedKeys = Set("rejectedSpans", "rejectedLogRecords", "rejectedDataPoints")

  def parsePartialSuccess(body: Array[Byte]): Option[ExportResult.PartialSuccess] =
    if (body == null || body.isEmpty || body.length > MaxBodyBytes) None
    else {
      val parser = new Parser(new String(body, StandardCharsets.UTF_8))
      try parser.parseTop()
      catch { case _: InvalidJson => None }
    }

  private final class InvalidJson extends RuntimeException with NoStackTrace

  private final class Parser(s: String) {
    private var pos = 0

    def parseTop(): Option[ExportResult.PartialSuccess] = {
      skipWs()
      expect('{')
      skipWs()
      if (consume('}')) return None

      var result: Option[ExportResult.PartialSuccess] = None
      var done                                        = false
      while (!done) {
        skipWs()
        val key = parseString()
        skipWs()
        expect(':')
        skipWs()
        if (key == "partialSuccess" && peek == '{') {
          val parsed = parsePartialSuccess()
          result = (result, parsed) match {
            case (Some(a), Some(b)) =>
              Some(ExportResult.PartialSuccess(addCapped(a.rejected, b.rejected), joinMessages(a.message, b.message)))
            case (None, b) => b
            case (a, _)    => a
          }
        } else skipValue(1)
        skipWs()
        if (consume(',')) ()
        else {
          expect('}')
          done = true
        }
      }
      skipWs()
      if (pos != s.length) throw new InvalidJson
      result
    }

    private def parsePartialSuccess(): Option[ExportResult.PartialSuccess] = {
      expect('{')
      skipWs()
      if (consume('}')) return None

      var rejected = 0L
      var message  = ""
      var done     = false
      while (!done) {
        skipWs()
        val key = parseString()
        skipWs()
        expect(':')
        skipWs()
        if (rejectedKeys.contains(key)) {
          rejected = addCapped(rejected, parseCount())
        } else if (key == "errorMessage") {
          if (peek == '"') message = parseString()
          else skipValue(2)
        } else skipValue(2)
        skipWs()
        if (consume(',')) ()
        else {
          expect('}')
          done = true
        }
      }
      if (rejected > 0L || message.nonEmpty) Some(ExportResult.PartialSuccess(rejected, message))
      else None
    }

    private def parseCount(): Long =
      if (peek == '"') {
        val text = parseString()
        parseUnsignedDigits(text)
      } else {
        val start = pos
        while (isDigit(peek)) pos += 1
        if (start == pos) throw new InvalidJson
        if (peek == '.' || peek == 'e' || peek == 'E') throw new InvalidJson
        parseUnsignedDigits(s.substring(start, pos))
      }

    private def parseUnsignedDigits(digits: String): Long = {
      if (digits.isEmpty) throw new InvalidJson
      var value    = 0L
      var i        = 0
      var overflow = false
      while (i < digits.length) {
        val c = digits.charAt(i)
        if (!isDigit(c)) throw new InvalidJson
        if (!overflow) {
          val d = (c - '0').toLong
          if (value > (Long.MaxValue - d) / 10L) overflow = true
          else value = value * 10L + d
        }
        i += 1
      }
      if (overflow) Long.MaxValue else value
    }

    private def parseString(): String = {
      expect('"')
      val sb   = new StringBuilder()
      var done = false
      while (!done) {
        if (pos >= s.length) throw new InvalidJson
        val c = s.charAt(pos)
        pos += 1
        c match {
          case '"'  => done = true
          case '\\' =>
            if (pos >= s.length) throw new InvalidJson
            val esc = s.charAt(pos)
            pos += 1
            esc match {
              case '"'  => sb.append('"')
              case '\\' => sb.append('\\')
              case '/'  => sb.append('/')
              case 'b'  => sb.append('\b')
              case 'f'  => sb.append('\f')
              case 'n'  => sb.append('\n')
              case 'r'  => sb.append('\r')
              case 't'  => sb.append('\t')
              case 'u'  =>
                if (pos + 4 > s.length) throw new InvalidJson
                var value = 0
                var i     = 0
                while (i < 4) {
                  val digit = Character.digit(s.charAt(pos + i), 16)
                  if (digit < 0) throw new InvalidJson
                  value = (value << 4) | digit
                  i += 1
                }
                pos += 4
                sb.append(value.toChar)
              case _ => throw new InvalidJson
            }
          case _ =>
            if (c < 0x20) throw new InvalidJson
            sb.append(c)
        }
      }
      sb.toString
    }

    private def skipValue(depth: Int): Unit = {
      if (depth > MaxDepth) throw new InvalidJson
      skipWs()
      peek match {
        case '"' => parseString(); ()
        case '{' =>
          pos += 1
          skipWs()
          if (consume('}')) return
          var done = false
          while (!done) {
            skipWs()
            parseString()
            skipWs()
            expect(':')
            skipValue(depth + 1)
            skipWs()
            if (consume(',')) ()
            else {
              expect('}')
              done = true
            }
          }
        case '[' =>
          pos += 1
          skipWs()
          if (consume(']')) return
          var done = false
          while (!done) {
            skipValue(depth + 1)
            skipWs()
            if (consume(',')) ()
            else {
              expect(']')
              done = true
            }
          }
        case 't'                         => expectLiteral("true")
        case 'f'                         => expectLiteral("false")
        case 'n'                         => expectLiteral("null")
        case c if c == '-' || isDigit(c) =>
          val start = pos
          if (c == '-') pos += 1
          if (!isDigit(peek)) throw new InvalidJson
          while (isDigit(peek)) pos += 1
          if (peek == '.') {
            pos += 1
            if (!isDigit(peek)) throw new InvalidJson
            while (isDigit(peek)) pos += 1
          }
          if (peek == 'e' || peek == 'E') {
            pos += 1
            if (peek == '+' || peek == '-') pos += 1
            if (!isDigit(peek)) throw new InvalidJson
            while (isDigit(peek)) pos += 1
          }
          if (start == pos) throw new InvalidJson
        case _ => throw new InvalidJson
      }
    }

    private def expectLiteral(literal: String): Unit = {
      if (!s.startsWith(literal, pos)) throw new InvalidJson
      pos += literal.length
    }

    private def skipWs(): Unit =
      while (
        pos < s.length && {
          val c = s.charAt(pos)
          c == ' ' || c == '\t' || c == '\n' || c == '\r'
        }
      ) pos += 1

    private def peek: Char = if (pos < s.length) s.charAt(pos) else '\u0000'

    private def consume(expected: Char): Boolean =
      if (pos < s.length && s.charAt(pos) == expected) {
        pos += 1
        true
      } else false

    private def expect(expected: Char): Unit =
      if (!consume(expected)) throw new InvalidJson

    private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'
  }

  private def addCapped(a: Long, b: Long): Long =
    if (a > Long.MaxValue - b) Long.MaxValue else a + b

  private def joinMessages(a: String, b: String): String =
    if (a.isEmpty) b
    else if (b.isEmpty || a == b) a
    else a + "; " + b
}
