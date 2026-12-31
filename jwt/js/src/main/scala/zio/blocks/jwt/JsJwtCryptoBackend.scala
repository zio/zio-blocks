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

import scala.scalajs.js
import scala.scalajs.js.Dynamic.{global => g}
import scala.scalajs.js.typedarray.{Int8Array, Uint8Array}
import scala.util.control.NonFatal

private[jwt] object JsCryptoCapability {
  private def defaultProbe(): Boolean =
    try {
      if (js.isUndefined(g.require) || g.require == null) false
      else {
        val c = g.require("crypto")
        !js.isUndefined(c) && c != null && !js.isUndefined(c.createSign) && !js.isUndefined(c.createVerify)
      }
    } catch {
      case _: js.JavaScriptException => false
      case NonFatal(_)               => false
    }

  private val probeRef =
    new java.util.concurrent.atomic.AtomicReference[() => Boolean](() => defaultProbe())

  def isAvailable: Boolean = probeRef.get()()

  def setForTest(value: Option[Boolean]): Unit =
    probeRef.set(value match {
      case Some(v) => () => v
      case None    => () => defaultProbe()
    })
}

/**
 * A [[JwtCryptoBackend]] for Scala.js. It supports `HS*` with the built-in pure
 * Scala implementation, and `RS*` and `ES*` through the `crypto` module of
 * Node.js. `PS*` and `EdDSA` are not supported. Key type, RSA size and EC curve
 * inspection for `RS*` and `ES*` requires Node.js 15.7 or newer, where
 * `KeyObject.asymmetricKeyDetails` is available. Call `install()` once at
 * startup so that [[Jwt]] uses it; until then the built-in backend handles HMAC
 * algorithms.
 */
object JsJwtCryptoBackend extends JwtCryptoBackend {

  /**
   * Makes this backend the one [[JwtCrypto]] uses, replacing the backend
   * installed before.
   */
  def install(): Unit = JwtCrypto.installBackend(this)

  /**
   * `HS256`, `HS384`, `HS512`, `RS256`, `RS384`, `RS512`, `ES256`, `ES384` and
   * `ES512`.
   */
  val supportedAlgorithms: Set[Algorithm] =
    Set(
      Algorithm.HS256,
      Algorithm.HS384,
      Algorithm.HS512,
      Algorithm.RS256,
      Algorithm.RS384,
      Algorithm.RS512,
      Algorithm.ES256,
      Algorithm.ES384,
      Algorithm.ES512
    )

  /**
   * Signs `data` with `key` and returns the raw signature bytes. `HS*` take the
   * secret bytes (at least 32, 48 or 64 for `HS256`, `HS384`, `HS512`). `RS*`
   * take a PKCS#8 DER RSA private key of at least 2048 bits, and `ES*` a PKCS#8
   * DER EC private key on the curve of the algorithm; `ES*` return the
   * signature as fixed-width `r || s` (64, 96 or 132 bytes). A key of another
   * type, an RSA key under 2048 bits, or an EC key on the wrong curve returns
   * `InvalidKey`.
   *
   * It returns `UnsupportedAlgorithm` for `PS*` and `EdDSA`, and for `RS*` and
   * `ES*` when the Node.js `crypto` module is not available. A short `HS*` key
   * or one that looks like asymmetric key material gives `InvalidKey`; a key
   * Node.js cannot decode also gives `InvalidKey`.
   */
  def sign(data: Array[Byte], key: Array[Byte], alg: Algorithm): Either[JwtError, Array[Byte]] = alg match {
    case Algorithm.HS256 | Algorithm.HS384 | Algorithm.HS512 =>
      SharedJwtCryptoBackend.sign(data, key, alg)
    case Algorithm.RS256 | Algorithm.RS384 | Algorithm.RS512 =>
      if (!JsCryptoCapability.isAvailable) Left(JwtError.UnsupportedAlgorithm(alg.name))
      else withNodeCrypto(signWithAsymmetric(data, key, alg))
    case Algorithm.ES256 | Algorithm.ES384 | Algorithm.ES512 =>
      if (!JsCryptoCapability.isAvailable) Left(JwtError.UnsupportedAlgorithm(alg.name))
      else withNodeCrypto(EcdsaDer.derToP1363(signWithAsymmetric(data, key, alg), ecComponentSize(alg)))
    case _ =>
      Left(JwtError.UnsupportedAlgorithm(alg.name))
  }

