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

import zio.test._

import scala.collection.mutable.ArrayBuffer

object LogSpec extends ZIOSpecDefault {

  private class TestLogProcessor extends LogRecordProcessor {
    val emitted: ArrayBuffer[LogRecord]    = ArrayBuffer.empty
    def onEmit(logRecord: LogRecord): Unit = emitted += logRecord
    def shutdown(): Unit                   = ()
    def forceFlush(): Unit                 = ()
  }

  private final class CustomLogException(message: String) extends RuntimeException(message)

  private final class RecordingProcessor(override val minimumLevel: Int) extends LogRecordProcessor {
    val received: ArrayBuffer[Severity]    = ArrayBuffer.empty
    def onEmit(logRecord: LogRecord): Unit = { received += logRecord.severity; () }
    def shutdown(): Unit                   = ()
    def forceFlush(): Unit                 = ()
  }
  private def withLogger(
    minSeverity: Severity = Severity.Trace,
    resource: Resource = Resource.empty
  )(
    f: TestLogProcessor => Unit
  ): TestLogProcessor = {
    val processor = new TestLogProcessor
    val provider  = LoggerProvider.builder
      .addLogRecordProcessor(processor)
      .setResource(resource)
      .build()
    val logger = provider.get("test")
    log.install(logger, minSeverity)
    try f(processor)
    finally {
      log.clearAllOverrides()
      log.removeAll()
    }
    processor
  }

