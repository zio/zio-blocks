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

package zio.blocks.codegen.ir

/**
 * Represents a method definition in the IR.
 *
 * @param name
 *   The method name
 * @param typeParams
 *   Type parameters for generic methods (defaults to empty list)
 * @param params
 *   Parameter lists (supports curried methods, defaults to empty list)
 * @param returnType
 *   The return type of the method
 * @param body
 *   Optional method body, as Scala source text written after ` = ` (defaults to
 *   None). Without a body the method is abstract.
 * @param annotations
 *   List of annotations on the method (defaults to empty list)
 * @param isOverride
 *   Whether this method overrides a parent method (defaults to false)
 * @param isImplicit
 *   Whether this method is implicit (defaults to false). `EmitterConfig.scala2`
 *   writes `implicit def`. With `scala3Syntax` the emitter writes a named
 *   `given` when every parameter list is a using or implicit list; a method
 *   with an ordinary parameter list stays `implicit def` because a Scala 3
 *   given cannot take ordinary parameters.
 * @param doc
 *   Optional documentation for the method (defaults to None)
 */
final case class Method(
  name: String,
  typeParams: List[TypeParam] = Nil,
  params: List[ParamList] = Nil,
  returnType: TypeRef,
  body: Option[String] = None,
  annotations: List[Annotation] = Nil,
  isOverride: Boolean = false,
  isImplicit: Boolean = false,
  doc: Option[String] = None
)

/**
 * Represents a method parameter in the IR.
 *
 * @param name
 *   The parameter name
 * @param typeRef
 *   The parameter type
 * @param defaultValue
 *   Optional default value as a string (defaults to None)
 * @param isByName
 *   Whether this is a by-name parameter (=> T) (defaults to false)
 * @param isVarargs
 *   Whether this is a varargs parameter (T*) (defaults to false). When both
 *   flags are set, `isByName` wins.
 */
final case class MethodParam(
  name: String,
  typeRef: TypeRef,
  defaultValue: Option[String] = None,
  isByName: Boolean = false,
  isVarargs: Boolean = false
)
