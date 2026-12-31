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

package zio.blocks.schema.json

import zio.blocks.chunk.{Chunk, ChunkBuilder, ChunkMap, NonEmptyChunk}
import zio.blocks.schema._
import zio.blocks.schema.binding._
import zio.blocks.schema.binding.RegisterOffset.RegisterOffset
import zio.blocks.typeid.{Owner, TypeId}

/**
 * Builds the `Reflect` of `Schema.fromJsonSchema`: a structure of
 * [[zio.blocks.schema.DynamicValue]] nodes that its JSON codec decodes. It
 * recognizes, in this order, a string `enum`, `items` (a sequence),
 * `properties` (a record) or `additionalProperties` alone (a map), a nullable
 * `type` or an `anyOf` of a schema and the null schema (built as that schema
 * alone, so `null` does not decode: a known bug), a `oneOf` keyed by case or by
 * a `const` field (a variant), `prefixItems` with `items: false` (a tuple), and
 * a single primitive `type`; anything else accepts any value.
 *
 * A property listed in `required` must be present; any other property may be
 * absent, in which case the rebuilt record leaves it out.
 *
 * Known bugs: `null` does not decode for a nullable type; and a value of a
 * string `enum`, or of a `oneOf` of keyed or `const`-tagged objects, never
 * decodes, because the decoded value loses its case. Other `oneOf` and `enum`
 * schemas fall through to the later shapes, usually any value, which `check`
 * then validates.
 */
