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

package zio.blocks.jwt

import zio.blocks.chunk.Chunk
import zio.test._

/**
 * Cross-platform regression tests for RFC 7515/7519 validation and parser
 * hardening: critical headers, exp boundary, duplicate JSON keys, strict UTF-8,
 * NumericDate resource bounds, HMAC key confusion and output escaping.
 */
object JwtSecurityHardeningSpec extends ZIOSpecDefault {

  private val key256     = Array.fill(32)(0x01.toByte)
  private val headerJson = JwtHeader.render(JwtHeader(Algorithm.HS256))

  private def rawTokenBytes(
    headerBytes: Array[Byte],
    payloadBytes: Array[Byte],
    key: Array[Byte] = key256
  ): String = {
    val headerSegment  = Base64Url.encode(headerBytes)
    val payloadSegment = Base64Url.encode(payloadBytes)
    val signingInput   = headerSegment + "." + payloadSegment
    val signature      = JwtCrypto.backend
      .sign(JwtText.encodeUtf8(signingInput), key, Algorithm.HS256)
      .fold(error => throw error, Base64Url.encode)
    signingInput + "." + signature
  }

  private def rawToken(headerJson: String, payloadJson: String): String =
    rawTokenBytes(headerJson.getBytes("UTF-8"), payloadJson.getBytes("UTF-8"))

  private def decodeRaw(payloadJson: String): Either[JwtError, JwtClaims] =
    Jwt.decode(rawToken(headerJson, payloadJson), key256, Algorithm.HS256)

  private def decodeRawWith(headerJson: String, payloadJson: String): Either[JwtError, JwtClaims] =
    Jwt.decode(rawToken(headerJson, payloadJson), key256, Algorithm.HS256)

