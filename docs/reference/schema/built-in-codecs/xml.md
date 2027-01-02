---
id: xml
title: "XML Codec Module"
---

`Xml` is a **sealed trait representing XML nodes**. It provides a type-safe, immutable representation of all valid XML document structures including elements, text nodes, CDATA sections, comments, and processing instructions.

```scala
sealed trait Xml {
  def xmlType: XmlType
  def is(xmlType: XmlType): Boolean
  def as(xmlType: XmlType): Option[xmlType.Type]
  def unwrap(xmlType: XmlType): Option[xmlType.Unwrap]
  def print: String
  def printPretty: String
  def select: XmlSelection
}
```

`Xml` supports:
- Type-safe representation of all XML node types
- Fluent navigation and querying with XmlSelection
- Schema-derived automatic codec generation
- Zero external dependencies
- Full cross-platform support (JVM and Scala.js)

## Overview

Zero-dependency XML codec for ZIO Blocks Schema with cross-platform support.

The schema-xml module provides automatic XML codec derivation for any type with a `Schema`. It includes a complete XML AST, fluent navigation API, and support for XML-specific features like attributes and namespaces.

Key features:

- **Zero Dependencies**: No external XML libraries required
- **Cross-Platform**: Full support for JVM and Scala.js
- **Schema-Based**: Automatic codec derivation from Schema definitions
- **XML AST**: Complete representation of XML documents
- **Fluent API**: Navigation and transformation with XmlSelection
- **Attributes**: First-class support for XML attributes via annotations
- **Namespaces**: XML namespace support with prefix handling

## Installation

To use the schema-xml module, add the following dependency to your `build.sbt`:

```scala
// ZIO Blocks schema xml module
libraryDependencies += "dev.zio" %% "zio-blocks-schema-xml" % "@VERSION@"
```

## Basic Usage

Start by deriving an XML codec from your Schema definition:

### Deriving Codecs

To create an XML codec, use `Schema[A].derive(XmlFormat)`:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Person(name: String, age: Int)

object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

// Derive XML codec using the unified format API
val codec = Schema[Person].derive(XmlFormat)
```

### Encoding to XML

Encode your values to XML using the codec:

```scala mdoc:silent
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(XmlFormat)
val person = Person("Alice", 30)
```

Encode to XML bytes:

```scala mdoc
val bytes: Array[Byte] = codec.encode(person)
```

Encode to XML string:

```scala mdoc
val xmlString: String = codec.encodeToString(person)
```

Encode to pretty-printed XML:

```scala mdoc
val prettyXml = codec.encodeToString(person, WriterConfig.pretty)
```

### Decoding from XML

Decode XML strings or bytes back to your typed values:

```scala mdoc:silent:nest
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(XmlFormat)

// Decode from XML string
val xml = "<Person><name>Alice</name><age>30</age></Person>"
```

Decode the XML string and see the result:

```scala mdoc
val result: Either[SchemaError, Person] = codec.decode(xml)
```

You can also decode from bytes:

```scala mdoc:silent
val bytes = xml.getBytes("UTF-8")
```

```scala mdoc
val fromBytes: Either[SchemaError, Person] = codec.decode(bytes)
```

## XML AST

The `Xml` ADT represents all valid XML node types:

```
Xml
 ├── Xml.Element          (element with name, attributes, children)
 ├── Xml.Text             (character data)
 ├── Xml.CData            (unparsed character data)
 ├── Xml.Comment          (XML comment)
 └── Xml.ProcessingInstruction (processing instruction)
```

### Creating XML Nodes

Construct XML nodes directly using the case class constructors:

```scala mdoc:compile-only
import zio.blocks.schema.xml._
import zio.blocks.chunk.Chunk

// Create elements
val simple = Xml.Element("person")
val withChildren = Xml.Element("person", Xml.Text("Alice"))

// Create with XmlName (for namespaces)
val namespaced = Xml.Element(
  XmlName("person", "http://example.com"),
  Chunk.empty,
  Chunk.empty
)

// Create text nodes
val text = Xml.Text("Hello, World!")
val cdata = Xml.CData("<script>...</script>")

