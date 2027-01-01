---
id: jwt
title: "JWT"
---

`zio-blocks-jwt` is a zero-dependency, cross-platform (JVM + Scala.js) JWT library for Scala 3.9 and 3.10.

## Getting Started

Add the dependency to your `build.sbt`:

```scala
// Scala 3.9
libraryDependencies += "dev.zio" %% "zio-blocks-jwt" % "@VERSION@"

// Scala 3.10 and newer (also needs scalacOptions += "-experimental")
libraryDependencies += "dev.zio" %% "zio-blocks-next-jwt" % "@VERSION@"
```

HMAC algorithms (`HS256`, `HS384`, `HS512`) work out of the box with the built-in pure Scala backend. For RSA, RSA-PSS, ECDSA and EdDSA, install a platform backend **once** at application startup:

```scala mdoc:compile-only
import zio.blocks.jwt._
JvmJwtCryptoBackend.install()
```

For Scala.js (Node.js) use `JsJwtCryptoBackend.install()` instead (available on the JS platform with `jwtJS`).

The installed backend is global. To use a different backend for one call, pass it in `JwtSignOptions(backend = Some(...))` or `JwtDecodeOptions(backend = Some(...))`.

## Signing

```scala mdoc:compile-only
import zio.blocks.jwt._
val key    = "0123456789ABCDEF0123456789ABCDEF".getBytes("UTF-8") // 32 bytes for HS256 (JWA minimum)
val claims = JwtClaims(sub = Some("user-123"), iss = Some("my-app"))
val token: Either[JwtError, String] = Jwt.sign(claims, key, Algorithm.HS256)
```

Every string in the header and claims, field names included, must be well-formed UTF-16. A surrogate that is not part of a high-low pair (for example `"admin\ud800"`, often the result of cutting a string in the middle of an emoji) has no UTF-8 form, so `Jwt.sign` returns `InvalidToken("unpaired unicode surrogate")` instead of signing a different string. Valid surrogate pairs are signed as they are.

## Decoding and Verifying

```scala mdoc:compile-only
import zio.blocks.jwt._
val key    = "0123456789ABCDEF0123456789ABCDEF".getBytes("UTF-8")
val claims = JwtClaims(sub = Some("user-123"), iss = Some("my-app"))
val token  = Jwt.sign(claims, key, Algorithm.HS256).getOrElse("")
val result: Either[JwtError, JwtClaims] =
  Jwt.decode(token, key, Algorithm.HS256, clockSkewSeconds = 30L, issuer = Some("my-app"))
```

`Jwt.decode` checks the token in this order: size limits, the three-segment structure, the header (including its `alg`), that the header's `alg` equals the `alg` argument, the signature, and only then the claims (`exp`, `nbf`, `iss`, `aud`). A tampered payload is therefore reported as `InvalidSignature`, never as a claim error.

Time checks:

- `exp` and `nbf` are only checked when present. By default a token without `exp` never expires. Set `JwtDecodeOptions(requireExp = true)` to reject it with `MissingClaim("exp")`; `"exp": null` counts as absent, so it is rejected too. The option does not limit how far in the future `exp` may be.
- A token is expired when `now - clockSkewSeconds >= exp`, and not yet valid when `now + clockSkewSeconds < nbf`. A token whose `exp` equals `now` (or `now + clockSkewSeconds`) is therefore expired, as RFC 7519 §4.1.4 requires `now` to be before `exp`.
- `now` is `System.currentTimeMillis() / 1000` unless `JwtDecodeOptions(nowSeconds = Some(t))` fixes it, which is useful in tests.

`Jwt.decodeWithoutVerification(token)` returns the header and claims **without checking the signature or any claim**. Use it only to inspect a token; never base an access decision on its output. `Jwt.decodeUnsafe` is an older name for the same operation.

## Claims

`JwtClaims` models the RFC 7519 registered claims plus arbitrary extra claims:

