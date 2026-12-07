package protectpageswithbasicauthorasessioncookie

import scala.language.implicitConversions

import zio.blocks.maybe.Maybe
import zio.http._

/**
 * How to Protect Pages with Basic Auth or a Session Cookie — Reading Basic
 * Credentials and Asking for Credentials With a 401 Challenge
 *
 * The Basic-credentials reader, the 401 challenge and the `basicAuth` wrapper,
 * shared by the Basic-auth sections and the complete example.
 */
object BasicAuth {
  def basicCredentials(request: Request): Maybe[Header.Authorization.Basic] =
    request.header(Header.Authorization).collect { case basic: Header.Authorization.Basic => basic }

  val realm = "Roastery staff"

  val basicChallenge: Response =
    Response
      .text(Status.Unauthorized, "Sign in to see the roastery's orders")
      .addHeader(Header.WWWAuthenticate("Basic", Map("realm" -> realm, "charset" -> "UTF-8")))

  def basicAuth(handler: (String, Request) => Response): Request => Response =
    request =>
      basicCredentials(request) match {
        case credentials if credentials.isAbsent => basicChallenge
        case credentials =>
          val basic = credentials.get
          Staff.authenticate(basic.username, basic.password) match {
            case Some(user) => handler(user, request)
            case None       =>
              println("auth: wrong Basic credentials") // Never log the password or the header.
              basicChallenge
          }
      }
}
