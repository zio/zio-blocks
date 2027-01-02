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

import java.security.{AlgorithmParameters, KeyFactory, MessageDigest, PrivateKey, PublicKey, Signature}
import java.security.interfaces.{ECKey, RSAPrivateKey, RSAPublicKey}
import java.security.spec.{
  ECGenParameterSpec,
  ECParameterSpec,
  MGF1ParameterSpec,
  PKCS8EncodedKeySpec,
  PSSParameterSpec,
  X509EncodedKeySpec
}
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * A [[JwtCryptoBackend]] built on the JDK's `java.security` and `javax.crypto`.
 * It supports the HMAC, RSA, RSA-PSS, ECDSA and Ed25519 algorithms of
 * [[Algorithm]]. Call `install()` once at startup so that [[Jwt]] uses it;
 * until then the built-in backend handles HMAC algorithms.
 */
object JvmJwtCryptoBackend extends JwtCryptoBackend {

  /**
   * Makes this backend the one [[JwtCrypto]] uses, replacing the backend
   * installed before.
   */
  def install(): Unit = JwtCrypto.installBackend(this)

  /**
   * The 13 algorithms in `Algorithm.all`: `HS*`, `RS*`, `PS*`, `ES*` and
   * `EdDSA`.
   */
  val supportedAlgorithms: Set[Algorithm] = Algorithm.all.toSet

  /**
   * Signs `data` with `key` and returns the raw signature bytes. `HS*` take the
   * secret bytes (at least 32, 48 or 64 for `HS256`, `HS384`, `HS512`). `RS*`
   * and `PS*` take a PKCS#8 DER RSA private key of at least 2048 bits. `ES*`
   * take a PKCS#8 DER EC private key on the curve of the algorithm, and return
   * the signature as fixed-width `r || s` (64, 96 or 132 bytes). `EdDSA` takes
   * a PKCS#8 DER Ed25519 private key.
   *
   * It returns `InvalidKey` for an `HS*` secret that is too short, an RSA key
   * under 2048 bits, an EC key that is not on the curve of the `ES*` algorithm
   * (P-256, P-384 or P-521, compared by all domain parameters, so another curve
   * of the same size is rejected too), an Ed448 key for `EdDSA`, a key of the
   * wrong type, and a key it cannot decode. It returns `UnsupportedAlgorithm`
   * when the JDK has no implementation of the algorithm.
   */
  def sign(data: Array[Byte], key: Array[Byte], alg: Algorithm): Either[JwtError, Array[Byte]] =
    withCrypto {
      alg match {
        case Algorithm.HS256 => signWithMac(data, key, "HmacSHA256", 32)
        case Algorithm.HS384 => signWithMac(data, key, "HmacSHA384", 48)
        case Algorithm.HS512 => signWithMac(data, key, "HmacSHA512", 64)
        case Algorithm.RS256 => signWithSignature(data, key, "SHA256withRSA", "RSA", Some(2048), alg)
        case Algorithm.RS384 => signWithSignature(data, key, "SHA384withRSA", "RSA", Some(2048), alg)
        case Algorithm.RS512 => signWithSignature(data, key, "SHA512withRSA", "RSA", Some(2048), alg)
        case Algorithm.PS256 =>
          signWithPss(data, key, "SHA256withRSA/PSS", "SHA-256", MGF1ParameterSpec.SHA256, 32, alg)
        case Algorithm.PS384 =>
          signWithPss(data, key, "SHA384withRSA/PSS", "SHA-384", MGF1ParameterSpec.SHA384, 48, alg)
        case Algorithm.PS512 =>
          signWithPss(data, key, "SHA512withRSA/PSS", "SHA-512", MGF1ParameterSpec.SHA512, 64, alg)
        case Algorithm.ES256 =>
          validateEcPrivateKey(key, alg)
          EcdsaDer.derToP1363(signWithSignature(data, key, "SHA256withECDSA", "EC", None, alg), 32)
        case Algorithm.ES384 =>
          validateEcPrivateKey(key, alg)
          EcdsaDer.derToP1363(signWithSignature(data, key, "SHA384withECDSA", "EC", None, alg), 48)
        case Algorithm.ES512 =>
          validateEcPrivateKey(key, alg)
          EcdsaDer.derToP1363(signWithSignature(data, key, "SHA512withECDSA", "EC", None, alg), 66)
        case Algorithm.EdDSA => signWithSignature(data, key, "Ed25519", "EdDSA", None, alg)
      }
    }

