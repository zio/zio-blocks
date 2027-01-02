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

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe

/**
 * A cookie as a client sends it in the `cookie` request header: a name and a
 * value, without attributes. The constructor checks neither field;
 * [[Cookie.renderRequest]] rejects a name or value that would change the
 * structure of the header (see [[Cookie.renderRequestEither]]). `toString`
 * masks `value` as `<redacted>`; use `value` or [[Cookie.renderRequest]] to
 * read or write the real value.
 */
final case class RequestCookie(name: String, value: String) {

  /** Renders `RequestCookie(name,<redacted>)`, hiding the cookie value. */
  override def toString: String = s"RequestCookie($name,<redacted>)"
}

/**
 * A cookie that a server sets with a `set-cookie` response header: the name,
 * the value and the attributes that tell the browser where to send it and when
 * to drop it. [[Cookie.renderResponse]] writes it and [[Cookie.parseResponse]]
 * reads it; `Response#addCookie` adds one to a response.
 *
 * {{{
 * import zio.blocks.maybe.Maybe
 *
 * val session = ResponseCookie(
 *   name = "session",
 *   value = "abc123",
 *   path = Maybe.present(Path("/")),
 *   maxAge = Maybe.present(3600L),
 *   isSecure = true,
 *   isHttpOnly = true,
 *   sameSite = Maybe.present(SameSite.Lax)
 * )
 *
 * Cookie.renderResponse(session)
 * // session=abc123; Path=/; Max-Age=3600; Secure; HttpOnly; SameSite=Lax
 * }}}
 *
 * Rendering checks the name and the value, rejects `SameSite=None` without
 * `Secure`, and rejects `expires`, `domain` or `path` that contain `;` or a
 * control character (see [[Cookie.renderResponseEither]]). `priority` is not
 * checked.
 *
 * @param expires
 *   the `Expires` attribute, written as given, so pass an HTTP date such as
 *   `Wed, 21 Oct 2026 07:28:00 GMT`
 * @param domain
 *   the `Domain` attribute, written as given
 * @param path
 *   the `Path` attribute, written with `Path#render`, without percent-encoding
 * @param maxAge
 *   the `Max-Age` attribute in seconds; `0` asks the browser to delete the
 *   cookie
 * @param sameSite
 *   the `SameSite` attribute; absent writes no attribute and leaves the
 *   browser's default
 * @param isPartitioned
 *   whether to write the `Partitioned` attribute (CHIPS)
 * @param priority
 *   the `Priority` attribute, which Chromium-based browsers read and RFC 6265
 *   does not define
 * @see
 *   [[https://zioblocks.com/reference/http-model/model/#responsecookie ResponseCookie]]
 */
final case class ResponseCookie(
  name: String,
  value: String,
  expires: Maybe[String] = Maybe.absent,
  domain: Maybe[String] = Maybe.absent,
  path: Maybe[Path] = Maybe.absent,
  maxAge: Maybe[Long] = Maybe.absent,
  isSecure: Boolean = false,
  isHttpOnly: Boolean = false,
  sameSite: Maybe[SameSite] = Maybe.absent,
  isPartitioned: Boolean = false,
  priority: Maybe[CookiePriority] = Maybe.absent
) {

  /**
   * Renders the cookie with `value` masked as `<redacted>` and every other
   * field as the case class would print it; use `value` or
   * [[Cookie.renderResponse]] to read or write the real value.
   */
  override def toString: String = {
    val sb = new StringBuilder("ResponseCookie(")
    sb.append(name)
    sb.append(",<redacted>")
    var i = 2
    while (i < productArity) {
      sb.append(',')
      sb.append(productElement(i))
      i += 1
    }
    sb.append(')')
    sb.toString
  }
}

/**
 * The `SameSite` attribute of a cookie: whether the browser sends it on
 * requests that come from another site.
 */
sealed trait SameSite

/** The three `SameSite` values. */
object SameSite {

  /** `SameSite=Strict`: sent only on requests from the same site. */
  case object Strict extends SameSite

