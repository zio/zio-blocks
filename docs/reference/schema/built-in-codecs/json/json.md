---
id: json
slug: /reference/schema/built-in-codecs/json/json
title: "Json"
---

`Json` is a type-safe, schema-free representation of JSON values that enables navigation, transformation, merging, and querying without losing fidelity.

## Overview

The `Json` type represents all valid JSON values with six cases:

```
Json
 ├── Json.Object   (key-value pairs, order-preserving)
 ├── Json.Array    (ordered sequence of values)
 ├── Json.String   (text)
 ├── Json.Number   (a BigDecimal)
 ├── Json.Boolean  (true/false)
 └── Json.Null     (null)
```

Key design decisions:

- **Objects use `Chunk[(String, Json)]`** to preserve insertion order while providing order-independent equality
- **Numbers use `BigDecimal`** to keep decimal digits that a `Double` would lose. Parsing rounds a number to 34 significant digits (`MathContext.DECIMAL128`) and rejects one with 308 or more digits, so a longer number does not keep every digit. Building a `Json.Number` from a `Double` or `Float` uses the shortest decimal digits that read back as the same value, without redundant trailing fractional zeros; whole values in plain range keep one fractional digit (`Json.Number(49.99)` prints `49.99` and `Json.Number(10.0)` prints `10.0`). Boundary exponents use `BigDecimal` notation (`Json.Number(1.0e-4)` prints `0.0001` and `Json.Number(12345678.0)` prints `12345678`); the value and digits are the same even where a `Double` codec writes scientific notation
- **All navigation returns `JsonSelection`** for fluent, composable chaining

## Creating JSON Values

A `Json` value comes from one of three sources: the case constructors, `Json.parse` on a string, or the `json"..."` interpolator.

### Using Constructors

`Json.Object` takes key-value pairs, `Json.Array` takes its elements, and `Json.String`, `Json.Number`, and `Json.Boolean` each wrap one Scala value:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

// Object with named fields
val person = Json.Object(
  "name" -> Json.String("Alice"),
  "age" -> Json.Number(30),
  "active" -> Json.Boolean(true)
)

// Array of values
val numbers = Json.Array(Json.Number(1), Json.Number(2), Json.Number(3))

// Primitive values
val name = Json.String("Bob")
val count = Json.Number(42)
val flag = Json.Boolean(false)
val nothing = Json.Null
```

### Parsing JSON Strings

`Json.parse` returns a parse failure as a `SchemaError` in a `Left`, while `Json.parseUnsafe` throws it:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.SchemaError

// Safe parsing (returns Either)
val parsed: Either[SchemaError, Json] = Json.parse("""{"name": "Alice", "age": 30}""")

// Unsafe parsing (throws on error)
val json = Json.parseUnsafe("""{"items": [1, 2, 3]}""")
```

`Json.parse` bounds recursion: input nested deeper than `ReaderConfig#maxDepth` (1000 by default) fails with a `SchemaError` (`nesting depth exceeded 'maxDepth'`) instead of overflowing the stack. Other limits, such as the maximum string length and buffer size, are also in `ReaderConfig`.

A parse failure from `Json.parse` also reports the failure position after the structural path: `(line L, column C, byte offset N)` for a `String`, `CharSequence`, `Array[Byte]`, `Chunk[Byte]` or array-backed `ByteBuffer`, and `(byte offset N)` for a direct `ByteBuffer`. The line and column are one-based, the byte offset is zero-based, and the column counts Unicode code points. The offset is the reader's current next-unread position: it points at the offending byte for value-position errors such as `expected JSON value`, and one byte past it for token-expectation errors such as `expected '"'`. Derived codecs keep their bare error messages and expose the path instead.

### String Interpolators

ZIO Blocks provides compile-time validated string interpolators for JSON:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

// JSON literal with compile-time validation
val person = json"""{"name": "Alice", "age": 30}"""

// With Scala value interpolation
val name = "Bob"
val age = 25
val person2 = json"""{"name": $name, "age": $age}"""

// Path interpolator for navigation
val path = p".users[0].name"
```

The `json"..."` interpolator validates JSON syntax at compile time, catching errors before runtime. A known bug in 0.0.56: on Scala 2.13, the interpolator does not compile in user code outside the `zio.blocks.schema` package, so the examples above fail there unless the code is inside that package. Use `Json.parseUnsafe` on Scala 2.13 until the bug is fixed.

## Type Testing and Access

Once you hold a `Json`, you can check which case it is with `Json#is`, narrow it with `Json#as`, and read an object's fields or an array's elements without pattern matching.

