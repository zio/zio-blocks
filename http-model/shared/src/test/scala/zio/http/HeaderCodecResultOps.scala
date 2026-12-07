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

/**
 * Test-only helpers that let a header test inspect a `A | ParseError` result
 * the way it used to inspect the `Either` a codec returned.
 */
object HeaderCodecResultOps {

  extension [A](result: A | ParseError) {
    def isRight: Boolean = !result.isInstanceOf[ParseError]

    def isLeft: Boolean = result.isInstanceOf[ParseError]

    def map[B](f: A => B): B | ParseError =
      result match {
        case e: ParseError => e
        case a             => f(a.asInstanceOf[A])
      }
  }
}
