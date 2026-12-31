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

package zio.blocks.schema.xml

import zio.blocks.chunk.Chunk
import zio.test._
import scala.util.Try

/**
 * Comparative hardening coverage informed by quick-xml/lxml/W3C XML 1.0 tests.
 */
object XmlHardeningSpec extends ZIOSpecDefault {

  private def typedError(input: String, config: ReaderConfig = ReaderConfig.default): Option[XmlCodecError] =
    Try(XmlReader.read(input, config)).toEither.swap.toOption.collect { case e: XmlCodecError => e }

  def spec = suite("XmlHardeningSpec")(
    suite("character references (XML 1.0 section 4.1)")(
      test("decodes decimal and hexadecimal character references in text") {
        val result = XmlReader.read("<root>&#65;&#233;&#xE9;&#x1F600;</root>")
        assertTrue(
          result == Xml.Element(XmlName("root"), Chunk.empty, Chunk(Xml.Text("Aéé\uD83D\uDE00")))
        )
      },
      test("decodes character references in attributes") {
        val result = XmlReader.read("""<root a="&#60;&#x26;&#34;"/>""")
        assertTrue(
          result == Xml.Element(XmlName("root"), Chunk((XmlName("a"), "<&\"")), Chunk.empty)
        )
      },
      test("normalizes literal whitespace in attribute values but keeps character references") {
        val result = XmlReader.read("<root a=\"x\n\ty\r\nz&#10;w\"/>")
        assertTrue(
          result == Xml.Element(XmlName("root"), Chunk((XmlName("a"), "x  y z\nw")), Chunk.empty)
        )
      },
      test("decodes XML whitespace character references") {
        val result = XmlReader.read("<root>&#9;&#10;&#13;</root>", ReaderConfig(preserveWhitespace = true))
        assertTrue(
          result == Xml.Element(XmlName("root"), Chunk.empty, Chunk(Xml.Text("\t\n\r")))
        )
      },
      test("decodes character reference boundary code points") {
        val result = XmlReader.read("<root>&#xD7FF;&#xE000;&#x10FFFF;</root>")
        assertTrue(
          result == Xml.Element(
            XmlName("root"),
            Chunk.empty,
            Chunk(
              Xml.Text(
                new String(Character.toChars(0xd7ff)) + new String(Character.toChars(0xe000)) + new String(
                  Character.toChars(0x10ffff)
                )
              )
            )
          )
        )
      },
      test("rejects null character reference") {
        assertTrue(typedError("<root>&#0;</root>").exists(_.getMessage.startsWith("Invalid character reference")))
      },
      test("rejects surrogate character references") {
        val high = typedError("<root>&#xD800;</root>")
        val low  = typedError("<root>&#xDFFF;</root>")
        assertTrue(high.isDefined && low.isDefined)
      },
      test("rejects character reference above U+10FFFF") {
        val above = typedError("<root>&#x110000;</root>")
        val max   = typedError("<root>&#xFFFFFFFF;</root>")
        assertTrue(above.isDefined && max.isDefined)
      },
      test("rejects empty and malformed character references") {
        val cases = List("<root>&#;</root>", "<root>&#x;</root>", "<root>&#+48;</root>", "<root>&#xGG;</root>")
        assertTrue(cases.forall(c => typedError(c).isDefined))
      },
      test("rejects non-XML control character references") {
        val cases = List("<root>&#1;</root>", "<root>&#xFFFE;</root>", "<root>&#xFFFF;</root>")
        assertTrue(cases.forall(c => typedError(c).isDefined))
      },
      test("rejects unknown and too-long entity references") {
        val unknown = typedError("<root>&xxe;</root>")
        val long    = typedError("<root>&" + ("a" * 100) + ";</root>")
        assertTrue(unknown.isDefined && long.isDefined)
      }
    ),
    suite("DTD and XXE hardening")(
      test("rejects DOCTYPE with an external entity") {
        val input =
          """<!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><foo>&xxe;</foo>"""
        val error = typedError(input)
        assertTrue(error.exists(_.getMessage.contains("DOCTYPE declarations are not supported")))
      },
      test("rejects billion-laughs entity expansion") {
        val input =
          """<!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;"><!ENTITY lol3 "&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;">]><lolz>&lol3;</lolz>"""
        val error = typedError(input)
        assertTrue(error.exists(_.getMessage.contains("DOCTYPE declarations are not supported")))
      },
      test("rejects internal subset without expansion") {
        val input = """<!DOCTYPE root [<!ENTITY a "aaaa">]><root>&a;</root>"""
        assertTrue(typedError(input).isDefined)
      }
    ),
    suite("prolog, epilog and well-formedness")(
      test("parses XML declaration, comments and processing instructions before the root") {
        val input =
          """<?xml version="1.0"?><!-- leading --><?pi data?><root>ok</root><!-- trailing --><?after?>"""
        val result = XmlReader.read(input)
        assertTrue(result == Xml.Element(XmlName("root"), Chunk.empty, Chunk(Xml.Text("ok"))))
      },
      test("rejects a second root element") {
        assertTrue(
          typedError("<root/><other/>").exists(_.getMessage.startsWith("Unexpected content after root element"))
        )
      },
      test("rejects trailing text after the root element") {
        assertTrue(typedError("<root/>trailing").isDefined)
      },
      test("rejects empty input") {
        assertTrue(typedError("").isDefined)
      },
      test("skips a leading UTF-8 BOM") {
        val input = "\uFEFF<root>ok</root>"
        val bytes = input.getBytes("UTF-8")
        assertTrue(
          XmlReader.read(input) == Xml.Element(XmlName("root"), Chunk.empty, Chunk(Xml.Text("ok")))
        ) &&
        assertTrue(XmlReader.readFromBytes(bytes) == XmlReader.read(input))
      },
      test("rejects unclosed comment, CDATA and processing instruction") {
        val cases = List("<root><!-- x</root>", "<root><![CDATA[x</root>", "<root><?pi x</root>")
        assertTrue(cases.forall(c => typedError(c).isDefined))
      },
      test("rejects unclosed attribute value") {
        assertTrue(typedError("""<root a="value/>""").isDefined)
      }
    ),
    suite("names, namespaces and attributes")(
      test("rejects mismatched namespace prefixes on closing tag") {
        val wrongPrefix = typedError("<p:a xmlns:p=\"urn:p\" xmlns:q=\"urn:q\"></q:a>")
        val noPrefix    = typedError("<p:a xmlns:p=\"urn:p\"></a>")
        assertTrue(wrongPrefix.isDefined && noPrefix.isDefined)
      },
      test("resolves matching namespace prefixes and drops declarations") {
        val result = XmlReader.read("<p:a xmlns:p=\"urn:p\"><p:b/></p:a>")
        assertTrue(
          result == Xml.Element(
            XmlName("a", Some("p"), Some("urn:p")),
            Chunk.empty,
            Chunk(Xml.Element(XmlName("b", Some("p"), Some("urn:p")), Chunk.empty, Chunk.empty))
          )
        )
      },
      test("resolves default namespaces for elements but not unprefixed attributes") {
        val result = XmlReader.read("""<root xmlns="urn:d" id="1"><child xmlns=""><leaf/></child></root>""")
        assertTrue(
          result == Xml.Element(
            XmlName("root", None, Some("urn:d")),
            Chunk((XmlName("id"), "1")),
            Chunk(
              Xml.Element(
                XmlName("child"),
                Chunk.empty,
                Chunk(Xml.Element(XmlName("leaf"), Chunk.empty, Chunk.empty))
              )
            )
          )
        )
      },
      test("resolves prefixed attributes and binds the xml prefix implicitly") {
        val result = XmlReader.read("""<root xmlns:x="urn:x" x:a="1" xml:lang="en"/>""")
        assertTrue(
          result == Xml.Element(
            XmlName("root"),
            Chunk(
              (XmlName("a", Some("x"), Some("urn:x")), "1"),
              (XmlName("lang", Some("xml"), Some("http://www.w3.org/XML/1998/namespace")), "en")
            ),
            Chunk.empty
          )
        )
      },
      test("rejects undeclared namespace prefixes on elements and attributes") {
        val element = typedError("<p:a/>")
        val attr    = typedError("""<root p:a="1"/>""")
        assertTrue(
          element.exists(_.getMessage.contains("Undeclared namespace prefix 'p'")),
          attr.exists(_.getMessage.contains("Undeclared namespace prefix 'p'"))
        )
      },
      test("rejects attributes that expand to the same namespace and local name") {
        val error = typedError("""<root xmlns:p="urn:x" xmlns:q="urn:x" p:a="1" q:a="2"/>""")
        assertTrue(error.exists(_.getMessage.contains("Duplicate attribute")))
      },
      test("namespaced element round-trips through print and read") {
        val elem = Xml.Element(
          XmlName("feed", None, Some("http://www.w3.org/2005/Atom")),
          Chunk.empty,
          Chunk(
            Xml.Element(XmlName("title", None, Some("http://www.w3.org/2005/Atom")), Chunk.empty, Chunk(Xml.Text("hi")))
          )
        )
        assertTrue(XmlReader.read(elem.print) == elem)
      },
      test("prefixed attribute namespace round-trips through print and read") {
        val elem = Xml.Element(
          XmlName("root", None, Some("urn:d")),
          Chunk(
            (XmlName("a", Some("x"), Some("urn:x")), "1"),
            (XmlName("b", Some("y"), Some("urn:y")), "2")
          ),
          Chunk.empty
        )
        assertTrue(
          elem.print == """<root xmlns="urn:d" xmlns:x="urn:x" xmlns:y="urn:y" x:a="1" y:b="2"/>""",
          XmlReader.read(elem.print) == elem
        )
      },
      test("rejects conflicting prefix bindings on write") {
        val conflicting = Xml.Element(
          XmlName("root"),
          Chunk(
            (XmlName("a", Some("p"), Some("urn:1")), "1"),
            (XmlName("b", Some("p"), Some("urn:2")), "2")
          ),
          Chunk.empty
        )
        val emptyNs = Xml.Element(
          XmlName("root"),
          Chunk((XmlName("a", Some("p"), Some("")), "1")),
          Chunk.empty
        )
        assertTrue(
          Try(conflicting.print).toEither.isLeft,
          Try(emptyNs.print).toEither.isLeft
        )
      },
      test("rejects malformed qualified names") {
        val cases = List("<a:b:c/>", "<:a/>", "<a:/>")
        assertTrue(cases.forall(c => typedError(c).isDefined))
      },
      test("rejects duplicate attributes") {
        assertTrue(typedError("""<root a="1" a="2"/>""").isDefined)
      },
      test("rejects duplicate namespace declarations") {
        assertTrue(typedError("""<root xmlns:p="urn:1" xmlns:p="urn:2"/>""").isDefined)
      }
    ),
    suite("content limits")(
      test("bounds attribute values") {
        val error = typedError("""<root a="123456"/>""", ReaderConfig(maxTextLength = 5))
        assertTrue(error.exists(_.getMessage.contains("Attribute value length")))
      },
      test("bounds CDATA sections") {
        val error = typedError("<root><![CDATA[123456]]></root>", ReaderConfig(maxTextLength = 5))
        assertTrue(error.exists(_.getMessage.contains("CDATA length")))
      },
      test("bounds comments") {
        val error = typedError("<root><!-- 123456 --></root>", ReaderConfig(maxTextLength = 5))
        assertTrue(error.exists(_.getMessage.contains("Comment length")))
      },
      test("bounds processing instructions") {
        val error = typedError("<root><?target 123456?></root>", ReaderConfig(maxTextLength = 5))
        assertTrue(error.exists(_.getMessage.contains("Processing instruction length")))
      },
      test("deep nesting with a small configured limit fails cleanly") {
        val config = ReaderConfig(maxDepth = 8)
        val input  = "<a>" * 20 + "</a>" * 20
        val error  = typedError(input, config)
        assertTrue(error.exists(_.getMessage.contains("Maximum depth 8 exceeded")))
      }
    )
  )
}