### Unified Type Operations

The `Json` type provides unified methods for type testing and narrowing with path-dependent return types.
`JsonType` also implements `Json => Boolean`, so it can be used directly as a predicate for filtering.

The example tests `json` with `Json#is`, narrows it with `Json#as`, extracts Scala values with `Json#unwrap`, and passes `JsonType.String` to `JsonSelection#query` as a predicate:

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonType}

val json: Json = Json.parseUnsafe("""{"count": 42}""")

// Type testing with is()
json.is(JsonType.Object)  // true
json.is(JsonType.Array)   // false

// Type narrowing with as() - returns Option[jsonType.Type]
val obj: Option[Json.Object] = json.as(JsonType.Object)  // Some(Json.Object(...))
val arr: Option[Json.Array] = json.as(JsonType.Array)    // None

// Value extraction with unwrap() - returns Option[jsonType.Unwrap]
val str: Json = Json.String("hello")
val strValue: Option[String] = str.unwrap(JsonType.String)  // Some("hello")

val num: Json = Json.Number(42)
val numValue: Option[BigDecimal] = num.unwrap(JsonType.Number)  // Some(42)

// JsonType as predicate - use directly in selection query
val strings = json.select.query(JsonType.String)  // all string values in the JSON tree
```

### Direct Value Access

`Json#fields` returns an object's key-value pairs and `Json#elements` returns an array's values, each as a `Chunk` (empty for any other case):

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val obj = Json.Object("a" -> Json.Number(1))
obj.fields  // Chunk(("a", Json.Number(1)))

val arr = Json.Array(Json.Number(1), Json.Number(2))
arr.elements  // Chunk(Json.Number(1), Json.Number(2))
```

## Navigation

Navigation reaches into nested objects and arrays, either one step at a time with `Json#get` and an index, or in one call with a `DynamicOptic` path; both return a `JsonSelection`.

### Simple Navigation

Navigate into objects by key and arrays by index:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.SchemaError

val json = Json.parseUnsafe("""{
  "users": [
    {"name": "Alice", "age": 30},
    {"name": "Bob", "age": 25}
  ]
}""")

// Navigate to a field
val users = json.get("users")  // JsonSelection

// Navigate to an array element
val firstUser = json.get("users")(0)  // JsonSelection

// Chain navigation
val firstName = json.get("users")(0).get("name")  // JsonSelection

// Extract the value
val name: Either[SchemaError, String] = firstName.as[String]  // Right("Alice")
```

### Path-Based Navigation with DynamicOptic

Use `DynamicOptic` paths for complex navigation:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

val json = Json.parseUnsafe("""{
  "company": {
    "employees": [
      {"name": "Alice", "department": "Engineering"},
      {"name": "Bob", "department": "Sales"}
    ]
  }
}""")

// Using path interpolator
val path = p".company.employees[0].name"
val name = json.get(path).as[String]  // Right("Alice")

// Equivalent to chained navigation
val sameName = json.get("company").get("employees")(0).get("name").as[String]
```

## JsonSelection

`JsonSelection` is a fluent wrapper for navigation results, enabling composable chaining:

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonSelection}

val json = Json.parseUnsafe("""{"users": [{"name": "Alice"}]}""")

// Fluent chaining
val result: JsonSelection = json
 .get("users")
 .arrays
 .apply(0)
 .get("name")
 .strings

// Extract values
result.as[String]  // Right("Alice")
result.one         // Right(Json.String("Alice"))
result.isSuccess   // true
result.isFailure   // false
```

### Terminal Operations

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonSelection}
import zio.blocks.schema.SchemaError

val json = Json.parseUnsafe("""{"name": "Alice", "age": 30}""")
val selection: JsonSelection = json.get("name")

// Get single value (exactly one required)
val oneValue: Either[SchemaError, Json] = selection.one
// Get any single value (first of many)
val anyValue: Either[SchemaError, Json] = selection.any
// Get all values condensed (wraps multiple in array)
val allValues: Either[SchemaError, Json] = selection.all

// Get underlying result
val underlying: Option[zio.blocks.chunk.Chunk[Json]] = selection.values
val asChunk: zio.blocks.chunk.Chunk[Json] = selection.toChunk  // empty on error

// Decode to specific types
val asString: Either[SchemaError, String] = selection.as[String]
val asBigDecimal: Either[SchemaError, BigDecimal] = selection.as[BigDecimal]
val asBoolean: Either[SchemaError, Boolean] = selection.as[Boolean]
val asInt: Either[SchemaError, Int] = selection.as[Int]
val asLong: Either[SchemaError, Long] = selection.as[Long]
val asDouble: Either[SchemaError, Double] = selection.as[Double]
```

