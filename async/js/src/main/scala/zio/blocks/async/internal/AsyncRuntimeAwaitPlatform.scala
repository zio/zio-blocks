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

package zio.blocks.async.internal

import zio.blocks.async.*

import scala.quoted.*

/**
 * Scala.js has no blocking runtime-await fallback, so the transformed
 * `cps.async` block gets only the `CpsMonad` instance.
 */
private[async] object AsyncRuntimeAwaitPlatform {

  /** Scala.js has no blocking runtime-await fallback. */
  def runtimeAwait(using Quotes): Option[Expr[cps.CpsRuntimeAwait[Async]]] =
    None
}
