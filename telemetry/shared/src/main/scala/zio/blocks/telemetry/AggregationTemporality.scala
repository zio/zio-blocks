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

package zio.blocks.telemetry

/**
 * How a sum's values relate to the time window they cover, as OpenTelemetry's
 * data model defines it. Every instrument in this module reports its total
 * since creation, so its [[MetricData.SumData]] is
 * [[AggregationTemporality.Cumulative]]. [[AggregationTemporality.Delta]] is
 * for callers who build a `SumData` from per-window values themselves.
 *
 * @see
 *   [[https://zioblocks.com/reference/telemetry/metrics/metric-data/ MetricData]]
 */
sealed trait AggregationTemporality

/** The two aggregation temporalities OTLP defines for sums. */
object AggregationTemporality {

  /**
   * Each value covers only the changes since the previous collection; the
   * receiver adds them to its running total.
   */
  case object Delta extends AggregationTemporality

  /**
   * Each value covers everything since the instrument or series started. The
   * instruments in this module report cumulative sums, with a start time of `0`
   * meaning the start is not tracked.
   */
  case object Cumulative extends AggregationTemporality
}