// Create comments and processing instructions
val comment = Xml.Comment("This is a comment")
val pi = Xml.ProcessingInstruction("xml-stylesheet", "href=\"style.css\"")
```

### XmlName

`XmlName` represents an element or attribute name with optional namespace. Create instances with different namespace configurations:

```scala mdoc:compile-only
import zio.blocks.schema.xml.XmlName

// Local name only
val simple = XmlName("person")
val localName = simple.localName     // "person"
val namespace = simple.namespace     // None
val prefix = simple.prefix        // None

// With namespace URI
val ns = XmlName("person", "http://example.com/ns")

// With prefix and namespace (for prefixed elements like atom:feed)
val prefixed = XmlName("feed", Some("atom"), Some("http://www.w3.org/2005/Atom"))
val prefixedName = prefixed.localName              // "feed"
prefixed.prefix.contains("atom") // true
prefixed.namespace.contains("http://www.w3.org/2005/Atom") // true
```

## XmlBuilder

Construct XML documents programmatically with a fluent API:

```scala mdoc:compile-only
import zio.blocks.schema.xml._

// Build an element with attributes and children
val doc = XmlBuilder.element("person")
  .attr("id", "123")
  .attr("status", "active")
  .child(XmlBuilder.element("name").text("Alice").build)
  .child(XmlBuilder.element("age").text("30").build)
  .build

// Result (compact; nothing pretty-prints it unless you ask):
// <person id="123" status="active"><name>Alice</name><age>30</age></person>

// Create other node types
val textNode = XmlBuilder.text("content")
val cdataNode = XmlBuilder.cdata("raw content")
val commentNode = XmlBuilder.comment("comment text")
```

## Configuration

The schema-xml module provides configuration options for both parsing and writing:

### WriterConfig

Use `WriterConfig` to control XML output formatting:

```scala mdoc:compile-only
import zio.blocks.schema.xml.WriterConfig

// Compact output (default)
val compact = WriterConfig.default
// <Person><name>Alice</name></Person>

// Pretty-printed with 2-space indentation
val pretty = WriterConfig.pretty
// <Person>
//   <name>Alice</name>
// </Person>

// With XML declaration
val withDecl = WriterConfig.withDeclaration
// <?xml version="1.0" encoding="UTF-8"?>
// <Person><name>Alice</name></Person>

// Custom configuration
val custom = WriterConfig(
  indentStep = 4,
  includeDeclaration = true,
  encoding = "UTF-8"
)
```

| Option | Default | Description |
|--------|---------|-------------|
| `indentStep` | `0` | Spaces per indentation level (0 = compact) |
| `includeDeclaration` | `false` | Include XML declaration |
| `encoding` | `"UTF-8"` | Character encoding in declaration |

### ReaderConfig

Controls XML parsing behavior and security limits:

```scala mdoc:compile-only
import zio.blocks.schema.xml.ReaderConfig

// Default configuration
val default = ReaderConfig.default

// Custom limits
val custom = ReaderConfig(
  maxDepth = 100,
  maxAttributes = 50,
  maxTextLength = 1000000,
  preserveWhitespace = true
)
```

| Option | Default | Description |
|--------|---------|-------------|
| `maxDepth` | `1000` | Maximum element nesting depth |
| `maxAttributes` | `1000` | Maximum attributes per element |
| `maxTextLength` | `10000000` | Maximum text run length; also bounds attribute values, CDATA, comments and processing instructions |
| `preserveWhitespace` | `false` | Preserve whitespace in text nodes |

## Attributes

A field is encoded as an XML attribute when it carries `Modifier.config("xml.attribute", name)`; an empty name uses the field name:

```scala mdoc:silent:nest
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Person(
  @Modifier.config("xml.attribute", "") id: String,
  @Modifier.config("xml.attribute", "status") active: String,
  name: String,
  age: Int
)