  /**
   * `SameSite=Lax`: also sent when the user follows a link from another site (a
   * top-level `GET` navigation), but not on cross-site form posts.
   */
  case object Lax extends SameSite

  /**
   * `SameSite=None`: sent on cross-site requests too. Browsers require `Secure`
   * with it, and rendering a cookie without `Secure` fails.
   */
  case object None_ extends SameSite
}

/**
 * The `Priority` attribute of a `set-cookie` header. `Low`, `Medium` and `High`
 * render as `Priority=Low`, `Priority=Medium` and `Priority=High`.
 */
sealed trait CookiePriority

/** The three `Priority` values. */
object CookiePriority {

  /** The `Priority=Low` cookie attribute value. */
  case object Low extends CookiePriority

  /** The `Priority=Medium` cookie attribute value. */
  case object Medium extends CookiePriority

  /** The `Priority=High` cookie attribute value. */
  case object High extends CookiePriority
}

/**
 * Reads and writes the values of the `cookie` and `set-cookie` headers.
 * `cookie` holds the [[RequestCookie]]s a client sends, as `name=value` pairs
 * separated by `; `. `set-cookie` holds one [[ResponseCookie]] with its
 * attributes. `Request#cookies`, `Request#addCookie`, `Response#cookies` and
 * `Response#addCookie` use these functions.
 *
 * {{{
 * import zio.blocks.maybe.Maybe
 *
 * Cookie.parseRequest("session=abc123; theme=dark")
 * // Chunk(RequestCookie(session,<redacted>),RequestCookie(theme,<redacted>))
 *
 * Cookie.renderResponse(ResponseCookie("theme", "dark", maxAge = Maybe.present(0L)))
 * // theme=dark; Max-Age=0
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/http-model/model/#cookie-management Cookie Management]]
 */
object Cookie {

  /**
   * Parses the value of a `cookie` header. It splits at `;`, trims each part
   * and splits it at the first `=` into a name and a value, both trimmed. Parts
   * without `=` or with an empty name are skipped. Names and values are not
   * checked, quotes around a value are kept, and repeated names are all
   * returned in order. The empty string gives an empty `Chunk`.
   *
   * {{{
   * Cookie.parseRequest("session=abc123;theme; =x; lang=en")
   * // Chunk(RequestCookie(session,<redacted>),RequestCookie(lang,<redacted>))
   * }}}
   */
  def parseRequest(s: String): Chunk[RequestCookie] = {
    if (s.isEmpty) return Chunk.empty[RequestCookie]
    val parts   = s.split(';')
    val builder = Chunk.newBuilder[RequestCookie]
    var i       = 0
    while (i < parts.length) {
      val part = parts(i).trim
      if (part.nonEmpty) {
        val eqIdx = part.indexOf('=')
        if (eqIdx > 0) {
          val name  = part.substring(0, eqIdx).trim
          val value = part.substring(eqIdx + 1).trim
          builder += RequestCookie(name, value)
        }
      }
      i += 1
    }
    builder.result()
  }

