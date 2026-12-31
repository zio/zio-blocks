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

import zio.blocks.maybe.Maybe

/**
 * An immutable URL, absolute (`https://shop.example.com/api/orders`) or
 * relative (`/api/orders?page=2`), split into scheme, host, port, [[Path]],
 * [[QueryParams]] and fragment. The path, query and fragment hold decoded text;
 * [[encode]] percent-encodes them again on output, so read and write them
 * without escaping by hand. Parse one with [[URL.parse]], and build on it with
 * `/` (a path segment) and `??` (a query parameter).
 *
 * {{{
 * val url = URL.parse("https://shop.example.com:8443/api/orders/42?page=2&sort=price#items").toOption.get
 *
 * url.scheme                         // Maybe.present(https)
 * url.host                           // Maybe.present(shop.example.com)
 * url.port                           // Maybe.present(8443)
 * url.path.segments                  // Chunk(api,orders,42)
 * url.queryParams.getFirst("sort")   // Maybe.present(price)
 * url.fragment                       // Maybe.present(items)
 * url.relative.encode                // /api/orders/42?page=2&sort=price#items
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/http-model/model/#url URL]]
 */
final case class URL(
  scheme: Maybe[Scheme],
  host: Maybe[String],
  port: Maybe[Int],
  path: Path,
  queryParams: QueryParams,
  fragment: Maybe[String]
) {

  /** Whether the URL has a scheme. */
  def isAbsolute: Boolean = scheme.isDefined

  /** Whether the URL has no scheme. */
  def isRelative: Boolean = !isAbsolute

  /**
   * Appends one decoded path segment (see `Path#/`). A `/` inside `segment`
   * stays part of the segment and is written as `%2F`.
   *
   * {{{
   * val base = URL.parse("https://shop.example.com").toOption.get
   *
   * (base / "api" / "orders" / "42").encode         // https://shop.example.com/api/orders/42
   * (URL.fromPath(Path.root) / "q3 plan/draft").encode // /q3%20plan%2Fdraft
   * }}}
   */
  def /(segment: String): URL = copy(path = path / segment)

  /**
   * Adds a query parameter, keeping existing values of the same key (see
   * [[QueryParams#add]]).
   *
   * {{{
   * val base = URL.parse("https://shop.example.com/api/orders").toOption.get
   *
   * base.??("include", "items").??("include", "customer").encode
   * // https://shop.example.com/api/orders?include=items&include=customer
   * }}}
   */
  def ??(key: String, value: String): URL = copy(queryParams = queryParams.add(key, value))

  /**
   * Renders the URL as a string: `scheme://`, the host and `:port`, the
   * percent-encoded path, `?` and the encoded query when there are parameters,
   * and `#` and the encoded fragment when there is one. The host is written as
   * given, without encoding. A URL with a host and an empty path gets the path
   * `/`.
   *
   * {{{
   * URL.parse("https://shop.example.com").toOption.get.encode       // https://shop.example.com/
   * URL.fromPath(Path("/notes/q3 plan")).??("tag", "a&b").encode     // /notes/q3%20plan?tag=a%26b
   * }}}
   */
  def encode: String = {
    val sb = new StringBuilder

    scheme.foreach { s =>
      sb.append(s.text)
      sb.append("://")
    }

    host.foreach { h =>
      sb.append(h)
      port.foreach { p =>
        sb.append(':')
        sb.append(p)
      }
    }

    val pathStr = path.encode
    if (host.isDefined && pathStr.isEmpty) {
      sb.append('/')
    } else {
      sb.append(pathStr)
    }

    val queryStr = queryParams.encode
    if (queryStr.nonEmpty) {
      sb.append('?')
      sb.append(queryStr)
    }

    fragment.foreach { f =>
      sb.append('#')
      sb.append(PercentEncoder.encode(f, PercentEncoder.ComponentType.Fragment))
    }

    sb.toString
  }

  /** Returns [[encode]]. */
  override def toString: String = encode

  /** Returns a copy with the host set to `h`, written as given. */
  def host(h: String): URL = copy(host = Maybe.present(h))

  /** Returns a copy with the port set to `p`, which is not range-checked. */
  def port(p: Int): URL = copy(port = Maybe.present(p))

  /** Returns a copy with the scheme set to `s`. */
  def scheme(s: Scheme): URL = copy(scheme = Maybe.present(s))

  /** Returns a copy with the path replaced by `p`. */
  def path(p: Path): URL = copy(path = p)

  /** Returns a copy with the fragment set to `f`, decoded text. */
  def fragment(f: String): URL = copy(fragment = Maybe.present(f))

  /** Same as `/`: appends one decoded path segment. */
  def addPath(segment: String): URL = this / segment

  /**
   * Appends the segments of `p` (see `Path#++`); the result takes its trailing
   * slash from `p`.
   */
  def addPath(p: Path): URL = copy(path = path ++ p)

  /**
   * Adds every parameter of `qp`, appending values to keys that already exist
   * (see `QueryParams#++`).
   */
  def addQueryParams(qp: QueryParams): URL = copy(queryParams = queryParams ++ qp)

  /**
   * Returns a copy whose query parameters are `f` applied to the current ones.
   */
  def updateQueryParams(f: QueryParams => QueryParams): URL = copy(queryParams = f(queryParams))

  /** Returns a copy whose path starts with `/`. */
  def addLeadingSlash: URL = copy(path = path.addLeadingSlash)

  /** Returns a copy whose path does not start with `/`. */
  def dropLeadingSlash: URL = copy(path = path.dropLeadingSlash)

  /**
   * Returns a copy whose path ends with `/`; a path with no segments is
   * unchanged.
   */
  def addTrailingSlash: URL = copy(path = path.addTrailingSlash)

  /** Returns a copy whose path does not end with `/`. */
  def dropTrailingSlash: URL = copy(path = path.dropTrailingSlash)

  /**
   * Returns `host:port`, or the host alone when there is no port, or absent
   * when there is no host. A port is not filled in from the scheme.
   */
  def hostPort: Maybe[String] = host.map(h => port.fold(h)(p => s"$h:$p"))

  /**
   * Returns a copy without scheme, host and port: the path, query and fragment.
   */
  def relative: URL = copy(scheme = Maybe.absent, host = Maybe.absent, port = Maybe.absent)
}