## Modification

`Json` is immutable, so `Json#set`, `Json#modify`, `Json#delete`, and `Json#insert` each return a new `Json` with the change at a `DynamicOptic` path; their `OrFail` variants return a `SchemaError` in a `Left` when the change cannot be made at that path.

### Setting Values

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

val json = Json.parseUnsafe("""{"user": {"name": "Alice", "age": 30}}""")

// Set a value at a path
val updated = json.set(p".user.name", Json.String("Bob"))
// {"user": {"name": "Bob", "age": 30}}

// Set with failure handling
val result = json.setOrFail(p".user.email", Json.String("alice@example.com"))
// Left(SchemaError) - path doesn't exist
```

### Modifying Values

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

val json = Json.parseUnsafe("""{"count": 10}""")

// Modify with a function
val incremented = json.modify(p".count") {
  case Json.Number(n) => Json.Number(n + 1)
  case other => other
}
// {"count": 11}

// Modify with failure on missing path
val result = json.modifyOrFail(p".count") {
  case Json.Number(n) => Json.Number(n * 2)
}
// Right({"count": 20})
```

### Deleting Values

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

val json = Json.parseUnsafe("""{"a": 1, "b": 2, "c": 3}""")

// Delete a field
val withoutB = json.delete(p".b")
// {"a": 1, "c": 3}

// Delete with failure handling
val result = json.deleteOrFail(p".missing")
// Left(SchemaError) - path doesn't exist
```

### Inserting Values

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

val json = Json.parseUnsafe("""{"existing": 1}""")

// Insert a new field
val withNew = json.insert(p".newField", Json.String("value"))
// {"existing": 1, "newField": "value"}
```

## Transformation

The transform methods rewrite the whole tree with a function that receives each value's path; `Json#transformUp` and `Json#transformDown` differ in whether children or parents are visited first, and `Json#transformKeys` rewrites object keys instead of values.

### Transform Up (Bottom-Up)

Transform children before parents:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.DynamicOptic

val json = Json.parseUnsafe("""{"values": [1, 2, 3]}""")

// Double all numbers
val doubled = json.transformUp { (path, value) =>
  value match {
    case Json.Number(n) => Json.Number(n * 2)
    case other => other
  }
}
// {"values": [2, 4, 6]}
```

### Transform Down (Top-Down)

Transform parents before children:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.DynamicOptic

val json = Json.parseUnsafe("""{"items": [{"x": 1}, {"x": 2}]}""")

// Add a field to all objects
val withId = json.transformDown { (path, value) =>
  value match {
    case Json.Object(fields) if !fields.exists(_._1 == "id") =>
      new Json.Object(("id" -> Json.String(path.toString)) +: fields)
    case other => other
  }
}
```

### Transform Keys

Rename object keys throughout the structure:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val json = Json.parseUnsafe("""{"user_name": "Alice", "user_age": 30}""")

// Convert snake_case to camelCase
val camelCase = json.transformKeys { (path, key) =>
  key.split("_").zipWithIndex.map {
    case (word, 0) => word
    case (word, _) => word.capitalize
  }.mkString
}
// {"userName": "Alice", "userAge": 30}
```

## Filtering

Filtering keeps or removes parts of a `Json` by predicate or by path, and returns a new `Json`.

### Filter Values

Keep only values matching a predicate using `Json#retain`, or remove values using `Json#prune`:

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonType}

val json = Json.parseUnsafe("""{"a": 1, "b": null, "c": 2, "d": null}""")

// Remove nulls using prune (removes values matching predicate)
val noNulls = json.prune(_.is(JsonType.Null))
// {"a": 1, "c": 2}