  /**
   * Parses the value of a `set-cookie` header. The text before the first `;` is
   * `name=value`: the name is trimmed and must be a valid cookie name, and the
   * value is trimmed and loses surrounding double quotes but is not checked.
   * The attributes after it match by name in any letter case: `Expires`,
   * `Domain` and `Path` are kept as text (`Path` is not percent-decoded),
   * `Max-Age` is read as a number, `SameSite` and `Priority` as one of their
   * values, and `Secure`, `HttpOnly` and `Partitioned` as flags. A `Max-Age`,
   * `SameSite` or `Priority` value it cannot read, and any unknown attribute,
   * is skipped. `SameSite=None` without `Secure` is accepted.
   *
   * It returns `Left` for the empty string, a first part with no name before
   * `=`, and an invalid name.
   *
   * {{{
   * Cookie.parseResponse("session=abc123; Path=/; Max-Age=3600; Secure; HttpOnly; SameSite=Lax")
   *   .map(c => (c.name, c.value, c.maxAge, c.sameSite))
   * // Right((session,abc123,Maybe.present(3600),Maybe.present(Lax)))
   *
   * Cookie.parseResponse("novalue") // Left(Missing cookie name)
   * }}}
   */
  def parseResponse(s: String): Either[String, ResponseCookie] = {
    if (s.isEmpty) return Left("Empty cookie string")

    val firstSemi = s.indexOf(';')
    val nameValue = if (firstSemi < 0) s else s.substring(0, firstSemi)
    val eqIdx     = nameValue.indexOf('=')
    if (eqIdx <= 0) return Left("Missing cookie name")

    val cookieName  = nameValue.substring(0, eqIdx).trim
    val cookieValue = unquote(nameValue.substring(eqIdx + 1).trim)

    if (cookieName.isEmpty) return Left("Empty cookie name")
    validateCookieName(cookieName) match {
      case Left(err) => return Left(err)
      case Right(()) => ()
    }

    var expires: Maybe[String]          = Maybe.absent
    var domain: Maybe[String]           = Maybe.absent
    var path: Maybe[Path]               = Maybe.absent
    var maxAge: Maybe[Long]             = Maybe.absent
    var isSecure: Boolean               = false
    var isHttpOnly: Boolean             = false
    var sameSite: Maybe[SameSite]       = Maybe.absent
    var isPartitioned: Boolean          = false
    var priority: Maybe[CookiePriority] = Maybe.absent

    if (firstSemi >= 0) {
      val attrs = s.substring(firstSemi + 1)
      val parts = attrs.split(';')
      var i     = 0
      while (i < parts.length) {
        val part    = parts(i).trim
        val attrEq  = part.indexOf('=')
        val attrKey =
          if (attrEq < 0) part.toLowerCase(Locale.ROOT) else part.substring(0, attrEq).trim.toLowerCase(Locale.ROOT)
        val attrVal = if (attrEq < 0) "" else part.substring(attrEq + 1).trim

        if (attrKey == "expires") expires = Maybe.present(attrVal)
        else if (attrKey == "domain") domain = Maybe.present(attrVal)
        else if (attrKey == "path") path = Maybe.present(Path(attrVal))
        else if (attrKey == "max-age") {
          try maxAge = Maybe.present(attrVal.toLong)
          catch { case _: NumberFormatException => () }
        } else if (attrKey == "secure") isSecure = true
        else if (attrKey == "httponly") isHttpOnly = true
        else if (attrKey == "partitioned") isPartitioned = true
        else if (attrKey == "samesite") {
          attrVal.toLowerCase(Locale.ROOT) match {
            case "strict" => sameSite = Maybe.present(SameSite.Strict)
            case "lax"    => sameSite = Maybe.present(SameSite.Lax)
            case "none"   => sameSite = Maybe.present(SameSite.None_)
            case _        => ()
          }
        } else if (attrKey == "priority") {
          attrVal.toLowerCase(Locale.ROOT) match {
            case "low"    => priority = Maybe.present(CookiePriority.Low)
            case "medium" => priority = Maybe.present(CookiePriority.Medium)
            case "high"   => priority = Maybe.present(CookiePriority.High)
            case _        => ()
          }
        }

        i += 1
      }
    }

    Right(
      ResponseCookie(
        cookieName,
        cookieValue,
        expires,
        domain,
        path,
        maxAge,
        isSecure,
        isHttpOnly,
        sameSite,
        isPartitioned,
        priority
      )
    )
  }

  /**
   * Renders cookies as the value of a `cookie` header, as
   * [[renderRequestEither]] does, but throws where that returns `Left`.
   *
   * @throws java.lang.IllegalArgumentException
   *   if a cookie name or value is invalid
   */
  def renderRequest(cookies: Chunk[RequestCookie]): String =
    renderRequestEither(cookies) match {
      case Right(value) => value
      case Left(err)    => throw new IllegalArgumentException(err)
    }

