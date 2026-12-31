# Migration Specialization — Implementation and Benchmark Proof

Date: 2026-12-31
Implementation started from `main@origin` `151b4b13` (#1738 migration hardening; migration API is Scala 3 only); latest reviewed `main@origin` `db89bb5`, PR #2105

## Verdict

Migration specialization is implemented in `zio-blocks-schema` itself and runs automatically through `Migration#apply`:

- **Direct plan** (Scala 3 `MigrationBuilder#build` macro): **40 B/op**, matching the hand-written lambda's **40 B/op** floor — **19.20× less allocation** than the dynamic path's **768 B/op** — at **44.72M ops/s** vs **0.535M ops/s** dynamic (**83.53×**). The hand-written lambda measured **39.43M ops/s** with the same 40 B/op floor; the Direct tier matches/exceeds it. (Absolute ops/s varies widely on the shared host; exact B/op and relative ordering were stable across runs.)
- **Register plan** (runtime compiler over schema register layouts, Scala 3 JVM/JS): **3.00M ops/s**, **112 B/op** — **5.60× throughput** and **6.86× less allocation** than dynamic.
- **Fallback**: `DynamicFallback(reason)` wraps the unchanged canonical `DynamicValue` path; every fallback case returns the exact same result or structured `SchemaError` (path + kind) as before.
- **Observability**: `Migration#plan` exposes `MigrationPlan.Specialized` or `MigrationPlan.DynamicFallback(reason)`, with `isSpecialized` and `fallbackReason`. The concrete Direct/Register execution tiers are `private[migration]` implementation details used only by the benchmark and tests in `zio.blocks.schema.migration`.
- **Verification**: 7,354 schema tests pass on Scala 3.9 JVM and 3.10 JVM (CI on current PR head); 6,332 on Scala 2.13 JVM (migration is Scala 3-only on current main); 7,080 on Scala 3.9 JS (8 pre-existing ignored); coverage 89.03% statement / 83.25% branch; scaladoc-check 53 tests pass on 3.9 and 3.10; migration docs mdoc compile with 0 errors.

## Implementation

### Public API

| Path | Change |
|---|---|
| `schema/shared/src/main/scala-3/zio/blocks/schema/migration/MigrationPlan.scala` | New public `MigrationPlan` sealed trait: `Specialized` and `DynamicFallback(reason)`, with `isSpecialized` and `fallbackReason`; internal `Direct`/`Register` tiers are `private[migration]`. |
| `schema/shared/src/main/scala-3/zio/blocks/schema/migration/Migration.scala` | `Migration` is now a final class with `plan: MigrationPlan` and a pre-resolved `run` function; `apply`, `++`, `andThen`, `reverse`, `isEmpty`, `size`, `actions`, companion `identity`, `fromDynamic`, `fromAction`, `fromActions`, `apply`/`unapply`, plus internal `uncompiled`, `withDirectCandidate`, `dynamicFallback`. |
| `schema/shared/src/main/scala-3/zio/blocks/schema/migration/MigrationPlanCompiler.scala` | New runtime register-plan compiler (`Scala 3`, JVM/JS). |
| `schema/shared/src/main/scala-3/zio/blocks/schema/migration/MigrationBuilderBuildMacros.scala` | New Scala 3 `build` macro deriving the direct plan candidate from `Changeset` marker types and generating direct field access + constructor code via quotes. |
| `schema/shared/src/main/scala-3/zio/blocks/schema/migration/MigrationBuilder.scala` | `build` invokes the new macro; `MigrationComplete` validation and transition checks are unchanged. |
| `schema/shared/src/test/scala-3/zio/blocks/schema/migration/MigrationPlanSpec.scala` | New 20-test runtime plan parity and fallback matrix. |
| `schema/shared/src/test/scala-3/zio/blocks/schema/migration/MigrationDirectPlanSpec.scala` | New 12-test direct plan + demotion matrix. |
| `schema/jvm/src/test/scala-3/zio/blocks/schema/migration/MigrationStructuralPlanSpec.scala` | New 2-test structural source/target Register-plan coverage. |
| `benchmarks/src/main/scala/zio/blocks/schema/migration/MigrationSpecializationBenchmark.scala` | Production JMH benchmark. |
| `benchmarks/src/test/scala/zio/blocks/schema/migration/MigrationSpecializationBenchmarkSpec.scala` | Production benchmark sanity spec. |
| `docs/reference/schema/migration.md`, `docs/reference/schema/index.md` | Execution plans section, semantics, and index entry. |

### Plan selection

1. **`MigrationPlanCompiler.compile` is the correctness oracle.** It succeeds only when source and target are records, all actions are supported top-level record actions (`AddField`/`TransformField`/`ChangeFieldType` with literal expressions, `DropField`, `RenameField`), field provenance is valid and all source/added fields are consumed, copied fields have equal reflects and compatible register kinds, literal defaults are `DynamicValue.Primitive` values targeting primitive fields, and copied field types are safe to share. Any exception during compilation is caught and becomes a fallback reason. `MandateField`/`OptionalizeField` (including the new `Option`/`Maybe` support from #1738) stay on the dynamic path.
2. **Scala 3 `build` macro tries Direct.** It reads the `Changeset` type markers (the same information `MigrationComplete` uses) and computes the expected target-field bindings. It generates an `Array[Any] => A => Either[SchemaError, B]` factory containing direct field selections and `new B(...)` construction, then calls `Migration.withDirectCandidate`. If markers are unsupported/ambiguous/nested, or A/B are not simple case classes, it emits ordinary `Migration.uncompiled(...)` instead.
3. **Runtime arbitration prevents semantic drift.** `withDirectCandidate` runs `MigrationPlanCompiler.compile`; it selects `Direct` only when register compilation succeeds and its provenance equals the macro's expected bindings. Any disagreement (hidden actions such as `transformElements`, altered/erased changesets, mismatch) silently selects `Register` or `DynamicFallback`. The direct factory is also guarded by `NonFatal` catch → `Register`.
4. **Composition and transformations.** `++` specializes combined actions only when `this.targetSchema == that.sourceSchema`; otherwise it records `DynamicFallback("intermediate schema mismatch in ++")`. `reverse`, `identity`, and `fromDynamic` compile plans through `uncompiled`. A `val run` function is called directly from `apply` (no per-call plan matching).

### Semantics notes

- Unchanged object fields are copied by reference, matching a hand-written `B(a.name, a.address)`; dynamic execution rebuilds them. Values remain equal under `==`; reference identity may differ.
- Literal defaults are decoded once when the migration is built and reused for every call. To keep sharing safe, only `DynamicValue.Primitive` literals targeting primitive fields are specialized; non-primitive literal defaults fall back to the dynamic path.
- All fallback cases (missing/duplicate fields, nested paths, variants, `MandateField`/`OptionalizeField`, `MigrateField`, collection/map actions, non-literal expressions, incompatible types/register kinds, dynamic/wrapper fields, invalid action paths) run the unchanged dynamic path.
- The Direct plan assumes the schemas' record bindings match the case class's standard constructor and field accessors (documented in `MigrationPlan.Direct` Scaladoc and migration.md); hand-built `Binding.Record` schemas should use `Migration.fromDynamic` so the register plan observes those bindings.

## Benchmark setup

Raw log: `target/logs/jmh-migration-production-final-1798522807-2566987.log`
Raw JSON: `target/logs/jmh-migration-production-final.json`

Command:

```bash
sbt --client "++3.9.0; benchmarks/clean; benchmarks/Jmh/run \
  -wi 3 -i 5 -f 1 -w 1s -r 1s -prof gc \
  -rf json -rff target/logs/jmh-migration-production-final.json \
  zio.blocks.schema.migration.MigrationSpecializationBenchmark \
  zio.blocks.schema.migration.MigrationPlanConstructionBenchmark"
```

Environment: OpenJDK 25.0.4.1 (Temurin), Linux x86_64 AMD Ryzen 7 PRO 8700GE, 12 CPUs / 47 GiB, JMH 1.37, `BaseBenchmark` fork JVM args, 1 fork/1 thread, 3 × 1s warmup, 5 × 1s measurement, `-prof gc`. Host is shared; absolute throughput varies substantially between runs, while allocation figures are exact (`±0.001 B/op`).

## Benchmark results (`PersonV1 -> PersonV2`, add `age = 0`)

| Path | Throughput (ops/s) | vs dynamic | Allocation (B/op) | vs dynamic |
|---|---:|---:|---:|---:|
| Dynamic `sourceSchema.toDynamicValue -> dynamicMigration -> targetSchema.fromDynamicValue` | 535,375.2 ± 5,061.2 | 1.00× | 768.0 | 1.00× |
| Register plan (`Migration.fromDynamic` with same actions) | 2,999,482.0 ± 65,511.2 | **5.60×** | **112.0** | **6.86× lower** (−85.4%) |
| **Direct plan** (Scala 3 `MigrationBuilder#build`) | **44,719,674.4 ± 2,438,024.6** | **83.53×** | **40.0** | **19.20× lower** (−94.8%) |
| Hand-written lambda (`p => Right(PersonV2(p.name, 0))`) | 39,428,214.7 ± 615,628.1 | 73.65× | 40.0 | 19.20× lower (−94.8%) |
Direct and hand-written both allocate exactly **40 B/op** (the target value + `Right`).

### Dynamic-path decomposition

| Operation | Throughput (ops/s) | Allocation (B/op) |
|---|---:|---:|
| `sourceSchema.toDynamicValue(input)` | 2,261,683.3 ± 89,909.2 | 144.0 |
| `dynamicMigration.apply(sourceDv)` (one literal `AddField`) | 1,593,995.3 ± 23,966.4 | 400.0 |
| `targetSchema.fromDynamicValue(migratedDv)` | 1,309,378.8 ± 33,184.1 | 224.0 |

Allocation sums exactly to the full dynamic path's 768 B/op.

### Plan construction (one-time)

| Operation | Time | Allocation |
|---|---:|---:|
| Register plan `Migration.fromDynamic(actions)` | 1.076 ± 0.013 µs/op | 888.0 B/op |
| Direct plan `Migration.newBuilder[PersonV1,PersonV2].addField(...).build` | 2.043 ± 0.043 µs/op | 3,008.0 B/op |

The direct construction cost includes building the builder chain/actions and runtime const extraction; it is paid once per migration, never per value.

## Verification evidence

| Scenario | Command | Result |
|---|---|---|
| Scala 3.9 JVM full schema suite | `sbt --client "++3.9.0; schemaJVM/test"` | **7,315 passed**, 0 failed |
| Scala 3.10 JVM full schema suite | `sbt --client "++3.10.0; schemaJVM/test"` | **7,315 passed**, 0 failed |
| Scala 2.13 JVM full schema suite | `sbt --client "++2.13.18; schemaJVM/test"` | **6,332 passed**, 0 failed |
| Scala 3.9 JS full schema suite | `sbt --client "++3.9.0; schemaJS/test"` | **7,080 passed**, 0 failed, 8 pre-existing ignored |
| Coverage (Scala 3.9 JVM) | `sbt --client "++3.9.0; project schemaJVM; coverage; test; coverageReport"` | **89.03% stmt / 83.25% branch** (gate 85/81) |
| Scaladoc examples | `sbt --client "++3.9.0; scaladoc-check/test; ++3.10.0; scaladoc-check/test"` | **53 passed** on both versions |
| Migration docs mdoc | `sbt --client "++3.9.0; docs/mdoc --include reference/schema/migration.md"` | **0 errors**, 5 pre-existing link warnings |
| Downstream | benchmarks/test; dataMigrationJVM/test; projectionJVM/test; scalaNextTestsJVM/test; schema-avro/test | **24 / 43 / 663 / 9 (1 ignored) / 65** passed |

New parity coverage includes: builder Direct plans (add/rename/drop/literal transform/change/identity/nested/null/captured values), direct demotions (hidden `transformElements`, `mandateField`, nested selector, non-literal transform, variant `renameCase`, `migrateField`), runtime register plans across all supported actions, structural source/target Register plans (Scala 3 JVM), `++` schema-boundary fallback, missing/duplicate fields, malformed literal/path, non-primitive literal fallback, leftover source field rejection, unsafe dynamic field fallback, legal identity/reverse/composition, and `Migration.apply`/`unapply` compatibility.

## Known limitations / caveats

- The Direct plan currently supports simple case-class records and the same top-level literal action subset as the register compiler; nested selectors, variants, `MandateField`/`OptionalizeField`, `MigrateField`, and collection/map actions fall back to `DynamicFallback`. The Direct plan also assumes the schemas' record bindings match the standard case-class constructor/field accessors; hand-built `Binding.Record` schemas should use `Migration.fromDynamic` (Register plan) to observe custom bindings.
- `++` does not fuse into a Direct plan; it specializes into a Register plan only when the shared schema boundary matches, and otherwise falls back dynamically.
- The migration API is Scala 3-only on current `main` (#1738); the Register plan works on JVM and Scala.js. Scala 2.13 schema build is unaffected and has no migration tests.
- Scaladoc examples are compiled on Scala 3.9/3.10; migration docs mdoc emits 5 pre-existing broken relative-link warnings in `migration.md` unrelated to this change.
- Throughput measurements were taken on a shared host and vary between runs; allocation figures from `-prof gc` are exact, and the Direct tier consistently allocates 40 B/op matching the hand-written lambda.

## Reproduction

```bash
# focused production tests
sbt --client "++3.9.0; schemaJVM/testOnly zio.blocks.schema.migration.*"

# cross matrix
sbt --client "++3.9.0; schemaJVM/test"
sbt --client "++3.10.0; schemaJVM/test"
sbt --client "++2.13.18; schemaJVM/test"
sbt --client "++3.9.0; schemaJS/test"

# coverage / scaladoc / docs / benchmark
sbt --client "++3.9.0; project schemaJVM; coverage; test; coverageReport"
sbt --client "++3.9.0; scaladoc-check/test; ++3.10.0; scaladoc-check/test"
sbt --client "++3.9.0; docs/mdoc --include reference/schema/migration.md"
sbt --client "++3.9.0; benchmarks/Jmh/run -wi 3 -i 5 -f 1 -w 1s -r 1s -prof gc \
  zio.blocks.schema.migration.MigrationSpecializationBenchmark \
  zio.blocks.schema.migration.MigrationPlanConstructionBenchmark"
```