object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(XmlFormat)
val person = Person("123", "active", "Alice", 30)
```

Encode the person; `id` and `status` are attributes of `Person`:

```scala mdoc
val xml = codec.encodeToString(person)
```

The value of the modifier is the attribute name:

- `@Modifier.config("xml.attribute", "")` uses the field name as the attribute name
- `@Modifier.config("xml.attribute", "customName")` uses the provided name as the attribute name

:::warning[`@xmlAttribute` has no effect in 0.0.56]
The `@xmlAttribute` and `@xmlNamespace` annotations exist, but `Schema.derived` records only `Modifier` annotations, so it drops them: a field marked `@xmlAttribute()` is still written as a child element. This is a known bug in 0.0.56. Use the `Modifier.config` form shown on this page, which the codec reads. On decoding, a missing attribute becomes `None` for an `Option` field and fails with `Missing required attribute: <name>` otherwise.
:::

## Namespaces

A record is written in an XML namespace when it carries the modifiers `Modifier.config("xml.namespace.uri", uri)` and, optionally, `Modifier.config("xml.namespace.prefix", prefix)`:

```scala mdoc:silent:nest
import zio.blocks.schema._
import zio.blocks.schema.xml._

@Modifier.config("xml.namespace.uri", "http://www.w3.org/2005/Atom")
@Modifier.config("xml.namespace.prefix", "atom")
case class Feed(
  title: String,
  updated: String
)

object Feed {
  implicit val schema: Schema[Feed] = Schema.derived
}

val codec = Schema[Feed].derive(XmlFormat)
val feed = Feed("My Blog", "2024-01-01T00:00:00Z")
```

Encode the feed with a namespace prefix. The element is `atom:Feed` and carries an `xmlns:atom` attribute:

```scala mdoc
val xml = codec.encodeToString(feed)
```

Without a prefix, the record gets a default `xmlns` attribute:

```scala mdoc:silent:nest
@Modifier.config("xml.namespace.uri", "http://www.w3.org/2005/Atom")
case class Feed(title: String)

object Feed {
  implicit val schema: Schema[Feed] = Schema.derived
}

val codec = Schema[Feed].derive(XmlFormat)
val feed = Feed("My Blog")
```

Encode the feed with the default namespace:


```scala mdoc
val xml = codec.encodeToString(feed)
```

`XmlReader` resolves local `xmlns` and `xmlns:prefix` declarations into `XmlName#namespace` for elements and prefixed attributes, and drops the declarations from the attribute list. `XmlWriter` emits the declaration for an element's namespace and for each prefixed attribute namespace it uses, so a namespaced element or prefixed attribute round-trips through `print` and `read`. Default namespaces apply to unprefixed elements but not to unprefixed attributes; the `xml` prefix is bound implicitly; an undeclared prefix or two attributes with the same namespace and local name is an error. Derived codecs still ignore namespaces when decoding fields. The reader skips a leading UTF-8 BOM, requires the closing tag to match the opening tag's prefix and local name, decodes decimal and hexadecimal character references, rejects `<!DOCTYPE ...>` (and therefore entity expansion/XXE), and rejects content after the root element.

As XML requires, the reader turns a literal newline, tab or carriage return in an attribute value into a space. To keep these characters, `XmlWriter` writes them as `&#10;`, `&#9;` and `&#13;` in attribute values, and writes a carriage return in text as `&#13;`, which other XML parsers would otherwise normalize to a newline. CDATA sections and comments cannot hold character references, so they are written as they are.

## XmlSelection

`XmlSelection` provides a fluent API for navigating and querying XML structures. `Xml#select` selects the root element itself, so `get(name)` looks at the root's children: for a `<library>` document, start with `get("books")`, not `get("library")`.

### Navigation

Navigate to child elements, filter by type, and extract content:

```scala mdoc:silent:nest
import zio.blocks.schema.xml._

val xml = XmlReader.read("""
<library>
  <books>
    <book id="1">
      <title>Functional Programming</title>
      <author>Alice</author>
    </book>
    <book id="2">
      <title>Advanced Scala</title>
      <author>Bob</author>
    </book>
  </books>
</library>
""")

// Navigate to child elements
val books = xml.select.get("books")

// Pick the first of the selected books
val firstBook = XmlSelection.succeed(books.get("book").toChunk.head)
```

Extract text content from the first book:

