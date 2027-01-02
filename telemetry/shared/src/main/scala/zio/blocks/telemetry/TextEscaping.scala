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

package zio.blocks.telemetry

/**
 * Keeps logged data from starting new lines or driving the terminal in the text
 * output formats. Not for JSON, which has its own escaping.
 *
 * Unsafe characters are the C0 controls (tab, CR and LF included), DEL, the C1
 * controls and the Unicode line and paragraph separators. They are written as
 * `\n`, `\r`, `\t`, `\b`, `\f` or a backslash, `u` and four hex digits.
 * Backslashes are left alone, so the output is for reading, not for decoding.
 */
private[telemetry] object TextEscaping {

  private def isUnsafe(c: Char): Boolean =
    c < 0x20 || (c >= 0x7f && (c <= 0x9f || c == 0x2028 || c == 0x2029))

  private def firstUnsafe(s: String): Int = {
    var i = 0
    while (i < s.length) {
      if (isUnsafe(s.charAt(i))) return i
      i += 1
    }
    -1
  }

  /** Appends `s` escaped; allocates nothing of its own for a safe string. */
  def append(sb: StringBuilder, s: String): Unit = {
    val from = if (s == null) -1 else firstUnsafe(s)
    if (from < 0) sb.append(s)
    else {
      sb.underlying.append(s, 0, from)
      var i = from
      while (i < s.length) {
        val c = s.charAt(i)
        if (isUnsafe(c)) appendEscape(sb, c) else sb.append(c)
        i += 1
      }
    }
  }

  /** `s` escaped; the same instance when there is nothing to escape. */
  def escaped(s: String): String =
    if (s == null || firstUnsafe(s) < 0) s
    else {
      val sb = new StringBuilder(s.length + 8)
      append(sb, s)
      sb.toString
    }

  /**
   * Appends the stack trace of `t`, which stays on several lines. The trace
   * contains exception messages, so every line that is not part of its shape
   * (indented, or starting with `Caused by: `) is indented with a tab, and no
   * message can put a line of its own in the first column. The header is
   * indented too if it does not start with the class name, as happens when
   * `toString` is overridden. Tabs and `\r\n` line endings are kept; other
   * unsafe characters are escaped.
   */
  def appendStackTrace(sb: StringBuilder, t: Throwable): Unit = {
    val sw = new java.io.StringWriter()
    t.printStackTrace(new java.io.PrintWriter(sw))
    val trace = sw.toString
    val out   = sb.underlying

    if (trace.nonEmpty && !trace.startsWith(t.getClass.getName)) out.append('\t')

    var from = 0
    var i    = 0
    while (i < trace.length) {
      val c    = trace.charAt(i)
      val next = i + 1
      if (c == '\n') {
        if (next < trace.length && !isTraceLine(trace, next)) {
          out.append(trace, from, next).append('\t')
          from = next
        }
      } else if (isUnsafe(c) && c != '\t' && !(c == '\r' && next < trace.length && trace.charAt(next) == '\n')) {
        out.append(trace, from, i)
        appendEscape(sb, c)
        from = next
      }
      i = next
    }
    out.append(trace, from, trace.length)
    ()
  }

  private def isTraceLine(trace: String, start: Int): Boolean = {
    val c = trace.charAt(start)
    c == '\t' || c == ' ' || trace.startsWith("Caused by: ", start)
  }

  private def appendEscape(sb: StringBuilder, c: Char): Unit = {
    sb.append('\\')
    (c: @scala.annotation.switch) match {
      case '\n' => sb.append('n')
      case '\r' => sb.append('r')
      case '\t' => sb.append('t')
      case '\b' => sb.append('b')
      case '\f' => sb.append('f')
      case _    =>
        sb.append('u')
        var shift = 12
        while (shift >= 0) {
          sb.append(Character.forDigit((c >> shift) & 0xf, 16))
          shift -= 4
        }
    }
    ()
  }
}
