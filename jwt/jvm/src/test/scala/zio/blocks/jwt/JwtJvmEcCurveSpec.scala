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

import java.math.BigInteger
import java.security.{AlgorithmParameters, Key, KeyFactory, KeyPairGenerator}
import java.security.interfaces.{ECPrivateKey, ECPublicKey}
import java.security.spec._

import zio.test._

/**
 * The `ES*` algorithms must only accept keys on their own named curve. JDK 16
 * and newer cannot use any other curve of these sizes, so keys that another
 * security provider would supply are modelled here by hand-written `ECKey`s.
 */
object JwtJvmEcCurveSpec extends ZIOSpecDefault {

  private val curves: List[(Algorithm, String, Int)] = List(
    (Algorithm.ES256, "secp256r1", 32),
    (Algorithm.ES384, "secp384r1", 48),
    (Algorithm.ES512, "secp521r1", 66)
  )

  private def named(curve: String): ECParameterSpec = {
    val parameters = AlgorithmParameters.getInstance("EC")
    parameters.init(new ECGenParameterSpec(curve))
    parameters.getParameterSpec(classOf[ECParameterSpec])
  }

  private def hex(value: String): BigInteger = new BigInteger(value, 16)

  // SEC 2, section 2.4.1
  private val secp256k1: ECParameterSpec = new ECParameterSpec(
    new EllipticCurve(
      new ECFieldFp(hex("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F")),
      BigInteger.ZERO,
      BigInteger.valueOf(7)
    ),
    new ECPoint(
      hex("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798"),
      hex("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8")
    ),
    hex("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141"),
    1
  )

  // RFC 5639, section 3.4
  private val brainpoolP256r1: ECParameterSpec = new ECParameterSpec(
    new EllipticCurve(
      new ECFieldFp(hex("A9FB57DBA1EEA9BC3E660A909D838D726E3BF623D52620282013481D1F6E5377")),
      hex("7D5A0975FC2C3057EEF67530417AFFE7FB8055C126DC5C6CE94A4B44F330B5D9"),
      hex("26DC5C6CE94A4B44F330B5D9BBD77CBF958416295CF7E1CE6BCCDC18FF8C07B6")
    ),
    new ECPoint(
      hex("8BD2AEB9CB7E57CB2C4B482FFC81B7AFB9DE27E1E3BD23C23A4453BD9ACE3262"),
      hex("547EF835C3DAC4FD97F8461A14611DC9C27745132DED8E545C1D54C72F046997")
    ),
    hex("A9FB57DBA1EEA9BC3E660A909D838D718C397AA3B561A6F7901E0E82974856A7"),
    1
  )

  private def publicKey(params: ECParameterSpec): ECPublicKey = new ECPublicKey {
    def getAlgorithm: String       = "EC"
    def getFormat: String          = "X.509"
    def getEncoded: Array[Byte]    = Array.emptyByteArray
    def getParams: ECParameterSpec = params
    def getW: ECPoint              = params.getGenerator
  }

  private def privateKey(params: ECParameterSpec): ECPrivateKey = new ECPrivateKey {
    def getAlgorithm: String       = "EC"
    def getFormat: String          = "PKCS#8"
    def getEncoded: Array[Byte]    = Array.emptyByteArray
    def getParams: ECParameterSpec = params
    def getS: BigInteger           = BigInteger.ONE
  }

  private def rejects(key: Key, alg: Algorithm): Boolean =
    try {
      JvmJwtCryptoBackend.validateEcCurve(key, alg)
      false
    } catch {
      case e: IllegalArgumentException => e.getMessage.contains("curve")
    }

  private def accepts(key: Key, alg: Algorithm): Boolean = !rejects(key, alg)

  private def rejectsBoth(params: ECParameterSpec, alg: Algorithm): Boolean =
    rejects(publicKey(params), alg) && rejects(privateKey(params), alg)

