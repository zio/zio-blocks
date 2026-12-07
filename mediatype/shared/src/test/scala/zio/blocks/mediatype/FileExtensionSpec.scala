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

package zio.blocks.mediatype

import zio.blocks.maybe.Maybe
import zio.test._

object FileExtensionSpec extends MediaTypeBaseSpec {
  def spec = suite("MediaType.forFileExtension")(
    suite("known extensions")(
      test("json returns application/json") {
        val result = MediaType.forFileExtension("json")
        assertTrue(
          result.contains(MediaTypes.application.json),
          result == Maybe.present(MediaTypes.application.json)
        )
      },
      test("html returns text/html") {
        val result = MediaType.forFileExtension("html")
        assertTrue(
          result.contains(MediaTypes.text.html),
          result == Maybe.present(MediaTypes.text.html)
        )
      },
      test("css returns text/css") {
        val result = MediaType.forFileExtension("css")
        assertTrue(
          result.contains(MediaTypes.text.css),
          result == Maybe.present(MediaTypes.text.css)
        )
      },
      test("png returns image/png") {
        val result = MediaType.forFileExtension("png")
        assertTrue(
          result.contains(MediaTypes.image.png),
          result == Maybe.present(MediaTypes.image.png)
        )
      },
      test("jpg returns image/jpeg") {
        val result = MediaType.forFileExtension("jpg")
        assertTrue(
          result.contains(MediaTypes.image.jpeg),
          result == Maybe.present(MediaTypes.image.jpeg)
        )
      },
      test("pdf returns application/pdf") {
        val result = MediaType.forFileExtension("pdf")
        assertTrue(
          result.contains(MediaTypes.application.pdf),
          result == Maybe.present(MediaTypes.application.pdf)
        )
      },
      test("xml returns appropriate type") {
        val result = MediaType.forFileExtension("xml")
        assertTrue(
          result.contains(MediaTypes.text.xml),
          result == Maybe.present(MediaTypes.text.xml)
        )
      },
      test("js prefers text/javascript for text types") {
        val result = MediaType.forFileExtension("js")
        assertTrue(
          result.exists(m => m.mainType == "text" || m.mainType == "application"),
          result == Maybe.present(MediaTypes.text.javascript)
        )
      }
    ),
    suite("unknown extensions")(
      test("unknown extension returns absent") {
        val result = MediaType.forFileExtension("xyz123unknown")
        assertTrue(
          result.isAbsent,
          result == Maybe.absent
        )
      },
      test("empty string returns absent") {
        val result = MediaType.forFileExtension("")
        assertTrue(
          result.isAbsent,
          result == Maybe.absent
        )
      },
      test("extension with dot still works if stripped") {
        val resultWithDot    = MediaType.forFileExtension(".json")
        val resultWithoutDot = MediaType.forFileExtension("json")
        assertTrue(
          resultWithDot == resultWithoutDot,
          resultWithDot == Maybe.present(MediaTypes.application.json)
        )
      },
      test("dot only returns absent") {
        val result = MediaType.forFileExtension(".")
        assertTrue(
          result.isAbsent,
          result == Maybe.absent
        )
      }
    ),
    suite("case handling")(
      test("case insensitive lookup") {
        val lower = MediaType.forFileExtension("json")
        val upper = MediaType.forFileExtension("JSON")
        val mixed = MediaType.forFileExtension("Json")
        assertTrue(
          lower == upper,
          upper == mixed,
          lower == Maybe.present(MediaTypes.application.json)
        )
      }
    )
  )
}
