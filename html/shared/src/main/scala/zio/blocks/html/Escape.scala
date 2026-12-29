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

package zio.blocks.html

/**
 * Escaping helpers for HTML text, JavaScript and CSS strings, and URL checks.
 */
private[html] object Escape {

  /** Escapes `&`, `<`, `>`, `"` and `'` as HTML entities. */
  def html(s: String): String = {
    val len = s.length
    if (len == 0) return s

    var needsEscape = false
    var i           = 0
    while (i < len) {
      val c = s.charAt(i)
      if (c == '&' || c == '<' || c == '>' || c == '"' || c == '\'') {
        needsEscape = true
        i = len
      }
      i += 1
    }

    if (!needsEscape) return s

    val sb = new java.lang.StringBuilder(len + 16)
    htmlTo(s, sb)
    sb.toString
  }

  /** Appends `s` to `sb`, escaped as `html` does. */
  def htmlTo(s: String, sb: java.lang.StringBuilder): Unit = {
    val len = s.length
    if (len == 0) return

    var i = 0
    while (i < len) {
      val c = s.charAt(i)
      if (c == '&') sb.append("&amp;")
      else if (c == '<') sb.append("&lt;")
      else if (c == '>') sb.append("&gt;")
      else if (c == '"') sb.append("&quot;")
      else if (c == '\'') sb.append("&#x27;")
      else sb.append(c)
      i += 1
    }
  }

  /**
   * Escapes `s` for a quoted JavaScript string: quotes, `\`, newline, carriage
   * return and tab get backslash escapes; `<`, `>`, `&`, the line and paragraph
   * separators and other control characters become Unicode escapes.
   */
  def jsString(s: String): String = {
    val len = s.length
    if (len == 0) return s

    var i = 0
    while (i < len) {
      val c = s.charAt(i)
      if (
        c == '"' || c == '\'' || c == '\\' || c == '\n' || c == '\r' || c == '\t' || c == '\b' || c == '\f' || c == '<' || c == '>' || c == '&' || c == '\u2028' || c == '\u2029' || c < 32
      ) {
        val sb = new java.lang.StringBuilder(len + 16)
        jsStringTo(s, sb)
        return sb.toString
      }
      i += 1
    }
    s
  }

  /** Appends `s` to `sb`, escaped as `jsString` does. */
  def jsStringTo(s: String, sb: java.lang.StringBuilder): Unit = {
    val len = s.length
    if (len == 0) return

    var i = 0
    while (i < len) {
      val c = s.charAt(i)
      if (c == '"') sb.append("\\\"")
      else if (c == '\'') sb.append("\\'")
      else if (c == '\\') sb.append("\\\\")
      else if (c == '\n') sb.append("\\n")
      else if (c == '\r') sb.append("\\r")
      else if (c == '\t') sb.append("\\t")
      else if (c == '<') sb.append("\\u003c")
      else if (c == '>') sb.append("\\u003e")
      else if (c == '&') sb.append("\\u0026")
      else if (c == '\u2028') sb.append("\\u2028")
      else if (c == '\u2029') sb.append("\\u2029")
      else if (c < 32) {
        sb.append("\\u")
        val hex = Integer.toHexString(c.toInt)
        var pad = 4 - hex.length
        while (pad > 0) {
          sb.append('0')
          pad -= 1
        }
        sb.append(hex)
      } else sb.append(c)
      i += 1
    }
  }

  private val dangerousUrlSchemes: Array[String] =
    Array("javascript:", "vbscript:", "data:text/html", "data:image/svg+xml")

  /**
   * Prefixes `unsafe:` to a URL that starts with a `javascript:`, `vbscript:`,
   * `data:text/html` or `data:image/svg+xml` scheme. A best-effort check, not a
   * sanitizer.
   *
   * The check matches the browser URL parser: ASCII tab, LF and CR are removed
   * anywhere in the URL before the scheme is read, and leading and trailing
   * controls and spaces are trimmed, so an obfuscated scheme such as
   * `java\tscript:` is still caught. Letter case is folded with `Locale.ROOT`,
   * independent of the JVM default locale.
   */
  def sanitizeUrl(url: String): String = {
    if (url.isEmpty) return url
    val normalized = removeAsciiTabAndNewlines(url).trim.toLowerCase(java.util.Locale.ROOT)
    var i          = 0
    while (i < dangerousUrlSchemes.length) {
      if (normalized.startsWith(dangerousUrlSchemes(i))) return "unsafe:" + url
      i += 1
    }
    url
  }

  /**
   * Applies [[sanitizeUrl]] to each comma-separated candidate of a `srcset`
   * value, leaving whitespace and descriptors in place.
   */
  def sanitizeSrcset(srcset: String): String = {
    if (srcset.isEmpty) return srcset
    val len   = srcset.length
    val sb    = new java.lang.StringBuilder(len + 16)
    var start = 0
    var i     = 0
    while (i <= len) {
      if (i == len || srcset.charAt(i) == ',') {
        val candidate = srcset.substring(start, i)
        appendSanitizedSrcsetCandidate(candidate, sb)
        if (i < len) sb.append(',')
        start = i + 1
      }
      i += 1
    }
    sb.toString
  }

  private def appendSanitizedSrcsetCandidate(candidate: String, sb: java.lang.StringBuilder): Unit = {
    val len      = candidate.length
    var urlStart = 0
    while (urlStart < len && isHtmlWhitespace(candidate.charAt(urlStart))) urlStart += 1
    val trimmedCandidate = candidate.substring(urlStart)
    val wholeSanitized   = sanitizeUrl(trimmedCandidate)
    if (wholeSanitized != trimmedCandidate) {
      sb.append(candidate, 0, urlStart)
      sb.append(wholeSanitized)
      return
    }
    var urlEnd = urlStart
    while (urlEnd < len && !isHtmlWhitespace(candidate.charAt(urlEnd))) urlEnd += 1
    val url       = candidate.substring(urlStart, urlEnd)
    val sanitized = sanitizeUrl(url)
    if (sanitized == url) sb.append(candidate)
    else {
      sb.append(candidate, 0, urlStart)
      sb.append(sanitized)
      sb.append(candidate, urlEnd, len)
    }
  }

  private def isHtmlWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\f' || c == '\r'

  private def removeAsciiTabAndNewlines(s: String): String = {
    val len          = s.length
    var i            = 0
    var needsRemoval = false
    while (i < len && !needsRemoval) {
      val c = s.charAt(i)
      if (c == '\t' || c == '\n' || c == '\r') needsRemoval = true
      i += 1
    }
    if (!needsRemoval) return s
    val sb = new java.lang.StringBuilder(len)
    i = 0
    while (i < len) {
      val c = s.charAt(i)
      if (c != '\t' && c != '\n' && c != '\r') sb.append(c)
      i += 1
    }
    sb.toString
  }

  /**
   * Escapes `\`, quotes, `<`, `>`, `&`, C0 and C1 controls (including DEL), and
   * the Unicode line and paragraph separators with CSS escapes.
   */
  def cssString(s: String): String = {
    val len = s.length
    if (len == 0) return s

    val sb = new java.lang.StringBuilder(len + 8)
    var i  = 0
    while (i < len) {
      val c = s.charAt(i)
      if (c == '\\') sb.append("\\\\")
      else if (c == '"') sb.append("\\\"")
      else if (c == '\'') sb.append("\\'")
      else if (c == '<') sb.append("\\3c ")
      else if (c == '>') sb.append("\\3e ")
      else if (c == '&') sb.append("\\26 ")
      else if (c < 32 || (c >= 0x7f && c <= 0x9f) || c == '\u2028' || c == '\u2029') {
        sb.append('\\')
        sb.append(Integer.toHexString(c.toInt))
        sb.append(' ')
      } else sb.append(c)
      i += 1
    }
    sb.toString
  }
}