  /** Each returned spec differs from `spec` in exactly one parameter. */
  private def altered(spec: ECParameterSpec): List[(String, ECParameterSpec)] = {
    val curve = spec.getCurve
    val field = curve.getField.asInstanceOf[ECFieldFp]
    val a     = curve.getA
    val b     = curve.getB
    val g     = spec.getGenerator
    val n     = spec.getOrder
    val h     = spec.getCofactor
    val two   = BigInteger.valueOf(2)

    def build(p: BigInteger, a: BigInteger, b: BigInteger, g: ECPoint, n: BigInteger, h: Int) =
      new ECParameterSpec(new EllipticCurve(new ECFieldFp(p), a, b), g, n, h)

    List(
      "field"     -> build(field.getP.add(two), a, b, g, n, h),
      "a"         -> build(field.getP, a.subtract(BigInteger.ONE), b, g, n, h),
      "b"         -> build(field.getP, a, b.subtract(BigInteger.ONE), g, n, h),
      "generator" -> build(
        field.getP,
        a,
        b,
        new ECPoint(g.getAffineX, field.getP.subtract(g.getAffineY)),
        n,
        h
      ),
      "order"    -> build(field.getP, a, b, g, n.subtract(two), h),
      "cofactor" -> build(field.getP, a, b, g, n, h + 1)
    )
  }

  // Minimal DER writer, to build keys the JDK cannot generate.
  private def der(tag: Int, content: Array[Byte]*): Array[Byte] = {
    val body   = content.foldLeft(Array.emptyByteArray)(_ ++ _)
    val length =
      if (body.length < 128) Array(body.length.toByte)
      else if (body.length < 256) Array(0x81.toByte, body.length.toByte)
      else Array(0x82.toByte, (body.length >> 8).toByte, body.length.toByte)
    Array(tag.toByte) ++ length ++ body
  }

  private def bytes(values: Int*): Array[Byte] = values.map(_.toByte).toArray

  private val idEcPublicKey      = der(0x06, bytes(0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01))
  private val secp256k1Oid       = der(0x06, bytes(0x2b, 0x81, 0x04, 0x00, 0x0a))
  private val brainpoolP256r1Oid = der(0x06, bytes(0x2b, 0x24, 0x03, 0x03, 0x02, 0x08, 0x01, 0x01, 0x07))

  private def fixed(value: BigInteger, size: Int): Array[Byte] = {
    val raw = value.toByteArray.dropWhile(_ == 0)
    Array.fill(size - raw.length)(0.toByte) ++ raw
  }

  private def spki(curveOid: Array[Byte], point: ECPoint): Array[Byte] =
    der(
      0x30,
      der(0x30, idEcPublicKey, curveOid),
      der(0x03, bytes(0x00, 0x04), fixed(point.getAffineX, 32), fixed(point.getAffineY, 32))
    )

  private def pkcs8(curveOid: Array[Byte]): Array[Byte] =
    der(
      0x30,
      der(0x02, bytes(0x00)),
      der(0x30, idEcPublicKey, curveOid),
      der(0x04, der(0x30, der(0x02, bytes(0x01)), der(0x04, fixed(BigInteger.ONE, 32))))
    )

  private def isInvalidKey(result: Either[JwtError, Any]): Boolean =
    result match {
      case Left(_: JwtError.InvalidKey) => true
      case _                            => false
    }

  private val data = "data".getBytes("UTF-8")

