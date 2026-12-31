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

package zio.blocks.html

/**
 * The value of a form's `method` attribute: how the browser submits the form.
 * HTML defines exactly three values, [[FormMethod.Get]], [[FormMethod.Post]]
 * and [[FormMethod.Dialog]], so they are the only ones this type represents.
 * HTTP methods such as `PUT` and `DELETE` are not form methods and live in
 * `zio.http.Method`.
 *
 * Build the attribute with [[AttributeKey]]'s `:=`, which renders the lowercase
 * keyword:
 *
 * {{{
 * import zio.blocks.html._
 *
 * form(method := FormMethod.Post).render // <form method="post"></form>
 * }}}
 *
 * A separate type for the `target` keywords (`_blank`, `_self`, `_parent`,
 * `_top`), such as an `HtmlTarget`, is a possible future addition. Until then
 * use the string form, for example `target := "_blank"`.
 *
 * @see
 *   [[https://developer.mozilla.org/en-US/docs/Web/HTML/Element/form#method method]]
 */
sealed abstract class FormMethod(val value: String)

/** The values of a form's `method` attribute. */
object FormMethod {

  /** `get`: submits the form data as URL query parameters. */
  case object Get extends FormMethod("get")

  /** `post`: submits the form data in the request body. */
  case object Post extends FormMethod("post")

  /** `dialog`: closes the dialog the form belongs to instead of submitting. */
  case object Dialog extends FormMethod("dialog")
}