  def spec: Spec[TestEnvironment, Any] = suite("JwtSecurityHardeningSpec")(
    suite("crit header (RFC 7515 4.1.11)")(
      test("rejects an unknown critical extension in a valid signed token") {
        val token = rawToken(
          """{"alg":"HS256","typ":"JWT","crit":["x-custom-policy"],"x-custom-policy":"require-mfa"}""",
          """{"sub":"user"}"""
        )
        val result = Jwt.decode(token, key256, Algorithm.HS256)
        assertTrue(result == Left(JwtError.InvalidClaim("crit", "unsupported critical header: x-custom-policy")))
      },
      test("rejects crit with malformed values (non-array, non-string, null, empty)") {
        val nonArray  = decodeRawWith("""{"alg":"HS256","crit":"b64"}""", """{"sub":"x"}""")
        val nonString = decodeRawWith("""{"alg":"HS256","crit":[123]}""", """{"sub":"x"}""")
        val nullEntry = decodeRawWith("""{"alg":"HS256","crit":[null]}""", """{"sub":"x"}""")
        val emptyList = decodeRawWith("""{"alg":"HS256","crit":[]}""", """{"sub":"x"}""")
        assertTrue(nonArray.isLeft) &&
        assertTrue(nonString.isLeft) &&
        assertTrue(nullEntry.isLeft) &&
        assertTrue(emptyList.isLeft) &&
        assertTrue(nonArray.left.exists(_.isInstanceOf[JwtError.InvalidClaim])) &&
        assertTrue(emptyList.left.exists(_.isInstanceOf[JwtError.InvalidClaim]))
      },
      test("rejects unsupported RFC 7797 b64=false extension listed in crit") {
        val result = decodeRawWith(
          """{"alg":"HS256","b64":false,"crit":["b64"]}""",
          """{"sub":"x"}"""
        )
        assertTrue(result.left.exists(_.isInstanceOf[JwtError.InvalidClaim]))
      },
      test("decodeWithoutVerification also rejects unknown crit") {
        val token = rawToken("""{"alg":"HS256","crit":["exp"]}""", """{"sub":"x"}""")
        assertTrue(Jwt.decodeWithoutVerification(token).left.exists(_.isInstanceOf[JwtError.InvalidClaim]))
      }
    ),
    suite("algorithm header hardening")(
      test("rejects alg none and case-variant algorithm names") {
        val none  = decodeRawWith("""{"alg":"none"}""", """{"sub":"x"}""")
        val lower = decodeRawWith("""{"alg":"hs256"}""", """{"sub":"x"}""")
        val mixed = decodeRawWith("""{"alg":"None"}""", """{"sub":"x"}""")
        assertTrue(none == Left(JwtError.UnsupportedAlgorithm("none"))) &&
        assertTrue(lower == Left(JwtError.UnsupportedAlgorithm("hs256"))) &&
        assertTrue(mixed == Left(JwtError.UnsupportedAlgorithm("None")))
      },
      test("rejects duplicate alg keys in a header instead of picking one") {
        val token  = rawToken("""{"alg":"HS256","alg":"none"}""", """{"sub":"x"}""")
        val result = Jwt.decode(token, key256, Algorithm.HS256)
        assertTrue(result == Left(JwtError.InvalidToken("duplicate field name")))
      }
    ),
    suite("time claim boundaries")(
      test("exp equal to now is expired, one second earlier is still valid") {
        val token  = rawToken(headerJson, """{"sub":"x","exp":1000}""")
        val atExp  = Jwt.decode(token, key256, Algorithm.HS256, JwtDecodeOptions(nowSeconds = Some(1000L)))
        val before = Jwt.decode(token, key256, Algorithm.HS256, JwtDecodeOptions(nowSeconds = Some(999L)))
        assertTrue(atExp == Left(JwtError.ExpiredToken(1000L, 1000L))) &&
        assertTrue(before.isRight)
      },
      test("clock skew boundary is inclusive at exp plus skew") {
        val token   = rawToken(headerJson, """{"sub":"x","exp":1000}""")
        val atLimit = Jwt.decode(
          token,
          key256,
          Algorithm.HS256,
          JwtDecodeOptions(clockSkewSeconds = 10L, nowSeconds = Some(1010L))
        )
        val withinLimit = Jwt.decode(
          token,
          key256,
          Algorithm.HS256,
          JwtDecodeOptions(clockSkewSeconds = 10L, nowSeconds = Some(1009L))
        )
        assertTrue(atLimit == Left(JwtError.ExpiredToken(1000L, 1010L))) &&
        assertTrue(withinLimit.isRight)
      },
      test("nbf equal to now is accepted, one second before is not yet valid") {
        val token  = rawToken(headerJson, """{"sub":"x","nbf":1000}""")
        val atNbf  = Jwt.decode(token, key256, Algorithm.HS256, JwtDecodeOptions(nowSeconds = Some(1000L)))
        val before = Jwt.decode(token, key256, Algorithm.HS256, JwtDecodeOptions(nowSeconds = Some(999L)))
        assertTrue(atNbf.isRight) &&
        assertTrue(before == Left(JwtError.NotYetValid(1000L, 999L)))
      },
      test("huge exponent NumericDate is rejected without expanding the BigDecimal") {
        val huge         = decodeRaw("""{"sub":"x","exp":1e999999999}""")
        val hugeNegative = decodeRaw("""{"sub":"x","nbf":-1e999999999}""")
        assertTrue(huge.left.exists(_.isInstanceOf[JwtError.InvalidClaim])) &&
        assertTrue(hugeNegative.left.exists(_.isInstanceOf[JwtError.InvalidClaim]))
      },
      test("fractional and tiny NumericDates still floor as before") {
        val tinyDecode = Jwt.decode(
          rawToken(headerJson, """{"sub":"x","exp":0.999}"""),
          key256,
          Algorithm.HS256,
          JwtDecodeOptions(nowSeconds = Some(0L))
        )
        assertTrue(tinyDecode == Left(JwtError.ExpiredToken(0L, 0L)))
      }
    ),
    suite("requiring exp")(
      test("a token without exp, or with exp null, is accepted by default") {
        val missing = decodeRaw("""{"sub":"x"}""")
        val isNull  = decodeRaw("""{"sub":"x","exp":null}""")
        assertTrue(!JwtDecodeOptions.Default.requireExp) &&
        assertTrue(missing.map(_.exp) == Right(None)) &&
        assertTrue(isNull.map(_.exp) == Right(None))
      },
      test("requireExp rejects a missing or null exp with MissingClaim") {
        val options                 = JwtDecodeOptions(nowSeconds = Some(0L), requireExp = true)
        def decode(payload: String) = Jwt.decode(rawToken(headerJson, payload), key256, Algorithm.HS256, options)
        assertTrue(decode("""{"sub":"x"}""") == Left(JwtError.MissingClaim("exp"))) &&
        assertTrue(decode("""{"sub":"x","exp":null}""") == Left(JwtError.MissingClaim("exp")))
      },
      test("requireExp accepts a live token and still checks its expiry and type") {
        val options                            = JwtDecodeOptions(nowSeconds = Some(999L), requireExp = true)
        def decode(payload: String, now: Long) =
          Jwt.decode(rawToken(headerJson, payload), key256, Algorithm.HS256, options.copy(nowSeconds = Some(now)))
        assertTrue(decode("""{"sub":"x","exp":1000}""", 999L).map(_.exp) == Right(Some(1000L))) &&
        assertTrue(decode("""{"sub":"x","exp":1000}""", 1000L) == Left(JwtError.ExpiredToken(1000L, 1000L))) &&
        assertTrue(
          decode("""{"sub":"x","exp":"1000"}""", 999L) == Left(JwtError.InvalidClaim("exp", "must be a number"))
        )
      },
      test("requireExp is reported before nbf, iss and aud, and after the signature") {
        val options = JwtDecodeOptions(
          issuer = Some("me"),
          expectedAudience = Some("you"),
          nowSeconds = Some(0L),
          requireExp = true
        )
        val token    = rawToken(headerJson, """{"sub":"x","nbf":1000}""")
        val result   = Jwt.decode(token, key256, Algorithm.HS256, options)
        val otherKey = Jwt.decode(token, Array.fill(32)(0x02.toByte), Algorithm.HS256, options)
        assertTrue(result == Left(JwtError.MissingClaim("exp"))) &&
        assertTrue(otherKey == Left(JwtError.InvalidSignature("HS256")))
      }
    ),
    suite("JSON parsing hardening")(
      test("rejects duplicate claim keys in payload and nested objects") {
        val topLevel = decodeRaw("""{"sub":"user","sub":"admin"}""")
        val nested   = decodeRaw("""{"sub":"user","meta":{"role":"user","role":"admin"}}""")
        assertTrue(topLevel == Left(JwtError.InvalidToken("duplicate field name"))) &&
        assertTrue(nested == Left(JwtError.InvalidToken("duplicate field name")))
      },
      test("rejects leading zeros and other malformed JSON numbers") {
        val payload  = decodeRaw("""{"sub":"x","n":01}""")
        val negative = decodeRaw("""{"sub":"x","n":-01}""")
        val header   = decodeRawWith("""{"alg":"HS256","n":01}""", """{"sub":"x"}""")
        assertTrue(payload == Left(JwtError.InvalidToken("leading zero in number"))) &&
        assertTrue(negative == Left(JwtError.InvalidToken("leading zero in number"))) &&
        assertTrue(header == Left(JwtError.InvalidToken("leading zero in number")))
      },
      test("rejects non-ASCII digits in JSON numbers and JwtValue.Num") {
        val arabicTwo = 0x0662.toChar
        val payload   = decodeRaw(s"""{"sub":"x","n":1$arabicTwo}""")
        val header    = decodeRawWith(s"""{"alg":"HS256","n":1$arabicTwo}""", """{"sub":"x"}""")
        val signed    = Jwt.sign(JwtClaims(extra = Map("n" -> JwtValue.Num(s"1$arabicTwo"))), key256, Algorithm.HS256)
        assertTrue(payload.left.exists(_.isInstanceOf[JwtError.InvalidToken])) &&
        assertTrue(header.left.exists(_.isInstanceOf[JwtError.InvalidToken])) &&
        assertTrue(signed == Left(JwtError.InvalidClaim("n", "not a JSON number")))
      },
      test("rejects non-JSON whitespace and signed unicode escapes") {
        val verticalTab = decodeRawWith("{\u000b\"alg\":\"HS256\"}", """{"sub":"x"}""")
        val formFeed    = decodeRawWith("{\f\"alg\":\"HS256\"}", """{"sub":"x"}""")
        val plusEscape  = decodeRaw("{\"sub\":\"\\u+041\"}")
        val minusEscape = decodeRaw("{\"sub\":\"\\u-041\"}")
        assertTrue(verticalTab == Left(JwtError.InvalidToken("expected '\"'"))) &&
        assertTrue(formFeed == Left(JwtError.InvalidToken("expected '\"'"))) &&
        assertTrue(plusEscape == Left(JwtError.InvalidToken("invalid unicode escape"))) &&
        assertTrue(minusEscape == Left(JwtError.InvalidToken("invalid unicode escape")))
      },
      test("rejects unpaired surrogates and roundtrips a valid surrogate pair") {
        val highOnly = decodeRaw("{\"sub\":\"\\ud800\"}")
        val lowOnly  = decodeRaw("{\"sub\":\"\\udc00\"}")
        val pair     = decodeRaw("{\"sub\":\"\\ud83d\\ude00\"}")
        assertTrue(highOnly == Left(JwtError.InvalidToken("unpaired unicode surrogate"))) &&
        assertTrue(lowOnly == Left(JwtError.InvalidToken("unpaired unicode surrogate"))) &&
        assertTrue(pair.map(_.sub) == Right(Some("\ud83d\ude00")))
      },
      test("rejects malformed, overlong and surrogate UTF-8 in header and payload") {
        val prefix                                     = """{"sub":"x","v":""""
        val suffix                                     = "\"}"
        def payloadOf(bytes: Array[Byte]): Array[Byte] =
          Array.concat(prefix.getBytes("UTF-8"), bytes, suffix.getBytes("UTF-8"))
        val malformed = Jwt.decode(
          rawTokenBytes(headerJson.getBytes("UTF-8"), payloadOf(Array(0xff.toByte))),
          key256,
          Algorithm.HS256
        )
        val overlong = Jwt.decode(
          rawTokenBytes(headerJson.getBytes("UTF-8"), payloadOf(Array(0xc0.toByte, 0xaf.toByte))),
          key256,
          Algorithm.HS256
        )
        val surrogate = Jwt.decode(
          rawTokenBytes(headerJson.getBytes("UTF-8"), payloadOf(Array(0xed.toByte, 0xa0.toByte, 0x80.toByte))),
          key256,
          Algorithm.HS256
        )
        val badHeaderPrefix = """{"alg":"HS256","x":""""
        val badHeaderBytes  =
          Array.concat(badHeaderPrefix.getBytes("UTF-8"), Array(0xc0.toByte, 0xaf.toByte), "\"}".getBytes("UTF-8"))
        val badHeader = Jwt.decode(
          rawTokenBytes(badHeaderBytes, """{"sub":"x"}""".getBytes("UTF-8")),
          key256,
          Algorithm.HS256
        )
        assertTrue(malformed == Left(JwtError.InvalidToken("invalid UTF-8"))) &&
        assertTrue(overlong == Left(JwtError.InvalidToken("invalid UTF-8"))) &&
        assertTrue(surrogate == Left(JwtError.InvalidToken("invalid UTF-8"))) &&
        assertTrue(badHeader == Left(JwtError.InvalidToken("invalid UTF-8")))
      },
      test("rejects unescaped control characters and preserves escaped control characters") {
        val rawControl = Jwt.decode(
          rawTokenBytes(headerJson.getBytes("UTF-8"), "{\"sub\":\"a\nb\"}".getBytes("UTF-8")),
          key256,
          Algorithm.HS256
        )
        val value   = "line1\nline2\t\"quoted\"\\\u0000\u001f"
        val claims  = JwtClaims(sub = Some(value), extra = Map("text" -> JwtValue.Str(value)))
        val token   = Jwt.sign(claims, key256, Algorithm.HS256).fold(e => throw e, identity)
        val decoded = Jwt.decode(token, key256, Algorithm.HS256)
        assertTrue(rawControl == Left(JwtError.InvalidToken("unescaped control character"))) &&
        assertTrue(decoded.map(_.sub) == Right(Some(value))) &&
        assertTrue(decoded.map(_.extra.get("text")) == Right(Some(JwtValue.Str(value))))
      },
      test("escapes header kid quotes, backslashes and newlines safely") {
        val kid     = "key\"\\\n\u0000id"
        val header  = JwtHeader(Algorithm.HS256, kid = Some(kid))
        val token   = Jwt.sign(JwtClaims(sub = Some("x")), key256, Algorithm.HS256, header).fold(e => throw e, identity)
        val decoded = Jwt.decodeWithoutVerification(token)
        assertTrue(decoded.map(_._1.kid) == Right(Some(kid)))
      }
    ),
    suite("zip and compressed payload handling")(
      test("does not decompress a payload whose header declares zip") {
        // Raw DEFLATE of {"hello": "world"} from the PyJWT compressed-payload test vector.
        val compressedPayload = "q1bKSM3JyVeyUlAqzy_KSVGqBQA"
        val headerSegment     = Base64Url.encode(
          """{"alg":"HS256","typ":"JWT","zip":"DEF"}""".getBytes("UTF-8")
        )
        val signingInput = headerSegment + "." + compressedPayload
        val signature    = JwtCrypto.backend
          .sign(JwtText.encodeUtf8(signingInput), key256, Algorithm.HS256)
          .fold(e => throw e, Base64Url.encode)
        val token  = signingInput + "." + signature
        val result = Jwt.decode(token, key256, Algorithm.HS256)
        assertTrue(result.left.exists(_.isInstanceOf[JwtError.InvalidToken]))
      }
    ),
    suite("HMAC key confusion")(
      test("rejects PEM and OpenSSH public keys used as HMAC secrets") {
        val pemKey =
          "-----BEGIN PUBLIC KEY-----\nMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE\n-----END PUBLIC KEY-----".getBytes("UTF-8")
        val sshKey =
          "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIPL1I9oiq+B8crkmuV4YViiUnhdLjCp3hvy1bNGuGfNL".getBytes("UTF-8")
        val claims    = JwtClaims(sub = Some("x"))
        val pemSign   = Jwt.sign(claims, pemKey, Algorithm.HS256)
        val sshSign   = Jwt.sign(claims, sshKey, Algorithm.HS256)
        val pemVerify = JwtCrypto.backend
          .verify("data".getBytes("UTF-8"), Array.fill(32)(0x00.toByte), pemKey, Algorithm.HS256)
        assertTrue(pemSign.left.exists(_.isInstanceOf[JwtError.InvalidKey])) &&
        assertTrue(sshSign.left.exists(_.isInstanceOf[JwtError.InvalidKey])) &&
        assertTrue(pemVerify.left.exists(_.isInstanceOf[JwtError.InvalidKey]))
      }
    ),
    suite("decodeWithoutVerification format checks")(
      test("rejects a signature segment that is not canonical base64url") {
        val token       = Jwt.sign(JwtClaims(sub = Some("x")), key256, Algorithm.HS256).fold(e => throw e, identity)
        val parts       = token.split('.')
        val badChars    = parts(0) + "." + parts(1) + ".@@"
        val badTrailing = parts(0) + "." + parts(1) + ".AB"
        assertTrue(
          Jwt.decodeWithoutVerification(badChars) == Left(JwtError.InvalidToken("invalid base64url character"))
        ) &&
        assertTrue(Jwt.decodeWithoutVerification(badTrailing).left.exists(_.isInstanceOf[JwtError.InvalidToken]))
      }
    ),
    suite("depth boundary for objects and arrays")(
      test("objects and arrays at the same nesting depth share the same limit") {
        val payloadObj          = """{"a":{}}"""
        val payloadArr          = """{"a":[]}"""
        val payloadObj3         = """{"a":{"b":1}}"""
        val payloadArr3         = """{"a":[1]}"""
        val limits              = JwtLimits(maxDepth = 2)
        def parse(json: String) = JwtClaims.parse(Base64Url.encode(json.getBytes("UTF-8")), limits)
        assertTrue(parse(payloadObj).isRight) &&
        assertTrue(parse(payloadArr).isRight) &&
        assertTrue(parse(payloadObj3).left.exists(_.isInstanceOf[JwtError.TooDeep])) &&
        assertTrue(parse(payloadArr3).left.exists(_.isInstanceOf[JwtError.TooDeep]))
      }
    ),
    suite("signing limits and claim validation")(
      test("sign applies maxDepth, maxFields and maxArrayElements like decode") {
        def shapeLimits(limits: JwtLimits, claims: JwtClaims): Either[JwtError, String] =
          Jwt.sign(claims, key256, Algorithm.HS256, JwtSignOptions(limits = limits))
        val deepClaims =
          JwtClaims(extra = Map("a" -> JwtValue.Obj(Map("b" -> JwtValue.Obj(Map("c" -> JwtValue.Num("1")))))))
        val manyFields = JwtClaims(extra = (0 until 5).map(i => s"k$i" -> (JwtValue.Str("v"): JwtValue)).toMap)
        val manyItems  =
          JwtClaims(extra = Map("arr" -> JwtValue.Arr(JwtValue.Num("1"), JwtValue.Num("2"), JwtValue.Num("3"))))
        assertTrue(shapeLimits(JwtLimits(maxDepth = 2), deepClaims).left.exists(_.isInstanceOf[JwtError.TooDeep])) &&
        assertTrue(
          shapeLimits(JwtLimits(maxFields = 2), manyFields).left.exists(_.isInstanceOf[JwtError.TooManyFields])
        ) &&
        assertTrue(
          shapeLimits(JwtLimits(maxArrayElements = 2), manyItems).left.exists(_.isInstanceOf[JwtError.TooManyElements])
        )
      },
      test("sign rejects a malformed JwtValue.Num instead of emitting invalid JSON") {
        val claims = JwtClaims(extra = Map("quota" -> JwtValue.Num("10 GB")))
        val result = Jwt.sign(claims, key256, Algorithm.HS256)
        assertTrue(result == Left(JwtError.InvalidClaim("quota", "not a JSON number")))
        val nested = JwtClaims(extra = Map("nested" -> JwtValue.Obj(Map("v" -> JwtValue.Num("01")))))
        assertTrue(
          Jwt.sign(nested, key256, Algorithm.HS256) == Left(JwtError.InvalidClaim("nested", "not a JSON number"))
        )
      }
    ),
    suite("unpaired surrogates when signing")(
      test("sign rejects an unpaired surrogate in every header and claim string") {
        // Built from code units so that no compiler or serializer can replace a lone surrogate.
        val high                          = 0xd800.toChar.toString
        val low                           = 0xdc00.toChar.toString
        val bad                           = "admin" + high
        def signClaims(c: JwtClaims)      = Jwt.sign(c, key256, Algorithm.HS256)
        def signHeader(header: JwtHeader) = Jwt.sign(JwtClaims(sub = Some("x")), key256, Algorithm.HS256, header)
        val results                       = Chunk(
          "sub"                 -> signClaims(JwtClaims(sub = Some(bad))),
          "sub, low surrogate"  -> signClaims(JwtClaims(sub = Some(low + "admin"))),
          "sub, reversed pair"  -> signClaims(JwtClaims(sub = Some(low + high))),
          "sub, high then text" -> signClaims(JwtClaims(sub = Some(high + "admin"))),
          "iss"                 -> signClaims(JwtClaims(iss = Some(bad))),
          "jti"                 -> signClaims(JwtClaims(jti = Some(bad))),
          "aud"                 -> signClaims(JwtClaims(aud = Some(JwtAudience.single(bad)))),
          "aud array"           -> signClaims(JwtClaims(aud = Some(JwtAudience.multiple("ok", bad)))),
          "extra value"         -> signClaims(JwtClaims(extra = Map("role" -> JwtValue.Str(bad)))),
          "extra name"          -> signClaims(JwtClaims(extra = Map(bad -> JwtValue.Bool(true)))),
          "nested array"        -> signClaims(JwtClaims(extra = Map("a" -> JwtValue.Arr(JwtValue.Str(bad))))),
          "nested name"         -> signClaims(
            JwtClaims(extra = Map("o" -> JwtValue.Obj(Map(bad -> (JwtValue.Null: JwtValue)))))
          ),
          "kid" -> signHeader(JwtHeader(Algorithm.HS256, kid = Some(bad))),
          "typ" -> signHeader(JwtHeader(Algorithm.HS256, typ = bad))
        )
        val expected = Left(JwtError.InvalidToken("unpaired unicode surrogate"))
        assertTrue(results.collect { case (field, result) if result != expected => field -> result }.isEmpty)
      },
      test("sign keeps valid surrogate pairs and ordinary non-ASCII text") {
        val value  = "admin \u00e9 \u20ac " + 0xd83d.toChar + 0xde00.toChar
        val claims = JwtClaims(
          sub = Some(value),
          aud = Some(JwtAudience.single(value)),
          extra = Map(value -> JwtValue.Str(value))
        )
        val header  = JwtHeader(Algorithm.HS256, kid = Some(value))
        val decoded = Jwt
          .sign(claims, key256, Algorithm.HS256, header)
          .flatMap(Jwt.decodeWithoutVerification(_))
        assertTrue(decoded == Right((header, claims)))
      }
    ),
    suite("signed claim rendering")(
      test("rejects every registered claim name supplied through extra") {
        val names   = Seq("iss", "sub", "aud", "exp", "nbf", "iat", "jti")
        val results = names.map { name =>
          Jwt.sign(JwtClaims(extra = Map(name -> JwtValue.Str("x"))), key256, Algorithm.HS256)
        }
        val allRejected = results.zip(names).forall { case (result, name) =>
          result == Left(JwtError.InvalidClaim(name, "registered claim must be set through its typed field"))
        }
        assertTrue(allRejected)
      },
      test("render omits registered names from extra so it never emits duplicate keys") {
        val rendered = JwtClaims.render(
          JwtClaims(sub = Some("user"), extra = Map("sub" -> JwtValue.Str("admin"), "role" -> JwtValue.Str("reader")))
        )
        assertTrue(rendered == """{"sub":"user","role":"reader"}""")
      }
    )
  )
}
