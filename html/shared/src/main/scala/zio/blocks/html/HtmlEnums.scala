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
 * Typed values for the two HTML attributes whose strings are easiest to
 * mistype: `target`, whose keywords start with an underscore, and `method`,
 * whose values are uppercase. [[Target]] and [[Method]] hold the allowed
 * values, and [[target]] and [[method]] build the attribute from one, so
 * `target(Target.Blank)` replaces `target := "_blank"`. The keys themselves,
 * `target` and `method`, are unchanged and still take a string.
 *
 * {{{
 * import zio.blocks.html._
 *
 * a(href := "/cart", target(Target.Blank)).render // <a href="/cart" target="_blank"></a>
 * form(method(Method.Post)).render                // <form method="POST"></form>
 * }}}
 */
trait HtmlEnums {

  /**
   * Returns the `target` attribute with `value`'s keyword, such as
   * `target="_blank"`.
   *
   * {{{
   * import zio.blocks.html._
   *
   * a(href := "/help", target(Target.Blank)).render // <a href="/help" target="_blank"></a>
   * }}}
   */
  def target(value: Target): Dom.Attribute = targetKey := value.value

  /**
   * Returns the `method` attribute with `value`'s uppercase name, such as
   * `method="POST"`.
   *
   * {{{
   * import zio.blocks.html._
   *
   * form(method(Method.Post)).render // <form method="POST"></form>
   * }}}
   */
  def method(value: Method): Dom.Attribute = methodKey := value.value

  private val targetKey: AttributeKey = new AttributeKey("target")

  private val methodKey: AttributeKey = new AttributeKey("method")
}

/**
 * A keyword of the `target` attribute: where a link or a form opens the result
 * it points to. Build the attribute with [[HtmlEnums.target]].
 *
 * {{{
 * import zio.blocks.html._
 *
 * Target.Blank.value   // "_blank"
 * Target.Self.value    // "_self"
 * Target.Parent.value  // "_parent"
 * Target.Top.value     // "_top"
 * }}}
 *
 * @see
 *   [[https://developer.mozilla.org/en-US/docs/Web/HTML/Element/a#target target]]
 */
sealed abstract class Target(val value: String)

/** The `target` keywords. */
object Target {

  /** `_blank`: a new, unnamed browsing context. */
  case object Blank extends Target("_blank")

  /** `_self`: the browsing context the link is in, the default. */
  case object Self extends Target("_self")

  /** `_parent`: the parent browsing context, or `_self` when there is none. */
  case object Parent extends Target("_parent")

  /** `_top`: the top-level browsing context. */
  case object Top extends Target("_top")
}

/**
 * A method a form submits with, as the `method` attribute takes it, written in
 * uppercase. HTML defines `GET` and `POST` for forms (and `DIALOG` for a form
 * that closes a dialog); the other names below are the remaining standard
 * methods a form can name. Build the attribute with [[HtmlEnums.method]].
 *
 * {{{
 * import zio.blocks.html._
 *
 * Method.Get.value  // "GET"
 * Method.Post.value // "POST"
 * }}}
 *
 * @see
 *   [[https://developer.mozilla.org/en-US/docs/Web/HTML/Element/form#method method]]
 */
sealed abstract class Method(val value: String)

/** The values of the `method` attribute. */
object Method {

  /** `GET`: submits the form data in the URL. */
  case object Get extends Method("GET")

  /** `POST`: submits the form data in the request body. */
  case object Post extends Method("POST")

  /** `PUT`: submits the form data as a replacement of the resource. */
  case object Put extends Method("PUT")

  /** `DELETE`: deletes the resource the form points to. */
  case object Delete extends Method("DELETE")

  /** `PATCH`: submits a partial update of the resource. */
  case object Patch extends Method("PATCH")

  /** `HEAD`: asks for the response headers only. */
  case object Head extends Method("HEAD")

  /** `OPTIONS`: asks which methods the resource supports. */
  case object Options extends Method("OPTIONS")

  /** `TRACE`: echoes the request back for diagnostics. */
  case object Trace extends Method("TRACE")
}