  def spec: Spec[Any, Nothing] = suite("log")(
    test("does nothing after removeAll") {
      log.removeAll()
      log.info("should not crash")
      assertTrue(true)
    },
    test("emits when log is installed") {
      val processor = withLogger() { _ =>
        log.info("hello")
      }
      assertTrue(
        processor.emitted.size == 1,
        processor.emitted.head.body.value == "hello",
        processor.emitted.head.severity == Severity.Info
      )
    },
    test("emits logger resource through log facade") {
      val resource = Resource.create(
        Attributes.of(AttributeKey.string("service.name"), "test-service")
      )
      val processor = withLogger(resource = resource) { _ =>
        log.info("hello")
      }
      assertTrue(
        processor.emitted.size == 1,
        processor.emitted.head.resource == resource,
        processor.emitted.head.resource.attributes.get(AttributeKey.string("service.name")).contains("test-service")
      )
    },
    test("source location attributes are present") {
      val processor = withLogger() { _ =>
        log.info("located")
      }
      val attrs = processor.emitted.head.attributes
      assertTrue(
        attrs.get(AttributeKey.string("code.filepath")).isDefined,
        attrs.get(AttributeKey.string("code.namespace")).isDefined,
        attrs.get(AttributeKey.string("code.function")).isDefined,
        attrs.get(AttributeKey.long("code.lineno")).isDefined
      )
    },
    test("level filtering skips messages below minSeverity") {
      val processor = withLogger(Severity.Info) { _ =>
        log.debug("should be skipped")
        log.info("should be emitted")
      }
      assertTrue(
        processor.emitted.size == 1,
        processor.emitted.head.body.value == "should be emitted"
      )
    },
    test("all six severity methods work") {
      val processor = withLogger() { _ =>
        log.trace("t")
        log.debug("d")
        log.info("i")
        log.warn("w")
        log.error("e")
        log.fatal("f")
      }
      assertTrue(
        processor.emitted.size == 6,
        processor.emitted(0).severity == Severity.Trace,
        processor.emitted(1).severity == Severity.Debug,
        processor.emitted(2).severity == Severity.Info,
        processor.emitted(3).severity == Severity.Warn,
        processor.emitted(4).severity == Severity.Error,
        processor.emitted(5).severity == Severity.Fatal
      )
    },
    suite("LogEnrichment")(
      test("string enrichment sets log body") {
        val processor = withLogger() { _ =>
          log.info("hello world")
        }
        assertTrue(
          processor.emitted.size == 1,
          processor.emitted.head.body.value == "hello world"
        )
      },
      test("key-value string enrichment adds attribute") {
        val processor = withLogger() { _ =>
          log.info("msg", "userId" -> "abc")
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          processor.emitted.head.body.value == "msg",
          attrs.get(AttributeKey.string("userId")).contains("abc")
        )
      },
      test("key-value long enrichment adds attribute") {
        val processor = withLogger() { _ =>
          log.info("msg", "count" -> 42L)
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          attrs.get(AttributeKey.long("count")).contains(42L)
        )
      },
      test("key-value int enrichment adds attribute") {
        val processor = withLogger() { _ =>
          log.info("msg", "count" -> 42)
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          attrs.get(AttributeKey.long("count")).contains(42L)
        )
      },
      test("key-value double enrichment adds attribute") {
        val processor = withLogger() { _ =>
          log.info("msg", "score" -> 3.14)
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          attrs.get(AttributeKey.double("score")).contains(3.14)
        )
      },
      test("key-value boolean enrichment adds attribute") {
        val processor = withLogger() { _ =>
          log.info("msg", "active" -> true)
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          attrs.get(AttributeKey.boolean("active")).contains(true)
        )
      },
      test("throwable enrichment adds exception attributes") {
        val ex: Throwable = new RuntimeException("boom")
        val processor     = withLogger() { _ =>
          log.info("failed", ex)
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          processor.emitted.head.body.value == "failed",
          attrs.get(AttributeKey.string("exception.type")).contains("java.lang.RuntimeException"),
          attrs.get(AttributeKey.string("exception.message")).contains("boom"),
          processor.emitted.head.throwable.contains(ex)
        )
      },
      test("inline concrete throwable subtypes are classified as throwable") {
        val processor = withLogger() { _ =>
          log.error("illegal", new IllegalStateException("bad state"))
          log.error("runtime", new RuntimeException("bad runtime"))
        }
        val illegalRecord = processor.emitted(0)
        val runtimeRecord = processor.emitted(1)
        val illegalAttrs  = illegalRecord.attributes
        val runtimeAttrs  = runtimeRecord.attributes
        assertTrue(
          processor.emitted.size == 2,
          illegalRecord.body.value == "illegal",
          illegalAttrs.get(AttributeKey.string("exception.type")).contains("java.lang.IllegalStateException"),
          illegalAttrs.get(AttributeKey.string("exception.message")).contains("bad state"),
          illegalRecord.throwable.exists(t =>
            t.isInstanceOf[IllegalStateException] &&
              t.getMessage == "bad state" &&
              t.getStackTrace.nonEmpty
          ),
          runtimeRecord.body.value == "runtime",
          runtimeAttrs.get(AttributeKey.string("exception.type")).contains("java.lang.RuntimeException"),
          runtimeAttrs.get(AttributeKey.string("exception.message")).contains("bad runtime"),
          runtimeRecord.throwable.exists(t =>
            t.isInstanceOf[RuntimeException] &&
              t.getMessage == "bad runtime" &&
              t.getStackTrace.nonEmpty
          )
        )
      },
      test("inline custom throwable subtype is classified as throwable") {
        val processor = withLogger() { _ =>
          log.error("failed", new CustomLogException("custom failure"))
        }
        val record = processor.emitted.head
        val attrs  = record.attributes
        assertTrue(
          processor.emitted.size == 1,
          record.body.value == "failed",
          attrs.get(AttributeKey.string("exception.type")).contains(classOf[CustomLogException].getName),
          attrs.get(AttributeKey.string("exception.message")).contains("custom failure"),
          record.throwable.exists(t =>
            t.isInstanceOf[CustomLogException] &&
              t.getMessage == "custom failure" &&
              t.getStackTrace.nonEmpty
          )
        )
      },
      test("severity enrichment overrides level") {
        val sev: Severity = Severity.Error
        val processor     = withLogger() { _ =>
          log.info("msg", sev)
        }
        assertTrue(
          processor.emitted.size == 1,
          processor.emitted.head.severity == Severity.Error,
          processor.emitted.head.severityText == "ERROR"
        )
      },
      test("multiple enrichments combine") {
        val processor = withLogger() { _ =>
          log.info("msg", "k1" -> "v1", "k2" -> 42L)
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          processor.emitted.head.body.value == "msg",
          attrs.get(AttributeKey.string("k1")).contains("v1"),
          attrs.get(AttributeKey.long("k2")).contains(42L)
        )
      },
      test("Logger.info preserves seq attribute Seq structure and type") {
        val processor = new TestLogProcessor
        val logger    = LoggerProvider.builder
          .addLogRecordProcessor(processor)
          .build()
          .get("test")
        logger.info(
          "msg",
          "tags"  -> AttributeValue.StringSeqValue(Seq("a", "b")),
          "nums"  -> AttributeValue.LongSeqValue(Seq(1L, 2L)),
          "rates" -> AttributeValue.DoubleSeqValue(Seq(1.5, 2.5)),
          "flags" -> AttributeValue.BooleanSeqValue(Seq(true, false))
        )
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          attrs.get(AttributeKey.stringSeq("tags")).contains(Seq("a", "b")),
          attrs.get(AttributeKey.longSeq("nums")).contains(Seq(1L, 2L)),
          attrs.get(AttributeKey.doubleSeq("rates")).contains(Seq(1.5, 2.5)),
          attrs.get(AttributeKey.booleanSeq("flags")).contains(Seq(true, false))
        )
      }
    ) @@ TestAspect.sequential,
    test("processor failures do not stop later processors") {
      val emitted = ArrayBuffer.empty[LogRecord]
      val failing = new LogRecordProcessor {
        def onEmit(logRecord: LogRecord): Unit = throw new RuntimeException("boom")
        def shutdown(): Unit                   = ()
        def forceFlush(): Unit                 = ()
      }
      val collecting = new LogRecordProcessor {
        def onEmit(logRecord: LogRecord): Unit = emitted += logRecord
        def shutdown(): Unit                   = ()
        def forceFlush(): Unit                 = ()
      }

      val logger = LoggerProvider.builder
        .addLogRecordProcessor(failing)
        .addLogRecordProcessor(collecting)
        .build()
        .get("test")

      logger.info("survives")

      assertTrue(emitted.size == 1, emitted.head.body.value == "survives")
    },
    suite("Hierarchical log levels")(
      test("specific prefix overrides general level") {
        val processor = withLogger(Severity.Warn) { _ =>
          log.setMinSeverity("zio.blocks.telemetry", Severity.Debug)
          log.debug("should be emitted")
        }
        assertTrue(
          processor.emitted.size == 1,
          processor.emitted.head.body.value == "should be emitted"
        )
      },
      test("most specific prefix wins") {
        var debugLevel = 0
        var noisyLevel = 0
        var otherLevel = 0
        withLogger(Severity.Info) { _ =>
          log.setMinSeverity("com.example", Severity.Debug)
          log.setMinSeverity("com.example.noisy", Severity.Warn)
          val state = GlobalLogState.get()
          debugLevel = state.effectiveLevel("com.example.Service")
          noisyLevel = state.effectiveLevel("com.example.noisy.Thing")
          otherLevel = state.effectiveLevel("com.other.Foo")
        }
        assertTrue(
          debugLevel == Severity.Debug.number,
          noisyLevel == Severity.Warn.number,
          otherLevel == Severity.Info.number
        )
      },
      test("clearLevel removes override") {
        var level = 0
        withLogger(Severity.Info) { _ =>
          log.setMinSeverity("com.test", Severity.Debug)
          log.clearMinSeverity("com.test")
          level = GlobalLogState.get().effectiveLevel("com.test.Foo")
        }
        assertTrue(level == Severity.Info.number)
      },
      test("clearAllLevels removes all overrides") {
        var aLevel = 0
        var bLevel = 0
        withLogger(Severity.Info) { _ =>
          log.setMinSeverity("a", Severity.Debug)
          log.setMinSeverity("b", Severity.Warn)
          log.clearAllOverrides()
          val state = GlobalLogState.get()
          aLevel = state.effectiveLevel("a.Foo")
          bLevel = state.effectiveLevel("b.Bar")
        }
        assertTrue(
          aLevel == Severity.Info.number,
          bLevel == Severity.Info.number
        )
      }
    ) @@ TestAspect.sequential,
    suite("per-processor minimumLevel")(
      test("each processor receives only records at or above its own minimumLevel") {
        val verbose   = new RecordingProcessor(Severity.Trace.number)
        val errorOnly = new RecordingProcessor(Severity.Error.number)
        val logger    = LoggerProvider.builder
          .addLogRecordProcessor(verbose)
          .addLogRecordProcessor(errorOnly)
          .build()
          .get("test")
        log.install(logger, Severity.Trace)
        try {
          log.debug("debug line")
          log.warn("warn line")
          log.error("error line")
        } finally {
          log.clearAllOverrides()
          log.removeAll()
        }
        assertTrue(
          verbose.received.toList == List(Severity.Debug, Severity.Warn, Severity.Error),
          errorOnly.received.toList == List(Severity.Error)
        )
      }
    ) @@ TestAspect.sequential,
    suite("log.annotated")(
      test("annotations attach to log records") {
        val processor = withLogger() { _ =>
          log.annotated("requestId" -> "abc") {
            log.info("test")
          }
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          attrs.get(AttributeKey.string("requestId")).contains("abc")
        )
      },
      test("annotations are removed after scope exits") {
        val processor = withLogger() { _ =>
          log.annotated("k" -> "v") {
            log.info("inside")
          }
          log.info("outside")
        }
        val insideAttrs  = processor.emitted(0).attributes
        val outsideAttrs = processor.emitted(1).attributes
        assertTrue(
          processor.emitted.size == 2,
          processor.emitted(0).body.value == "inside",
          processor.emitted(1).body.value == "outside",
          insideAttrs.get(AttributeKey.string("k")).contains("v"),
          outsideAttrs.get(AttributeKey.string("k")).isEmpty
        )
      },
      test("nested annotations merge") {
        val processor = withLogger() { _ =>
          log.annotated("a" -> "1") {
            log.annotated("b" -> "2") {
              log.info("nested")
            }
          }
        }
        val attrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          attrs.get(AttributeKey.string("a")).contains("1"),
          attrs.get(AttributeKey.string("b")).contains("2")
        )
      },
      test("annotations cleanup on exception") {
        val processor = withLogger() { _ =>
          try
            log.annotated("k" -> "v") {
              throw new RuntimeException("boom")
            }
          catch {
            case _: RuntimeException => ()
          }
          log.info("after")
        }
        val afterAttrs = processor.emitted.head.attributes
        assertTrue(
          processor.emitted.size == 1,
          processor.emitted.head.body.value == "after",
          afterAttrs.get(AttributeKey.string("k")).isEmpty
        )
      }
    ) @@ TestAspect.sequential
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock
}
