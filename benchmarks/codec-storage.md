# JSON codec storage benchmark notes

Microbenchmark of `zio.blocks.schema.json.JsonCodecStorageBenchmark` at
`benchmarks/src/main/scala/zio/blocks/schema/json/JsonCodecStorageBenchmark.scala`.
These notes cover the five encoding paths and come from the measured JMH JSON at
`target/logs/storage-final.json`.

## Reproduce

From the repository root:

```bash
mkdir -p target/logs
BENCH_ROOT="$PWD"
sbt "++3.9.0; benchmarks/Jmh/run -wi 3 -i 5 -w 500ms -r 500ms -f 2 -t 1 -p size=1,100,1000 -prof gc -rf json -rff $BENCH_ROOT/target/logs/storage-final.json -foe true JsonCodecStorageBenchmark"
```

`mkdir -p target/logs` and the absolute `-rff` result path are intentional: the
JMH fork may run with `benchmarks` as its working directory, so a relative
result path can land in the wrong place. The table below was read from that
JSON with `jq`:

```bash
jq -r '.[] | select(.benchmark | test("writing")) |
  [.benchmark, .params.size, (.primaryMetric.score|tostring),
   (.primaryMetric.scoreError|tostring),
   (.secondaryMetrics."gc.alloc.rate.norm".score|tostring)] | @tsv' \
  target/logs/storage-final.json
```

## Environment

- JVM: `/opt/jdk-25/bin/java`, OpenJDK 64-Bit Server VM `25.0.4.1+1-LTS`
  (JDK 25.0.4.1)
- JMH: 1.37, throughput mode, 1 thread, 2 forks, 3 warmup iterations and 5
  measurement iterations of 500 ms each, `-prof gc`

## Encoding results

`ops/s` is the mean throughput with the half-width of JMH's 99.9% confidence
interval (`scoreError`); `B/op` is `gc.alloc.rate.norm` from `-prof gc`.

| Path | 100 records: ops/s (± 99.9% CI half-width) | 100 records: B/op | 1000 records: ops/s (± 99.9% CI half-width) | 1000 records: B/op |
| --- | ---: | ---: | ---: | ---: |
| `writingJsonSpecialized` (`JsonCodec.encode`) | 76,140.07 ± 761.60 | 8,920.16 | 7,142.77 ± 129.86 | 318,449.66 |
| `writingGenericOwned` (`Codec.encode`) | 72,445.01 ± 5,262.42 | 8,920.16 | 7,099.83 ± 70.64 | 318,449.67 |
| `writingReusedSinkToArray` (`encodeTo` + `toArray`) | 76,418.68 ± 1,517.07 | 8,920.16 | 7,662.29 ± 132.01 | 89,025.55 |
| `writingHttpRetryOwned` (ByteBuffer retry + exact copy) | 21,170.06 ± 435.02 | 50,672.56 | 2,921.37 ± 95.70 | 364,740.07 |
| `writingReusedSink` (borrowed `sink.array`) | 80,591.70 ± 317.21 | 0.15 | 7,900.92 ± 151.55 | 1.49 |

### Single-record observation

At `size=1`, the entire payload fits in the first 256-byte buffer and the fast
owned paths cluster within a few percent:

| Path | ops/s (± 99.9% CI half-width) | B/op |
| --- | ---: | ---: |
| `writingJsonSpecialized` | 8,200,028.14 ± 195,745.20 | 112.00 |
| `writingGenericOwned` | 7,732,216.00 ± 171,663.90 | 112.00 |
| `writingReusedSinkToArray` | 8,223,712.16 ± 87,575.86 | 112.00 |
| `writingHttpRetryOwned` | 7,780,895.80 ± 433,310.00 | 440.00 |
| `writingReusedSink` | 8,354,188.58 ± 80,808.88 | ~0.001 |

The owned paths allocate one exact-size result array per call (~112 B for one
record) plus the retry path's repeated ByteBuffer attempts; the pre-grown
borrowed sink allocates essentially nothing because the caller keeps the
backing array.

## Caveats and how to read this

- **Specialized vs generic**: `writingJsonSpecialized` calls `JsonCodec.encode`
  concretely, while `writingGenericOwned` goes through the `Codec` interface.
  At 100 and 1000 records they are close (about 0.6-1% apart at 1000, with
  overlapping 99.9% confidence intervals at both sizes); the abstraction is
  not a large cost.
- **Retry is a prototype baseline**: `writingHttpRetryOwned` is the
  allocate-256-byte-`ByteBuffer`, double-and-retry HTTP baseline copied to an
  exact array. It is a benchmark prototype/experiment, not a production HTTP
  encoding path; repeated throws and re-encoding explain its high `B/op`
  (50,672.56 at 100 records, 364,740.07 at 1000) and lower throughput.
- **Borrowed vs owned**: `writingReusedSink` returns the sink's backing
  `array` without copying, so it is borrowed and only valid until the next
  `reset`/encode. `writingReusedSinkToArray` and the owned paths return a fresh
  exact-size array owned by the caller, which costs the copy/allocation. At 1000
  records the pre-grown sink's `toArray` path allocates 89,025.55 B/op, far less
  than the 318,449.66 B/op of the owned `encode` paths, because the reusable
  sink grows once instead of per call.
- **Pre-grown reusable sink vs reset copy**: the reusable sink is created once
  with `ByteSink.growing(256)` and reset between invocations, so its capacity is
  retained; this is not the same as a fresh sink per call. The borrowed result
  from `writingReusedSink` is overwritten by the next benchmark iteration.
- **Not a 10x win and not HTTP end-to-end**: measured differences between the
  fast encode paths are on the order of a few percent to roughly 10%, not 10x.
  These are codec-only microbenchmarks; they exclude HTTP request parsing,
  header handling, routing, streaming and network costs, so they do not
  represent end-to-end HTTP throughput.
