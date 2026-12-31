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

package auditp06

import zio.blocks.async._
import zio.test._

/**
 * Runs from outside `zio.blocks.async`, using only the public wildcard import,
 * to verify that the JVM runtime-await fallback is reachable for `.await`
 * inside a user higher-order-function lambda.
 */
object AsyncRuntimeAwaitSpec extends ZIOSpecDefault {

  private def twice(f: Int => Int): Int = f(1) + f(2)

  private def price(sku: Int): Async[Int] = Async.succeed(sku * 10)

  def spec = suite("AsyncRuntimeAwaitSpec")(
    test("await inside an unshifted user higher-order-function lambda compiles via wildcard import") {
      val total = Async.async(twice(sku => price(sku).await))
      assertTrue(total.block == 30)
    },
    test("nested awaits inside an unshifted lambda preserve left-to-right values") {
      def combine(a: Int, b: Int): Int = a * 100 + b
      val total                        = Async.async {
        twice(i => combine(price(i).await, price(i + 1).await))
      }
      // twice(f) = f(1) + f(2) = (10*100+20) + (20*100+30) = 3050
      assertTrue(total.block == 3050)
    }
  )
}