// Keep only numbers using retain (keeps values matching predicate)
val onlyNumbers = json.retain(_.is(JsonType.Number))
// {"a": 1, "c": 2}
```

### Project Paths

Extract only specific paths:

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

val json = Json.parseUnsafe("""{
  "user": {"name": "Alice", "email": "alice@example.com", "password": "secret"},
  "metadata": {"created": "2024-01-01"}
}""")

// Keep only specific fields
val projected = json.project(p".user.name", p".user.email")
// {"user": {"name": "Alice", "email": "alice@example.com"}}
```

### Partition

Split based on a predicate:

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonType}

val json = Json.parseUnsafe("""{"a": 1, "b": "text", "c": 2}""")

// Separate numbers from non-numbers
val (numbers, nonNumbers) = json.partition(_.is(JsonType.Number))
// numbers: {"a": 1, "c": 2}
// nonNumbers: {"b": "text"}
```

## Folding

Folding walks the whole tree and combines every value, together with its path, into one result; `Json#foldUp` and `Json#foldDown` differ in visit order.

### Fold Up (Bottom-Up)

Accumulate values from children to parents:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val json = Json.parseUnsafe("""{"values": [1, 2, 3, 4, 5]}""")

// Sum all numbers
val sum = json.foldUp(BigDecimal(0)) { (path, value, acc) =>
  value match {
    case n: Json.Number => acc + n.value
    case _ => acc
  }
}
// sum = 15
```

### Fold Down (Top-Down)

Accumulate values from parents to children:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.DynamicOptic

val json = Json.parseUnsafe("""{"a": {"b": {"c": 1}}}""")

// Collect all paths
val paths = json.foldDown(Vector.empty[DynamicOptic]) { (path, value, acc) =>
  acc :+ path
}
```

## Merging

Combine two JSON values using different strategies:

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, MergeStrategy}

val base = Json.parseUnsafe("""{"a": 1, "b": {"x": 10}}""")
val overlay = Json.parseUnsafe("""{"b": {"y": 20}, "c": 3}""")

// Auto strategy (default) - deep merge objects, merge arrays by index
val merged = base.merge(overlay)
// {"a": 1, "b": {"x": 10, "y": 20}, "c": 3}

// Shallow merge (only top-level)
val shallow = base.merge(overlay, MergeStrategy.Shallow)

// Replace (right wins)
val replaced = base.merge(overlay, MergeStrategy.Replace)
// {"b": {"y": 20}, "c": 3}

// Concat: deep merge objects, append arrays
val concat = base.merge(overlay, MergeStrategy.Concat)

// Custom strategy
val custom = base.merge(overlay, MergeStrategy.Custom { (path, left, right) =>
  // Your merge logic here
  right
})
```

### Merge Strategies

| Strategy       | Objects                           | Arrays                                       | Primitives   |
|----------------|-----------------------------------|----------------------------------------------|--------------|
| `Auto`         | Merge by key at every depth       | Merge by index (`[1,2,3]` + `[9]` = `[9,2,3]`) | Right wins   |
| `Shallow`      | Merge top-level keys; nested right wins | Merge top-level by index; nested right wins | Right wins   |
| `Replace`      | Right wins                        | Right wins                                   | Right wins   |
| `Concat`       | Merge by key at every depth       | Append right to left                         | Right wins   |
| `Custom(f, r)` | `r` decides whether to descend    | `r` decides whether to descend               | `f` decides  |

## Normalization

Clean up JSON values:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val json = Json.parseUnsafe("""{
  "z": 1,
  "a": null,
  "m": {"empty": {}},
  "b": 2
}""")

// Sort object keys alphabetically
val sorted = json.sortKeys
// {"a": null, "b": 2, "m": {"empty": {}}, "z": 1}

// Remove null values
val noNulls = json.dropNulls
// {"z": 1, "m": {"empty": {}}, "b": 2}

// Remove empty objects and arrays
val noEmpty = json.dropEmpty
// {"z": 1, "a": null, "b": 2}

// Apply all normalizations
val normalized = json.normalize
// {"b": 2, "z": 1}
```

## Encoding and Decoding

Any type with a `Schema` can be encoded to and decoded from JSON, either through its `JsonCodec` or through extension methods on the value.

### Built-in Codecs

The built-in schemas of primitives, standard collections and `java.time`/`java.util` types each give a `JsonCodec` through `Schema#jsonCodec`:

