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

package zio.blocks.telemetry.otel

import zio.blocks.telemetry._

/**
 * A `SpanProcessor` that queues ended spans and posts them as OTLP JSON to
 * `<endpoint>/v1/traces`, flushing periodically on the `PlatformExecutor`'s
 * thread.
 */
private[otel] final class OtlpJsonTraceExporter(
  config: ExporterConfig,
  resource: Resource,
  scope: InstrumentationScope,
  httpSender: HttpSender,
  platformExecutor: PlatformExecutor
) extends SpanProcessor {

  private val url     = config.endpoint + "/v1/traces"
  private val headers = OtlpJsonExporter.mergeHeaders(config)

  private val batchProcessor: BatchProcessor[SpanData] = new BatchProcessor[SpanData](
    exportFn = { batch =>
      OtlpJsonExporter.send(
        batch,
        config,
        url,
        headers,
        encode = spans => OtlpJsonEncoder.encodeTraces(spans, resource, scope),
        httpSender = httpSender
      )
    },
    executor = platformExecutor.executor,
    maxQueueSize = config.maxQueueSize,
    maxBatchSize = config.maxBatchSize,
    flushIntervalMillis = config.flushIntervalMillis
  )

  def onStart(span: Span): Unit = ()

  def onEnd(spanData: SpanData): Unit =
    batchProcessor.enqueue(spanData)

  def shutdown(): Unit = {
    batchProcessor.shutdown()
    httpSender.shutdown()
  }

  def forceFlush(): Unit =
    batchProcessor.forceFlush()
}
