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

package zio.http.datastar

import scala.annotation.implicitNotFound
import zio.blocks.schema.Schema

/**
 * Compile-time evidence that a component definition context is in scope.
 *
 * Instances are provided only inside [[Component]] subclasses (via the
 * protected `componentOwner` member), so [[Signal.local]] declarations outside
 * a component definition fail to compile. The abstract member `O` is the
 * declaring component's brand; it flows into [[LocalSignal]] through dependent
 * method results, so declarations stay tied to their component without
 * requiring callers to name the brand explicitly. The evidence also carries the
 * declaring component reference, which backs the runtime ownership check in
 * [[ComponentScope.bind]] at erased or generic boundaries where the brand is
 * unavailable.
 */
@implicitNotFound(
  "Signal.local must be declared inside a Component subclass: no ComponentOwner in scope. " +
    "Move the declaration into the Component definition body, where the protected componentOwner member provides it."
)
trait ComponentOwner {
  type O
  private[datastar] def ownerRef: AnyRef
}

/**
 * A component-owned relative signal declaration.
 *
 * Created with [[Signal.local]] inside a [[Component]] definition. A
 * `LocalSignal` is not a standalone patch target and has no global name: it
 * must be bound to an instance with [[ComponentScope.bind]] before any
 * `Dom`/`Js` is constructed, producing an ordinary [[Signal]] handle whose name
 * is deterministic for the component instance.
 *
 * The `Owner` brand ties the declaration to its declaring component at compile
 * time. Accidental cross-component binding is rejected by the type checker;
 * erased or generic boundaries are guarded by a runtime owner check in
 * [[ComponentScope.bind]].
 *
 * @param name
 *   the relative signal name, validated like [[Signal]] names
 * @param initialJson
 *   the pre-serialized default value, if declared with an initial value
 */
final class LocalSignal[A, Owner] private[datastar] (
  val name: String,
  private[datastar] val initialJson: Option[String],
  private[datastar] val ownerRef: AnyRef
) {

  /**
   * Creates a value update descriptor for this declaration.
   *
   * Like [[Signal.:=]], the result is serialized initialization/patch data, not
   * a client-side assignment. Binding it to a mounted instance requires a
   * compatible instance target.
   */
  def :=(value: A)(implicit schema: Schema[A]): LocalSignalUpdate[A, Owner] = {
    val serialized = schema.jsonCodec.encodeToString(value)
    new LocalSignalUpdate[A, Owner](this, serialized)
  }

  /**
   * Binds this declaration to the ordinary typed signal handle for the current
   * instance scope.
   *
   * Sugar for `scope.bind(this)`; the `__ifmissing` registration and ownership
   * check still run in [[ComponentScope.bind]], which remains the low-level
   * primitive.
   */
  def bind(implicit scope: ComponentScope[Owner]): Signal[A] =
    scope.bind(this)

  /**
   * Builds a client-side assignment expression for this declaration's bound
   * instance signal.
   *
   * Sugar for `scope.bind(this).set(value)`; see [[Signal.set]].
   */
  def set(value: A)(implicit schema: Schema[A], scope: ComponentScope[Owner]): ClientOperation =
    scope.bind(this).set(value)

  /**
   * Builds a client-side toggle expression for this declaration's bound
   * instance signal.
   *
   * Sugar for `scope.bind(this).toggle`; see [[Signal.toggle]]. Only available
   * for `LocalSignal[Boolean]`; other types fail to compile.
   */
  def toggle(implicit ev: A =:= Boolean, scope: ComponentScope[Owner]): ClientOperation =
    scope.bind(this).toggle
}

/**
 * A value update descriptor for a [[LocalSignal]] declaration.
 *
 * Created via `LocalSignal.:=`. The `serialized` payload is the JSON string
 * produced by the value's schema codec. Existing [[SignalUpdate]] remains the
 * page patch data type; this descriptor needs a compatible instance target
 * before it can address a mounted component.
 */
final class LocalSignalUpdate[A, Owner] private[datastar] (
  val local: LocalSignal[A, Owner],
  val serialized: String
)

/**
 * Resolves component-local declarations in Datastar expression positions.
 *
 * The instance routes through [[ComponentScope.bind]], so `__ifmissing`
 * registration and the owner check still run; [[ComponentScope.bind]] remains
 * the explicit low-level primitive. Resolution needs the render scope in
 * implicit scope (as in `view`), so a local used with no matching scope — or
 * with another component's scope — fails to compile.
 */
object LocalSignal {

  implicit def localSignalToDatastarExpr[A, O](implicit
    scope: ComponentScope[O]
  ): ToDatastarExpr[LocalSignal[A, O]] =
    new ToDatastarExpr[LocalSignal[A, O]] {
      def toDatastarExpr(local: LocalSignal[A, O]): String = "$" + scope.bind(local).name
    }
}