```scala mdoc:compile-only
import zio.blocks.schema.Schema

// Primitives
Schema[String].jsonCodec
Schema[Int].jsonCodec
Schema[Long].jsonCodec
Schema[Double].jsonCodec
Schema[Boolean].jsonCodec
Schema[BigDecimal].jsonCodec

// Collections
Schema[List[Int]].jsonCodec
Schema[Vector[String]].jsonCodec
Schema[Map[String, Int]].jsonCodec
Schema[Option[String]].jsonCodec

// Java time/util types
Schema[java.time.Instant].jsonCodec
Schema[java.time.LocalDate].jsonCodec
Schema[java.time.ZonedDateTime].jsonCodec
Schema[java.util.UUID].jsonCodec
```

### Custom Codecs and Recursion

`ReaderConfig#maxDepth` is enforced by the built-in codecs and by codecs derived from a `Schema` for records, variants, sequences and maps, including recursive types: each nested value is counted through the reader. A hand-written `JsonCodec` that decodes a recursive type by calling its own `decodeValue` does not go through those derived guards, so it is responsible for bounding its own recursion. Carry a depth counter in the codec (or its parameter) and fail with `error("...")` before the stack can overflow; otherwise deeply nested input can still throw `StackOverflowError` despite `maxDepth`.

### Extension Syntax

When a `Schema` is in scope, you can use convenient extension methods on any Scala value to encode and decode JSON. These work on primitives, case classes, and all other types:

```scala mdoc:compile-only
import zio.blocks.schema._

case class Person(name: String, age: Int)
object Person {
  implicit val schema: Schema[Person] = Schema.derived
}

val person = Person("Alice", 30)

// Convert to Json AST
val json = person.toJson  // Json.Object(...)

// Convert directly to JSON string
val jsonString = person.toJsonString  // {"name":"Alice","age":30}

// Convert to UTF-8 bytes
val jsonBytes = person.toJsonBytes  // Array[Byte]

// Parse JSON string back to a typed value
val parsed = """{"name":"Bob","age":25}""".fromJson[Person]  // Right(Person("Bob", 25))

// Parse from bytes
val fromBytes = jsonBytes.fromJson[Person]  // Right(Person("Alice", 30))

// Works on primitives too
val intJson = 42.toJson  // Json.Number(42)
val strJson = "hello".toJson  // Json.String("hello")
val intResult = intJson.as[Int]  // Right(42)
```

These extension methods provide a more ergonomic API compared to explicitly creating encoders/decoders, and work consistently across all types.

## Printing JSON

`Json#print` and `Json#printBytes` turn a `Json` into text or bytes, `WriterConfig` controls the output layout, and `ReaderConfig` is the matching setting for parsing.

### Basic Printing

`Json#print` with no arguments renders `json` as compact text with no whitespace:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val json = Json.Object("name" -> Json.String("Alice"), "age" -> Json.Number(30))

// Compact output
val compact: String = json.print
// {"name":"Alice","age":30}
```

### With Writer Config

Passing a `WriterConfig` to `Json#print` changes the layout; `WriterConfig.withIndentionStep2` gives 2-space indentation:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.json.WriterConfig

val json = Json.Object("name" -> Json.String("Alice"))

// Pretty-printed output (2-space indentation)
val pretty = json.print(WriterConfig.withIndentionStep2)
// {
//   "name": "Alice"
// }

// Custom indentation
val indented4 = json.print(WriterConfig.withIndentionStep(4))
```

### WriterConfig Options

`WriterConfig` controls JSON output formatting:

| Option | Default | Description |
|--------|---------|-------------|
| `indentionStep` | `0` | Spaces per indentation level (0 = compact) |
| `escapeUnicode` | `false` | Escape non-ASCII characters as `\uXXXX` |
| `preferredBufSize` | `32768` | Internal buffer size in bytes |

Each option has a `with` method on `WriterConfig`, and the calls chain to combine options:

```scala mdoc:compile-only
import zio.blocks.schema.json.WriterConfig

// Compact output (default)
val compact = WriterConfig

// Pretty-printed with 2-space indentation
val pretty = WriterConfig.withIndentionStep(2)

// Escape Unicode for ASCII-only output
val ascii = WriterConfig.withEscapeUnicode(true)