```scala mdoc
val title: Either[SchemaError, String] = firstBook.get("title").text
```

`XmlSelection#apply(index)` is not "the nth selected value": it returns the child at that index of every selected element. To pick one element of a selection, take it from `toChunk` as above.

You can also navigate descendants recursively:

```scala mdoc
val allTitles = xml.select.descendant("title")
```

### Filtering

Filter selections by node type or custom predicates:

```scala mdoc:compile-only
import zio.blocks.schema.xml._

val xml = XmlReader.read("<root><item>text1</item><comment>note</comment></root>")
val selection = xml.select.descendant("item")

// Filter by type
val elements = selection.elements
val texts = selection.texts
val comments = selection.comments

// Custom filtering
val filtered = selection.filter(xml => xml.is(XmlType.Element))
```

### Terminal Operations

Execute a selection to extract values or convert to other formats:

```scala mdoc:compile-only
import zio.blocks.schema.xml._

val xml = XmlReader.read("<root><item>A</item><item>B</item></root>")
val selection = xml.select.get("item")

// Get single value (fails if not exactly one)
val one: Either[SchemaError, Xml] = selection.one

// Get any value (first of many)
val any: Either[SchemaError, Xml] = selection.any

// Get all values as a single XML element
val all: Either[SchemaError, Xml] = selection.all

// Convert to chunk
val chunk = selection.toChunk

// Extract text content
val text: Either[SchemaError, String] = selection.text
val allText: String = selection.textContent
```

### Combinators

Combine and transform selections using monadic operations:

```scala mdoc:compile-only
import zio.blocks.schema.xml._

val xml1 = XmlReader.read("<root><item>X</item></root>")
val xml2 = XmlReader.read("<root><item>Y</item></root>")
val selection1 = xml1.select.get("item")
val selection2 = xml2.select.get("item")

// Map over selections
val mapped = selection1.map(xml => xml)

// FlatMap for chaining
val nested = selection1.flatMap(xml => XmlSelection.succeed(xml))

// Combine selections
val combined = selection1 ++ selection2

// Alternative on failure
val withFallback = selection1.orElse(selection2)
```

## XmlPatch

`XmlPatch` provides composable XML modification operations. A patch path starts at the children of the root element, as `XmlSelection` does: for `<person>...</person>`, `DynamicOptic.root` is the `<person>` element itself and `p".name"` is its `<name>` child. A path that starts with the root's own name, such as `p".person"`, fails with `Element 'person' not found`.

### Creating Patches

Create patches for add, remove, replace, and attribute operations:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._

// Patch paths start at the children of the root element; DynamicOptic.root is the root itself
val path = p".books.book"

// Add content
val addPatch = XmlPatch.add(
  path,
  XmlBuilder.element("book").attr("id", "3").build,
  XmlPatch.Position.AppendChild
)

// Remove element
val removePatch = XmlPatch.remove(path)

// Replace element
val replacePatch = XmlPatch.replace(
  path,
  XmlBuilder.element("book").attr("id", "999").build
)

// Set attribute
val attrPatch = XmlPatch.setAttribute(path, "featured", "true")

// Remove attribute
val removeAttrPatch = XmlPatch.removeAttribute(path, "id")
```

### Position Options

Position options control where new content is inserted relative to the target:

```scala mdoc:compile-only
import zio.blocks.schema.xml.XmlPatch.Position

val before = Position.Before         // Insert before the target element
val after = Position.After          // Insert after the target element
val prepend = Position.PrependChild   // Insert as first child of target
val append = Position.AppendChild    // Insert as last child of target
```

### Applying Patches

Apply a patch to an XML document to produce a modified result:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._

val xml = XmlReader.read("<person><name>Alice</name></person>")
val patch = XmlPatch.setAttribute(DynamicOptic.root, "active", "true")

// Apply the patch
val result: Either[SchemaError, Xml] = patch(xml)
```

### Composing Patches

Combine multiple patches to apply transformations in sequence:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._

val patch1 = XmlPatch.setAttribute(DynamicOptic.root, "id", "123")
val patch2 = XmlPatch.add(
  DynamicOptic.root,
  XmlBuilder.element("email").text("alice@example.com").build,
  XmlPatch.Position.AppendChild
)

