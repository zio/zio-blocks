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

package zio.blocks.smithy

/**
 * A shape in a Smithy model: a named type with traits applied to it. Subtypes
 * cover the shape categories of the Smithy specification: simple shapes
 * (`StringShape`, `IntegerShape`, ...), enum shapes, aggregate shapes
 * (`StructureShape`, `ListShape`, `MapShape`, `UnionShape`) and service shapes
 * (`ServiceShape`, `OperationShape`, `ResourceShape`). Match on the subtype to
 * read a shape's members.
 *
 * {{{
 * def describe(shape: Shape): String = shape match {
 *   case s: StructureShape => "structure with " + s.members.size + " members"
 *   case s: OperationShape => "operation, input " + s.input.map(_.name).getOrElse("none")
 *   case _: StringShape    => "string"
 *   case other             => other.getClass.getSimpleName
 * }
 *
 * describe(StringShape("City")) // string
 * describe(OperationShape("GetForecast", input = Some(ShapeId("com.example.weather", "GetForecastInput"))))
 * // operation, input GetForecastInput
 * describe(BooleanShape("Flag")) // BooleanShape
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/smithy/#shape-catalog Shape Catalog]]
 */
sealed trait Shape {

  /** The shape name (e.g., "MyStructure"). */
  def name: String

  /** The traits applied to this shape. */
  def traits: List[TraitApplication]

  /**
   * The mixin shape IDs applied to this shape with `with [...]`, in source
   * order. The parser records them but does not merge mixin members into the
   * shape.
   */
  def mixins: List[ShapeId]
}

// ---------------------------------------------------------------------------
// Simple shapes
// ---------------------------------------------------------------------------

/**
 * A blob shape representing arbitrary binary data.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class BlobShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A boolean shape representing true/false values.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class BooleanShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A string shape representing UTF-8 text.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class StringShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A byte shape representing an 8-bit signed integer.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class ByteShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A short shape representing a 16-bit signed integer.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class ShortShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * An integer shape representing a 32-bit signed integer.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class IntegerShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A long shape representing a 64-bit signed integer.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class LongShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A float shape representing a single-precision IEEE 754 floating point number.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class FloatShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A double shape representing a double-precision IEEE 754 floating point
 * number.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class DoubleShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A bigInteger shape representing an arbitrarily large signed integer.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class BigIntegerShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A bigDecimal shape representing an arbitrary-precision decimal number.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class BigDecimalShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A timestamp shape representing a point in time.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class TimestampShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

/**
 * A document shape representing protocol-agnostic open content.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 */
final case class DocumentShape(name: String, traits: List[TraitApplication] = Nil, mixins: List[ShapeId] = Nil)
    extends Shape

// ---------------------------------------------------------------------------
// Enum shapes
// ---------------------------------------------------------------------------

/**
 * A string enum shape containing a fixed set of string values.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param members
 *   the enum members defining allowed values
 */
final case class EnumShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  members: List[EnumMember] = Nil,
  mixins: List[ShapeId] = Nil
) extends Shape

/**
 * An integer enum shape containing a fixed set of integer values.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param members
 *   the enum members defining allowed integer values
 */
final case class IntEnumShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  members: List[IntEnumMember] = Nil,
  mixins: List[ShapeId] = Nil
) extends Shape

// ---------------------------------------------------------------------------
// Aggregate shapes
// ---------------------------------------------------------------------------

/**
 * A list shape representing an ordered homogeneous collection.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param member
 *   the member definition specifying the element type
 */
final case class ListShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  member: MemberDefinition,
  mixins: List[ShapeId] = Nil
) extends Shape

/**
 * A map shape representing a collection of key-value pairs.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param key
 *   the member definition specifying the key type
 * @param value
 *   the member definition specifying the value type
 */
final case class MapShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  key: MemberDefinition,
  value: MemberDefinition,
  mixins: List[ShapeId] = Nil
) extends Shape

/**
 * A structure shape representing a fixed set of named, heterogeneous members,
 * like a record or a case class. Operation inputs, outputs and errors are
 * structures.
 *
 * {{{
 * val forecast = StructureShape(
 *   "Forecast",
 *   members = List(
 *     MemberDefinition("city", ShapeId("smithy.api", "String"), List(TraitApplication.required)),
 *     MemberDefinition("celsius", ShapeId("smithy.api", "Float"))
 *   )
 * )
 * SmithyModel("2", "com.example.weather", Nil, Map.empty, List(ShapeDefinition("Forecast", forecast))).prettyPrint
 * // \$version: "2"
 * //
 * // namespace com.example.weather
 * //
 * // structure Forecast {
 * //     @required
 * //     city: String
 * //     celsius: Float
 * // }
 * }}}
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param members
 *   the member definitions
 * @see
 *   [[https://zioblocks.com/reference/smithy/#aggregate-shapes Aggregate Shapes]]
 */
final case class StructureShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  members: List[MemberDefinition] = Nil,
  mixins: List[ShapeId] = Nil
) extends Shape

/**
 * A union shape representing a tagged union of named members.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param members
 *   the member definitions (exactly one is set at any time)
 */
final case class UnionShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  members: List[MemberDefinition] = Nil,
  mixins: List[ShapeId] = Nil
) extends Shape

// ---------------------------------------------------------------------------
// Service shapes
// ---------------------------------------------------------------------------