| Field   | Type                                  | RFC claim |
|---------|---------------------------------------|-----------|
| `iss`   | `Option[String]`                      | Issuer    |
| `sub`   | `Option[String]`                      | Subject   |
| `aud`   | `Option[JwtAudience]`                 | Audience  |
| `exp`   | `Option[Long]`                        | Expiration (Unix seconds) |
| `nbf`   | `Option[Long]`                        | Not Before (Unix seconds) |
| `iat`   | `Option[Long]`                        | Issued At (Unix seconds)  |
| `jti`   | `Option[String]`                      | JWT ID    |
| `extra` | `Map[String, JwtValue]`                 | Custom claims, preserving JSON type |

`exp`/`nbf`/`iat` are `NumericDate` per RFC 7519 §2: JSON numbers (integer, fractional, exponent) truncated toward zero to seconds, and rejected with `InvalidClaim` if negative or out of `Long` range.

### Extra claims

`JwtValue` is the public JSON ADT for `extra` (and for `JwtClaims` round-trip):

```scala mdoc:compile-only
import zio.blocks.jwt._
import zio.blocks.chunk.Chunk
val claims = JwtClaims(
  sub   = Some("user-123"),
  extra = Map(
    "role"   -> JwtValue.Str("admin"),
    "level"  -> JwtValue.Num("3"),
    "active" -> JwtValue.Bool(true),
    "meta"   -> JwtValue.Null,
    "tags"   -> JwtValue.Arr(Chunk(JwtValue.Str("a"), JwtValue.Num("1"))),
    "profile"-> JwtValue.Obj(Map("age" -> JwtValue.Num("30"), "nested" -> JwtValue.Obj(Map("k" -> JwtValue.Str("v")))))
  )
)
```

Objects and arrays nest up to `JwtLimits.maxDepth` (default 32) and keep their values. A repeated field name in a header or payload object is rejected with `InvalidToken` instead of silently keeping one of the values. Do not put registered claim names (`iss`, `sub`, `aud`, `exp`, `nbf`, `iat`, `jti`) in `extra`; use the dedicated fields: `Jwt.sign` rejects such a name with `InvalidClaim`, and `JwtClaims.render` omits it.

### Audience

Per RFC 7519 §4.1.3, `aud` may be a single string or an array. A JSON `null` `aud` in a token is treated as absent. Arrays must contain only strings; an array with any non-string element is rejected with `InvalidClaim("aud", "array must contain only strings")`:

```scala mdoc:compile-only
import zio.blocks.jwt._
import zio.blocks.chunk.Chunk
val c1 = JwtClaims(aud = Some(JwtAudience.Single("my-service")))
val c2 = JwtClaims(aud = Some(JwtAudience.Multiple(Chunk("service-a", "service-b"))))
val c3 = JwtClaims(aud = None) // absent
```

When `expectedAudience` is set in `JwtDecodeOptions`, `aud` must be present and equal (or, for an array, contain) the expected value. A missing `aud` yields `MissingClaim("aud")`, and a mismatch yields `InvalidClaim("aud", "expected <expected> but found <actual>")`. When `expectedAudience` is not set, `aud` is only parsed, never checked.

### Limits and Options

`JwtLimits` bounds the token, each segment, the JSON text, the nesting depth, the fields per object and the elements per array; the following example sets each limit and passes them to decoding and signing:

```scala mdoc:compile-only
import zio.blocks.jwt._
val limits = JwtLimits(maxTokenChars = 8192, maxSegmentChars = 4096, maxJsonChars = 8192, maxDepth = 32, maxFields = 512, maxArrayElements = 512)
val decodeOpts = JwtDecodeOptions(
  issuer = Some("my-app"),
  expectedAudience = Some("my-service"),
  clockSkewSeconds = 30L,
  limits = limits,
  nowSeconds = Some(1700000000L)
)
val signOpts = JwtSignOptions(limits = limits)
val key = "0123456789ABCDEF0123456789ABCDEF".getBytes("UTF-8")
val claims = JwtClaims(sub = Some("user-123"))
val token = Jwt.sign(claims, key, Algorithm.HS256, signOpts).getOrElse("")
Jwt.sign(claims, key, Algorithm.HS256, signOpts)
Jwt.decode(token, key, Algorithm.HS256, decodeOpts)
```