// Combine options
val custom = WriterConfig
  .withIndentionStep(2)
  .withEscapeUnicode(true)
  .withPreferredBufSize(65536)
```

### ReaderConfig Options

`ReaderConfig` controls JSON parsing behavior:

| Option | Default | Description |
|--------|---------|-------------|
| `preferredBufSize` | `32768` | Preferred byte buffer size |
| `preferredCharBufSize` | `4096` | Preferred char buffer size for strings |
| `maxBufSize` | `33554432` | Maximum byte buffer size (32MB) |
| `maxCharBufSize` | `4194304` | Maximum char buffer size (4MB) |
| `maxDepth` | `1000` | Maximum nesting depth of arrays, objects and derived containers |
| `checkForEndOfInput` | `true` | Error on trailing non-whitespace |

`ReaderConfig` has the same kind of `with` methods, for example to allow trailing content or to enlarge the buffers:

```scala mdoc:compile-only
import zio.blocks.schema.json.ReaderConfig

// Default configuration
val default = ReaderConfig

// Allow trailing content (useful for streaming)
val lenient = ReaderConfig.withCheckForEndOfInput(false)

// Increase buffer sizes for large documents
val largeDoc = ReaderConfig
  .withPreferredBufSize(65536)
  .withPreferredCharBufSize(8192)
```

### To Bytes

`Json#printBytes` encodes `json` as a byte array instead of a `String`:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val json = Json.Object("x" -> Json.Number(1))

// As byte array
val bytes: Array[Byte] = json.printBytes
```

## Query Operations

Query operations search the whole tree for values that match a condition, or flatten it into path-value pairs.

### Query with Predicate

Find all values matching a condition:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val json = Json.parseUnsafe("""{
  "users": [
    {"name": "Alice", "active": true},
    {"name": "Bob", "active": false},
    {"name": "Charlie", "active": true}
  ]
}""")

// Find all active users using queryBoth on a selection
val activeUsers = json.select.queryBoth { (path, value) =>
  value.get("active").as[Boolean].getOrElse(false)
}
```

### Convert to Key-Value Pairs

Flatten to path-value pairs:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.DynamicOptic
import zio.blocks.chunk.Chunk

val json = Json.parseUnsafe("""{"a": {"b": 1, "c": 2}}""")

val pairs: Chunk[(DynamicOptic, Json)] = json.toKV
// Chunk((.a.b,1),(.a.c,2))
```

## Comparison and Equality

`Json` values compare by content: object equality ignores key order, and `Json#compare` gives a total ordering across all cases.

### Object Equality

Objects are compared **order-independently** (keys are compared as sorted sets):

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val obj1 = Json.parseUnsafe("""{"a": 1, "b": 2}""")
val obj2 = Json.parseUnsafe("""{"b": 2, "a": 1}""")

obj1 == obj2  // true (order-independent)
```

### Ordering

JSON values have a total ordering for sorting:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json

val values = List(
  Json.String("z"),
  Json.Number(1),
  Json.Null,
  Json.Boolean(true)
)

// Sort by type, then by value
val sorted = values.sortWith((a, b) => a.compare(b) < 0)
// [null, true, 1, "z"]
```

Type ordering: Null < Boolean < Number < String < Array < Object

## JSON Diffing

`JsonDiffer` computes the difference between two JSON values, producing a [`JsonPatch`](./json-patch.md) that transforms the source into the target:

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonPatch}

val source = Json.parseUnsafe("""{"name": "Alice", "age": 30}""")
val target = Json.parseUnsafe("""{"name": "Alice", "age": 31, "active": true}""")

// Create a patch describing the differences
val patch: JsonPatch = JsonPatch.diff(source, target)