private[schema] object JsonSchemaToReflect {

  // A null register value marks an absent optional field; a present JSON null
  // decodes to DynamicValue.Null, which is distinct.
  private[this] val absentFieldValue: DynamicValue = null.asInstanceOf[DynamicValue]

  private[this] def extractTitle(schema: JsonSchema): Option[String] = schema match {
    case obj: JsonSchema.Object => obj.title
    case _                      => None
  }

  private[this] def typeIdFromTitle(title: Option[String]): TypeId[DynamicValue] = title match {
    case Some(name) => TypeId.nominal[DynamicValue](name, Owner.Root)
    case _          => TypeId.of[DynamicValue]
  }

  private[json] sealed trait Shape

  private[json] object Shape {

    /** The primitive type of a [[Primitive]] shape. */
    sealed trait PrimKind

    /** The five primitive kinds. */
    object PrimKind {

      /** A string. */
      case object String extends PrimKind

      /** An integer, decoded as a `BigInt`. */
      case object Integer extends PrimKind

      /** A number, decoded as a `BigDecimal`. */
      case object Number extends PrimKind

      /** A boolean. */
      case object Boolean extends PrimKind

      /** Null, which accepts any value. */
      case object Null extends PrimKind
    }

    /**
     * A primitive `type`, with the length, pattern and range keywords of
     * `schema`.
     */
    case class Primitive(kind: PrimKind, schema: JsonSchema.Object) extends Shape

    /**
     * An object with `properties`; `required` names the fields that must be
     * present, and every other field may be absent.
     */
    case class Record(fields: ChunkMap[String, JsonSchema], required: Set[String], closed: Boolean) extends Shape

    /**
     * An object with only `additionalProperties`, the schema of every value.
     */
    case class MapShape(values: JsonSchema) extends Shape

    /** An array whose elements all follow `items`. */
    case class Sequence(items: JsonSchema) extends Shape

    /** An array of a fixed length, from `prefixItems` with `items: false`. */
    case class Tuple(prefixItems: Chunk[JsonSchema]) extends Shape

    /** A string `enum`. */
    case class Enum(cases: Chunk[String]) extends Shape

    /** A `oneOf` of objects with one property each, the case name. */
    case class KeyVariant(cases: ChunkMap[String, JsonSchema]) extends Shape

    /**
     * A `oneOf` of objects told apart by a `const` property; built as a
     * [[KeyVariant]].
     */
    case class FieldVariant(discriminator: String, cases: ChunkMap[String, JsonSchema]) extends Shape

    /**
     * A nullable type, or an `anyOf` of a schema and the null schema; built as
     * the inner schema alone, so `null` does not decode (a known bug).
     */
    case class OptionOf(inner: JsonSchema) extends Shape

    /** Any value. */
    case object Dynamic extends Shape
  }

  /**
   * Returns the structure that `Schema.fromJsonSchema` wraps, for `jsonSchema`.
   */
  def toReflect(jsonSchema: JsonSchema): Reflect[Binding, DynamicValue] = {
    val shape = analyze(jsonSchema)
    wrapWithValidation(jsonSchema, shape, build(shape, jsonSchema))
  }

  private[json] def analyze(schema: JsonSchema): Shape = schema match {
    case _: JsonSchema.True.type  => Shape.Dynamic
    case _: JsonSchema.False.type => Shape.Dynamic
    case obj: JsonSchema.Object   =>
      analyzeEnum(obj)
        .orElse(analyzeSequence(obj))
        .orElse(analyzeMapOrRecord(obj))
        .orElse(analyzeOption(obj))
        .orElse(analyzeVariant(obj))
        .orElse(analyzeTuple(obj))
        .orElse(analyzePrimitive(obj))
        .getOrElse(Shape.Dynamic)
  }

  private[this] def analyzeEnum(obj: JsonSchema.Object): Option[Shape] =
    obj.`enum` match {
      case Some(values) =>
        val strings = values.collect { case Json.String(s) => s }
        if (strings.length == values.length) new Some(new Shape.Enum(strings))
        else None
      case _ => None
    }

  private[this] def analyzeOption(obj: JsonSchema.Object): Option[Shape] =
    obj.`type` match {
      case Some(SchemaType.Union(types)) if types.length == 2 && types.contains(JsonSchemaType.Null) =>
        types.collectFirst { case jt if jt ne JsonSchemaType.Null => jt } match {
          case Some(jt) =>
            new Some(new Shape.OptionOf(new JsonSchema.Object(`type` = new Some(new SchemaType.Single(jt)))))
          case _ => None
        }
      case _ =>
        obj.anyOf match {
          case Some(schemas) if schemas.length == 2 =>
            val nullSchema   = schemas.find(isNullSchema)
            val otherSchemas = schemas.filterNot(isNullSchema)
            if (nullSchema.isDefined && otherSchemas.length == 1) new Some(new Shape.OptionOf(otherSchemas.head))
            else None
          case _ => None
        }
    }

  private[this] def isNullSchema(schema: JsonSchema): Boolean = schema match {
    case obj: JsonSchema.Object =>
      obj.`type` match {
        case Some(SchemaType.Single(JsonSchemaType.Null)) => true
        case _                                            => false
      }
    case _ => false
  }

  private[this] def analyzeVariant(obj: JsonSchema.Object): Option[Shape] = obj.oneOf match {
    case Some(cases) => analyzeKeyDiscriminatedVariant(cases).orElse(analyzeFieldDiscriminatedVariant(cases))
    case _           => None
  }

  private[this] def analyzeKeyDiscriminatedVariant(cases: NonEmptyChunk[JsonSchema]): Option[Shape.KeyVariant] = {
    val extracted = new ChunkMap.ChunkMapBuilder[String, JsonSchema]
    cases.toChunk.foreach {
      case caseObj: JsonSchema.Object =>
        caseObj.properties match {
          case Some(props) if props.size == 1 =>
            val kv = props.head
            caseObj.required match {
              case Some(req) if req.size == 1 && req.contains(kv._1) => extracted.addOne(kv)
              case _                                                 =>
            }
          case _ =>
        }
      case _ =>
    }
    if (extracted.knownSize != cases.length) None
    else new Some(new Shape.KeyVariant(extracted.result()))
  }

  private[this] def analyzeFieldDiscriminatedVariant(cases: NonEmptyChunk[JsonSchema]): Option[Shape.FieldVariant] = {
    val caseObjects = cases.collect { case obj: JsonSchema.Object => obj }
    if (caseObjects.length != cases.length) return None
    val allConstFields = caseObjects.map { obj =>
      val fields = Set.newBuilder[String]
      obj.properties
        .getOrElse(ChunkMap.empty)
        .foreach {
          case (name, propSchema: JsonSchema.Object) if propSchema.const.isDefined => fields.addOne(name)
          case _                                                                   =>
        }
      fields.result()
    }
    val commonConstFields = allConstFields.reduceOption(_ intersect _).getOrElse(Set.empty)
    commonConstFields.headOption.flatMap { discField =>
      val extracted = new ChunkMap.ChunkMapBuilder[String, JsonSchema]
      caseObjects.foreach { obj =>
        val props = obj.properties.getOrElse(ChunkMap.empty)
        props.get(discField) match {
          case Some(propSchema: JsonSchema.Object) =>
            propSchema.const.foreach {
              case Json.String(caseName) =>
                val bodyProps    = props.removed(discField)
                val bodyRequired = obj.required.map(_ - discField).filter(_.nonEmpty)
                val bodySchema   = JsonSchema.obj(
                  properties = if (bodyProps.nonEmpty) new Some(bodyProps) else None,
                  required = bodyRequired,
                  additionalProperties = obj.additionalProperties
                )
                extracted.add(caseName, bodySchema)
              case _ =>
            }
          case _ =>
        }
      }
      if (extracted.knownSize != cases.length) None
      else new Some(new Shape.FieldVariant(discField, extracted.result()))
    }
  }

  private[this] def analyzeTuple(obj: JsonSchema.Object): Option[Shape] = obj.prefixItems match {
    case Some(items) if obj.items.contains(JsonSchema.False) => new Some(new Shape.Tuple(items))
    case _                                                   => None
  }

  private[this] def analyzeSequence(obj: JsonSchema.Object): Option[Shape] = obj.items match {
    case Some(itemsSchema) if itemsSchema ne JsonSchema.False => new Some(new Shape.Sequence(itemsSchema))
    case _                                                    => None
  }

  private[this] def analyzeMapOrRecord(obj: JsonSchema.Object): Option[Shape] = {
    val hasProperties = obj.properties.exists(_.nonEmpty)
    if (!hasProperties && obj.additionalProperties.isDefined && (obj.additionalProperties.get ne JsonSchema.False)) {
      new Some(new Shape.MapShape(obj.additionalProperties.get))
    } else if (hasProperties) {
      val props    = obj.properties.getOrElse(ChunkMap.empty)
      val required = obj.required.getOrElse(Set.empty)
      val closed   = obj.additionalProperties.contains(JsonSchema.False)
      new Some(new Shape.Record(props, required, closed))
    } else None
  }

  private[this] def analyzePrimitive(obj: JsonSchema.Object): Option[Shape] = obj.`type` match {
    case Some(st) =>
      st match {
        case SchemaType.Single(jst) =>
          new Some(
            new Shape.Primitive(
              jst match {
                case _: JsonSchemaType.String.type  => Shape.PrimKind.String
                case _: JsonSchemaType.Integer.type => Shape.PrimKind.Integer
                case _: JsonSchemaType.Number.type  => Shape.PrimKind.Number
                case _: JsonSchemaType.Boolean.type => Shape.PrimKind.Boolean
                case _: JsonSchemaType.Null.type    => Shape.PrimKind.Null
                case _                              => return None
              },
              obj
            )
          )
        case _ => None
      }
    case _ => None
  }

  private[this] def build(shape: Shape, originalSchema: JsonSchema): Reflect[Binding, DynamicValue] = shape match {
    case p: Shape.Primitive     => buildPrimitive(p.kind, p.schema)
    case r: Shape.Record        => buildRecord(r.fields, r.required, r.closed, extractTitle(originalSchema))
    case ms: Shape.MapShape     => buildMap(ms.values)
    case s: Shape.Sequence      => buildSequence(s.items)
    case t: Shape.Tuple         => buildTuple(t.prefixItems)
    case e: Shape.Enum          => buildEnum(e.cases, extractTitle(originalSchema))
    case kv: Shape.KeyVariant   => buildKeyVariant(kv.cases, extractTitle(originalSchema))
    case fv: Shape.FieldVariant => buildFieldVariant(fv.discriminator, fv.cases, extractTitle(originalSchema))
    case oo: Shape.OptionOf     => toReflect(oo.inner)
    case _                      => Reflect.dynamic[Binding]
  }

  private[this] def buildPrimitive(kind: Shape.PrimKind, schemaObj: JsonSchema.Object): Reflect[Binding, DynamicValue] =
    wrapPrimitive((kind match {
      case _: Shape.PrimKind.String.type  => new PrimitiveType.String(buildStringValidation(schemaObj))
      case _: Shape.PrimKind.Integer.type => new PrimitiveType.BigInt(buildBigIntValidation(schemaObj))
      case _: Shape.PrimKind.Number.type  => new PrimitiveType.BigDecimal(buildBigDecimalValidation(schemaObj))
      case _: Shape.PrimKind.Boolean.type => new PrimitiveType.Boolean(Validation.None)
      case _                              => return Reflect.dynamic[Binding]
    }).asInstanceOf[PrimitiveType[?]])

  private[this] def buildStringValidation(obj: JsonSchema.Object): Validation[String] =
    obj.pattern match { // Pattern takes precedence; length constraints cannot be combined in Validation ADT
      case Some(regex) => Validation.String.Pattern(regex.value)
      case _           =>
        val minLen = obj.minLength.map(_.value)
        val maxLen = obj.maxLength.map(_.value)
        if ((minLen ne None) || (maxLen ne None)) {
          if ((minLen ne None) && (maxLen ne None) && minLen.get == maxLen.get && minLen.get == 1) {
            Validation.String.NonEmpty
          } else new Validation.String.Length(minLen, maxLen)
        } else Validation.None
    }

  private[this] def buildBigIntValidation(obj: JsonSchema.Object): Validation[BigInt] = {
    val min = obj.minimum.orElse(obj.exclusiveMinimum).map(_.toBigInt)
    val max = obj.maximum.orElse(obj.exclusiveMaximum).map(_.toBigInt)
    if (min.isDefined || max.isDefined) new Validation.Numeric.Range(min, max)
    else Validation.None
  }

  private[this] def buildBigDecimalValidation(obj: JsonSchema.Object): Validation[BigDecimal] = {
    val min = obj.minimum.orElse(obj.exclusiveMinimum)
    val max = obj.maximum.orElse(obj.exclusiveMaximum)
    if (min.isDefined || max.isDefined) new Validation.Numeric.Range(min, max)
    else Validation.None
  }

  private[this] def wrapPrimitive[A](primitiveType: PrimitiveType[A]): Reflect[Binding, DynamicValue] = {
    val innerReflect   = new Reflect.Primitive[Binding, A](primitiveType, primitiveType.typeId, primitiveType.binding)
    val wrapperBinding = new Binding.Wrapper[DynamicValue, A](
      wrap = a => primitiveType.toDynamicValue(a),
      unwrap = dv =>
        primitiveType.fromDynamicValue(dv) match {
          case Right(a) => a
          case _        =>
            primitiveType match {
              case _: PrimitiveType.String     => ""
              case _: PrimitiveType.BigInt     => BigInt(0)
              case _: PrimitiveType.BigDecimal => BigDecimal(0)
              case _: PrimitiveType.Boolean    => false
              case _: PrimitiveType.Unit.type  => ()
              case _                           => null.asInstanceOf[A]
            }
        }
    )
    new Reflect.Wrapper(innerReflect, TypeId.of[DynamicValue], wrapperBinding)
  }

  private[this] def buildRecord(
    fields: ChunkMap[String, JsonSchema],
    required: Set[String],
    closed: Boolean,
    title: Option[String]
  ): Reflect[Binding, DynamicValue] = {
    val fieldCount = fields.size
    val fieldTerms = Chunk.from(fields).map { case (fieldName, fieldSchema) =>
      val isRequired   = required.contains(fieldName)
      val fieldReflect =
        if (isRequired) toReflect(fieldSchema)
        else Reflect.dynamic[Binding]
      val fieldModifiers =
        if (isRequired) Nil
        else
          Seq(
            Modifier.config("json.optional", "true"),
            Modifier.config("json.schema", fieldSchema.toJson.print)
          )
      new Term[Binding, DynamicValue, DynamicValue](fieldName, fieldReflect, modifiers = fieldModifiers)
    }
    val fieldEntries   = fields.toArray
    val fieldNames     = fieldEntries.map(_._1)
    val fieldOptionals = fieldEntries.map(kv => !required.contains(kv._1))
    val recordBinding  = new Binding.Record[DynamicValue](
      constructor = new Constructor[DynamicValue] {
        def usedRegisters: RegisterOffset = RegisterOffset(objects = fieldCount)

        def construct(in: Registers, offset: RegisterOffset): DynamicValue = {
          val result = ChunkBuilder.make[(String, DynamicValue)](fieldCount)
          var idx    = 0
          while (idx < fieldCount) {
            var elem = in.getObject(offset + idx).asInstanceOf[DynamicValue]
            if (fieldOptionals(idx)) {
              if (elem ne null) result.addOne((fieldNames(idx), elem))
            } else {
              if (elem eq null) elem = DynamicValue.Null
              result.addOne((fieldNames(idx), elem))
            }
            idx += 1
          }
          new DynamicValue.Record(result.result())
        }
      },
      deconstructor = new Deconstructor[DynamicValue] {
        def usedRegisters: RegisterOffset = RegisterOffset(objects = fieldCount)

        def deconstruct(out: Registers, offset: RegisterOffset, in: DynamicValue): Unit = in match {
          case r: DynamicValue.Record =>
            val fieldMap = r.fields.toMap
            var idx      = 0
            while (idx < fieldCount) {
              val name  = fieldNames(idx)
              val value = fieldMap.getOrElse(name, if (fieldOptionals(idx)) absentFieldValue else DynamicValue.Null)
              out.setObject(offset + idx, value.asInstanceOf[AnyRef])
              idx += 1
            }
          case _ =>
            var idx = 0
            while (idx < fieldCount) {
              val value = if (fieldOptionals(idx)) absentFieldValue else DynamicValue.Null
              out.setObject(offset + idx, value.asInstanceOf[AnyRef])
              idx += 1
            }
        }
      }
    )
    val baseRecord = new Reflect.Record(fieldTerms, typeIdFromTitle(title), recordBinding)
    if (closed) baseRecord
    else baseRecord.modifier(Modifier.config("json.closure", "open"))
  }

  private[this] def buildMap(valuesSchema: JsonSchema): Reflect[Binding, DynamicValue] = {
    val valueReflect   = toReflect(valuesSchema)
    val keyReflect     = Reflect.dynamic[Binding]
    val mapReflect     = Reflect.map[Binding, DynamicValue, DynamicValue](keyReflect, valueReflect)
    val wrapperBinding = new Binding.Wrapper[DynamicValue, Map[DynamicValue, DynamicValue]](
      wrap = map => new DynamicValue.Map(Chunk.from(map)),
      unwrap = {
        case m: DynamicValue.Map => m.entries.toMap
        case _                   => Map.empty
      }
    )
    new Reflect.Wrapper(mapReflect, TypeId.of[DynamicValue], wrapperBinding)
  }

  private[this] def buildSequence(itemsSchema: JsonSchema): Reflect[Binding, DynamicValue] = {
    val elementReflect = toReflect(itemsSchema)
    val seqReflect     = Reflect.chunk[Binding, DynamicValue](elementReflect)
    val wrapperBinding = new Binding.Wrapper[DynamicValue, Chunk[DynamicValue]](
      wrap = chunk => new DynamicValue.Sequence(chunk),
      unwrap = {
        case s: DynamicValue.Sequence => s.elements
        case _                        => Chunk.empty
      }
    )
    new Reflect.Wrapper(seqReflect, TypeId.of[DynamicValue], wrapperBinding)
  }

  private[this] def buildTuple(prefixItems: Chunk[JsonSchema]): Reflect[Binding, DynamicValue] = {
    val fieldTerms = prefixItems.map {
      var idx = 0
      schema =>
        idx += 1
        new Term[Binding, DynamicValue, DynamicValue](s"_$idx", toReflect(schema))
    }
    val tupleSize     = fieldTerms.length
    val recordBinding = new Binding.Record[DynamicValue](
      constructor = new Constructor[DynamicValue] {
        def usedRegisters: RegisterOffset = RegisterOffset(objects = tupleSize)

        def construct(in: Registers, offset: RegisterOffset): DynamicValue = {
          val elems = new Array[DynamicValue](tupleSize)
          var idx   = 0
          while (idx < tupleSize) {
            var elem = in.getObject(offset + idx).asInstanceOf[DynamicValue]
            if (elem eq null) elem = DynamicValue.Null
            elems(idx) = elem
            idx += 1
          }
          new DynamicValue.Sequence(Chunk.fromArray(elems))
        }
      },
      deconstructor = new Deconstructor[DynamicValue] {
        def usedRegisters: RegisterOffset = RegisterOffset(objects = tupleSize)

        def deconstruct(out: Registers, offset: RegisterOffset, in: DynamicValue): Unit = in match {
          case DynamicValue.Sequence(elements) =>
            var idx = 0
            while (idx < tupleSize) {
              val elem =
                if (idx < elements.length) elements(idx)
                else DynamicValue.Null
              out.setObject(offset + idx, elem.asInstanceOf[AnyRef])
              idx += 1
            }
          case _ =>
            var idx = 0
            while (idx < tupleSize) {
              out.setObject(offset + idx, DynamicValue.Null.asInstanceOf[AnyRef])
              idx += 1
            }
        }
      }
    )
    new Reflect.Record[Binding, DynamicValue](fieldTerms, TypeId.of[DynamicValue], recordBinding)
  }

  private[this] def buildEnum(cases: Chunk[String], title: Option[String]): Reflect[Binding, DynamicValue] = {
    val caseTerms = cases.map { caseName =>
      val emptyRecordBinding = new Binding.Record[DynamicValue](
        constructor = new Constructor[DynamicValue] {
          def usedRegisters: RegisterOffset                                  = 0L
          def construct(in: Registers, offset: RegisterOffset): DynamicValue = new DynamicValue.Record(Chunk.empty)
        },
        deconstructor = new Deconstructor[DynamicValue] {
          def usedRegisters: RegisterOffset                                               = 0L
          def deconstruct(out: Registers, offset: RegisterOffset, in: DynamicValue): Unit = ()
        }
      )
      val caseReflect =
        new Reflect.Record[Binding, DynamicValue](Chunk.empty, TypeId.of[DynamicValue], emptyRecordBinding)
      new Term[Binding, DynamicValue, DynamicValue](caseName, caseReflect)
    }
    val caseNames      = cases.toArray
    val variantBinding = new Binding.Variant[DynamicValue](
      discriminator = new Discriminator[DynamicValue] {
        def discriminate(a: DynamicValue): Int = a match {
          case v: DynamicValue.Variant =>
            val idx = caseNames.indexOf(v.caseNameValue)
            if (idx >= 0) idx else 0
          case _ => 0
        }
      },
      matchers = new Matchers[DynamicValue](
        Chunk.fromArray(caseNames.map { cn =>
          new Matcher[DynamicValue] {
            override def downcastOrNull(any: Any): DynamicValue = any match {
              case v: DynamicValue.Variant if v.caseNameValue == cn => v
              case _                                                => null.asInstanceOf[DynamicValue]
            }
          }
        })
      )
    )
    new Reflect.Variant(caseTerms, typeIdFromTitle(title), variantBinding)
  }

  private[this] def buildKeyVariant(
    cases: ChunkMap[String, JsonSchema],
    title: Option[String]
  ): Reflect[Binding, DynamicValue] = {
    val caseTerms = Chunk.fromArray {
      val caseNames = cases.keysChunk
      val schemas   = cases.valuesChunk
      val len       = cases.size
      val arr       = new Array[Term[Binding, DynamicValue, DynamicValue]](len)
      var idx       = 0
      while (idx < len) {
        arr(idx) = new Term[Binding, DynamicValue, DynamicValue](caseNames(idx), toReflect(schemas(idx)))
        idx += 1
      }
      arr
    }
    val caseNames      = cases.keysChunk.toArray
    val variantBinding = new Binding.Variant[DynamicValue](
      discriminator = new Discriminator[DynamicValue] {
        def discriminate(a: DynamicValue): Int = a match {
          case v: DynamicValue.Variant =>
            val idx = caseNames.indexOf(v.caseNameValue)
            if (idx >= 0) idx else 0
          case _ => 0
        }
      },
      matchers = new Matchers[DynamicValue](
        Chunk.fromArray(caseNames.map { cn =>
          new Matcher[DynamicValue] {
            override def downcastOrNull(any: Any): DynamicValue = any match {
              case v: DynamicValue.Variant if v.caseNameValue == cn => v
              case _                                                => null.asInstanceOf[DynamicValue]
            }
          }
        })
      )
    )
    new Reflect.Variant(caseTerms, typeIdFromTitle(title), variantBinding)
  }

  private[this] def buildFieldVariant(
    @scala.annotation.unused discriminator: String,
    cases: ChunkMap[String, JsonSchema],
    title: Option[String]
  ): Reflect[Binding, DynamicValue] = buildKeyVariant(cases, title)

  private[this] def wrapWithValidation(
    @scala.annotation.unused schema: JsonSchema,
    shape: Shape,
    built: Reflect[Binding, DynamicValue]
  ): Reflect[Binding, DynamicValue] = shape match {
    case t: Shape.Tuple => wrapTupleWithValidation(t.prefixItems.length, built)
    case _              => built
  }

  private[this] def wrapTupleWithValidation(
    expectedLength: Int,
    inner: Reflect[Binding, DynamicValue]
  ): Reflect[Binding, DynamicValue] =
    new Reflect.Wrapper[Binding, DynamicValue, DynamicValue](
      wrapped = inner,
      typeId = TypeId.of[DynamicValue],
      wrapperBinding = new Binding.Wrapper[DynamicValue, DynamicValue](
        wrap = dv => {
          validateTuple(dv, expectedLength) match {
            case Some(error) => throw error
            case _           => dv
          }
        },
        unwrap = dv => dv
      )
    )

  private[this] def validateTuple(dv: DynamicValue, expectedLength: Int): Option[SchemaError] = dv match {
    case DynamicValue.Sequence(elements) =>
      val len = elements.length
      if (len == expectedLength) None
      else new Some(SchemaError.expectationMismatch(Nil, s"Expected tuple of length $expectedLength, got $len"))
    case _ => new Some(SchemaError.expectationMismatch(Nil, "Expected a sequence (tuple)"))
  }
}
