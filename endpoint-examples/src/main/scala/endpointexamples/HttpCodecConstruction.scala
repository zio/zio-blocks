package endpointexamples

import zio.blocks.chunk.Chunk
import zio.blocks.docs.Doc
import zio.blocks.endpoint._
import zio.blocks.mediatype.MediaTypes
import zio.blocks.maybe.Maybe
import zio.blocks.schema.Schema

/**
 * HttpCodec — Smart Constructors and Composition
 *
 * Demonstrates building `HttpCodec` atoms (query parameters, headers, bodies,
 * status codes) and composing them with `++` (sequential) and `|`
 * (alternative).
 *
 * Run with: sbt "endpoint-examples/runMain
 * endpointexamples.HttpCodecConstruction"
 */
@main def HttpCodecConstruction(): Unit = {

  // --- Smart constructors ---

  // Query parameter with an optional default value
  val pageCodec  = HttpCodec.query("page", Schema.int, default = Maybe.present(1))
  val limitCodec = HttpCodec.query("limit", Schema.int)

  println(s"Query 'page'  default: ${pageCodec.default}")
  println(s"Query 'limit' default: ${limitCodec.default}")

  // Request header by name and schema
  val traceHeader = HttpCodec.requestHeader("X-Trace-Id", Schema.string)
  println(s"Request header name: ${traceHeader.name}")

  // Response header
  val totalCount = HttpCodec.responseHeader("X-Total-Count", Schema.int)
  println(s"Response header name: ${totalCount.name}")

  // Request body restricted to JSON
  val jsonBody =
    HttpCodec.requestBody(Schema.string, mediaTypes = Chunk.single(MediaTypes.application.`json`))
  println(s"Request body codec node: ${jsonBody.getClass.getSimpleName}")

  // Response body
  val respBody = HttpCodec.responseBody(Schema.string)
  println(s"Response body codec node: ${respBody.getClass.getSimpleName}")

  // Status code atoms — predefined constants
  println(s"Ok status:       ${HttpCodec.Ok}")
  println(s"Created status:  ${HttpCodec.Created}")
  println(s"NotFound status: ${HttpCodec.NotFound}")

  // --- Sequential composition with ++ ---
  // Combines two request-side codecs into a single codec whose value is a tuple
  val nameAndAgeQuery: HttpCodec[CodecKind.Request, (String, Int)] =
    HttpCodec.query("name", Schema.string) ++ HttpCodec.query("age", Schema.int)

  println(s"Sequential codec: ${nameAndAgeQuery.getClass.getSimpleName}")

  // --- Alternative composition with | ---
  // Builds a fallback: try the left codec, then the right
  val okOrCreated =
    (HttpCodec.responseBody(Schema.string) ++ HttpCodec.Ok) |
      (HttpCodec.responseBody(Schema.int) ++ HttpCodec.Created)

  println(s"Alternative codec: ${okOrCreated.getClass.getSimpleName}")

  // --- Metadata: doc, examples, default ---
  val richQuery = HttpCodec.query(
    name = "limit",
    schema = Schema.int,
    default = Maybe.present(20),
    doc = Doc.empty,
    examples = Chunk("default" -> 20, "max" -> 100)
  )
  println(s"Rich query default: ${richQuery.default}")
  println(s"Rich query examples count: ${richQuery.examples.length}")

  // --- Auth codecs ---
  val bearerCodec = HttpCodec.bearerAuth
  val basicCodec  = HttpCodec.basicAuth
  val digestCodec = HttpCodec.digestAuth
  println(s"Bearer codec: ${bearerCodec.getClass.getSimpleName}")
  println(s"Basic codec:  ${basicCodec.getClass.getSimpleName}")
  println(s"Digest codec: ${digestCodec.getClass.getSimpleName}")

  println("HttpCodecConstruction complete")
}