  /**
   * Checks `signature` over `data` against `key`. The key is a raw secret for
   * `HS*` and an X.509 SubjectPublicKeyInfo DER public key for the other
   * algorithms, with the same size and curve rules as `sign`.
   *
   * It returns `Right(false)` for a signature that does not match, and
   * `InvalidSignature` for an `RS*`, `PS*`, `ES*` or `EdDSA` signature of the
   * wrong length. Key problems give `InvalidKey`, as in `sign`.
   */
  def verify(data: Array[Byte], signature: Array[Byte], key: Array[Byte], alg: Algorithm): Either[JwtError, Boolean] =
    withCrypto {
      alg match {
        case Algorithm.HS256 => verifyWithMac(data, signature, key, "HmacSHA256", 32)
        case Algorithm.HS384 => verifyWithMac(data, signature, key, "HmacSHA384", 48)
        case Algorithm.HS512 => verifyWithMac(data, signature, key, "HmacSHA512", 64)
        case Algorithm.RS256 => verifyWithSignature(data, signature, key, "SHA256withRSA", "RSA", Some(2048), alg)
        case Algorithm.RS384 => verifyWithSignature(data, signature, key, "SHA384withRSA", "RSA", Some(2048), alg)
        case Algorithm.RS512 => verifyWithSignature(data, signature, key, "SHA512withRSA", "RSA", Some(2048), alg)
        case Algorithm.PS256 =>
          verifyWithPss(data, signature, key, "SHA256withRSA/PSS", "SHA-256", MGF1ParameterSpec.SHA256, 32, alg)
        case Algorithm.PS384 =>
          verifyWithPss(data, signature, key, "SHA384withRSA/PSS", "SHA-384", MGF1ParameterSpec.SHA384, 48, alg)
        case Algorithm.PS512 =>
          verifyWithPss(data, signature, key, "SHA512withRSA/PSS", "SHA-512", MGF1ParameterSpec.SHA512, 64, alg)
        case Algorithm.ES256 =>
          validateEcPublicKey(key, alg)
          verifyWithSignature(data, EcdsaDer.p1363ToDer(signature, 32), key, "SHA256withECDSA", "EC", None, alg)
        case Algorithm.ES384 =>
          validateEcPublicKey(key, alg)
          verifyWithSignature(data, EcdsaDer.p1363ToDer(signature, 48), key, "SHA384withECDSA", "EC", None, alg)
        case Algorithm.ES512 =>
          validateEcPublicKey(key, alg)
          verifyWithSignature(data, EcdsaDer.p1363ToDer(signature, 66), key, "SHA512withECDSA", "EC", None, alg)
        case Algorithm.EdDSA => verifyWithSignature(data, signature, key, "Ed25519", "EdDSA", None, alg)
      }
    }

  private def signWithMac(data: Array[Byte], key: Array[Byte], algorithm: String, minBytes: Int): Array[Byte] = {
    validateHmacKeyOrThrow(key, minBytes, algorithm)
    val mac = Mac.getInstance(algorithm)
    mac.init(new SecretKeySpec(key, algorithm))
    mac.doFinal(data)
  }

  private def verifyWithMac(
    data: Array[Byte],
    signature: Array[Byte],
    key: Array[Byte],
    algorithm: String,
    minBytes: Int
  ): Boolean =
    MessageDigest.isEqual(signWithMac(data, key, algorithm, minBytes), signature)

  private def signWithSignature(
    data: Array[Byte],
    key: Array[Byte],
    algorithm: String,
    keyAlgorithm: String,
    minRsaBits: Option[Int],
    jwtAlg: Algorithm
  ): Array[Byte] = {
    val privateKey = loadPrivateKey(key, keyAlgorithm)
    minRsaBits.foreach(bits => validateRsaKey(privateKey, bits, jwtAlg))
    val signer = Signature.getInstance(algorithm)
    signer.initSign(privateKey)
    signer.update(data)
    signer.sign()
  }

  private def verifyWithSignature(
    data: Array[Byte],
    signature: Array[Byte],
    key: Array[Byte],
    algorithm: String,
    keyAlgorithm: String,
    minRsaBits: Option[Int],
    jwtAlg: Algorithm
  ): Boolean = {
    val publicKey = loadPublicKey(key, keyAlgorithm)
    minRsaBits.foreach(bits => validateRsaKey(publicKey, bits, jwtAlg))
    val verifier = Signature.getInstance(algorithm)
    verifier.initVerify(publicKey)
    verifier.update(data)
    verifier.verify(signature)
  }

  private def signWithPss(
    data: Array[Byte],
    key: Array[Byte],
    preferredAlgorithm: String,
    digestAlgorithm: String,
    mgf1Algorithm: MGF1ParameterSpec,
    saltLength: Int,
    jwtAlg: Algorithm
  ): Array[Byte] = {
    val privateKey = loadPrivateKey(key, "RSA")
    validateRsaKey(privateKey, 2048, jwtAlg)
    val signer = pssSignature(preferredAlgorithm, digestAlgorithm, mgf1Algorithm, saltLength)
    signer.initSign(privateKey)
    signer.update(data)
    signer.sign()
  }

  private def verifyWithPss(
    data: Array[Byte],
    signature: Array[Byte],
    key: Array[Byte],
    preferredAlgorithm: String,
    digestAlgorithm: String,
    mgf1Algorithm: MGF1ParameterSpec,
    saltLength: Int,
    jwtAlg: Algorithm
  ): Boolean = {
    val publicKey = loadPublicKey(key, "RSA")
    validateRsaKey(publicKey, 2048, jwtAlg)
    val verifier = pssSignature(preferredAlgorithm, digestAlgorithm, mgf1Algorithm, saltLength)
    verifier.initVerify(publicKey)
    verifier.update(data)
    verifier.verify(signature)
  }

