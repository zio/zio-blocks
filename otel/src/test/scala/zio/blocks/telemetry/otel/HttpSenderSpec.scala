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
import zio.test._
import java.net.{InetAddress, ServerSocket}
import java.nio.ByteBuffer
import java.time.{Clock, Duration, Instant, ZoneOffset}
import java.util.concurrent.{Flow, TimeUnit}

object HttpSenderSpec extends ZIOSpecDefault {
  def spec = suite("HttpSenderSpec")(
    test("HttpResponse case class creation") {
      val response = HttpResponse(
        statusCode = 200,
        body = "test body".getBytes(),
        headers = Map("content-type" -> Seq("application/json"))
      )
      assertTrue(
        response.statusCode == 200 &&
          response.body.sameElements("test body".getBytes()) &&
          response.firstHeader("content-type").contains("application/json")
      )
    },
    test("HttpResponse case class with empty body") {
      val response = HttpResponse(
        statusCode = 204,
        body = Array.empty[Byte],
        headers = Map.empty[String, Seq[String]]
      )
      assertTrue(
        response.statusCode == 204 &&
          response.body.isEmpty &&
          response.headers.isEmpty
      )
    },
    test("HttpResponse case class with multiple headers") {
      val response = HttpResponse(
        statusCode = 201,
        body = Array.empty[Byte],
        headers = Map(
          "x-header-1"   -> Seq("value1"),
          "x-header-2"   -> Seq("value2"),
          "content-type" -> Seq("text/plain")
        )
      )
      assertTrue(
        response.headers.size == 3 &&
          response.firstHeader("x-header-1").contains("value1") &&
          response.firstHeader("x-header-2").contains("value2") &&
          response.firstHeader("content-type").contains("text/plain")
      )
    },
    test("HttpResponse preserves multi-value headers") {
      val response = HttpResponse(
        statusCode = 200,
        body = Array.empty[Byte],
        headers = Map("set-cookie" -> Seq("a=1", "b=2"))
      )
      assertTrue(
        response.headers("set-cookie").size == 2 &&
          response.firstHeader("set-cookie").contains("a=1")
      )
    },
    test("JdkHttpSender construction with default timeout") {
      val sender = new JdkHttpSender()
      assertTrue(sender != null)
    },
    test("JdkHttpSender construction with custom timeout") {
      val sender = new JdkHttpSender(timeout = Duration.ofSeconds(60))
      assertTrue(sender != null)
    },
    test("JdkHttpSender shutdown is callable") {
      val sender = new JdkHttpSender()
      sender.shutdown()
      assertTrue(true)
    },
    suite("HttpResponse Retry-After")(
      test("parses delay-seconds, ignoring surrounding whitespace") {
        val response = HttpResponse(429, Array.emptyByteArray, Map("Retry-After" -> Seq(" 120 ")))
        assertTrue(response.retryAfter == Some(Duration.ofSeconds(120L)))
      },
      test("parses an RFC 1123 HTTP-date relative to the supplied clock") {
        val clock    = Clock.fixed(Instant.parse("2015-10-21T07:27:30Z"), ZoneOffset.UTC)
        val response =
          HttpResponse(503, Array.emptyByteArray, Map("retry-after" -> Seq("Wed, 21 Oct 2015 07:28:00 GMT")))
        assertTrue(response.retryAfter(clock) == Some(Duration.ofSeconds(30L)))
      },
      test("an HTTP-date in the past yields zero") {
        val clock    = Clock.fixed(Instant.parse("2015-10-21T08:00:00Z"), ZoneOffset.UTC)
        val response =
          HttpResponse(503, Array.emptyByteArray, Map("Retry-After" -> Seq("Wed, 21 Oct 2015 07:28:00 GMT")))
        assertTrue(response.retryAfter(clock) == Some(Duration.ZERO))
      },
      test("returns None when the header is absent or invalid") {
        val clock  = Clock.fixed(Instant.parse("2015-10-21T07:27:30Z"), ZoneOffset.UTC)
        val values = List("", "  ", "-1", "1.5", "+5", "abc", "Wed, 99 Oct 2015 07:28:00 GMT")
        assertTrue(
          HttpResponse(429, Array.emptyByteArray, Map.empty).retryAfter.isEmpty,
          values.forall(v => HttpResponse.parseRetryAfter(v, clock).isEmpty),
          HttpResponse.parseRetryAfter(null, clock).isEmpty,
          HttpResponse.parseRetryAfter("99999999999999999999", clock).isEmpty
        )
      }
    ),
    suite("Bounded response body")(
      test("BoundedBodySubscriber truncates at the limit and cancels the subscription") {
        val subscriber = new BoundedBodySubscriber(8)
        val requests   = new java.util.concurrent.atomic.AtomicInteger(0)
        val cancelled  = new java.util.concurrent.atomic.AtomicBoolean(false)
        subscriber.onSubscribe(new Flow.Subscription {
          def request(n: Long): Unit = {
            requests.incrementAndGet()
            ()
          }
          def cancel(): Unit = {
            cancelled.set(true)
            ()
          }
        })
        subscriber.onNext(java.util.List.of(ByteBuffer.wrap(Array[Byte](1, 2, 3, 4, 5))))
        subscriber.onNext(java.util.List.of(ByteBuffer.wrap(Array[Byte](6, 7, 8, 9, 10))))
        val bytes = subscriber.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS)
        assertTrue(
          bytes.sameElements(Array[Byte](1, 2, 3, 4, 5, 6, 7, 8)),
          cancelled.get(),
          requests.get() >= 2
        )
      },
      test("BoundedBodySubscriber completes a body within the limit") {
        val subscriber = new BoundedBodySubscriber(8)
        val cancelled  = new java.util.concurrent.atomic.AtomicBoolean(false)
        subscriber.onSubscribe(new Flow.Subscription {
          def request(n: Long): Unit = ()
          def cancel(): Unit         = {
            cancelled.set(true)
            ()
          }
        })
        subscriber.onNext(java.util.List.of(ByteBuffer.wrap(Array[Byte](1, 2, 3))))
        subscriber.onComplete()
        val bytes = subscriber.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS)
        assertTrue(bytes.sameElements(Array[Byte](1, 2, 3)), !cancelled.get())
      },
      test("BoundedBodySubscriber keeps truncated bytes if cancel triggers an error") {
        var subscriber: BoundedBodySubscriber = null
        subscriber = new BoundedBodySubscriber(4)
        subscriber.onSubscribe(new Flow.Subscription {
          def request(n: Long): Unit = ()
          def cancel(): Unit         = {
            subscriber.onError(new java.io.IOException("cancelled"))
            ()
          }
        })
        subscriber.onNext(java.util.List.of(ByteBuffer.wrap(Array[Byte](1, 2, 3, 4, 5))))
        val bytes = subscriber.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS)
        assertTrue(bytes.sameElements(Array[Byte](1, 2, 3, 4)))
      },
      test("BoundedBodySubscriber propagates stream errors") {
        val subscriber = new BoundedBodySubscriber(8)
        subscriber.onSubscribe(new Flow.Subscription {
          def request(n: Long): Unit = ()
          def cancel(): Unit         = ()
        })
        subscriber.onError(new RuntimeException("boom"))
        val failed =
          try {
            subscriber.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS)
            false
          } catch {
            case e: java.util.concurrent.ExecutionException => e.getCause.getMessage == "boom"
          }
        assertTrue(failed)
      },
      test("JdkHttpSender times out when a response body stalls") {
        val server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port   = server.getLocalPort
        val worker = new Thread(() => {
          try {
            val client = server.accept()
            try {
              val in   = client.getInputStream
              val buf  = new Array[Byte](4096)
              val text = new StringBuilder
              var done = false
              while (!done) {
                val n = in.read(buf)
                if (n < 0) done = true
                else {
                  text.append(new String(buf, 0, n, "UTF-8"))
                  if (text.contains("\r\n\r\n")) done = true
                }
              }
              val out = client.getOutputStream
              out.write(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1000\r\n\r\n{"
                  .getBytes("UTF-8")
              )
              out.flush()
              Thread.sleep(10000L)
            } finally client.close()
          } catch {
            case _: Throwable => ()
          }
        })
        worker.setDaemon(true)
        worker.start()
        val sender  = new JdkHttpSender(Duration.ofMillis(1000L))
        val started = System.nanoTime()
        val outcome =
          try {
            sender.send(s"http://127.0.0.1:$port/v1/traces", Map.empty, Array.emptyByteArray)
            "completed"
          } catch {
            case _: java.net.http.HttpTimeoutException => "timeout"
            case e: Throwable                          => e.getClass.getSimpleName
          }
        val elapsedMillis = (System.nanoTime() - started) / 1000000L
        server.close()
        worker.interrupt()
        assertTrue(outcome == "timeout", elapsedMillis < 5000L)
      }
    )
  )
}
