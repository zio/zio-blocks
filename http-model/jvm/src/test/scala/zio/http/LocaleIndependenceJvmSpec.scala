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

import zio.blocks.maybe.Maybe
import zio.test._

object LocaleIndependenceJvmSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment, Any] = suite("Locale independence (JVM)")(
    test("charset, scheme and header parsers ignore the Turkish default locale") {
      val previous = Locale.getDefault
      val checks   = try {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        List(
          Locale.getDefault.getLanguage == "tr",
          Charset.fromString("iso-8859-1").contains(Charset.ISO_8859_1),
          Charset.fromString("us-ascii").contains(Charset.ASCII),
          ContentType.parse("text/plain; CHARSET=\"us-ascii\"") ==
            Right(ContentType(zio.blocks.mediatype.MediaTypes.text.`plain`, charset = Maybe.present(Charset.ASCII))),
          Scheme.fromString("FILE") == Scheme.Custom("file"),
          Header.Authorization.parse("BASIC dXNlcjpwYXNz") == Header.Authorization.Basic("user", "pass"),
          Header.ProxyAuthorization.parse("DIGEST realm=\"shop\"") ==
            Header.ProxyAuthorization.Digest(Map("realm" -> "shop")),
          Header.ContentEncoding.parse("GZIP") == Header.ContentEncoding.GZip,
          Header.ContentTransferEncoding.parse("BINARY") == Header.ContentTransferEncoding.Binary,
          Header.Connection.parse("KEEP-ALIVE") == Header.Connection.KeepAlive,
          Header.TransferEncoding.parse("IDENTITY") == Header.TransferEncoding.Identity,
          Header.CacheControl.parse("PRIVATE") == Header.CacheControl.Private,
          Header.CacheControl.parse("MIN-FRESH=5") == Header.CacheControl.MinFresh(5L),
          Header.AcceptEncoding.parse("IDENTITY") == Header.AcceptEncoding.Identity(Maybe.absent),
          Header.XFrameOptions.parse("SAMEORIGIN") == Header.XFrameOptions.SameOrigin
        )
      } finally Locale.setDefault(previous)
      assertTrue(checks.forall(identity))
    }
  )
}