  def spec: Spec[TestEnvironment, Any] = suite("JwtJvmEcCurveSpec")(
    test("another 256-bit curve is rejected for ES256") {
      assertTrue(
        rejectsBoth(secp256k1, Algorithm.ES256),
        rejectsBoth(brainpoolP256r1, Algorithm.ES256)
      )
    },
    test("a curve differing in a single parameter is rejected") {
      val accepted = for {
        (alg, curve, _)  <- curves
        (label, changed) <- altered(named(curve))
        if !rejectsBoth(changed, alg)
      } yield s"${alg.name}: $label"
      assertTrue(accepted == List.empty[String])
    },
    test("the named curve is accepted, also as an equal explicit specification") {
      val results = curves.map { case (alg, curve, _) =>
        val spec     = named(curve)
        val explicit = new ECParameterSpec(
          new EllipticCurve(spec.getCurve.getField, spec.getCurve.getA, spec.getCurve.getB),
          new ECPoint(spec.getGenerator.getAffineX, spec.getGenerator.getAffineY),
          spec.getOrder,
          spec.getCofactor
        )
        List(spec, explicit).forall(s => accepts(publicKey(s), alg) && accepts(privateKey(s), alg))
      }
      assertTrue(results == List(true, true, true))
    },
    test("generated and explicitly specified keys sign and verify") {
      val results = curves.map { case (alg, curve, size) =>
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(new ECGenParameterSpec(curve))
        val pair = generator.generateKeyPair()

        val spec     = named(curve)
        val explicit = new ECParameterSpec(spec.getCurve, spec.getGenerator, spec.getOrder, spec.getCofactor)
        val factory  = KeyFactory.getInstance("EC")
        val priv     = factory.generatePrivate(
          new ECPrivateKeySpec(pair.getPrivate.asInstanceOf[ECPrivateKey].getS, explicit)
        )
        val pub = factory.generatePublic(new ECPublicKeySpec(pair.getPublic.asInstanceOf[ECPublicKey].getW, explicit))

        List((pair.getPrivate, pair.getPublic), (priv, pub)).forall { case (signing, verifying) =>
          JvmJwtCryptoBackend
            .sign(data, signing.getEncoded, alg)
            .flatMap { signature =>
              JvmJwtCryptoBackend
                .verify(data, signature, verifying.getEncoded, alg)
                .map(valid => valid && signature.length == 2 * size)
            } == Right(true)
        }
      }
      assertTrue(results == List(true, true, true))
    },
    test("encoded keys on another 256-bit curve give InvalidKey without key material") {
      val results = List(
        secp256k1Oid       -> secp256k1,
        brainpoolP256r1Oid -> brainpoolP256r1
      ).flatMap { case (oid, params) =>
        List(
          JvmJwtCryptoBackend.sign(data, pkcs8(oid), Algorithm.ES256),
          JvmJwtCryptoBackend.verify(data, Array.fill(64)(1.toByte), spki(oid, params.getGenerator), Algorithm.ES256)
        )
      }
      val x = secp256k1.getGenerator.getAffineX
      assertTrue(
        results.forall(isInvalidKey),
        results.forall(_.left.exists(e => !e.message.contains(x.toString) && !e.message.contains(x.toString(16))))
      )
    },
    test("the JDK rejects an explicit DER encoding of P-256 with InvalidKey") {
      val spec                       = named("secp256r1")
      val curve                      = spec.getCurve
      val g                          = spec.getGenerator
      def integer(value: BigInteger) = der(0x02, value.toByteArray)
      def octets(value: BigInteger)  = der(0x04, fixed(value, 32))
      val point                      = bytes(0x04) ++ fixed(g.getAffineX, 32) ++ fixed(g.getAffineY, 32)
      val primeField                 = der(0x06, bytes(0x2a, 0x86, 0x48, 0xce, 0x3d, 0x01, 0x01))
      val parameters                 = der(
        0x30,
        integer(BigInteger.ONE),
        der(0x30, primeField, integer(curve.getField.asInstanceOf[ECFieldFp].getP)),
        der(0x30, octets(curve.getA), octets(curve.getB)),
        der(0x04, point),
        integer(spec.getOrder),
        integer(BigInteger.ONE)
      )
      val result =
        JvmJwtCryptoBackend.verify(data, Array.fill(64)(1.toByte), spki(parameters, g), Algorithm.ES256)
      assertTrue(isInvalidKey(result))
    }
  )
}