On decode, the size limits run before any parsing, and the header's JSON limits (`maxDepth`, `maxFields`, `maxArrayElements`) run before the signature is checked. The payload is parsed only after the signature verifies. On sign, the rendered header and claims JSON are checked against the same limits before the token is encoded, and a `JwtValue.Num` whose text is not a valid JSON number is rejected with `InvalidClaim`. In `maxDepth`, the top-level object is depth 1 and each nested value is one level deeper, for both objects and arrays. Header and payload JSON must be valid strict UTF-8 and contain no duplicate object field names; both are rejected with `InvalidToken`. A `crit` header is rejected with `InvalidClaim` (RFC 7515 §4.1.11) because the module implements no critical extensions, including RFC 7797 `b64: false`.

`JwtHeader` also carries `kid` and `typ` (default `"JWT"`):

```scala mdoc:compile-only
import zio.blocks.jwt._
val hdr = JwtHeader(Algorithm.HS256, typ = "JWT", kid = Some("key-1"))
val key = "0123456789ABCDEF0123456789ABCDEF".getBytes("UTF-8")
val claims = JwtClaims(sub = Some("user-123"))
Jwt.sign(claims, key, Algorithm.HS256, hdr)
```

`kid` is written and parsed but never used to select a key, and `typ` is not checked on decode.

## Supported Algorithms and Key Strength

| Algorithm | JVM | JS (Node.js) | Pure Scala | Key minima / curve |
|-----------|-----|--------------|-----------|--------------------|
| HS256     | ✓   | ✓            | ✓         | 32 bytes |
| HS384     | ✓   | ✓            | ✓         | 48 bytes |
| HS512     | ✓   | ✓            | ✓         | 64 bytes |
| RS256     | ✓   | ✓            | —         | RSA ≥2048 bits |
| RS384     | ✓   | ✓            | —         | RSA ≥2048 bits |
| RS512     | ✓   | ✓            | —         | RSA ≥2048 bits |
| PS256     | ✓   | —            | —         | RSA ≥2048 bits, PSS |
| PS384     | ✓   | —            | —         | RSA ≥2048 bits, PSS |
| PS512     | ✓   | —            | —         | RSA ≥2048 bits, PSS |
| ES256     | ✓   | ✓            | —         | P-256 (`prime256v1`) |
| ES384     | ✓   | ✓            | —         | P-384 (`secp384r1`) |
| ES512     | ✓   | ✓            | —         | P-521 (`secp521r1`, 66-byte components) |
| EdDSA     | ✓   | —            | —         | Ed25519 |

HMAC keys shorter than the minimum length for their algorithm are rejected with `InvalidKey` (not `UnsupportedAlgorithm` or `InvalidToken`) on every backend. An `HS*` key that looks like a PEM, OpenSSH or DER asymmetric key (a public or private key passed as an HMAC secret) is also rejected with `InvalidKey`, preventing public-key-as-HMAC algorithm confusion. This is an encoding heuristic: PEM, OpenSSH and DER SPKI/PKCS#8/PKCS#1/SEC1 containers are rejected, while raw key bytes with no container cannot be distinguished from a random secret. On the JVM and Node.js backends, RSA keys under 2048 bits, a key whose type does not match the algorithm (`EC` key for `RS*`, RSA key for `ES*`) and an EC key that is not on the curve of the `ES*` algorithm (e.g. `ES256` with `secp384r1` or `secp256k1`) are also rejected with `InvalidKey`. The JVM backend compares all curve domain parameters, so another curve with the same field size is rejected too. The Node.js backend requires Node.js 15.7 or newer for RSA key-size and EC curve inspection.

Query what a backend supports at runtime:

```scala mdoc
import zio.blocks.jwt._
JvmJwtCryptoBackend.supportedAlgorithms // Set[Algorithm]
```

`UnsupportedAlgorithm` is returned when the backend does not support the algorithm: any asymmetric algorithm when no platform backend is installed, `PS*`/`EdDSA` on JS (Node), or a token whose `alg` header is not a known algorithm (such as `FOO` or `none`).

In a browser or other JavaScript runtime without Node's `crypto` module, `JsJwtCryptoBackend` returns `UnsupportedAlgorithm` for `RS*`/`ES*`; HMAC algorithms still work.

### Key Formats

Every `key` argument is an `Array[Byte]`:

