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

package zio.http.schema

import zio.blocks.bytes.ByteSink
import zio.blocks.chunk.Chunk
import zio.blocks.docs.Doc
import zio.blocks.maybe.Maybe
import zio.blocks.mediatype.MediaType
import zio.blocks.schema._
import zio.blocks.schema.binding._
import zio.blocks.schema.codec.{Codec, Format}
import zio.blocks.schema.derive.{Deriver, HasInstance}
import zio.blocks.schema.json.JsonFormat
import zio.blocks.typeid.TypeId
import zio.http._
import zio.test._

import java.nio.charset.StandardCharsets.UTF_8

object BodyCodecSpec extends ZIOSpecDefault {

  final case class Person(name: String, age: Int)
  object Person {
    implicit val schema: Schema[Person] = Schema.derived[Person]
  }

  private val jsonMediaType: MediaType    = MediaType.parse("application/json").toOption.get
  private val plainMediaType: MediaType   = MediaType.parse("text/plain").toOption.get
  private val customMediaType: MediaType  = MediaType("text", "x-custom")
  private val binaryMediaType: MediaType  = MediaType("application", "x-int")
  private val intTextMediaType: MediaType = MediaType("text", "x-int")

  private val intByteCodec: Codec[Int] = new Codec[Int] {
    def decode(input: Array[Byte]): Either[SchemaError, Int] =
      if (input.length < 4) Left(SchemaError("binary int requires 4 bytes"))
      else {
        val value =
          ((input(0) & 0xff) << 24) | ((input(1) & 0xff) << 16) | ((input(2) & 0xff) << 8) | (input(3) & 0xff)
        Right(value)
      }

    def encode(value: Int): Array[Byte] =
      Array[Byte]((value >>> 24).toByte, (value >>> 16).toByte, (value >>> 8).toByte, value.toByte)
  }

  private val stringUtf8Codec: Codec[String] = new Codec[String] {
    def decode(input: Array[Byte]): Either[SchemaError, String] = Right(new String(input, UTF_8))

    def encode(value: String): Array[Byte] = value.getBytes(UTF_8)
  }

  private object IntTextDeriver extends Deriver[Codec] {
    override def derivePrimitive[A](
      primitiveType: PrimitiveType[A],
      typeId: TypeId[A],
      binding: Binding.Primitive[A],
      doc: Doc,
      modifiers: Seq[Modifier.Reflect],
      defaultValue: Option[A],
      examples: Seq[A]
    ): Lazy[Codec[A]] =
      Lazy(new Codec[A] {
        def encode(value: A): Array[Byte] = value.toString.getBytes(UTF_8)

        def decode(input: Array[Byte]): Either[SchemaError, A] = {
          val raw = new String(input, UTF_8)
          primitiveType match {
            case _: PrimitiveType.Int =>
              raw.toIntOption match {
                case Some(value) => Right(value.asInstanceOf[A])
                case None        => Left(SchemaError(s"Cannot parse '$raw' as Int"))
              }
            case _ => Left(SchemaError(s"Unsupported primitive type: $primitiveType"))
          }
        }
      })

    override def deriveRecord[F[_, _], A](
      fields: IndexedSeq[Term[F, A, ?]],
      typeId: TypeId[A],
      binding: Binding.Record[A],
      doc: Doc,
      modifiers: Seq[Modifier.Reflect],
      defaultValue: Option[A],
      examples: Seq[A]
    )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[Codec[A]] = ???

    override def deriveVariant[F[_, _], A](
      cases: IndexedSeq[Term[F, A, ?]],
      typeId: TypeId[A],
      binding: Binding.Variant[A],
      doc: Doc,
      modifiers: Seq[Modifier.Reflect],
      defaultValue: Option[A],
      examples: Seq[A]
    )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[Codec[A]] = ???

    override def deriveSequence[F[_, _], C[_], A](
      element: Reflect[F, A],
      typeId: TypeId[C[A]],
      binding: Binding.Seq[C, A],
      doc: Doc,
      modifiers: Seq[Modifier.Reflect],
      defaultValue: Option[C[A]],
      examples: Seq[C[A]]
    )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[Codec[C[A]]] = ???

    override def deriveMap[F[_, _], M[_, _], K, V](
      key: Reflect[F, K],
      value: Reflect[F, V],
      typeId: TypeId[M[K, V]],
      binding: Binding.Map[M, K, V],
      doc: Doc,
      modifiers: Seq[Modifier.Reflect],
      defaultValue: Option[M[K, V]],
      examples: Seq[M[K, V]]
    )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[Codec[M[K, V]]] = ???