  /**
   * Checks `signature` over `data` against `key`. The key is a raw secret for
   * `HS*` and an X.509 SubjectPublicKeyInfo DER public key for `RS*` and `ES*`.
   *
   * It returns `Right(false)` for a signature that does not match, and
   * `InvalidSignature` for an `ES*` signature of the wrong length. Key type,
   * RSA key size and EC curve are checked as in `sign`; a key of the wrong type
   * or curve, an RSA key under 2048 bits, or a public key Node.js cannot decode
   * gives `InvalidKey`.
   */
  def verify(data: Array[Byte], signature: Array[Byte], key: Array[Byte], alg: Algorithm): Either[JwtError, Boolean] =
    alg match {
      case Algorithm.HS256 | Algorithm.HS384 | Algorithm.HS512 =>
        SharedJwtCryptoBackend.verify(data, signature, key, alg)
      case Algorithm.RS256 | Algorithm.RS384 | Algorithm.RS512 =>
        if (!JsCryptoCapability.isAvailable) Left(JwtError.UnsupportedAlgorithm(alg.name))
        else withNodeCrypto(verifyWithAsymmetric(data, signature, key, alg))
      case Algorithm.ES256 | Algorithm.ES384 | Algorithm.ES512 =>
        if (!JsCryptoCapability.isAvailable) Left(JwtError.UnsupportedAlgorithm(alg.name))
        else
          withNodeCrypto(
            verifyWithAsymmetric(data, EcdsaDer.p1363ToDer(signature, ecComponentSize(alg)), key, alg)
          )
      case _ =>
        Left(JwtError.UnsupportedAlgorithm(alg.name))
    }

  private def nodeCrypto: js.Dynamic = g.require("crypto")

  private def signWithAsymmetric(data: Array[Byte], key: Array[Byte], alg: Algorithm): Array[Byte] = {
    val crypto = nodeCrypto
    val keyObj = loadPrivateKeyObject(key)
    validateKey(keyObj, alg)
    val signer = crypto.createSign(nodeAlgorithm(alg))
    signer.update(bytesToBuffer(data))
    bufferToBytes(signer.sign(keyObj))
  }

  private def verifyWithAsymmetric(
    data: Array[Byte],
    signature: Array[Byte],
    key: Array[Byte],
    alg: Algorithm
  ): Boolean = {
    val crypto = nodeCrypto
    val keyObj = loadPublicKeyObject(key)
    validateKey(keyObj, alg)
    val verifier = crypto.createVerify(nodeAlgorithm(alg))
    verifier.update(bytesToBuffer(data))
    verifier.verify(keyObj, bytesToBuffer(signature)).asInstanceOf[Boolean]
  }

  private def loadPrivateKeyObject(key: Array[Byte]): js.Dynamic =
    try {
      nodeCrypto.createPrivateKey(
        js.Dynamic.literal(
          key = bytesToBuffer(key),
          format = "der",
          `type` = "pkcs8"
        )
      )
    } catch {
      case js.JavaScriptException(err) =>
        throw new IllegalArgumentException(s"invalid private key: ${jsErrorMessage(err)}")
    }

  private def loadPublicKeyObject(key: Array[Byte]): js.Dynamic =
    try {
      nodeCrypto.createPublicKey(
        js.Dynamic.literal(
          key = bytesToBuffer(key),
          format = "der",
          `type` = "spki"
        )
      )
    } catch {
      case js.JavaScriptException(err) =>
        throw new IllegalArgumentException(s"invalid public key: ${jsErrorMessage(err)}")
    }

  private def validateKey(keyObj: js.Dynamic, alg: Algorithm): Unit = {
    val keyType = keyTypeOf(keyObj)
    alg match {
      case Algorithm.RS256 | Algorithm.RS384 | Algorithm.RS512 =>
        if (keyType != "rsa")
          throw new IllegalArgumentException(s"${alg.name} requires an RSA key, got $keyType")
        val details = keyObj.asymmetricKeyDetails
        if (js.isUndefined(details) || details == null || js.isUndefined(details.modulusLength))
          throw new IllegalArgumentException(s"${alg.name} requires Node.js 15.7+ to inspect RSA key size")
        val bits = details.modulusLength.asInstanceOf[Int]
        if (bits < 2048)
          throw new IllegalArgumentException(s"${alg.name} RSA key too weak: $bits bits, minimum 2048 bits required")
      case Algorithm.ES256 | Algorithm.ES384 | Algorithm.ES512 =>
        if (keyType != "ec")
          throw new IllegalArgumentException(s"${alg.name} requires an EC key, got $keyType")
        val expectedCurve = alg match {
          case Algorithm.ES256 => "prime256v1"
          case Algorithm.ES384 => "secp384r1"
          case _               => "secp521r1"
        }
        val details = keyObj.asymmetricKeyDetails
        if (js.isUndefined(details) || details == null || js.isUndefined(details.namedCurve))
          throw new IllegalArgumentException(s"${alg.name} requires Node.js 15.7+ to inspect EC key curve")
        val actualCurve = details.namedCurve.asInstanceOf[String]
        if (actualCurve != expectedCurve)
          throw new IllegalArgumentException(
            s"${alg.name} EC key curve mismatch: $actualCurve, expected $expectedCurve"
          )
      case _ => ()
    }
  }