  /**
   * Renders cookies as the value of a `cookie` header: `name=value` pairs
   * joined with `; `. No cookies give the empty string.
   *
   * It returns `Left` when a name is empty or contains `;`, `=` or a control
   * character, or when a value contains `;` or a control character; any of
   * these would change which cookies or headers the receiver reads. A
   * horizontal tab is allowed, as it is in any header value. The error message
   * repeats neither the name nor the value, since either may hold a secret.
   *
   * The check is looser than the one of [[renderResponseEither]], because a
   * client has to send back what a server set: quotes, `=`, spaces, commas,
   * backslashes and non-ASCII characters are written as given. So every cookie
   * that [[parseRequest]] reads from a valid header value can be rendered
   * again.
   *
   * {{{
   * import zio.blocks.chunk.Chunk
   *
   * Cookie.renderRequestEither(Chunk(RequestCookie("session", "\"YWJjZA==\""), RequestCookie("theme", "dark")))
   * // Right(session="YWJjZA=="; theme=dark)
   * Cookie.renderRequestEither(Chunk(RequestCookie("theme", "dark; session=forged")))
   * // Left(Invalid cookie value)
   * }}}
   */
  def renderRequestEither(cookies: Chunk[RequestCookie]): Either[String, String] = {
    val sb = new StringBuilder
    var i  = 0
    while (i < cookies.length) {
      val c = cookies(i)
      if (c.name.isEmpty) return Left("Cookie name cannot be empty")
      if (breaksRequestCookie(c.name) || c.name.indexOf('=') >= 0) return Left("Invalid cookie name")
      if (breaksRequestCookie(c.value)) return Left("Invalid cookie value")
      if (i > 0) sb.append("; ")
      sb.append(c.name).append('=').append(c.value)
      i += 1
    }
    Right(sb.toString)
  }

  /**
   * Renders a cookie as the value of a `set-cookie` header, as
   * [[renderResponseEither]] does, but throws where that returns `Left`.
   *
   * @throws java.lang.IllegalArgumentException
   *   if the name or the value is invalid, or `SameSite=None` is set without
   *   `Secure`
   */
  def renderResponse(cookie: ResponseCookie): String =
    renderResponseEither(cookie) match {
      case Right(value) => value
      case Left(err)    => throw new IllegalArgumentException(err)
    }

  /**
   * Renders a cookie as the value of a `set-cookie` header: `name=value`, then
   * the attributes that are set, in the order `Expires`, `Domain`, `Path`,
   * `Max-Age`, `Secure`, `HttpOnly`, `SameSite`, `Partitioned`, `Priority`.
   *
   * It returns `Left` when the name is empty or contains a space, a control or
   * non-ASCII character, or one of `()<>@,;:\"/[]?={}`; when the value contains
   * a character RFC 6265 does not allow in a cookie value (a space, `"`, `,`,
   * `;`, `\`, a control or non-ASCII character; so a value in double quotes is
   * rejected too); when `expires`, `domain` or the rendered `path` contains `;`
   * or a control character, which would add or split attributes; or when
   * `SameSite=None` is set without `Secure`.
   *
   * {{{
   * import zio.blocks.maybe.Maybe
   *
   * Cookie.renderResponseEither(ResponseCookie("session", "abc 123"))
   * // Left(Invalid cookie value)
   * Cookie.renderResponseEither(ResponseCookie("session", "abc123", sameSite = Maybe.present(SameSite.None_)))
   * // Left(SameSite=None cookies must also be Secure)
   * Cookie.renderResponseEither(
   *   ResponseCookie("session", "abc123", domain = Maybe.present("shop.example.com; HttpOnly"))
   * )
   * // Left(Invalid cookie domain)
   * }}}
   */
  def renderResponseEither(cookie: ResponseCookie): Either[String, String] = {
    validateCookieName(cookie.name) match {
      case Left(err) => return Left(err)
      case Right(()) => ()
    }
    validateCookieValue(cookie.value) match {
      case Left(err) => return Left(err)
      case Right(()) => ()
    }
    val attributeError =
      cookie.expires.fold[Either[String, Unit]](Right(()))(e => validateCookieAttribute(e, "expires")) match {
        case Left(err) => Left(err)
        case Right(()) =>
          cookie.domain.fold[Either[String, Unit]](Right(()))(d => validateCookieAttribute(d, "domain")) match {
            case Left(err) => Left(err)
            case Right(()) =>
              cookie.path.fold[Either[String, Unit]](Right(()))(p => validateCookieAttribute(p.render, "path"))
          }
      }
    attributeError match {
      case Left(err) => return Left(err)
      case Right(()) => ()
    }
    if (cookie.sameSite.contains(SameSite.None_) && !cookie.isSecure) {
      return Left("SameSite=None cookies must also be Secure")
    }

    val sb = new StringBuilder
    sb.append(cookie.name).append('=').append(cookie.value)

    cookie.expires.foreach { e =>
      sb.append("; Expires=").append(e)
    }
    cookie.domain.foreach { d =>
      sb.append("; Domain=").append(d)
    }
    cookie.path.foreach { p =>
      sb.append("; Path=").append(p.render)
    }
    cookie.maxAge.foreach { ma =>
      sb.append("; Max-Age=").append(ma)
    }
    if (cookie.isSecure) sb.append("; Secure")
    if (cookie.isHttpOnly) sb.append("; HttpOnly")
    cookie.sameSite.foreach {
      case SameSite.Strict => sb.append("; SameSite=Strict")
      case SameSite.Lax    => sb.append("; SameSite=Lax")
      case SameSite.None_  => sb.append("; SameSite=None")
    }
    if (cookie.isPartitioned) sb.append("; Partitioned")
    cookie.priority.foreach {
      case CookiePriority.Low    => sb.append("; Priority=Low")
      case CookiePriority.Medium => sb.append("; Priority=Medium")
      case CookiePriority.High   => sb.append("; Priority=High")
    }

    Right(sb.toString)
  }

