---
id: bytes
title: "Bytes"
---

`zio-blocks-bytes` provides ownership-aware, effect-free byte regions for encoders, decoders, and protocol writers. The module depends only on `chunk`: it does not use ZIO Blocks streams, `Async`, or an effect system. It builds for Scala 2.13 and Scala 3 on the JVM, and for Scala 3 on Scala.js. It provides `java.io` stream adapters (`asOutputStream`, `asInputStream`) and reports fixed-sink overflow with `java.nio.BufferOverflowException`.

## ByteSink

`ByteSink` exposes a writable region of a backing array through `array`, `position`, and `limit`. A writer can write directly into that region and commit the new absolute position, or use `ensureWritable` when it needs more contiguous space.

```scala mdoc:compile-only
import zio.blocks.bytes.ByteSink

val sink = ByteSink.growing(16)
sink.writeUtf8("hello")
val bytes = sink.toArray // Array[Byte]("hello")
```

Factories:

- `ByteSink.growing(initialCapacity)` returns a reusable, resettable sink. `toArray` returns an independent copy.
- `ByteSink.fixed(array)` and `ByteSink.fixed(array, from, to)` write into a caller-owned region without growing.
- `ByteSink.chunked(segmentSize)` keeps completed segments and returns them as an immutable `Chunk[Byte]` from `result()`.
- `ByteSink.flushingTo(output, bufferSize)` buffers writes and flushes them to a stream. `flush()` drains the buffer and flushes the stream; closing the sink's stream adapter never closes the destination.

`writeUtf8` encodes text directly as UTF-8 without an intermediate byte array; `writeUtf8(value, from, to)` encodes the substring `[from, to)` under the same rules. Unpaired UTF-16 surrogates are encoded as a single `?` (`0x3f`) byte, matching `String#getBytes(StandardCharsets.UTF_8)` on the JVM rather than the WHATWG `U+FFFD` replacement.

`ensureWritable` may switch to a new backing array. Writers must re-read `array`, `position`, and `limit` after calling it. Commits advance monotonically within the current region.

### Buffer sizing and limits

Size parameters are caller configuration, validated for range and allocated eagerly:

- `ByteSink.growing(initialCapacity)` and `ByteSink.chunked(segmentSize)` allocate their starting array when constructed; `ByteSink.flushingTo(output, bufferSize)` allocates its buffer then, and grows it if `ensureWritable` needs a larger contiguous region; `ByteSource.fromInputStream(input, bufferSize)` allocates its buffer when constructed, even though no stream read happens until the first region is pulled.
- Caller-supplied sizes (`segmentSize > 0`, `bufferSize > 0`, `initialCapacity >= 0`) have no arbitrary library upper cap beyond the platform array limit. A huge value may throw `OutOfMemoryError` at construction, so callers passing sizes derived from untrusted input must clamp them first.
- Growth that would require more than `Int.MaxValue` bytes in a `growing` sink or `readAll` throws `OutOfMemoryError` instead of overflowing an index, and a single-region `writeUtf8` whose encoded length would exceed `Int.MaxValue` throws `OutOfMemoryError` before writing.

## ByteSource

`ByteSource` exposes the current readable region through `unsafeArray`, `position`, and `limit`. The array is borrowed: callers must not modify it or retain a reference after consuming or advancing past the region.

```scala mdoc:compile-only
import zio.blocks.bytes.ByteSource

val source = ByteSource("hello".getBytes("UTF-8"), 1, 4)
val slice  = source.readAll() // Array[Byte]("ell")
```

Factories:

- `ByteSource(array)` and `ByteSource(array, from, to)` create a borrowed view of an array range.
- `ByteSource.fromChunk(chunk)` uses a contiguous chunk array directly without copying; other chunks are exposed through bounded windows.
- `ByteSource.fromChunks(iterator)` and `ByteSource.fromInputStream(input, bufferSize)` pull regions lazily as `advance()` is called.
- `read` and `readAll` copy into caller-owned arrays. `asInputStream` adapts a source for APIs that require a stream. It never closes the underlying source.

A source is forward-only: `consume` advances within the current region, and `advance()` installs the next non-empty region after the current one is exhausted.

## Ownership

`ByteSink` owns committed bytes. A borrowed `array` view is valid only until the next `ensureWritable` or reset. `ByteSource` retains ownership of input storage; decoding must not retain `unsafeArray` beyond the current region. For output that must outlive a buffer, copy it or use `chunked`/`growing` results.