// Compose patches - applies patch1, then patch2
val combined = patch1 ++ patch2
```

## Extension Syntax

When a `Schema` is in scope, use convenient extension methods:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._
import zio.blocks.schema.xml.syntax._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val person = Person("Alice", 30)

// Encode to XML AST
val xml: Xml = person.toXml

// Encode to XML string
val xmlString: String = person.toXmlString
// <Person><name>Alice</name><age>30</age></Person>

// Encode to bytes
val bytes: Array[Byte] = person.toXmlBytes

// Decode from XML string
val parsed: Either[SchemaError, Person] = 
  "<Person><name>Bob</name><age>25</age></Person>".fromXml[Person]

// Decode from bytes
val fromBytes: Either[SchemaError, Person] = bytes.fromXml[Person]
```

## Printing XML

Format XML documents using compact or pretty-printed output. You can convert XML to string with different formatting options:

```scala mdoc:silent:nest
import zio.blocks.schema.xml._

val xml = Xml.Element("person", Xml.Element("name", Xml.Text("Alice")))
```

Compact output:

```scala mdoc
val compact: String = xml.print
```

Pretty-printed output:

```scala mdoc
val pretty: String = xml.printPretty
```

Custom configuration:

```scala mdoc:compile-only
val custom: String = xml.print(WriterConfig(indentStep = 4))
```

## Type Testing and Access

Test and extract values from XML nodes using type guards and unwrapping:

```scala mdoc:compile-only
import zio.blocks.schema.xml._

val xml: Xml = Xml.Element("person")

// Type testing
xml.is(XmlType.Element)  // true
xml.is(XmlType.Text)     // false

// Type narrowing (returns Option)
val elem: Option[Xml.Element] = xml.as(XmlType.Element)

// Value extraction (returns Option)
val (name, attrs, children) = xml.unwrap(XmlType.Element).get
```

## Supported Types

All standard ZIO Blocks Schema types are supported:

**Numeric Types**:
- `Boolean`, `Byte`, `Short`, `Int`, `Long`, `Float`, `Double`, `Char`
- `BigInt`, `BigDecimal`

**Text Types**:
- `String`

**Special Types**:
- `Unit`, `UUID`, `Currency`

**Java Time Types**:
- `Instant`, `LocalDate`, `LocalTime`, `LocalDateTime`
- `OffsetTime`, `OffsetDateTime`, `ZonedDateTime`
- `Duration`, `Period`
- `Year`, `YearMonth`, `MonthDay`
- `DayOfWeek`, `Month`
- `ZoneId`, `ZoneOffset`

**Composite Types**:
- Records (case classes)
- Variants (sealed traits), at the top level only: a sealed trait inside a record, sequence or map loses its case name and does not decode back (a known bug in 0.0.56)
- Sequences (`List`, `Vector`, `Set`, etc.)
- Maps (`Map[K, V]`)
- Options (`Option[A]`), except inside a sequence or a map, where an `Option` does not decode back (a known bug in 0.0.56)
- Wrappers (newtypes)

## XmlCodec

`XmlCodec[A]` is the low-level codec interface that bridges Schema definitions with XML serialization. While usually derived automatically, you can work with it directly:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

// Get the underlying XML codec
val codec: XmlCodec[Person] = Schema[Person].derive(XmlFormat)

// Encode to Xml directly
val person = Person("Alice", 30)
val xml: Xml = codec.encodeValue(person)

// Decode from Xml directly
val decoded: Person = codec.decodeValue(xml)
```

**XmlCodec supports all Schema types:**
- Primitives (Int, String, Boolean, etc.)
- Java time types (Instant, LocalDate, Duration, etc.)
- Records (case classes with field-level configuration)
- Variants (sealed traits with discriminators)
- Collections (List, Vector, Map, etc.)
- Optional fields (Option[A])
- Custom wrappers and dynamic values

## Error Handling

All decoding operations return `Either[SchemaError, A]`. The `SchemaError` type provides detailed error information:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val codec = Schema[Person].derive(XmlFormat)

// Decoding invalid XML
val invalid = "<Person><name>Alice</name></Person>"  // missing age
val result = codec.decode(invalid)

result match {
  case Right(person) => println(s"Decoded: $person")
  case Left(error) =>
    println(s"Error: ${error.getMessage}")
    // Malformed XML reports (line: L, column: C); a bad value reports a path such as `at: .qty`; a missing field reports `Missing required field: age`
}
```

