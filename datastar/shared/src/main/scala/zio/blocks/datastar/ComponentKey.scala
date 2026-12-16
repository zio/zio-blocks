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

package zio.http.datastar

/**
 * A validated component instance key.
 *
 * Keys identify a rendered surface (for example `compose-thread-8` or
 * `edit-reply-17`), not just a domain entity: two editors for the same reply
 * require distinct keys. Keys are unique within a [[ComponentPage]]; nested
 * child keys are derived from the parent key with a `/` separator.
 *
 * Arbitrary key strings are mapped to Datastar-safe identifier segments with
 * [[ComponentKey.encode]]. The encoding is injective and reversible (see
 * [[ComponentKey.decode]]) and never emits `__`, which Datastar reserves for
 * modifier syntax. In particular it never replaces punctuation lossily: two
 * distinct raw keys always encode to distinct segments.
 */
final class ComponentKey private (val raw: String) extends AnyVal {
  override def toString: String = raw
}

object ComponentKey {

  /**
   * Validates `raw` and wraps it as a [[ComponentKey]].
   *
   * @throws IllegalArgumentException
   *   if `raw` is empty
   */
  def apply(raw: String): ComponentKey = {
    requireValid(raw)
    new ComponentKey(raw)
  }

  /**
   * Encodes an arbitrary key string as a Datastar-safe identifier segment.
   *
   * Letters and digits pass through unchanged. `_` becomes `_u` and every other
   * code point becomes `_` + fixed-width 6-digit lowercase hex (for example `-`
   * becomes `_00002d`, `/` becomes `_00002f`, `$` becomes `_000024`). The
   * output alphabet is `[A-Za-z0-9_]`, with `_` appearing only as an escape
   * introducer (always followed by `u` or a hex digit, never by another `_`),
   * so encoded segments never contain `__` (which Datastar reserves for
   * modifier syntax), `-`, `.`, or `$`, and are always valid Datastar
   * signal-name parts: a generated `$_c_...` expression reference parses as a
   * single identifier path. The mapping is injective: use [[decode]] to recover
   * the original string.
   */
  def encode(raw: String): String = {
    if (raw == null)
      throw new IllegalArgumentException("Invalid component key 'null'. Keys must be non-empty.")
    val sb = new java.lang.StringBuilder(raw.length + 8)
    var i  = 0
    while (i < raw.length) {
      val cp = raw.codePointAt(i)
      if ((cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') || (cp >= '0' && cp <= '9')) sb.append(cp.toChar)
      else if (cp == '_') sb.append("_u")
      else {
        sb.append('_')
        val hex = Integer.toHexString(cp)
        var p   = hex.length
        while (p < 6) {
          sb.append('0')
          p += 1
        }
        sb.append(hex)
      }
      i += Character.charCount(cp)
    }
    sb.toString
  }

  /**
   * Reverses [[encode]].
   *
   * @throws IllegalArgumentException
   *   if `encoded` is not a valid encoding produced by [[encode]]
   */
  def decode(encoded: String): String = {
    if (encoded == null)
      throw new IllegalArgumentException("Invalid encoded component key 'null'.")
    val sb = new java.lang.StringBuilder(encoded.length)
    var i  = 0
    while (i < encoded.length) {
      val c = encoded.charAt(i)
      if (c != '_') {
        sb.append(c)
        i += 1
      } else if (encoded.startsWith("_u", i)) {
        sb.append('_')
        i += 2
      } else {
        if (i + 7 > encoded.length)
          throw new IllegalArgumentException(s"Invalid encoded component key '$encoded'.")
        val hex = encoded.substring(i + 1, i + 7)
        var cp  = 0
        var h   = 0
        while (h < 6) {
          val digit = Character.digit(hex.charAt(h), 16)
          if (digit < 0) throw new IllegalArgumentException(s"Invalid encoded component key '$encoded'.")
          cp = cp * 16 + digit
          h += 1
        }
        sb.appendCodePoint(cp)
        i += 7
      }
    }
    sb.toString
  }

  private[datastar] def requireValid(raw: String): Unit =
    if (raw == null || raw.isEmpty)
      throw new IllegalArgumentException(s"Invalid component key '$raw'. Keys must be non-empty.")

  /**
   * Renders the deterministic instance namespace for a component `tag` and raw
   * instance key.
   *
   * The namespace is underscore-rooted (`_c_<tag>_<key>`, both segments encoded
   * with [[encode]]) and known to the server without any browser round trip.
   * Top-level instances use their [[ComponentRef.key]] directly; nested
   * instances use the full derived key (see [[ComponentScope.childKey]]).
   */
  private[datastar] def namespaceFor(tag: String, rawKey: String): String =
    "_c_" + encode(tag) + "_" + encode(rawKey)
}