  /**
   * Whether `s` contains `;`, which ends a cookie pair, or a control character
   * other than horizontal tab.
   */
  private def breaksRequestCookie(s: String): Boolean = {
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (c == ';' || (c < 0x20 && c != '\t') || c == 0x7f) return true
      i += 1
    }
    false
  }

  /** Checks a cookie name against the RFC 6265 token rules. */
  private def validateCookieName(name: String): Either[String, Unit] = {
    if (name.isEmpty) return Left("Cookie name cannot be empty")
    var i = 0
    while (i < name.length) {
      val c = name.charAt(i)
      if (
        c <= 0x20 || c >= 0x7f || c == '(' || c == ')' || c == '<' || c == '>' || c == '@' || c == ',' ||
        c == ';' || c == ':' || c == '\\' || c == '"' || c == '/' || c == '[' || c == ']' || c == '?' || c == '=' ||
        c == '{' || c == '}'
      ) return Left(s"Invalid cookie name: $name")
      i += 1
    }
    Right(())
  }

  private def isCookieOctet(c: Char): Boolean =
    c == 0x21 || (c >= 0x23 && c <= 0x2b) || (c >= 0x2d && c <= 0x3a) || (c >= 0x3c && c <= 0x5b) ||
      (c >= 0x5d && c <= 0x7e)

  /** Checks that every character of a cookie value is a cookie-octet. */
  private def validateCookieValue(value: String): Either[String, Unit] = {
    var i = 0
    while (i < value.length) {
      val c = value.charAt(i)
      if (!isCookieOctet(c)) return Left("Invalid cookie value")
      i += 1
    }
    Right(())
  }

  /** Checks a cookie attribute value for semicolons and control characters. */
  private def validateCookieAttribute(value: String, attribute: String): Either[String, Unit] = {
    var i = 0
    while (i < value.length) {
      val c = value.charAt(i)
      if (c == ';' || c < 0x20 || c == 0x7f) return Left(s"Invalid cookie $attribute")
      i += 1
    }
    Right(())
  }

  private def unquote(value: String): String =
    if (value.length >= 2 && value.charAt(0) == '"' && value.charAt(value.length - 1) == '"')
      value.substring(1, value.length - 1)
    else value
}