/**
 * Parses and creates [[URL]]s.
 *
 * @see
 *   [[https://zioblocks.com/reference/http-model/model/#parsing-urls Parsing URLs]]
 */
object URL {

  /** `http://localhost/`. */
  val root: URL =
    URL(
      Maybe.present(Scheme.HTTP),
      Maybe.present("localhost"),
      Maybe.absent,
      Path.root,
      QueryParams.empty,
      Maybe.absent
    )

  /** A relative URL with `path`, no query and no fragment. */
  def fromPath(path: Path): URL = URL(Maybe.absent, Maybe.absent, Maybe.absent, path, QueryParams.empty, Maybe.absent)

  private def isValidScheme(s: String): Boolean = {
    if (s.isEmpty) return false
    val first = s.charAt(0)
    if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z'))) return false
    var i = 1
    while (i < s.length) {
      val c = s.charAt(i)
      if (
        !((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
          c == '+' || c == '-' || c == '.')
      ) return false
      i += 1
    }
    true
  }

  private def isDigits(s: String): Boolean = {
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (c < '0' || c > '9') return false
      i += 1
    }
    true
  }

  /**
   * Parses an absolute URL (`scheme://host:port/path?query#fragment`) or a
   * relative one (`/path?query#fragment`). The path, query and fragment are
   * percent-decoded. The scheme is lower-cased and the host is kept as written;
   * user info before the last `@` in the authority is dropped. A URL that
   * starts with `//`, such as `//cdn.example.com/app.js`, has no scheme, so it
   * parses as a path whose first segment is empty, with no host.
   *
   * It returns `Left` for the empty string, for a port that is not a decimal
   * number from 0 to 65535, for an empty host before a `:`, and for an
   * unbracketed host containing more than one `:`. Anything else parses, so a
   * `Right` does not mean the URL is well formed. A scheme is recognized only
   * before the first path, query or fragment delimiter, and only when it
   * matches the RFC 3986 scheme syntax, so `://`, `/` or `@` inside a query
   * does not change how the target is split.
   *
   * {{{
   * URL.parse("https://shop.example.com:8443/api/orders/42?page=2").map(_.port) // Right(Maybe.present(8443))
   * URL.parse("/search?q=tea%20cups").map(_.queryParams.getFirst("q"))          // Right(Maybe.present(tea cups))
   * URL.parse("http://shop.example.com:99999/")                                 // Left(Invalid port: 99999)
   * URL.parse("")                                                               // Left(Empty URL string)
   * }}}
   */
  def parse(s: String): Either[String, URL] = {
    if (s.isEmpty) return Left("Empty URL string")

    val len = s.length
    var pos = 0

    // 1. Detect scheme only at the start of the string, before any path/query/fragment.
    var scheme: Maybe[Scheme] = Maybe.absent
    val colonSlashSlash       = s.indexOf("://")
    if (colonSlashSlash > 0 && isValidScheme(s.substring(0, colonSlashSlash))) {
      scheme = Maybe.present(Scheme.fromString(s.substring(0, colonSlashSlash)))
      pos = colonSlashSlash + 3
    }

    // 2. Parse authority (host, port) if scheme present
    var host: Maybe[String] = Maybe.absent
    var port: Maybe[Int]    = Maybe.absent
    if (scheme.isDefined && pos < len) {
      // The authority ends at the first path, query or fragment delimiter.
      var authorityEnd = len
      val slashIdx     = s.indexOf('/', pos)
      if (slashIdx >= 0 && slashIdx < authorityEnd) authorityEnd = slashIdx
      val qIdx = s.indexOf('?', pos)
      if (qIdx >= 0 && qIdx < authorityEnd) authorityEnd = qIdx
      val hIdx = s.indexOf('#', pos)
      if (hIdx >= 0 && hIdx < authorityEnd) authorityEnd = hIdx

      // Skip userinfo up to the last @ inside the authority.
      val atIdx = s.lastIndexOf('@', authorityEnd - 1)
      if (atIdx >= pos) pos = atIdx + 1

      // Parse host (may be IPv6 bracketed)
      val authority = s.substring(pos, authorityEnd)
      if (authority.nonEmpty) {
        if (authority.charAt(0) == '[') {
          // IPv6
          val closeBracket = authority.indexOf(']')
          if (closeBracket >= 0) {
            host = Maybe.present(authority.substring(0, closeBracket + 1))
            if (closeBracket + 1 < authority.length) {
              if (authority.charAt(closeBracket + 1) != ':') return Left(s"Invalid host: $authority")
              val portStr = authority.substring(closeBracket + 2)
              if (portStr.nonEmpty) {
                if (!isDigits(portStr)) return Left(s"Invalid port: $portStr")
                try {
                  val p = portStr.toInt
                  if (p < 0 || p > 65535) return Left(s"Invalid port: $p")
                  port = Maybe.present(p)
                } catch { case _: NumberFormatException => return Left(s"Invalid port: $portStr") }
              }
            }
          } else {
            host = Maybe.present(authority)
          }
        } else {
          val colonIdx = authority.indexOf(':')
          if (colonIdx >= 0) {
            val hostPart = authority.substring(0, colonIdx)
            if (hostPart.isEmpty) return Left("Invalid host: cannot be empty")
            if (colonIdx != authority.lastIndexOf(':')) return Left(s"Invalid host: $hostPart")
            host = Maybe.present(hostPart)
            val portStr = authority.substring(colonIdx + 1)
            if (portStr.nonEmpty) {
              if (!isDigits(portStr)) return Left(s"Invalid port: $portStr")
              try {
                val p = portStr.toInt
                if (p < 0 || p > 65535) return Left(s"Invalid port: $p")
                port = Maybe.present(p)
              } catch { case _: NumberFormatException => return Left(s"Invalid port: $portStr") }
            }
          } else {
            host = Maybe.present(authority)
          }
        }
      }
      pos = authorityEnd
    }

    // 3. Parse path, query, fragment from remaining string
    val remaining = if (pos < len) s.substring(pos) else ""

    var pathStr: String            = ""
    var queryStr: Maybe[String]    = Maybe.absent
    var fragmentStr: Maybe[String] = Maybe.absent

    if (remaining.nonEmpty) {
      // Split off fragment first
      val hashIdx        = remaining.indexOf('#')
      val beforeFragment = if (hashIdx >= 0) {
        fragmentStr = Maybe.present(PercentEncoder.decode(remaining.substring(hashIdx + 1)))
        remaining.substring(0, hashIdx)
      } else {
        remaining
      }

      // Split off query
      val qIdx = beforeFragment.indexOf('?')
      if (qIdx >= 0) {
        pathStr = beforeFragment.substring(0, qIdx)
        queryStr = Maybe.present(beforeFragment.substring(qIdx + 1))
      } else {
        pathStr = beforeFragment
      }
    }

    val parsedPath =
      if (pathStr.isEmpty && scheme.isDefined) Path.root
      else if (pathStr.isEmpty) Path.empty
      else Path.fromEncoded(pathStr)

    val parsedQuery = queryStr.fold(QueryParams.empty)(QueryParams.fromEncoded)

    Right(URL(scheme, host, port, parsedPath, parsedQuery, fragmentStr))
  }
}
