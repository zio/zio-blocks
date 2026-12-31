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

import java.util.Locale
import zio.test._

object MediaTypeLocaleJvmSpec extends MediaTypeBaseSpec {

  def spec = suite("MediaType locale independence")(
    test("ASCII case folding does not depend on the default locale") {
      val previous = Locale.getDefault
      try {
        Locale.setDefault(new Locale("tr", "TR"))
        val parsed = MediaType.parse("IMAGE/PNG")
        val ext    = MediaType.forFileExtension("PNG")
        assertTrue(
          parsed == Right(MediaTypes.image.png),
          ext == zio.blocks.maybe.Maybe.present(MediaTypes.image.png),
          MediaType.parse("APPLICATION/JSON") == Right(MediaTypes.application.json)
        )
      } finally Locale.setDefault(previous)
    }
  )
}