  private def pssSignature(
    preferredAlgorithm: String,
    digestAlgorithm: String,
    mgf1Algorithm: MGF1ParameterSpec,
    saltLength: Int
  ): Signature =
    try Signature.getInstance(preferredAlgorithm)
    catch {
      case _: Exception =>
        val signature = Signature.getInstance("RSASSA-PSS")
        signature.setParameter(new PSSParameterSpec(digestAlgorithm, "MGF1", mgf1Algorithm, saltLength, 1))
        signature
    }

  private def loadPrivateKey(key: Array[Byte], algorithm: String): PrivateKey =
    KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(key))

  private def loadPublicKey(key: Array[Byte], algorithm: String): PublicKey =
    KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(key))

  private def withCrypto[A](thunk: => A): Either[JwtError, A] =
    try Right(thunk)
    catch {
      case e: java.security.NoSuchAlgorithmException =>
        Left(JwtError.UnsupportedAlgorithm(Option(e.getMessage).getOrElse(e.getClass.getName)))
      case e: java.security.NoSuchProviderException =>
        Left(JwtError.UnsupportedAlgorithm(Option(e.getMessage).getOrElse(e.getClass.getName)))
      case e: java.security.spec.InvalidKeySpecException =>
        Left(JwtError.InvalidKey(Option(e.getMessage).getOrElse(e.getClass.getName)))
      case e: java.security.InvalidKeyException =>
        Left(JwtError.InvalidKey(Option(e.getMessage).getOrElse(e.getClass.getName)))
      case e: java.security.SignatureException =>
        Left(JwtError.InvalidSignature(Option(e.getMessage).getOrElse("invalid signature")))
      case e: IllegalArgumentException =>
        val msg   = Option(e.getMessage).getOrElse(e.getClass.getName)
        val lower = msg.toLowerCase
        if (lower.contains("key") || lower.contains("curve") || lower.contains("rsa") || lower.contains("hmac"))
          Left(JwtError.InvalidKey(msg))
        else if (
          lower.contains("der") || lower.contains("p1363") || lower
            .contains("ecdsa") || lower.contains("p-521") || lower.contains("signature")
        )
          Left(JwtError.InvalidSignature(msg))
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

  private def validateHmacKeyOrThrow(key: Array[Byte], minBytes: Int, algorithm: String): Unit =
    HmacKeyValidation.validate(key, minBytes, algorithm)

  private def validateRsaKey(key: java.security.Key, minBits: Int, alg: Algorithm): Unit = {
    val bits = key match {
      case rsa: RSAPublicKey  => rsa.getModulus.bitLength()
      case rsa: RSAPrivateKey => rsa.getModulus.bitLength()
      case _                  => return // cannot inspect, skip
    }
    if (bits < minBits)
      throw new IllegalArgumentException(s"${alg.name} RSA key too weak: $bits bits, minimum $minBits bits required")
  }

  private def validateEcPrivateKey(key: Array[Byte], alg: Algorithm): Unit =
    validateEcCurve(loadPrivateKey(key, "EC"), alg)

  private def validateEcPublicKey(key: Array[Byte], alg: Algorithm): Unit =
    validateEcCurve(loadPublicKey(key, "EC"), alg)

  // The field size alone does not identify a curve: secp256k1 and brainpoolP256r1
  // have the size of P-256, and a security provider may supply such keys.
  private[jwt] def validateEcCurve(key: java.security.Key, alg: Algorithm): Unit =
    key match {
      case ec: ECKey =>
        val (name, expected) = alg match {
          case Algorithm.ES256 => ("secp256r1", p256)
          case Algorithm.ES384 => ("secp384r1", p384)
          case _               => ("secp521r1", p521)
        }
        if (!sameCurve(ec.getParams, expected))
          throw new IllegalArgumentException(s"${alg.name} EC key curve mismatch: expected $name")
      case _ => ()
    }

  private lazy val p256: ECParameterSpec = namedCurve("secp256r1")
  private lazy val p384: ECParameterSpec = namedCurve("secp384r1")
  private lazy val p521: ECParameterSpec = namedCurve("secp521r1")

  private def namedCurve(name: String): ECParameterSpec = {
    val parameters = AlgorithmParameters.getInstance("EC")
    parameters.init(new ECGenParameterSpec(name))
    parameters.getParameterSpec(classOf[ECParameterSpec])
  }

  // `ECParameterSpec` has no `equals`. `EllipticCurve.equals` compares the
  // field, `a` and `b`, and ignores the optional seed.
  private def sameCurve(actual: ECParameterSpec, expected: ECParameterSpec): Boolean =
    actual.getCurve == expected.getCurve &&
      actual.getGenerator == expected.getGenerator &&
      actual.getOrder == expected.getOrder &&
      actual.getCofactor == expected.getCofactor
}

private[jwt] object JvmJwtInit {
  def install(): Unit = JvmJwtCryptoBackend.install()
}