// The patch describes the minimal changes:
// - NumberDelta for age: 30 -> 31
// - Add field "active": true
```

The differ uses optimal operations:
- **NumberDelta** for numeric changes (stores the delta, not the new value)
- **StringEdit** for string changes when edits are more compact than replacement
- **ArrayEdit** with LCS-based Insert/Delete operations for arrays
- **ObjectEdit** with Add/Remove/Modify operations for objects

## JSON Patching

`JsonPatch` represents a sequence of operations that transform a JSON value. Patches are composable and can be applied with different failure modes.

### Computing and Applying Patches

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonPatch}
import zio.blocks.schema.patch.PatchMode
import zio.blocks.schema.SchemaError

val original = Json.parseUnsafe("""{"count": 10, "items": ["a", "b"]}""")
val modified = Json.parseUnsafe("""{"count": 15, "items": ["a", "b", "c"]}""")

// Compute the patch
val patch = JsonPatch.diff(original, modified)

// Apply with default (Strict) mode - fails on any precondition violation
val result1: Either[SchemaError, Json] = patch(original)

// Apply with Lenient mode - skips failing operations
val result2 = patch(original, PatchMode.Lenient)

// Apply with Clobber mode - forces changes on conflicts
val result3 = patch(original, PatchMode.Clobber)
```

### Patch Modes

| Mode | Behavior |
|------|----------|
| `Strict` | Fail immediately on any precondition violation |
| `Lenient` | Skip operations that fail preconditions |
| `Clobber` | Force changes, overwriting on conflicts |

### Composing Patches

`JsonPatch#++` joins two patches into one that applies the first and then the second:

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonPatch}

val patch1 = JsonPatch.diff(
  Json.parseUnsafe("""{"x": 1}"""),
  Json.parseUnsafe("""{"x": 2}""")
)

val patch2 = JsonPatch.diff(
  Json.parseUnsafe("""{"x": 2}"""),
  Json.parseUnsafe("""{"x": 2, "y": 3}""")
)

// Compose patches - applies patch1, then patch2
val combined = patch1 ++ patch2

// Apply the combined patch
val result = combined(Json.parseUnsafe("""{"x": 1}"""))
// Right({"x": 2, "y": 3})
```

### Converting to DynamicPatch

`JsonPatch` can be converted to and from `DynamicPatch` for interoperability with the typed patching system:

```scala mdoc:compile-only
import zio.blocks.schema.json.{Json, JsonPatch}
import zio.blocks.schema.patch.DynamicPatch
import zio.blocks.schema.SchemaError

val source = Json.parseUnsafe("""{"value": 1}""")
val target = Json.parseUnsafe("""{"value": 2}""")
val jsonPatch: JsonPatch = JsonPatch.diff(source, target)

// Convert to DynamicPatch
val dynamicPatch: DynamicPatch = jsonPatch.toDynamicPatch

// Convert from DynamicPatch (may fail for unsupported operations)
val restored: Either[SchemaError, JsonPatch] = JsonPatch.fromDynamicPatch(dynamicPatch)
```

## Conversion to DynamicValue

Convert JSON to ZIO Blocks' semi-structured `DynamicValue`:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.DynamicValue

val json = Json.parseUnsafe("""{"name": "Alice"}""")

val dynamic: DynamicValue = json.toDynamicValue
```

This enables interoperability with other ZIO Blocks formats (Avro, TOON, etc.).

## Error Handling

Navigation and decoding report failures as a `SchemaError` in a `Left` rather than throwing, and the error records the path where the failure happened.

### SchemaError

Errors include path information for debugging:

```scala mdoc:compile-only
import zio.blocks.schema.json.Json
import zio.blocks.schema.SchemaError

val json = Json.parseUnsafe("""{"users": [{"name": "Alice"}]}""")

val result = json.get("users")(5).get("name").as[String]
// Left(zio.blocks.schema.SchemaError: Index 5 out of bounds (size: 1) at: [5])
```

### Error Properties

```scala mdoc:compile-only
import zio.blocks.schema._
import zio.blocks.schema.json._

case class User(id: Int, name: String)
object User {
  implicit val schema: Schema[User] = Schema.derived
}

val codec = User.schema.derive(JsonFormat)
val invalidJson = """{"id": "not-a-number", "name": "Alice"}"""
val result = codec.decode(invalidJson)

// Extract error properties when decoding fails
result match {
  case Left(error: SchemaError) =>
    error.message            // Error description
    error.errors.head.source // DynamicOptic path to error location
  case Right(_) => ()
}
```

## Cross-Platform Support

The `Json` type works on two platforms: the JVM, with full functionality, and Scala.js, in the browser and on Node.js.

String interpolators use compile-time validation that works on both platforms too.

## See Also

- [How to Read and Modify JSON Without Case Classes](../../../../guides/json-without-case-classes.md) - A task-oriented guide to parsing, reading, changing, and printing JSON as a tree