    override def deriveDynamic[F[_, _]](
      binding: Binding.Dynamic,
      doc: Doc,
      modifiers: Seq[Modifier.Reflect],
      defaultValue: Option[DynamicValue],
      examples: Seq[DynamicValue]
    )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[Codec[DynamicValue]] = ???

    override def deriveWrapper[F[_, _], A, B](
      wrapped: Reflect[F, B],
      typeId: TypeId[A],
      binding: Binding.Wrapper[A, B],
      doc: Doc,
      modifiers: Seq[Modifier.Reflect],
      defaultValue: Option[A],
      examples: Seq[A]
    )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[Codec[A]] = ???
  }

  private object IntTextFormat extends Format[Codec]("text/x-int", IntTextDeriver)

  private def jsonBody(text: String): Body =
    Body.fromArray(text.getBytes("UTF-8"), ContentType.`application/json`)

  private def bytesBody(text: String, charset: Charset, contentType: ContentType): Body =
    Body.fromArray(text.getBytes(charset.name), contentType)

  def spec: Spec[TestEnvironment, Any] = suite("BodyCodec")(
    test("round-trips JSON values through encode and decode") {
      val codec   = BodyCodec.json[Person]
      val value   = Person("Ada", 36)
      val encoded = codec.encode(value)

      assertTrue(
        codec.mediaType == jsonMediaType,
        encoded == jsonBody("""{"name":"Ada","age":36}"""),
        codec.decode(encoded, Maybe.present(encoded.contentType)) == value
      )
    },
    test("grows the JSON encode buffer for large values") {
      val codec   = BodyCodec.json[Person]
      val value   = Person("x" * 400, 7)
      val encoded = codec.encode(value)

      assertTrue(
        encoded.length == Maybe.present((s"""{"name":"${"x" * 400}","age":7}""").getBytes("UTF-8").length.toLong),
        codec.decode(encoded, Maybe.present(encoded.contentType)) == value
      )
    },
    test("derives BodyCodec from Schema for Request.bodyAs") {
      import zio.http.schema._
      val body    = jsonBody("""{"name":"Ada","age":36}""")
      val request = Request.post(URL.fromPath(Path.root), body)

      assertTrue(request.bodyAs[Person] == Person("Ada", 36))
    },
    test("prefers an explicit BodyCodec over the schema-derived given") {
      import zio.http.schema._
      given customBodyCodec: BodyCodec[Person] = BodyCodec.make[Person](customMediaType)(
        body => Person(s"override:${body.asString()}", 0),
        person => Body.fromArray(person.name.getBytes("UTF-8"), ContentType(customMediaType))
      )
      val body    = bytesBody("Ada", Charset.UTF8, ContentType(customMediaType))
      val request = Request.post(URL.fromPath(Path.root), body)

      assertTrue(request.bodyAs[Person] == Person("override:Ada", 0))
    },
    test("accepts matching, parameterized, mixed-case, +json, and absent content types") {
      val codec = BodyCodec.json[Person]
      val value = Person("Ada", 36)
      val body  = jsonBody("""{"name":"Ada","age":36}""")

      val parameterized = ContentType(MediaType.parse("application/json; profile=test").toOption.get)
      val mixedCase     = ContentType(MediaType("Application", "JSON"))
      val problemJson   = ContentType(MediaType.parse("application/problem+json").toOption.get)

      assertTrue(
        codec.decode(body, Maybe.present(ContentType.`application/json`)) == value,
        codec.decode(body, Maybe.present(parameterized)) == value,
        codec.decode(body, Maybe.present(mixedCase)) == value,
        codec.decode(body, Maybe.present(problemJson)) == value,
        codec.decode(body, Maybe.absent) == value
      )
    },
    test("reports UnsupportedMediaType with Maybe when content types do not match") {
      val codec    = BodyCodec.json[Person]
      val body     = jsonBody("""{"name":"Ada","age":36}""")
      val textCt   = ContentType.`text/plain`
      val result   = codec.decode(body, Maybe.present(textCt))
      val expected = BodyDecodeError.UnsupportedMediaType(Maybe.present(textCt), Chunk(jsonMediaType))

      assertTrue(result == expected)
    },
    test("reports malformed JSON as Malformed with a SchemaError cause") {
      val codec  = BodyCodec.json[Person]
      val result = codec.decode(jsonBody("""{"name":"""), Maybe.present(ContentType.`application/json`))

      result match {
        case BodyDecodeError.Malformed(message, cause) =>
          assertTrue(
            message == "unexpected end of input at: .name",
            cause.exists(_.isInstanceOf[SchemaError])
          )
        case _ => assertTrue(false)
      }
    },
    test("reports an empty body as Malformed") {
      val codec  = BodyCodec.json[Person]
      val result = codec.decode(Body.empty, Maybe.present(ContentType.`application/json`))

      assertTrue(
        result == BodyDecodeError.Malformed("Empty body: cannot decode application/json", Maybe.absent)
      )
    },
    test("wraps a byte codec and reports its malformed input") {
      val codec   = BodyCodec.fromCodec(intByteCodec, binaryMediaType)
      val encoded = codec.encode(42)
      val short   = Body.fromArray(Array[Byte](1, 2), ContentType(binaryMediaType))

      assertTrue(
        codec.mediaType == binaryMediaType,
        encoded == Body.fromArray(Array[Byte](0, 0, 0, 42), ContentType(binaryMediaType)),
        codec.decode(encoded, Maybe.present(ContentType(binaryMediaType))) == 42,
        codec.decode(short, Maybe.present(ContentType(binaryMediaType))) ==
          BodyDecodeError.Malformed(
            "binary int requires 4 bytes",
            Maybe.present(SchemaError("binary int requires 4 bytes"))
          )
      )
    },
    test("wraps a text codec and honors content-type charsets with a configured fallback") {
      val utf8Codec   = BodyCodec.fromCodec(stringUtf8Codec, plainMediaType)
      val latin1Codec = BodyCodec.fromCodec(stringUtf8Codec, plainMediaType, Charset.ISO_8859_1)
      val value       = "café"
      val utf8Ct      = ContentType(plainMediaType, charset = Maybe.present(Charset.UTF8))
      val latin1Ct    = ContentType(plainMediaType, charset = Maybe.present(Charset.ISO_8859_1))
      val noCharsetCt = ContentType(plainMediaType)
      val utf8Body    = bytesBody(value, Charset.UTF8, utf8Ct)
      val latin1Body  = bytesBody(value, Charset.ISO_8859_1, latin1Ct)
      val longValue   = "café" * 100
      val longBody    = latin1Codec.encode(longValue)

      assertTrue(
        utf8Codec.encode(value) == utf8Body,
        latin1Codec.encode(value) == latin1Body,
        utf8Codec.decode(latin1Body, Maybe.present(latin1Ct)) == value,
        latin1Codec.decode(latin1Body, Maybe.present(noCharsetCt)) == value,
        latin1Codec.decode(latin1Body, Maybe.absent) == value,
        latin1Codec.decode(longBody, Maybe.present(longBody.contentType)) == longValue
      )
    },
    test("decodes a non-contiguous body larger than one source window") {
      val codec  = BodyCodec.fromCodec(stringUtf8Codec, plainMediaType)
      val value  = "x" * 9000
      val bytes  = value.getBytes(UTF_8)
      val first  = Chunk.fromArray(java.util.Arrays.copyOfRange(bytes, 0, 4500))
      val second = Chunk.fromArray(java.util.Arrays.copyOfRange(bytes, 4500, bytes.length))
      val body   = Body.fromChunk(first ++ second, ContentType(plainMediaType, charset = Maybe.present(Charset.UTF8)))

      assertTrue(
        codec.decode(body, Maybe.present(body.contentType)) == value
      )
    },
    test("decodes a chunked JSON body spanning multiple source regions") {
      val codec   = BodyCodec.json[Person]
      val value   = Person("x" * 9000, 7)
      val encoded = codec.encode(value)
      val bytes   = encoded.toArray
      val split   = 4500
      val chunk   = Chunk.fromArray(java.util.Arrays.copyOfRange(bytes, 0, split)) ++
        Chunk.fromArray(java.util.Arrays.copyOfRange(bytes, split, bytes.length))
      val body = Body.fromChunk(chunk, encoded.contentType)

      assertTrue(
        codec.decode(body, Maybe.present(body.contentType)) == value
      )
    },
    test("builds a custom codec with make and still validates its media type") {
      val codec = BodyCodec.make[String](customMediaType)(
        body => s"decoded:${body.asString()}",
        value => Body.fromArray(s"encoded:$value".getBytes("UTF-8"), ContentType(customMediaType))
      )
      val matching = ContentType(customMediaType)
      val mismatch = ContentType.`text/plain`
      val body     = bytesBody("hello", Charset.UTF8, matching)

      assertTrue(
        codec.mediaType == customMediaType,
        codec.decode(body, Maybe.present(matching)) == "decoded:hello",
        codec.decode(body, Maybe.absent) == "decoded:hello",
        codec.encode("hi") == bytesBody("encoded:hi", Charset.UTF8, matching),
        codec.decode(body, Maybe.present(mismatch)) ==
          BodyDecodeError.UnsupportedMediaType(Maybe.present(mismatch), Chunk(customMediaType))
      )
    },
    test("derives from JsonFormat and parses its media type") {
      val codec   = BodyCodec.fromFormat[Person, JsonFormat.type](JsonFormat)
      val value   = Person("Ada", 36)
      val encoded = codec.encode(value)

      assertTrue(
        codec.mediaType == MediaType.parse(JsonFormat.mimeType).toOption.get,
        encoded == jsonBody("""{"name":"Ada","age":36}"""),
        codec.decode(encoded, Maybe.present(encoded.contentType)) == value
      )
    },
    test("derives from a text format with its UTF-8 content type") {
      val codec      = BodyCodec.fromFormat[Int, IntTextFormat.type](IntTextFormat)
      val expectedCt = ContentType(intTextMediaType, charset = Maybe.present(Charset.UTF8))
      val encoded    = codec.encode(42)
      val latin1Ct   = ContentType(intTextMediaType, charset = Maybe.present(Charset.ISO_8859_1))
      val latin1Body = bytesBody("42", Charset.ISO_8859_1, latin1Ct)

      assertTrue(
        codec.mediaType == intTextMediaType,
        encoded == bytesBody("42", Charset.UTF8, expectedCt),
        codec.decode(encoded, Maybe.present(expectedCt)) == 42,
        codec.decode(latin1Body, Maybe.present(latin1Ct)) == 42
      )
    },
    test("repeated encodes return independent bodies") {
      val codec       = BodyCodec.json[Person]
      val small       = codec.encode(Person("Ada", 36))
      val smallBefore = small.toArray
      val largeText   = s"""{"name":"${"x" * 400}","age":7}"""
      val large       = codec.encode(Person("x" * 400, 7))
      val smallAfter  = small.toArray
      val smallBytes  = """{"name":"Ada","age":36}""".getBytes(UTF_8)

      assertTrue(
        smallBefore.sameElements(smallBytes),
        smallAfter.sameElements(smallBytes),
        small == jsonBody("""{"name":"Ada","age":36}"""),
        large == jsonBody(largeText)
      )
    },
    test("releases the pooled sink when an encode throws") {
      val failingCodec = new Codec[Int] {
        def decode(input: Array[Byte]): Either[SchemaError, Int] = Right(0)

        def encode(value: Int): Array[Byte] = Array(value.toByte)

        override def encodeTo(value: Int, sink: ByteSink): Unit = {
          sink.writeByte(0x7f.toByte)
          if (value < 0) throw new IllegalStateException("encode failed")
          sink.writeByte(value.toByte)
        }
      }
      val codec  = BodyCodec.fromCodec(failingCodec, binaryMediaType)
      val failed =
        try {
          codec.encode(-1)
          false
        } catch {
          case error: IllegalStateException => error.getMessage == "encode failed"
        }
      val encoded = codec.encode(42)

      assertTrue(
        failed,
        encoded == Body.fromArray(Array[Byte](0x7f, 42), ContentType(binaryMediaType))
      )
    },
    test("nested encode uses a fresh sink without corrupting the outer encode") {
      val nestedCodec = BodyCodec.json[Person]
      var innerBody   = Body.empty
      val reentrant   = new Codec[Int] {
        def decode(input: Array[Byte]): Either[SchemaError, Int] = Right(0)

        def encode(value: Int): Array[Byte] = Array(value.toByte)

        override def encodeTo(value: Int, sink: ByteSink): Unit = {
          sink.writeByte(value.toByte)
          innerBody = nestedCodec.encode(Person("Ada", 36))
          val innerBytes = innerBody.toArray
          sink.write(innerBytes, 0, innerBytes.length)
          sink.writeByte(42)
        }
      }
      val codec     = BodyCodec.fromCodec(reentrant, binaryMediaType)
      val encoded   = codec.encode(7)
      val innerJson = """{"name":"Ada","age":36}""".getBytes(UTF_8)
      val expected  = Array[Byte](7) ++ innerJson ++ Array[Byte](42)

      assertTrue(
        innerBody == jsonBody("""{"name":"Ada","age":36}"""),
        encoded.toArray.sameElements(expected)
      )
    },
    test("drops an oversized pooled sink and encodes the next value exactly") {
      val codec      = BodyCodec.json[Person]
      val largeValue = Person("x" * 140000, 1)
      val largeText  = s"""{"name":"${"x" * 140000}","age":1}"""
      val large      = codec.encode(largeValue)
      val small      = codec.encode(Person("Ada", 36))

      assertTrue(
        large == jsonBody(largeText),
        codec.decode(large, Maybe.present(large.contentType)) == largeValue,
        small == jsonBody("""{"name":"Ada","age":36}"""),
        codec.decode(small, Maybe.present(small.contentType)) == Person("Ada", 36)
      )
    }
  ) @@ TestAspect.timeout(zio.Duration.fromSeconds(60))
}