/**
 * A service shape representing an API service entry point: the operations and
 * resources a client can call, and the errors every operation can return.
 *
 * {{{
 * val weather = ServiceShape(
 *   "Weather",
 *   version = Some("2024-06-01"),
 *   operations = List(ShapeId("com.example.weather", "GetForecast"))
 * )
 * SmithyModel("2", "com.example.weather", Nil, Map.empty, List(ShapeDefinition("Weather", weather))).prettyPrint
 * // \$version: "2"
 * //
 * // namespace com.example.weather
 * //
 * // service Weather {
 * //     version: "2024-06-01"
 * //     operations: [GetForecast]
 * // }
 * }}}
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param version
 *   the optional version string for the service
 * @param operations
 *   the ShapeIds of operations bound to this service
 * @param resources
 *   the ShapeIds of resources bound to this service
 * @param errors
 *   the ShapeIds of common errors for the service
 * @see
 *   [[https://zioblocks.com/reference/smithy/#service-shapes Service Shapes]]
 */
final case class ServiceShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  version: Option[String] = None,
  operations: List[ShapeId] = Nil,
  resources: List[ShapeId] = Nil,
  errors: List[ShapeId] = Nil,
  mixins: List[ShapeId] = Nil
) extends Shape

/**
 * An operation shape representing a single API operation: its input and output
 * structures, the errors it can return, and traits such as `@http` that bind it
 * to a protocol.
 *
 * {{{
 * val getForecast = OperationShape(
 *   "GetForecast",
 *   traits = List(TraitApplication(ShapeId("smithy.api", "readonly"), None), TraitApplication.http("GET", "/forecast/{city}")),
 *   input = Some(ShapeId("com.example.weather", "GetForecastInput")),
 *   output = Some(ShapeId("com.example.weather", "Forecast")),
 *   errors = List(ShapeId("com.example.weather", "CityNotFound"))
 * )
 * SmithyModel("2", "com.example.weather", Nil, Map.empty, List(ShapeDefinition("GetForecast", getForecast))).prettyPrint
 * // \$version: "2"
 * //
 * // namespace com.example.weather
 * //
 * // @readonly
 * // @http(method: "GET", uri: "/forecast/{city}")
 * // operation GetForecast {
 * //     input: GetForecastInput
 * //     output: Forecast
 * //     errors: [CityNotFound]
 * // }
 * }}}
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param input
 *   the optional ShapeId of the input structure
 * @param output
 *   the optional ShapeId of the output structure
 * @param errors
 *   the ShapeIds of errors this operation can return
 * @see
 *   [[https://zioblocks.com/reference/smithy/#service-shapes Service Shapes]]
 */
final case class OperationShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  input: Option[ShapeId] = None,
  output: Option[ShapeId] = None,
  errors: List[ShapeId] = Nil,
  mixins: List[ShapeId] = Nil
) extends Shape

/**
 * A resource shape representing a RESTful resource with lifecycle operations.
 *
 * @param name
 *   the shape name
 * @param traits
 *   the traits applied to this shape
 * @param identifiers
 *   the resource identifiers mapping names to their target ShapeIds. Being a
 *   `Map`, it does not keep the source order; `prettyPrint` writes the entries
 *   sorted by name.
 * @param create
 *   the optional ShapeId of the create lifecycle operation
 * @param read
 *   the optional ShapeId of the read lifecycle operation
 * @param update
 *   the optional ShapeId of the update lifecycle operation
 * @param delete
 *   the optional ShapeId of the delete lifecycle operation
 * @param list
 *   the optional ShapeId of the list lifecycle operation
 * @param operations
 *   the ShapeIds of non-lifecycle operations bound to this resource
 * @param collectionOperations
 *   the ShapeIds of collection-level operations
 * @param resources
 *   the ShapeIds of child resources
 */
final case class ResourceShape(
  name: String,
  traits: List[TraitApplication] = Nil,
  identifiers: Map[String, ShapeId] = Map.empty,
  create: Option[ShapeId] = None,
  read: Option[ShapeId] = None,
  update: Option[ShapeId] = None,
  delete: Option[ShapeId] = None,
  list: Option[ShapeId] = None,
  operations: List[ShapeId] = Nil,
  collectionOperations: List[ShapeId] = Nil,
  resources: List[ShapeId] = Nil,
  mixins: List[ShapeId] = Nil
) extends Shape

// ---------------------------------------------------------------------------
// Supporting types
// ---------------------------------------------------------------------------

/**
 * Defines a member within a shape (structure field, list element, map
 * key/value, union variant).
 *
 * @param name
 *   the member name
 * @param target
 *   the ShapeId of the target type. The parser gives a target written without a
 *   namespace (`String`) an empty namespace.
 * @param traits
 *   the traits applied to this member
 */
final case class MemberDefinition(
  name: String,
  target: ShapeId,
  traits: List[TraitApplication] = Nil
)

/**
 * Defines a member of a string enum shape.
 *
 * @param name
 *   the enum member name
 * @param value
 *   the optional string value; None when the IDL gives none, in which case
 *   Smithy uses the member name
 * @param traits
 *   the traits applied to this enum member
 */
final case class EnumMember(
  name: String,
  value: Option[String] = None,
  traits: List[TraitApplication] = Nil
)

/**
 * Defines a member of an integer enum shape.
 *
 * @param name
 *   the enum member name
 * @param value
 *   the integer value for this member
 * @param traits
 *   the traits applied to this enum member
 */
final case class IntEnumMember(
  name: String,
  value: Int,
  traits: List[TraitApplication] = Nil
)