  private def keyTypeOf(keyObj: js.Dynamic): String = {
    val keyType = keyObj.asymmetricKeyType
    if (js.isUndefined(keyType) || keyType == null) "unknown" else keyType.asInstanceOf[String]
  }

  private def nodeAlgorithm(alg: Algorithm): String = alg match {
    case Algorithm.RS256 => "RSA-SHA256"
    case Algorithm.RS384 => "RSA-SHA384"
    case Algorithm.RS512 => "RSA-SHA512"
    case Algorithm.ES256 => "SHA256"
    case Algorithm.ES384 => "SHA384"
    case Algorithm.ES512 => "SHA512"
    case other           => throw new IllegalArgumentException("unsupported algorithm: " + other.name)
  }

  private def bytesToBuffer(bytes: Array[Byte]): js.Dynamic = {
    val uint8 = new Uint8Array(bytes.length)
    var index = 0
    while (index < bytes.length) {
      uint8(index) = (bytes(index) & 0xff).toShort
      index += 1
    }
    g.Buffer.from(uint8.buffer.asInstanceOf[js.typedarray.ArrayBuffer], uint8.byteOffset, uint8.byteLength)
  }

  private def bufferToBytes(buffer: js.Dynamic): Array[Byte] = {
    val offset = buffer.byteOffset.asInstanceOf[Int]
    val length = buffer.length.asInstanceOf[Int]
    val buf    = buffer.buffer.asInstanceOf[js.typedarray.ArrayBuffer]
    new Int8Array(buf, offset, length).toArray
  }

  private def ecComponentSize(alg: Algorithm): Int = alg match {
    case Algorithm.ES256 => 32
    case Algorithm.ES384 => 48
    case Algorithm.ES512 => 66
    case _               => throw new IllegalArgumentException("unsupported ECDSA algorithm: " + alg.name)
  }

  private def withNodeCrypto[A](thunk: => A): Either[JwtError, A] =
    try Right(thunk)
    catch {
      case e: IllegalArgumentException =>
        val msg   = Option(e.getMessage).getOrElse(e.getClass.getName)
        val lower = msg.toLowerCase
        if (lower.contains("key") || lower.contains("hmac")) Left(JwtError.InvalidKey(msg))
        else if (
          lower.contains("der") || lower.contains("p1363") || lower
            .contains("ecdsa") || lower.contains("p-521") || lower.contains("signature")
        )
          Left(JwtError.InvalidSignature(msg))
        else Left(JwtError.InvalidToken(msg))
      case js.JavaScriptException(err) =>
        val msg   = jsErrorMessage(err)
        val lower = msg.toLowerCase
        if (
          lower.contains("require is not defined") ||
          lower.contains("cannot find module") ||
          lower.contains("crypto") && lower.contains("not defined") ||
          lower.contains("is not a function")
        ) Left(JwtError.UnsupportedAlgorithm(msg))
        else if (lower.contains("unsupported") || lower.contains("not supported"))
          Left(JwtError.UnsupportedAlgorithm(msg))
        else if (lower.contains("key")) Left(JwtError.InvalidKey(msg))
        else if (lower.contains("der") || lower.contains("signature")) Left(JwtError.InvalidSignature(msg))
        else Left(JwtError.InvalidToken(msg))
      case e: Exception =>
        val msg   = Option(e.getMessage).getOrElse(e.getClass.getName)
        val lower = msg.toLowerCase
        if (lower.contains("unsupported")) Left(JwtError.UnsupportedAlgorithm(msg))
        else if (lower.contains("key")) Left(JwtError.InvalidKey(msg))
        else if (lower.contains("der") || lower.contains("p1363") || lower.contains("signature"))
          Left(JwtError.InvalidSignature(msg))
        else Left(JwtError.InvalidToken(msg))
    }

  private def jsErrorMessage(err: Any): String =
    if (err == null || js.isUndefined(err.asInstanceOf[js.Any])) "JavaScript error"
    else err.toString
}

private[jwt] object JsJwtInit {
  def install(): Unit = JsJwtCryptoBackend.install()
}