`SchemaError` provides detailed error information for debugging:

```scala mdoc:compile-only
import zio.blocks.schema.xml._

val error = SchemaError("Parse failed")

// Error message
val message: String = error.getMessage

// Get error message for inspection
val errorMsg: String = error.getMessage
```

Error handling best practices:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Config(database: String, port: Int)
object Config {
  implicit val schema: Schema[Config] = Schema.derived
}

def loadConfig(xml: String): Either[String, Config] = {
  val codec = Schema[Config].derive(XmlFormat)
  codec.decode(xml).left.map { error =>
    s"Configuration error: ${error.getMessage}\nCheck XML format and required fields."
  }
}
```

## Cross-Platform Support

The XML module works across all platforms:

- **JVM** - Full functionality
- **Scala.js** - Browser and Node.js

All features including parsing, writing, navigation, and patching work identically on both platforms.

## Examples

These examples demonstrate common use cases and patterns with the XML module:

### Complete Example with Attributes and Namespaces

Define a schema with attributes and namespaces, then encode and decode:

```scala mdoc:silent
import zio.blocks.schema._
import zio.blocks.schema.xml._

@Modifier.config("xml.namespace.uri", "http://www.w3.org/2005/Atom")
@Modifier.config("xml.namespace.prefix", "atom")
case class Entry(
  @Modifier.config("xml.attribute", "") id: String,
  title: String,
  updated: String,
  author: Author
)

case class Author(name: String, email: String)

object Entry {
  implicit val authorSchema: Schema[Author] = Schema.derived
  implicit val schema: Schema[Entry] = Schema.derived
}

val codec = Schema[Entry].derive(XmlFormat)

val entry = Entry(
  id = "entry-1",
  title = "First Post",
  updated = "2024-01-01T00:00:00Z",
  author = Author("Alice", "alice@example.com")
)
```

Encode the entry with pretty printing:

```scala mdoc
val xmlStr = codec.encodeToString(entry, WriterConfig.pretty)
```

Decode the XML back to a typed value. Decoding ignores the namespace, so it reads the `atom:Entry` element as an `Entry`:

```scala mdoc
val decoded = codec.decode(xmlStr)
```

### Navigation and Transformation

Find elements, extract data, and apply patches to modify XML. Selections and patch paths start below the root element, so the `<library>` name does not appear in them:

```scala mdoc:silent:reset
import zio.blocks.schema._
import zio.blocks.schema.xml._

val xmlString = """
<library>
  <books>
    <book id="1">
      <title>Functional Programming</title>
      <price>49.99</price>
    </book>
    <book id="2">
      <title>Advanced Scala</title>
      <price>59.99</price>
    </book>
  </books>
</library>
"""

val xml = XmlReader.read(xmlString)

// Find all books
val books = xml.select.get("books").get("book")

// Extract all titles
val titles = books.get("title").toChunk.map { titleElem =>
  titleElem.asInstanceOf[Xml.Element].children.head match {
    case Xml.Text(text) => text
    case _ => ""
  }
}

// Apply a patch to add a new book
val patch = XmlPatch.add(
  p".books",
  XmlBuilder.element("book")
    .attr("id", "3")
    .child(XmlBuilder.element("title").text("ZIO Essentials").build)
    .child(XmlBuilder.element("price").text("39.99").build)
    .build,
  XmlPatch.Position.AppendChild
)