| Algorithm family     | Signing key (`Jwt.sign`)        | Verification key (`Jwt.decode`)              |
|----------------------|---------------------------------|----------------------------------------------|
| `HS*`                | Raw secret bytes                | The same secret bytes                        |
| `RS*`, `PS*`         | RSA private key, PKCS#8 DER     | RSA public key, X.509 SubjectPublicKeyInfo DER |
| `ES*`                | EC private key, PKCS#8 DER      | EC public key, X.509 SubjectPublicKeyInfo DER  |
| `EdDSA`              | Ed25519 private key, PKCS#8 DER | Ed25519 public key, X.509 SubjectPublicKeyInfo DER |

On the JVM, `java.security.PrivateKey.getEncoded` returns PKCS#8 DER and `PublicKey.getEncoded` returns X.509 DER. The module does not parse PEM or JWK: for a PEM file, drop the `-----BEGIN ...-----`/`-----END ...-----` lines and Base64-decode the rest. Only `BEGIN PRIVATE KEY` and `BEGIN PUBLIC KEY` PEM files contain these formats; convert PKCS#1 or SEC1 keys first. A key in the wrong format is rejected with `InvalidKey`.

## Error Handling

All errors are represented as `JwtError` subtypes (no stack traces). Limits and validation map to distinct cases:

| Error                | Meaning                                      |
|----------------------|----------------------------------------------|
| `InvalidToken`       | Malformed structure (not three segments, empty segment), invalid Base64URL, invalid UTF-8, duplicate JSON field names, or invalid JSON; on `sign`, an unpaired surrogate in a header or claim string |
| `ExpiredToken`       | `exp` is at or before `now - clockSkewSeconds` (with `nowSeconds`) |
| `NotYetValid`        | `nbf` is in the future                       |
| `InvalidSignature`   | Signature did not verify (after `alg` check, before claims parsing) |
| `UnsupportedAlgorithm` | Backend does not support the algorithm, or the `alg` header is unknown (`FOO`, `none`) |
| `MissingClaim`       | Required claim absent (`alg`, `iss` when `issuer` is set, `aud` when `expectedAudience` is set, `exp` when `requireExp` is set) |
| `InvalidClaim`       | A claim has the wrong type (`iss`/`sub` not a string, `exp` not a number, `aud` array with non-strings), `iss`/`aud` does not match `issuer`/`expectedAudience`, a registered claim name appears in `JwtClaims.extra`, or a `crit` header is present |
| `AlgorithmMismatch`  | On `decode`, the token's `alg` header differs from the `alg` argument; on `sign`, `header.alg` differs from the `alg` argument |
| `InvalidKey`         | Key bytes are malformed, in the wrong format, or too weak (short HMAC secret, HMAC key that looks like asymmetric key material; on JVM, RSA under 2048 bits or an EC key that is not on the curve of the `ES*` algorithm) |
| `TokenTooLarge`      | Compact token > `maxTokenChars` |
| `SegmentTooLarge`    | A segment > `maxSegmentChars` |
| `JsonTooLarge`       | Decoded JSON > `maxJsonChars` |
| `TooDeep`            | JSON depth > `maxDepth` |
| `TooManyFields`      | Object fields > `maxFields` |
| `TooManyElements`    | Array elements > `maxArrayElements` |

## Base64URL Encoding

`Base64Url` is a public object that encodes/decodes with no padding (`=`), per RFC 7515 §2 and RFC 4648 §5. Tokens containing `=` are rejected with `InvalidToken`; length `mod 4 == 1` and non-Base64Url chars (`+`, `/`, `!`) are rejected; trailing bits for 2- or 3-char tails must be zero (e.g. `AB` / `ABC` are rejected).

## Limitations

- No JWK or JWKS support, and no key lookup by `kid`.
- No JWE: tokens are signed, not encrypted, so anyone holding a token can read its claims.
- The module is new and has no binary-compatibility (MiMa) baseline yet; expect API changes.

## See Also

- [How to Issue and Verify JWTs](../guides/issue-and-verify-jwts.md): sign and verify with HMAC, RSA and EdDSA keys, fix the clock in tests, load PEM keys, and reject hostile tokens.
- [How to Protect an Endpoint with JWT Bearer Tokens](../guides/protect-endpoints-with-jwt.md): read the bearer token from a request, verify it, and answer 401 or 403 correctly.
