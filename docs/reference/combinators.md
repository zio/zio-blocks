---
id: combinators
title: "Combinators"
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

The `combinators` module provides compile-time typeclasses for composing and decomposing values in type-safe ways. Each module focuses on a specific domain: tuples, concatenation widening, Either types, and union types.

## Overview

The combinators module consists of four core modules:

- **Tuples** - Tuple composition with automatic flattening and separation
- **Concat** - Union-aware widening for sequential composition: the supertype or `Either` on Scala 2, `L | R` on Scala 3
- **Eithers** - Either canonicalization to left-nested form
- **Unions** - Union type operations (Scala 3 only)

Each module provides:
- A unified typeclass (e.g., `Tuples.Tuples[L, R]`) that provides both `Tuples.Tuples#combine` and `Tuples.Tuples#separate` operations
- A convenience function like `Tuples.combine` (the `Tuples#separate` operation is available on the typeclass instance)

All typeclasses are derived automatically via compile-time resolution and provide zero-cost abstractions.

## Installation

Add the following to your `build.sbt`:

```sbt
// ZIO Blocks combinators module
libraryDependencies += "dev.zio" %% "zio-blocks-combinators" % "@VERSION@"
```

For cross-platform projects (Scala.js):

```sbt
// ZIO Blocks combinators module
libraryDependencies += "dev.zio" %%% "zio-blocks-combinators" % "@VERSION@"
```

Supported platforms:
- **Tuples, Concat, Eithers**: JVM, Scala.js (Scala 3.9 and 3.10)
- **Unions**: JVM, Scala.js (Scala 3 only)

## Motivation

Building type-safe, composable systems requires managing values and types at both runtime and compile time. The combinators module solves three distinct problems that arise in complex Scala applications:

### The Tuple Nesting Problem

When building up results step-by-step—aggregating function parameters, accumulating intermediate results, or constructing compound values—you often end up with deeply nested tuples:

```scala mdoc
// Manual nesting is tedious and error-prone
val step1 = (1, "a")
val step2 = (step1, true)
val step3 = (step2, 3.14)
val step4 = (step3, 'x') 
```

This creates two problems:
1. **Ergonomic burden**: Consumers of compound values must destructure deeply nested structures
2. **Inconsistency**: Different code paths produce different tuple shapes, making composition fragile

The `Tuples` combinator automatically flattens these structures, producing clean, predictable tuples at each step.

### The Either Canonicalization Problem

Error handling often involves composing multiple error types through Either chains. Without systematic canonicalization, Either types nest unpredictably:

```scala
// Inconsistent nesting across code paths
val result1: Either[E1, V] = Left(e1)
val result2: Either[E1, Either[E2, V]] = Right(Left(e2))
val result3: Either[Either[E1, E2], V] = Right(Right(v))
// Each path has a different structure!
```

This causes problems when:
1. **Serializing error types** for schemas (each variant has a different shape)
2. **Accumulating errors** (inconsistent nesting makes aggregation complex)
3. **Pattern matching** (must handle multiple nesting patterns)

The `Eithers` combinator canonicalizes all Either types to a uniform left-nested form, ensuring systematic error composition.

### The Scala 3 Union Type Gap

Scala 3 introduces native union types (`A | B`) that are more idiomatic than `Either[A, B]`. However, existing code, libraries, and serialization infrastructure are built around `Either`. When adopting Scala 3, you face a choice:

1. Stick with `Either` for compatibility (missing idiomatic Scala 3 syntax)
2. Switch to union types (breaking compatibility with Either-based code)
3. Maintain two parallel type systems (duplication and cognitive overhead)

The `Unions` combinator bridges this gap, enabling bidirectional conversion between `Either[L, R]` and `L | R` with zero runtime overhead. Use union types idiomatically in your APIs while maintaining Either compatibility at serialization boundaries.

## Quick Example

Here is how to combine multiple values and canonicalize error types:

```scala mdoc
import zio.blocks.combinators.{Tuples, Eithers}

// Aggregate three values into a flattened tuple
val username: String = "alice"
val userId: Int = 42
val email: String = "alice@example.com"
val userTuple: Tuple3[String, Int, String] = Tuples.combine(username, Tuples.combine(userId, email))

// Canonicalize nested Either types to left-nested form
val validationError: Either[String, Either[String, Boolean]] = Right(Left("invalid email"))
val canonical      : Either[Either[String, String], Boolean] = Eithers.combine(validationError)
```

The nested `Tuples.combine` call relies on Scala 3 flattening a tuple on the right-hand side. On Scala 2.13 it gives `(String, (Int, String))` and the `Tuple3` annotation does not compile; see [Tuples: Version Differences](#tuples-version-differences).

## Concat

`Concat` is the witness used by APIs such as `Stream.++` / `Stream.concat` to give the result of a concatenation the same shape on both Scala versions. On Scala 3 it derives `Out = L | R` and is identity-like. On Scala 2 it preserves that union behavior without introducing a separate operator.

On Scala 2, its rules are:

- same type => keep that type
- subtype + supertype => keep the supertype
- siblings with a unique meaningful common supertype => keep that supertype (e.g. `Dog` and `Cat` under sealed `Animal` collapse to `Animal`)
- otherwise (no shared meaningful supertype) => widen to `Either[L, R]` (the Scala 2 encoding of `L | R`)

For example, Scala 2 infers witnesses equivalent to these shapes (on Scala 3 the last one is `Concat.WithOut[String, Int, String | Int]`):

```scala
Concat.WithOut[Int, Int, Int]
Concat.WithOut[Dog, Animal, Animal]
Concat.WithOut[Dog, Cat, Animal]
Concat.WithOut[String, Int, Either[String, Int]]
```

A common supertype is "meaningful" when it is something other than the noise types Scala 2's LUB inference produces by default (`Any`, `AnyRef`, `AnyVal`, `Object`, `Product`, `Serializable`, `java.io.Serializable`, `Comparable`). If filtering those parents leaves exactly one candidate, it becomes the result type — and the witness is identity-like, so callers such as `Stream.concat` reuse values bare without wrapping. Zero or multiple meaningful parents fall through to `Either`.

`Concat` is not usually called directly at runtime. It exists mainly so shared APIs can infer the same public result types on both versions: on Scala 2 through the rules above, on Scala 3 through native unions.

## Tuples

The `Tuples` module combines values into flat tuples and separates them back.

### combine

To combine two values into a flattened tuple:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

val result1 = Tuples.combine(1, "hello")                 // (1, "hello")
val result2 = Tuples.combine((1, "hello"), true)         // (1, "hello", true)
val result3 = Tuples.combine((1, "hello"), (true, 3.14)) // (1, "hello", true, 3.14)
```

#### Identity Handling

Unit and EmptyTuple values are automatically eliminated:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

Tuples.combine((), 42)              // 42
Tuples.combine("hello", ())          // "hello"
Tuples.combine(EmptyTuple, "world")  // "world"
```

#### Tuple Flattening

Nested tuples are automatically flattened:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

Tuples.combine((1, "a"), true)          // (1, "a", true)
Tuples.combine((1, "a"), (true, 3.14))  // (1, "a", true, 3.14)
```

### separate

To split a tuple into its init (all but last) and last element, access `Tuples#separate` via the unified typeclass instance:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

val t2 = summon[Tuples.Tuples[Int, String]]
t2.separate((1, "hello")) // (1, "hello")

val t3 = summon[Tuples.Tuples[(Int, String), Boolean]]
t3.separate((1, "hello", true)) // ((1, "hello"), true)

val t4 = summon[Tuples.Tuples[(Int, String, Boolean), Double]]
t4.separate((1, "hello", true, 3.14)) // ((1, "hello", true), 3.14)
```

When building recursive data structures like path codecs, `separate` decomposes combined tuples to process each segment independently:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

// Simulating recursive path encoding: a codec combines left and right path segments
case class PathSegment(name: String, value: String)

def encodePathSegment(combined: (String, String)): PathSegment = {
  val tuples = summon[Tuples.Tuples[String, String]]
  val (left, right) = tuples.separate(combined)
  PathSegment(left, right)
}

// Decompose a 3-element path into segments for recursive encoding
val path: (String, String, String) = ("users", "123", "profile")
val tuples3 = summon[Tuples.Tuples[(String, String), String]]
val (prefix, suffix) = tuples3.separate(path)
// prefix = ("users", "123"), suffix = "profile"
```

## Eithers

The `Eithers` module canonicalizes Either types to left-nested form and separates them.

### combine

To transform an `Either[L, R]` into its left-nested canonical form:

```scala mdoc
import zio.blocks.combinators.Eithers

// Atomic Either - unchanged
Eithers.combine(Left(42): Either[Int, String])

// Right-nested Either - reassociates to left-nested
val input2 = Right(Right(true)): Either[Int, Either[String, Boolean]]
Eithers.combine(input2)

// Left(42) becomes Left(Left(42))
val input3 = Left(42): Either[Int, Either[String, Boolean]]
Eithers.combine(input3)
```

#### Canonical Form

The canonical form is always left-nested:

```
Right-nested input:          Left-nested output:
Either[A, Either[B, C]]  =>  Either[Either[A, B], C]
Either[A, Either[B, Either[C, D]]]  =>  Either[Either[Either[A, B], C], D]
```

This transformation preserves values while reassociating the structure:
- `Left(a)` → `Left(Left(a))`
- `Right(Left(b))` → `Left(Right(b))`
- `Right(Right(c))` → `Right(c)`

### separate

`Eithers#separate` is accessed via the unified typeclass instance and reverses the canonicalization performed by `combine`. Together, they form a round-trip: canonicalizing to left-nested form and then separating back to the original structure:

```scala mdoc
import zio.blocks.combinators.Eithers

val e = summon[Eithers.Eithers[Int, String]]
val input = Left(42): Either[Int, String]
e.separate(e.combine(input))
```

Use `separate` to decompose a canonical Either back to its original structure when you need to handle different error types differently:

```scala mdoc:silent:nest
import zio.blocks.combinators.Eithers

sealed trait ValidationError
case class FieldError(field: String) extends ValidationError
case class FormatError(message: String) extends ValidationError

// You have a right-nested Either from multiple validation steps
val input: Either[FieldError, Either[FormatError, String]] = Right(Left(FormatError("invalid date")))

val eithers = summon[Eithers.Eithers[FieldError, Either[FormatError, String]]]
```

Canonicalize to left-nested form for uniform processing, then reverse it to extract the original error types:

```scala mdoc
// Original form: Either[FieldError, Either[FormatError, String]]
input

// Canonicalize to left-nested form for uniform processing
val canonicalized = eithers.combine(input)

// Reverse canonicalization to extract the original error types
val original = eithers.separate(canonicalized)

// Back to original form
original
```

Handle each error type independently:

```scala mdoc:compile-only
// Handle each error type independently
original match {
  case Left(fieldErr: FieldError) => println(s"Field validation failed: ${fieldErr.field}")
  case Right(Left(formatErr: FormatError)) => println(s"Format error: ${formatErr.message}")
  case Right(Right(value)) => println(s"Valid: $value")
}
```

## Unions (Scala 3 Only)

The `Unions` module converts between Either types and Scala 3 union types.

### combine

`Unions.Unions[L, R]` converts an `Either[L, R]` to a union type `L | R`:

```scala mdoc
import zio.blocks.combinators.Unions

val either1 = Left(42): Either[Int, String]
Unions.combine(either1)

val either2 = Right("hello"): Either[Int, String]
Unions.combine(either2)
```

### separate

`Unions#separate` is accessed via the unified typeclass instance and discriminates a union type back to Either:

```scala mdoc
import zio.blocks.combinators.Unions

val u = summon[Unions.Unions.WithOut[Int, String, Int | String]]
u.separate(42: Int | String)
u.separate("hello": Int | String)
```
### Same-Type Rejection

Union types collapse same types (`A | A` = `A`), making them ambiguous. The separator rejects overlapping types at compile time, including when one side is a subtype of the other (`Shape` and `Circle`, either way round):

```scala mdoc:compile-only
import zio.blocks.combinators.Unions

// Compile error: Union types must contain unique types
// val u = summon[Unions.Unions.WithOut[Int, Int, Int | Int]]

// Compile error: a subtype and its supertype overlap
// sealed trait Shape
// final case class Circle(radius: Double) extends Shape
// val s = summon[Unions.Unions.WithOut[Shape, Circle, Shape | Circle]]

// Use Either for same-type alternation instead:
import zio.blocks.combinators.Eithers
val either: Either[Int, Int] = Left(1)  // Distinguishable via Left/Right
```

### Type Erasure Caveat

Union discrimination relies on runtime type tests, which cannot distinguish erased type arguments. `Unions` therefore rejects applications of the same type constructor with different type arguments at compile time instead of silently choosing the wrong side:

```scala mdoc:compile-only
import scala.collection.immutable.List

// Compile error: List[Int] and List[String] erase to List
// val u = summon[Unions.Unions.WithOut[List[Int], List[String], List[Int] | List[String]]]

// Safe: Use distinct concrete types
val value: Int | String = 42  // Works reliably
```

## Generic Usage Patterns

The combinators module supports both Scala 2's implicit parameters and Scala 3's context parameters. Here are idiomatic usage patterns for each:

<Tabs groupId="scala-version" defaultValue="scala2">
  <TabItem value="scala2" label="Scala 2">

To combine multiple values using implicit typeclass resolution:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

def combineAll[A, B, C](a: A, b: B, c: C)(
  implicit ab: Tuples.Tuples[A, B],
           abc: Tuples.Tuples[ab.Out, C]
): abc.Out = {
  val step1 = ab.combine(a, b)
  abc.combine(step1, c)
}

val result = combineAll(1, "hello", true)
// result: (Int, String, Boolean)
```

  </TabItem>
  <TabItem value="scala3" label="Scala 3">

To combine multiple values using context parameters:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

def combineAll[A, B, C](a: A, b: B, c: C)(using
  ab: Tuples.Tuples[A, B],
  abc: Tuples.Tuples[ab.Out, C]
): abc.Out =
  val step1 = ab.combine(a, b)
  abc.combine(step1, c)

val result = combineAll(1, "hello", true)
// result: (Int, String, Boolean)
```

  </TabItem>
</Tabs>

### Path-Dependent Types

The `Out` type member is path-dependent:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

def process[L, R](l: L, r: R)(using t: Tuples.Tuples[L, R]): (L, R) =
  t.separate(t.combine(l, r))

val result: (Int, String) = process(1, "hello")
```

## Integration Points

The combinator types integrate with other ZIO Blocks modules through systematic composition:

**Sum Type Encoding**: The `Eithers` canonicalization strategy gives every Either encoding of a sum type the same left-nested form, so code that serializes such types can rely on one shape. The `schema` module does not use it itself.

**Error Handling**: `Eithers` provides a foundation for systematic error composition. Libraries building polymorphic error types can leverage canonicalization to ensure uniform error nesting, preventing subtle bugs from inconsistent Either structure.

**Scala 3 APIs**: The `Unions` type enables idiomatic Scala 3 DSLs and API designs that use native union syntax. Gateway types that convert between union-based and Either-based representations (e.g., for serialization compatibility) can use `Unions` for zero-cost interop.

**Tuple-Based Builders**: The `Tuples` module supports builder patterns and accumulator-based APIs that need to combine heterogeneous values step-by-step. By flattening automatically, it eliminates the ergonomic burden of manual nesting, making fluent builder chains natural.

## Scala 2 vs Scala 3: Compatibility and Differences

The combinators module builds for Scala 3.9 and 3.10 only; its Scala 2.13 build ended with the 0.0.x line. The comparison below is kept as historical reference for codebases still on the last 2.13 artifact.

### Tuples: Version Differences

**Scala 2.13 limitations (historical):**
- Maximum arity of 22 (the standard library tuple limit)
- Tuple flattening only works when the left argument is a tuple (right argument cannot be recursively flattened)
- No `EmptyTuple` type (use `Unit` as identity instead)

**Scala 3.x Enhancements:**
- Unlimited arity (tuples are truly variable-length)
- Recursive flattening on both sides: `Tuples.combine((1, "a"), (true, 3.14))` flattens both tuples into a 4-tuple
- `EmptyTuple` as a first-class type with proper identity semantics

**Example: The difference in practice**

<Tabs groupId="scala-version" defaultValue="scala2">
  <TabItem value="scala2" label="Scala 2.13">

In Scala 2.13, combining two tuples compiles, but only the left tuple is flattened; the right one stays nested (a known limitation of the Scala 2 implementation, not a compile error):

```scala
import zio.blocks.combinators.Tuples

// compiles; right side not flattened
val result = Tuples.combine((1, 2), (3, 4))  // (1, 2, (3, 4))
```

  </TabItem>
  <TabItem value="scala3" label="Scala 3.x">

In Scala 3.x, recursive flattening on both sides works seamlessly:

```scala mdoc:compile-only
import zio.blocks.combinators.Tuples

// OK: both sides flattened
val result = Tuples.combine((1, 2), (3, 4))  // (1, 2, 3, 4)
```

  </TabItem>
</Tabs>

### Eithers: Full Cross-Version Support

`Eithers` canonicalization produces the same shapes on Scala 2.13 and 3.x, and is deterministic. One difference remains in how you obtain the instance: on Scala 2.13, `implicitly[Eithers.Eithers[L, R]]` loses the `Out` type member (the macro's declared type is `Eithers[L, R]`), so `separate` is usable only through an implicit parameter, as in the Scaladoc examples. The same applies to `Tuples`, and the `summon[...]` examples on this page are Scala 3 only.

### Unions: Scala 3 Only

`Unions` requires Scala 3 because:
- Union types (`A | B`) are a Scala 3 language feature
- Runtime type tests (via `TypeTest`) are only available in Scala 3
- Scala 2 has no native union syntax

For Scala 2.13 codebases, use `Either` directly or `Eithers` canonicalization instead.

### Feature Matrix

| Feature                        | Scala 2.13 | Scala 3.x | Notes                         |
|--------------------------------|------------|-----------|-------------------------------|
| **Tuples.combine**             | ✅          | ✅         | Left-only flattening in 2.13  |
| **Tuples.separate**            | ✅          | ✅         | Works identically on both     |
| **Eithers.combine**            | ✅          | ✅         | No differences                |
| **Eithers.separate**           | ✅          | ✅         | No differences                |
| **Unions.combine**             | ❌          | ✅         | Requires Scala 3              |
| **Unions.separate**            | ❌          | ✅         | Requires Scala 3              |
| **EmptyTuple as identity**     | ❌          | ✅         | Use `Unit` in Scala 2         |
| **Unlimited tuple arity**      | ❌          | ✅         | Limited to 22 in Scala 2      |
| **Recursive tuple flattening** | ❌          | ✅         | Right side not flattened in 2 |

### Migration Path from Scala 2 to 3

When adopting Scala 3, no changes are required for existing `Tuples` and `Eithers` code. Your code continues to work without modification. However, you can take advantage of new capabilities:

1. **Adopt `EmptyTuple` idiom**: Use `EmptyTuple` instead of `Unit` when combining with `Tuples` in Scala 3 for consistency with modern tuple syntax. Note that `Unit` remains fully supported and valid—`EmptyTuple` is a stylistic enhancement, not a replacement.
2. **Simplify tuple builders**: Leverage recursive flattening on both sides to remove manual nesting. In Scala 3, `Tuples.combine((1, "a"), (true, 3.14))` automatically flattens to `(1, "a", true, 3.14)`.
3. **Adopt `Unions` in Scala 3-only code**: Replace `Either` with union types in new Scala 3-only code for idiomatic syntax using the `Unions` combinator.
4. **Gradual adoption**: Keep `Either` in cross-version modules and use `Unions` in Scala-3-only modules. Convert between them at module boundaries using `Unions.combine` and `Unions.separate` as needed.

## See Also

- **HTTP Model Schema** — When extracting multiple typed query parameters or headers in the HTTP Model schema module, `Eithers` provides systematic composition of error types for uniform error handling.