val updated = patch(xml)
```

The extracted titles and the patched document:

```scala mdoc
println(titles)
println(updated.map(_.print))
```

## Real-World Examples

Learn by examining practical examples of XML codecs in action:

### RSS Feed Parsing

Parse an RSS-style feed by defining a schema and decoding XML. The codec writes each element of a list as an `item` element under the field's element, and decoding ignores the `rss:` namespace, so the input below decodes into a `Channel`:

```scala mdoc:reset
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Item(
  guid: String,
  title: String,
  link: String,
  pubDate: String,
  description: String
)

@Modifier.config("xml.namespace.uri", "http://www.rss.org/")
@Modifier.config("xml.namespace.prefix", "rss")
case class Channel(
  title: String,
  link: String,
  description: String,
  items: List[Item]
)

object Channel {
  implicit val itemSchema: Schema[Item] = Schema.derived
  implicit val schema: Schema[Channel] = Schema.derived
}

// Parse RSS feed from string
val feedXml = """<rss:Channel xmlns:rss="http://www.rss.org/">
  <title>Tech Blog</title>
  <link>https://example.com</link>
  <description>Latest tech articles</description>
  <items>
    <item>
      <guid>1</guid>
      <title>Functional Programming in Scala</title>
      <link>https://example.com/fp</link>
      <pubDate>2024-01-01</pubDate>
      <description>Deep dive into FP concepts</description>
    </item>
  </items>
</rss:Channel>"""

val codec = Schema[Channel].derive(XmlFormat)
val result: Either[SchemaError, Channel] = codec.decode(feedXml)

println(result)
```

### Atom Feed with Advanced Features

Work with Atom feeds using attributes, multiple entries, and custom configurations. The output below shows that each list element is written as an `item` element, and that the nested record repeats the `xmlns:atom` declaration:

```scala mdoc:reset
import zio.blocks.schema._
import zio.blocks.schema.xml._

@Modifier.config("xml.namespace.uri", "http://www.w3.org/2005/Atom")
@Modifier.config("xml.namespace.prefix", "atom")
case class Entry(
  @Modifier.config("xml.attribute", "") id: String,
  title: String,
  author: String,
  updated: String,
  @Modifier.config("xml.attribute", "href") link: String
)

@Modifier.config("xml.namespace.uri", "http://www.w3.org/2005/Atom")
@Modifier.config("xml.namespace.prefix", "atom")
case class Feed(
  @Modifier.config("xml.attribute", "") id: String,
  title: String,
  updated: String,
  entries: List[Entry]
)

object Feed {
  implicit val entrySchema: Schema[Entry] = Schema.derived
  implicit val schema: Schema[Feed] = Schema.derived
}

// Encode feed to XML with custom formatting
val feed = Feed(
  id = "urn:uuid:60a76c80-d399-11d9-b91C-0003939e0af6",
  title = "Example Feed",
  updated = "2024-01-01T18:30:02Z",
  entries = List(
    Entry(
      id = "urn:uuid:1225c695-cfb8-4ebb-aaaa-80da344efa6a",
      title = "Atom-Powered Robots Run Amok",
      author = "John Doe",
      updated = "2024-01-01T18:30:02Z",
      link = "http://example.org/2024/01/entry"
    )
  )
)

val codec = Schema[Feed].derive(XmlFormat)
val xmlOutput = codec.encodeToString(feed, WriterConfig.pretty)

println(xmlOutput)
```

### Sitemap XML

Generate sitemap XML with URLs and optional metadata fields:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.xml._

case class Url(
  loc: String,
  lastmod: Option[String],
  changefreq: Option[String],
  priority: Option[Double]
)

case class Urlset(
  urls: List[Url]
)

object Urlset {
  implicit val urlSchema: Schema[Url] = Schema.derived
  implicit val schema: Schema[Urlset] = Schema.derived
}

// Build and encode sitemap
val sitemap = Urlset(List(
  Url("https://example.com", Some("2024-01-01"), Some("monthly"), Some(1.0)),
  Url("https://example.com/about", Some("2024-01-01"), Some("monthly"), Some(0.8)),
  Url("https://example.com/contact", None, Some("monthly"), Some(0.5))
))

val codec = Schema[Urlset].derive(XmlFormat)
val sitemapXml = codec.encodeToString(sitemap, WriterConfig(
  indentStep = 2,
  includeDeclaration = true
))
```
