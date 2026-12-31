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

package zio.http

import org.openjdk.jmh.annotations.{Scope => JScope, _}
import java.util.concurrent.TimeUnit

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe

/**
 * JMH benchmark for `Headers` lookups.
 *
 * Each benchmark scans a header set of `size` entries. The `hit` variants place
 * the target header last, so every representation walks the whole set before it
 * finds the match; the `miss` variants omit the target entirely, which is the
 * worst case for a linear scan. `getStrictHit` exercises the strict
 * `Either[String, Maybe[A]]` lookup that keeps the parse error.
 */
@State(JScope.Thread)
@BenchmarkMode(Array(Mode.Throughput))
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(
  value = 1,
  jvmArgs = Array(
    "-server",
    "-Xnoclassgc",
    "-Xms3g",
    "-Xmx3g",
    "-Xss4m",
    "-XX:NewSize=2g",
    "-XX:MaxNewSize=2g",
    "-XX:InitialCodeCacheSize=512m",
    "-XX:ReservedCodeCacheSize=512m",
    "-XX:TLABSize=16m",
    "-XX:-ResizeTLAB",
    "-XX:+UseParallelGC",
    "-XX:-UseAdaptiveSizePolicy",
    "-XX:MaxInlineLevel=20",
    "-XX:InlineSmallCode=2500",
    "-XX:+AlwaysPreTouch",
    "-XX:+PerfDisableSharedMem",
    "-XX:-UsePerfData",
    "-XX:+UnlockExperimentalVMOptions",
    "-XX:+TrustFinalNonStaticFields"
  )
)
class HeadersBenchmark {

  /** The number of header entries in the set under test. */
  @Param(Array("5", "20"))
  var size: Int = 0

  private val targetName  = "content-length"
  private val targetValue = "512"

  /** Headers with the target header last (worst-case hit). */
  private var hit: Headers = Headers.empty

  /** Headers without the target header (worst-case miss). */
  private var miss: Headers = Headers.empty

  @Setup(Level.Trial)
  def setup(): Unit = {
    hit = build(size, withTarget = true)
    miss = build(size, withTarget = false)
  }

  private def build(n: Int, withTarget: Boolean): Headers = {
    val fillerCount = if (withTarget) n - 1 else n
    val builder     = List.newBuilder[(String, String)]
    var i           = 0
    while (i < fillerCount) {
      builder += ((s"x-header-$i", s"value-$i"))
      i += 1
    }
    if (withTarget) builder += ((targetName, targetValue))
    Headers(builder.result()*)
  }

  // -- raw, untyped lookups ----------------------------------------------------

  @Benchmark
  def rawGetHit: Maybe[String] = hit.rawGet(targetName)

  @Benchmark
  def rawGetMiss: Maybe[String] = miss.rawGet(targetName)

  // -- typed lookups -----------------------------------------------------------

  @Benchmark
  def getHit: Maybe[Header.ContentLength] = hit.get(Header.ContentLength)

  @Benchmark
  def getMiss: Maybe[Header.ContentLength] = miss.get(Header.ContentLength)

  @Benchmark
  def getStrictHit: Either[String, Maybe[Header.ContentLength]] = hit.getStrict(Header.ContentLength)

  // -- presence and multi-value lookups ---------------------------------------

  @Benchmark
  def hasHit: Boolean = hit.has(targetName)

  @Benchmark
  def getLastHit: Maybe[Header.ContentLength] = hit.getLast(Header.ContentLength)

  @Benchmark
  def getAllHit: Chunk[Header.ContentLength] = hit.getAll(Header.ContentLength)
}
