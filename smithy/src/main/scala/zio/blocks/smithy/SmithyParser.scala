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
 * Parser for Smithy IDL (Interface Definition Language) text;
 * `SmithyModel.parse` calls it.
 *
 * Parses a Smithy IDL text string into a `SmithyModel` AST. The parser handles
 * version declarations (any version string), metadata, namespaces, use and
 * apply statements, shape definitions (simple, aggregate, enum, service), trait
 * applications, documentation comments, mixins (recorded on `Shape#mixins`),
 * member default values (desugared to `@default`), resource and mixin target
 * elision, inline operation input and output, text blocks and
 * `$operationInputSuffix` / `$operationOutputSuffix` control statements. A bare
 * trait name resolves through `use` statements, then the model namespace, then
 * `smithy.api`. Unknown string escapes are rejected. `set` shapes and Smithy
 * 2.1 inline collection declarations are rejected.
 */
private[smithy] object SmithyParser {

  /**
   * Parses a Smithy IDL string into a `SmithyModel`.
   *
   * @param input
   *   the complete Smithy IDL text to parse
   * @return
   *   `Right(SmithyModel)` on success, or `Left(SmithyError)` describing the
   *   parse failure with location information
   */
  def parse(input: String): Either[SmithyError, SmithyModel] = {
    val parser = new SmithyParserState(input)
    parser.parseModel()
  }

  private val simpleShapeKeywords: Set[String] = Set(
    "blob",
    "boolean",
    "string",
    "byte",
    "short",
    "integer",
    "long",
    "float",
    "double",
    "bigInteger",
    "bigDecimal",
    "timestamp",
    "document"
  )

  private val aggregateShapeKeywords: Set[String] = Set(
    "structure",
    "union",
    "list",
    "map"
  )

  private val enumShapeKeywords: Set[String] = Set(
    "enum",
    "intEnum"
  )

  private val serviceShapeKeywords: Set[String] = Set(
    "service",
    "operation",
    "resource"
  )

  /**
   * Maximum nesting depth for node values (arrays, objects and trait values).
   * Deeper input returns a typed parse error instead of overflowing the stack.
   */
  private val MaxNodeNestingDepth: Int = 100

  private val BareTraitNamespace = "\u0000bare"
  private val ElidedNamespace    = "\u0000elided"

  private class SmithyParserState(input: String) {
    import scala.collection.mutable.ListBuffer

    private var pos: Int                      = 0
    private var line: Int                     = 1
    private var column: Int                   = 1
    private var operationInputSuffix: String  = "Input"
    private var operationOutputSuffix: String = "Output"
    private val useByName                     = scala.collection.mutable.Map.empty[String, ShapeId]
    private val forResources                  = scala.collection.mutable.Map.empty[String, ShapeId]
    private val elisionLocations              = scala.collection.mutable.Map.empty[(String, String), (Int, Int)]

    def parseModel(): Either[SmithyError, SmithyModel] =
      try {
        skipWsAndComments()

        val version = parseVersion() match {
          case Right(v)  => v
          case Left(err) => return Left(err)
        }

        skipWsAndComments()

        // Parse optional control statements that affect inline input/output naming.
        while (lookingAt("$operationInputSuffix") || lookingAt("$operationOutputSuffix")) {
          val isInput = lookingAt("$operationInputSuffix")
          expectString(if (isInput) "$operationInputSuffix" else "$operationOutputSuffix")
          skipWsInline()
          expectChar(':')
          skipWsInline()
          readQuotedString() match {
            case Right(v)  => if (isInput) operationInputSuffix = v else operationOutputSuffix = v
            case Left(err) => return Left(err)
          }
          skipWsAndComments()
        }

        var metadata      = Map.empty[String, NodeValue]
        var namespace     = ""
        val useStatements = ListBuffer.empty[ShapeId]

        // Parse metadata that appears before namespace
        while (lookingAt("metadata")) {
          parseMetadataEntry() match {
            case Right((k, v)) => metadata = metadata + (k -> v)
            case Left(err)     => return Left(err)
          }
          skipWsAndComments()
        }

        // Parse namespace (required)
        if (!lookingAt("namespace")) {
          return Left(error("Expected 'namespace' declaration"))
        }
        parseNamespace() match {
          case Right(ns) => namespace = ns
          case Left(err) => return Left(err)
        }

        skipWsAndComments()

        // Parse remaining metadata and use statements
        while (lookingAt("metadata") || lookingAt("use")) {
          if (lookingAt("metadata")) {
            parseMetadataEntry() match {
              case Right((k, v)) => metadata = metadata + (k -> v)
              case Left(err)     => return Left(err)
            }
          } else {
            parseUseStatement() match {
              case Right(id) =>
                useStatements += id
                useByName += (id.name -> id)
              case Left(err) => return Left(err)
            }
          }
          skipWsAndComments()
        }

        // Parse shapes and apply statements
        val shapes          = ListBuffer.empty[ShapeDefinition]
        val applyStatements = ListBuffer.empty[ApplyStatement]
        while (!atEnd) {
          skipWsAndComments()
          if (!atEnd) {
            if (lookingAt("apply")) {
              parseApplyStatement() match {
                case Right(as) => applyStatements += as
                case Left(err) => return Left(err)
              }
            } else {
              parseShapeStatement() match {
                case Right(defs) => shapes ++= defs
                case Left(err)   => return Left(err)
              }
            }
            skipWsAndComments()
          }
        }

        resolveModel(shapes.toList, applyStatements.toList, namespace) match {
          case Right((resolvedShapes, resolvedApplies)) =>
            Right(
              SmithyModel(version, namespace, useStatements.toList, metadata, resolvedShapes, resolvedApplies)
            )
          case Left(err) => Left(err)
        }
      } catch {
        case e: SmithyParseException =>
          Left(SmithyError.ParseError(e.getMessage, e.line, e.column, None))
      }

    private def resolveModel(
      shapes: List[ShapeDefinition],
      applyStatements: List[ApplyStatement],
      namespace: String
    ): Either[SmithyError, (List[ShapeDefinition], List[ApplyStatement])] = {
      val localNames = shapes.map(_.name).toSet

      def resolveTrait(t: TraitApplication): TraitApplication =
        if (t.id.namespace == BareTraitNamespace) {
          val ns = if (localNames.contains(t.id.name)) namespace else "smithy.api"
          t.copy(id = ShapeId(ns, t.id.name))
        } else t

      def resolveTraits(ts: List[TraitApplication]): List[TraitApplication] = ts.map(resolveTrait)

      def shapeTraits(shape: Shape): Shape = shape match {
        case s: BlobShape       => s.copy(traits = resolveTraits(s.traits))
        case s: BooleanShape    => s.copy(traits = resolveTraits(s.traits))
        case s: StringShape     => s.copy(traits = resolveTraits(s.traits))
        case s: ByteShape       => s.copy(traits = resolveTraits(s.traits))
        case s: ShortShape      => s.copy(traits = resolveTraits(s.traits))
        case s: IntegerShape    => s.copy(traits = resolveTraits(s.traits))
        case s: LongShape       => s.copy(traits = resolveTraits(s.traits))
        case s: FloatShape      => s.copy(traits = resolveTraits(s.traits))
        case s: DoubleShape     => s.copy(traits = resolveTraits(s.traits))
        case s: BigIntegerShape => s.copy(traits = resolveTraits(s.traits))
        case s: BigDecimalShape => s.copy(traits = resolveTraits(s.traits))
        case s: TimestampShape  => s.copy(traits = resolveTraits(s.traits))
        case s: DocumentShape   => s.copy(traits = resolveTraits(s.traits))
        case s: EnumShape       =>
          s.copy(
            traits = resolveTraits(s.traits),
            members = s.members.map(m => m.copy(traits = resolveTraits(m.traits)))
          )
        case s: IntEnumShape =>
          s.copy(
            traits = resolveTraits(s.traits),
            members = s.members.map(m => m.copy(traits = resolveTraits(m.traits)))
          )
        case s: ListShape      => s.copy(traits = resolveTraits(s.traits))
        case s: MapShape       => s.copy(traits = resolveTraits(s.traits))
        case s: StructureShape => s.copy(traits = resolveTraits(s.traits))
        case s: UnionShape     => s.copy(traits = resolveTraits(s.traits))
        case s: ServiceShape   => s.copy(traits = resolveTraits(s.traits))
        case s: OperationShape => s.copy(traits = resolveTraits(s.traits))
        case s: ResourceShape  => s.copy(traits = resolveTraits(s.traits))
      }

      def membersOf(shape: Shape): List[MemberDefinition] = shape match {
        case s: StructureShape => s.members
        case s: UnionShape     => s.members
        case s: ListShape      => List(s.member)
        case s: MapShape       => List(s.key, s.value)
        case _                 => Nil
      }

      def withMembers(shape: Shape, members: List[MemberDefinition]): Shape = shape match {
        case s: StructureShape => s.copy(members = members)
        case s: UnionShape     => s.copy(members = members)
        case s: ListShape      => members.headOption.fold(s)(m => s.copy(member = m))
        case s: MapShape       =>
          (members.headOption, members.lift(1)) match {
            case (Some(k), Some(v)) => s.copy(key = k, value = v)
            case _                  => s
          }
        case other => other
      }

      val shapeByName: Map[String, ShapeDefinition] = shapes.map(sd => sd.name -> sd).toMap

      def targetOf(
        sd: ShapeDefinition,
        memberName: String,
        visited: Set[(String, String)]
      ): Option[ShapeId] = {
        val key = (sd.name, memberName)
        if (visited.contains(key)) None
        else {
          val fromResource = forResources.get(sd.name).flatMap { resourceId =>
            shapeByName.get(resourceId.name).flatMap { resourceDef =>
              resourceDef.shape match {
                case r: ResourceShape => r.identifiers.get(memberName)
                case _                => None
              }
            }
          }
          fromResource.orElse {
            sd.shape.mixins.iterator.flatMap { mixinId =>
              shapeByName.get(mixinId.name).iterator.flatMap { mixinDef =>
                membersOf(mixinDef.shape).find(_.name == memberName).flatMap { mixinMember =>
                  if (mixinMember.target.namespace == ElidedNamespace)
                    targetOf(mixinDef, mixinMember.target.name, visited + key)
                  else Some(mixinMember.target)
                }
              }
            }.toList.headOption
          }
        }
      }

      def resolveShape(sd: ShapeDefinition): Either[SmithyError, ShapeDefinition] = {
        var failure: Option[SmithyError] = None
        val resolvedMembers              = membersOf(sd.shape).map { member =>
          val target =
            if (member.target.namespace == ElidedNamespace) {
              targetOf(sd, member.target.name, Set.empty) match {
                case Some(resolved) => resolved
                case None           =>
                  val (errLine, errColumn) = elisionLocations.getOrElse((sd.name, member.name), (1, 1))
                  if (failure.isEmpty)
                    failure = Some(
                      SmithyError.ParseError(
                        s"Unresolved elided member '${member.name}' in shape '${sd.name}'",
                        errLine,
                        errColumn,
                        None
                      )
                    )
                  member.target
              }
            } else member.target
          member.copy(target = target, traits = resolveTraits(member.traits))
        }
        failure match {
          case Some(err) => Left(err)
          case None      => Right(sd.copy(shape = shapeTraits(withMembers(sd.shape, resolvedMembers))))
        }
      }

      val resolvedShapes               = ListBuffer.empty[ShapeDefinition]
      var failure: Option[SmithyError] = None
      var idx                          = 0
      while (idx < shapes.length && failure.isEmpty) {
        resolveShape(shapes(idx)) match {
          case Right(resolved) => resolvedShapes += resolved
          case Left(err)       => failure = Some(err)
        }
        idx += 1
      }
      failure match {
        case Some(err) => Left(err)
        case None      =>
          val resolvedApplies = applyStatements.map(a => a.copy(traits = resolveTraits(a.traits)))
          Right((resolvedShapes.toList, resolvedApplies))
      }
    }

    // -----------------------------------------------------------------------
    // Control section parsers
    // -----------------------------------------------------------------------

    private def parseVersion(): Either[SmithyError, String] = {
      if (!lookingAt("$version")) {
        return Left(error("Expected '$version' declaration"))
      }
      expectString("$version")
      skipWsInline()
      expectChar(':')
      skipWsInline()
      readQuotedString() match {
        case Right(v)  => Right(v)
        case Left(err) => Left(err)
      }
    }

    private def parseNamespace(): Either[SmithyError, String] = {
      expectString("namespace")
      skipWsInline()
      val ns = readNamespaceId()
      if (ns.isEmpty) Left(error("Expected namespace identifier"))
      else Right(ns)
    }

    private def parseUseStatement(): Either[SmithyError, ShapeId] = {
      expectString("use")
      skipWsInline()
      val fullId = readAbsoluteShapeId()
      if (fullId.isEmpty) return Left(error("Expected shape ID after 'use'"))
      val hashIdx = fullId.indexOf('#')
      if (hashIdx < 0) return Left(error("Use statement must contain '#', got: " + fullId))
      val ns   = fullId.substring(0, hashIdx)
      val name = fullId.substring(hashIdx + 1)
      if (ns.isEmpty || name.isEmpty) return Left(error("Invalid shape ID in use statement: " + fullId))
      Right(ShapeId(ns, name))
    }

    private def parseMetadataEntry(): Either[SmithyError, (String, NodeValue)] = {
      expectString("metadata")
      skipWsInline()
      val key =
        if (!atEnd && peekChar() == '"') {
          readQuotedString() match {
            case Right(k)  => k
            case Left(err) => return Left(err)
          }
        } else {
          val k = readIdentifier()
          if (k.isEmpty) return Left(error("Expected metadata key"))
          k
        }
      skipWsInline()
      expectChar('=')
      skipWsInline()
      parseNodeValue() match {
        case Right(v)  => Right((key, v))
        case Left(err) => Left(err)
      }
    }

    // -----------------------------------------------------------------------
    // Shape parsing
    // -----------------------------------------------------------------------

    private def parseShapeStatement(): Either[SmithyError, List[ShapeDefinition]] = {
      // Collect trait applications (including doc comments)
      val traits = collectTraits() match {
        case Right(ts) => ts
        case Left(err) => return Left(err)
      }

      skipWsAndComments()

      // Now expect a shape keyword
      val keyword = readIdentifier()
      if (keyword.isEmpty) return Left(error("Expected shape keyword"))
      if (keyword == "set")
        return Left(error("set shapes are not supported; use list with uniqueItems"))

      skipWsInline()
      val shapeName = readIdentifier()
      if (shapeName.isEmpty) return Left(error("Expected shape name after '" + keyword + "'"))

      if (simpleShapeKeywords.contains(keyword)) {
        parseOptionalMixins() match {
          case Right(mixins) =>
            val shape = createSimpleShape(keyword, shapeName, traits, mixins)
            Right(List(ShapeDefinition(shapeName, shape)))
          case Left(err) => Left(err)
        }
      } else if (aggregateShapeKeywords.contains(keyword)) {
        parseAggregateShape(keyword, shapeName, traits).map(List(_))
      } else if (enumShapeKeywords.contains(keyword)) {
        parseEnumShape(keyword, shapeName, traits).map(List(_))
      } else if (serviceShapeKeywords.contains(keyword)) {
        parseServiceShape(keyword, shapeName, traits)
      } else {
        Left(
          error("Unexpected keyword: " + keyword)
        )
      }
    }

    private def parseOptionalMixins(): Either[SmithyError, List[ShapeId]] = {
      skipWsAndComments()
      if (!lookingAt("with")) Right(Nil)
      else {
        expectString("with")
        skipWsAndComments()
        if (atEnd || peekChar() != '[') return Left(error("Expected '[' after 'with'"))
        advance() // [
        skipWsAndComments()
        val mixins = ListBuffer.empty[ShapeId]
        while (!atEnd && peekChar() != ']') {
          val target = readShapeTarget()
          if (target.isEmpty) return Left(error("Expected shape ID in mixin list"))
          mixins += parseTargetShapeId(target)
          skipWsAndComments()
          if (!atEnd && peekChar() == ',') {
            advance()
            skipWsAndComments()
          }
        }
        if (atEnd) return Left(error("Unterminated mixin list"))
        advance() // ]
        if (mixins.isEmpty) Left(error("Mixin list cannot be empty"))
        else Right(mixins.toList)
      }
    }

    private def parseOptionalForResource(): Either[SmithyError, Option[ShapeId]] = {
      skipWsAndComments()
      if (!lookingAt("for")) Right(None)
      else {
        expectString("for")
        skipWsInline()
        val target = readShapeTarget()
        if (target.isEmpty) Left(error("Expected shape ID after 'for'"))
        else Right(Some(parseTargetShapeId(target)))
      }
    }

    private def parseOptionalValueAssignment(): Either[SmithyError, Option[NodeValue]] = {
      skipWsInline()
      if (!atEnd && peekChar() == '=') {
        advance()
        skipWsAndComments()
        parseNodeValue().map(Some(_))
      } else Right(None)
    }

    // -----------------------------------------------------------------------
    // Apply statement parsing
    // -----------------------------------------------------------------------

    private def parseApplyStatement(): Either[SmithyError, ApplyStatement] = {
      expectString("apply")
      skipWsInline()
      val target = readApplyTarget()
      if (target.isEmpty) return Left(error("Expected shape name after 'apply'"))
      skipWsInline()
      val traits = collectTraits() match {
        case Right(ts) => ts
        case Left(err) => return Left(err)
      }
      if (traits.isEmpty) return Left(error("Expected at least one trait after 'apply " + target + "'"))
      Right(ApplyStatement(target, traits))
    }

    // -----------------------------------------------------------------------
    // Aggregate shape parsing
    // -----------------------------------------------------------------------

    private def parseAggregateShape(
      keyword: String,
      name: String,
      traits: List[TraitApplication]
    ): Either[SmithyError, ShapeDefinition] = {
      val forResource = parseOptionalForResource() match {
        case Right(v)  => v
        case Left(err) => return Left(err)
      }
      val mixins = parseOptionalMixins() match {
        case Right(v)  => v
        case Left(err) => return Left(err)
      }
      forResource.foreach(resource => forResources += (name -> resource))

      skipWsAndComments()
      expectChar('{')
      skipWsAndComments()

      keyword match {
        case "structure" =>
          parseMemberDefinitions(name) match {
            case Right(members) =>
              expectChar('}')
              Right(ShapeDefinition(name, StructureShape(name, traits, members, mixins)))
            case Left(err) => Left(err)
          }
        case "union" =>
          parseMemberDefinitions(name) match {
            case Right(members) =>
              expectChar('}')
              Right(ShapeDefinition(name, UnionShape(name, traits, members, mixins)))
            case Left(err) => Left(err)
          }
        case "list" =>
          parseMemberDefinitions(name) match {
            case Right(members) =>
              expectChar('}')
              members.find(_.name == "member") match {
                case Some(member) => Right(ShapeDefinition(name, ListShape(name, traits, member, mixins)))
                case None         => Left(error("List shape '" + name + "' must have a 'member' definition"))
              }
            case Left(err) => Left(err)
          }
        case "map" =>
          parseMemberDefinitions(name) match {
            case Right(members) =>
              expectChar('}')
              (members.find(_.name == "key"), members.find(_.name == "value")) match {
                case (Some(key), Some(value)) =>
                  Right(ShapeDefinition(name, MapShape(name, traits, key, value, mixins)))
                case (None, _) =>
                  Left(error("Map shape '" + name + "' must have a 'key' definition"))
                case (_, None) =>
                  Left(error("Map shape '" + name + "' must have a 'value' definition"))
              }
            case Left(err) => Left(err)
          }
        case _ => Left(error("Unknown aggregate keyword: " + keyword))
      }
    }

    private def parseMemberDefinitions(shapeName: String): Either[SmithyError, List[MemberDefinition]] = {
      val members = ListBuffer.empty[MemberDefinition]
      while (!atEnd && peekChar() != '}') {
        skipWsAndComments()
        if (!atEnd && peekChar() == '}') {
          // done
        } else {
          // Collect member traits
          val memberTraits = collectTraits() match {
            case Right(ts) => ts
            case Left(err) => return Left(err)
          }
          skipWsAndComments()
          if (!atEnd && peekChar() != '}') {
            val (memberName, target) = if (peekChar() == '$') {
              val elisionLine = line
              val elisionCol  = column
              advance()
              val elidedName = readIdentifier()
              if (elidedName.isEmpty) return Left(error("Expected member name after '$'"))
              elisionLocations += ((shapeName, elidedName) -> (elisionLine, elisionCol))
              (elidedName, ShapeId(ElidedNamespace, elidedName))
            } else {
              val name = readIdentifier()
              if (name.isEmpty) return Left(error("Expected member name"))
              skipWsInline()
              expectChar(':')
              skipWsAndComments()
              val targetStr = readShapeTarget()
              if (targetStr.isEmpty) return Left(error("Expected target shape for member '" + name + "'"))
              (name, parseTargetShapeId(targetStr))
            }
            val defaultValue = parseOptionalValueAssignment() match {
              case Right(v)  => v
              case Left(err) => return Left(err)
            }
            val traitsWithDefault = defaultValue.fold(memberTraits) { v =>
              memberTraits :+ TraitApplication(ShapeId("smithy.api", "default"), Some(v))
            }
            members += MemberDefinition(memberName, target, traitsWithDefault)
            skipWsInline()
            // Skip optional comma
            if (!atEnd && peekChar() == ',') advance()
          }
        }
        skipWsAndComments()
      }
      Right(members.toList)
    }

    private def readShapeTarget(): String = {
      // Reads a shape target: either a simple name or namespace#name
      val sb    = new StringBuilder
      val first = readIdentifier()
      if (first.isEmpty) return ""
      sb.append(first)
      // Check for dots (namespace) or hash (absolute)
      while (!atEnd && (peekChar() == '.' || peekChar() == '#')) {
        sb.append(advance())
        val next = readIdentifier()
        sb.append(next)
      }
      sb.toString
    }

    private def parseTargetShapeId(s: String): ShapeId = {
      val hashIdx = s.indexOf('#')
      if (hashIdx >= 0) {
        ShapeId(s.substring(0, hashIdx), s.substring(hashIdx + 1))
      } else {
        // Relative name — store with empty namespace
        ShapeId("", s)
      }
    }

    // -----------------------------------------------------------------------
    // Enum shape parsing
    // -----------------------------------------------------------------------

    private def parseEnumShape(
      keyword: String,
      name: String,
      traits: List[TraitApplication]
    ): Either[SmithyError, ShapeDefinition] = {
      val mixins = parseOptionalMixins() match {
        case Right(v)  => v
        case Left(err) => return Left(err)
      }
      skipWsAndComments()
      expectChar('{')
      skipWsAndComments()

      keyword match {
        case "enum" =>
          parseEnumMembers() match {
            case Right(members) =>
              expectChar('}')
              Right(ShapeDefinition(name, EnumShape(name, traits, members, mixins)))
            case Left(err) => Left(err)
          }
        case "intEnum" =>
          parseIntEnumMembers() match {
            case Right(members) =>
              expectChar('}')
              Right(ShapeDefinition(name, IntEnumShape(name, traits, members, mixins)))
            case Left(err) => Left(err)
          }
        case _ => Left(error("Unknown enum keyword: " + keyword))
      }
    }

    private def parseEnumMembers(): Either[SmithyError, List[EnumMember]] = {
      val members = ListBuffer.empty[EnumMember]
      while (!atEnd && peekChar() != '}') {
        skipWsAndComments()
        if (!atEnd && peekChar() == '}') {
          // done
        } else {
          val memberTraits = collectTraits() match {
            case Right(ts) => ts
            case Left(err) => return Left(err)
          }
          skipWsAndComments()
          if (!atEnd && peekChar() != '}') {
            val memberName = readIdentifier()
            if (memberName.isEmpty) return Left(error("Expected enum member name"))
            skipWsInline()
            // Optional = "value"
            val value = if (!atEnd && peekChar() == '=') {
              advance()
              skipWsInline()
              readQuotedString() match {
                case Right(v)  => Some(v)
                case Left(err) => return Left(err)
              }
            } else {
              None
            }
            members += EnumMember(memberName, value, memberTraits)
            skipWsInline()
            if (!atEnd && peekChar() == ',') advance()
          }
        }
        skipWsAndComments()
      }
      Right(members.toList)
    }

    private def parseIntEnumMembers(): Either[SmithyError, List[IntEnumMember]] = {
      val members = ListBuffer.empty[IntEnumMember]
      while (!atEnd && peekChar() != '}') {
        skipWsAndComments()
        if (!atEnd && peekChar() == '}') {
          // done
        } else {
          val memberTraits = collectTraits() match {
            case Right(ts) => ts
            case Left(err) => return Left(err)
          }
          skipWsAndComments()
          if (!atEnd && peekChar() != '}') {
            val memberName = readIdentifier()
            if (memberName.isEmpty) return Left(error("Expected intEnum member name"))
            skipWsInline()
            expectChar('=')
            skipWsInline()
            readNumber() match {
              case Right(v) =>
                if (!v.isWhole) return Left(error("intEnum value must be a whole number, got: " + v))
                if (!v.isValidInt) return Left(error("intEnum value out of Int range: " + v))
                members += IntEnumMember(memberName, v.toInt, memberTraits)
              case Left(err) => return Left(err)
            }
            skipWsInline()
            if (!atEnd && peekChar() == ',') advance()
          }
        }
        skipWsAndComments()
      }
      Right(members.toList)
    }

    // -----------------------------------------------------------------------
    // Service shape parsing
    // -----------------------------------------------------------------------

    private def parseServiceShape(
      keyword: String,
      name: String,
      traits: List[TraitApplication]
    ): Either[SmithyError, List[ShapeDefinition]] = {
      val mixins = parseOptionalMixins() match {
        case Right(v)  => v
        case Left(err) => return Left(err)
      }
      skipWsAndComments()
      expectChar('{')
      skipWsAndComments()

      keyword match {
        case "service"   => parseServiceBody(name, traits, mixins).map(List(_))
        case "operation" => parseOperationBody(name, traits, mixins)
        case "resource"  => parseResourceBody(name, traits, mixins).map(List(_))
        case _           => Left(error("Unknown service keyword: " + keyword))
      }
    }

    private def parseServiceBody(
      name: String,
      traits: List[TraitApplication],
      mixins: List[ShapeId]
    ): Either[SmithyError, ShapeDefinition] = {
      var version: Option[String]   = None
      var operations: List[ShapeId] = Nil
      var resources: List[ShapeId]  = Nil
      var errors: List[ShapeId]     = Nil

      while (!atEnd && peekChar() != '}') {
        skipWsAndComments()
        if (!atEnd && peekChar() != '}') {
          val key = readIdentifier()
          if (key.isEmpty) return Left(error("Expected service property name"))
          skipWsInline()
          expectChar(':')
          skipWsInline()
          key match {
            case "version" =>
              readQuotedString() match {
                case Right(v)  => version = Some(v)
                case Left(err) => return Left(err)
              }
            case "operations" =>
              parseShapeIdList() match {
                case Right(ids) => operations = ids
                case Left(err)  => return Left(err)
              }
            case "resources" =>
              parseShapeIdList() match {
                case Right(ids) => resources = ids
                case Left(err)  => return Left(err)
              }
            case "errors" =>
              parseShapeIdList() match {
                case Right(ids) => errors = ids
                case Left(err)  => return Left(err)
              }
            case other => return Left(error("Unknown service property: " + other))
          }
          skipWsInline()
          if (!atEnd && peekChar() == ',') advance()
        }
        skipWsAndComments()
      }
      expectChar('}')
      Right(ShapeDefinition(name, ServiceShape(name, traits, version, operations, resources, errors, mixins)))
    }

    private def parseOperationBody(
      name: String,
      traits: List[TraitApplication],
      mixins: List[ShapeId]
    ): Either[SmithyError, List[ShapeDefinition]] = {
      var input: Option[ShapeId]  = None
      var output: Option[ShapeId] = None
      var errors: List[ShapeId]   = Nil
      val generated               = ListBuffer.empty[ShapeDefinition]

      while (!atEnd && peekChar() != '}') {
        skipWsAndComments()
        if (!atEnd && peekChar() != '}') {
          val key = readIdentifier()
          if (key.isEmpty) return Left(error("Expected operation property name"))
          skipWsInline()
          expectChar(':')
          skipWsInline()
          key match {
            case "input" =>
              if (!atEnd && peekChar() == '=') {
                advance()
                skipWsAndComments()
                parseInlineAggregateShape(name + operationInputSuffix, "input") match {
                  case Right(sd) =>
                    generated += sd
                    input = Some(ShapeId("", sd.name))
                  case Left(err) => return Left(err)
                }
              } else {
                val target = readShapeTarget()
                if (target.isEmpty) return Left(error("Expected target for 'input'"))
                input = Some(parseTargetShapeId(target))
              }
            case "output" =>
              if (!atEnd && peekChar() == '=') {
                advance()
                skipWsAndComments()
                parseInlineAggregateShape(name + operationOutputSuffix, "output") match {
                  case Right(sd) =>
                    generated += sd
                    output = Some(ShapeId("", sd.name))
                  case Left(err) => return Left(err)
                }
              } else {
                val target = readShapeTarget()
                if (target.isEmpty) return Left(error("Expected target for 'output'"))
                output = Some(parseTargetShapeId(target))
              }
            case "errors" =>
              parseShapeIdList() match {
                case Right(ids) => errors = ids
                case Left(err)  => return Left(err)
              }
            case other => return Left(error("Unknown operation property: " + other))
          }
          skipWsInline()
          if (!atEnd && peekChar() == ',') advance()
        }
        skipWsAndComments()
      }
      expectChar('}')
      Right(
        List(ShapeDefinition(name, OperationShape(name, traits, input, output, errors, mixins))) ++ generated.toList
      )
    }

    private def parseInlineAggregateShape(
      name: String,
      traitName: String
    ): Either[SmithyError, ShapeDefinition] = {
      val extraTraits = collectTraits() match {
        case Right(ts) => ts
        case Left(err) => return Left(err)
      }
      val forResource = parseOptionalForResource() match {
        case Right(v)  => v
        case Left(err) => return Left(err)
      }
      val mixins = parseOptionalMixins() match {
        case Right(v)  => v
        case Left(err) => return Left(err)
      }
      forResource.foreach(resource => forResources += (name -> resource))
      skipWsAndComments()
      expectChar('{')
      skipWsAndComments()
      parseMemberDefinitions(name) match {
        case Right(members) =>
          expectChar('}')
          val traits = TraitApplication(ShapeId("smithy.api", traitName), None) :: extraTraits
          Right(ShapeDefinition(name, StructureShape(name, traits, members, mixins)))
        case Left(err) => Left(err)
      }
    }

    private def parseResourceBody(
      name: String,
      traits: List[TraitApplication],
      mixins: List[ShapeId]
    ): Either[SmithyError, ShapeDefinition] = {
      var identifiers: Map[String, ShapeId]   = Map.empty
      var create: Option[ShapeId]             = None
      var read: Option[ShapeId]               = None
      var update: Option[ShapeId]             = None
      var delete: Option[ShapeId]             = None
      var list: Option[ShapeId]               = None
      var operations: List[ShapeId]           = Nil
      var collectionOperations: List[ShapeId] = Nil
      var resources: List[ShapeId]            = Nil

      while (!atEnd && peekChar() != '}') {
        skipWsAndComments()
        if (!atEnd && peekChar() != '}') {
          val key = readIdentifier()
          if (key.isEmpty) return Left(error("Expected resource property name"))
          skipWsInline()
          expectChar(':')
          skipWsInline()
          key match {
            case "identifiers" =>
              parseIdentifiersMap() match {
                case Right(ids) => identifiers = ids
                case Left(err)  => return Left(err)
              }
            case "create" =>
              val t = readShapeTarget()
              if (t.isEmpty) return Left(error("Expected target for 'create'"))
              create = Some(parseTargetShapeId(t))
            case "read" =>
              val t = readShapeTarget()
              if (t.isEmpty) return Left(error("Expected target for 'read'"))
              read = Some(parseTargetShapeId(t))
            case "update" =>
              val t = readShapeTarget()
              if (t.isEmpty) return Left(error("Expected target for 'update'"))
              update = Some(parseTargetShapeId(t))
            case "delete" =>
              val t = readShapeTarget()
              if (t.isEmpty) return Left(error("Expected target for 'delete'"))
              delete = Some(parseTargetShapeId(t))
            case "list" =>
              val t = readShapeTarget()
              if (t.isEmpty) return Left(error("Expected target for 'list'"))
              list = Some(parseTargetShapeId(t))
            case "operations" =>
              parseShapeIdList() match {
                case Right(ids) => operations = ids
                case Left(err)  => return Left(err)
              }
            case "collectionOperations" =>
              parseShapeIdList() match {
                case Right(ids) => collectionOperations = ids
                case Left(err)  => return Left(err)
              }
            case "resources" =>
              parseShapeIdList() match {
                case Right(ids) => resources = ids
                case Left(err)  => return Left(err)
              }
            case other => return Left(error("Unknown resource property: " + other))
          }
          skipWsInline()
          if (!atEnd && peekChar() == ',') advance()
        }
        skipWsAndComments()
      }
      expectChar('}')
      Right(
        ShapeDefinition(
          name,
          ResourceShape(
            name,
            traits,
            identifiers,
            create,
            read,
            update,
            delete,
            list,
            operations,
            collectionOperations,
            resources,
            mixins
          )
        )
      )
    }

    private def parseShapeIdList(): Either[SmithyError, List[ShapeId]] = {
      expectChar('[')
      skipWsAndComments()
      val ids = ListBuffer.empty[ShapeId]
      while (!atEnd && peekChar() != ']') {
        skipWsAndComments()
        if (!atEnd && peekChar() != ']') {
          val target = readShapeTarget()
          if (target.isEmpty) return Left(error("Expected shape ID in list"))
          ids += parseTargetShapeId(target)
          skipWsInline()
          if (!atEnd && peekChar() == ',') advance()
        }
        skipWsAndComments()
      }
      if (atEnd) return Left(error("Unterminated shape ID list"))
      expectChar(']')
      Right(ids.toList)
    }

    private def parseIdentifiersMap(): Either[SmithyError, Map[String, ShapeId]] = {
      expectChar('{')
      skipWsAndComments()
      var ids = Map.empty[String, ShapeId]
      while (!atEnd && peekChar() != '}') {
        skipWsAndComments()
        if (!atEnd && peekChar() != '}') {
          val key = readIdentifier()
          if (key.isEmpty) return Left(error("Expected identifier name"))
          skipWsInline()
          expectChar(':')
          skipWsInline()
          val target = readShapeTarget()
          if (target.isEmpty) return Left(error("Expected target for identifier '" + key + "'"))
          ids = ids + (key -> parseTargetShapeId(target))
          skipWsInline()
          if (!atEnd && peekChar() == ',') advance()
        }
        skipWsAndComments()
      }
      if (atEnd) return Left(error("Unterminated identifiers map"))
      expectChar('}')
      Right(ids)
    }

    private def collectTraits(): Either[SmithyError, List[TraitApplication]] = {
      val traits = ListBuffer.empty[TraitApplication]

      skipWsAndComments()
      while (!atEnd) {
        if (
          peekChar() == '/' && pos + 2 < input.length && input.charAt(pos + 1) == '/' && input.charAt(pos + 2) == '/'
        ) {
          // Doc comment
          val docLines = collectDocCommentLines()
          val docText  = docLines.mkString("\n")
          traits += TraitApplication.documentation(docText)
          skipWsAndComments()
        } else if (peekChar() == '@') {
          parseTraitApplication() match {
            case Right(ta) =>
              traits += ta
              skipWsAndComments()
            case Left(err) => return Left(err)
          }
        } else {
          return Right(traits.toList)
        }
      }

      Right(traits.toList)
    }

    private def collectDocCommentLines(): List[String] = {
      val lines = ListBuffer.empty[String]
      while (
        !atEnd && peekChar() == '/' && pos + 2 < input.length && input
          .charAt(pos + 1) == '/' && input.charAt(pos + 2) == '/'
      ) {
        advance() // /
        advance() // /
        advance() // /
        // Skip single leading space if present
        if (!atEnd && peekChar() == ' ') advance()
        val sb = new StringBuilder
        while (!atEnd && peekChar() != '\n') {
          sb.append(peekChar())
          advance()
        }
        lines += sb.toString
        // Skip newline
        if (!atEnd && peekChar() == '\n') advance()
        skipWsAndComments()
      }
      lines.toList
    }

    private def parseTraitApplication(): Either[SmithyError, TraitApplication] = {
      expectChar('@')
      val traitId = readTraitId()
      if (traitId.isEmpty) return Left(error("Expected trait name after '@'"))

      val shapeId = parseShapeIdFromString(traitId)

      // Check for trait value
      if (!atEnd && peekChar() == '(') {
        advance() // skip (
        skipWsAndComments()
        // Check if it's a structured value (key: value pairs) or a single value
        if (!atEnd && peekChar() == ')') {
          advance() // empty ()
          Right(TraitApplication(shapeId, Some(NodeValue.Object(Nil))))
        } else {
          // Look ahead to determine if this is an object body (key: value) or a single value
          val savedPos    = pos
          val savedLine   = line
          val savedColumn = column
          val isObject    = isObjectBody()
          pos = savedPos
          line = savedLine
          column = savedColumn

          if (isObject) {
            // Parse as object fields
            parseObjectFields() match {
              case Right(fields) =>
                skipWsAndComments()
                expectChar(')')
                Right(TraitApplication(shapeId, Some(NodeValue.Object(fields))))
              case Left(err) => Left(err)
            }
          } else {
            // Parse as single value
            parseNodeValue() match {
              case Right(v) =>
                skipWsAndComments()
                expectChar(')')
                Right(TraitApplication(shapeId, Some(v)))
              case Left(err) => Left(err)
            }
          }
        }
      } else {
        Right(TraitApplication(shapeId, None))
      }
    }

    private def isObjectBody(): Boolean = {
      // Try to determine if the content looks like key: value pairs
      // Read an identifier, then check for ':'
      skipWsAndComments()
      if (atEnd) return false
      val c = peekChar()
      if (!isIdentStart(c)) return false
      // Read the identifier
      while (!atEnd && isIdentPart(peekChar())) advance()
      skipWsInline()
      !atEnd && peekChar() == ':'
    }

    private def parseShapeIdFromString(s: String): ShapeId = {
      val hashIdx = s.indexOf('#')
      if (hashIdx >= 0) {
        ShapeId(s.substring(0, hashIdx), s.substring(hashIdx + 1))
      } else {
        // A use-imported name resolves immediately; other bare names are
        // resolved after the whole model is parsed (local namespace, then
        // smithy.api).
        useByName.getOrElse(s, ShapeId(BareTraitNamespace, s))
      }
    }

    // -----------------------------------------------------------------------
    // Node value parsing
    // -----------------------------------------------------------------------

    private def parseNodeValue(depth: Int = 0): Either[SmithyError, NodeValue] = {
      skipWsAndComments()
      if (atEnd) return Left(error("Unexpected end of input, expected a value"))
      if (depth > MaxNodeNestingDepth) {
        return Left(error(s"Maximum nesting depth exceeded (max is $MaxNodeNestingDepth)"))
      }

      peekChar() match {
        case '"'                         => readQuotedString().map(NodeValue.String(_))
        case '['                         => parseArrayValue(depth + 1)
        case '{'                         => parseObjectValue(depth + 1)
        case c if c == '-' || isDigit(c) => readNumber().map(NodeValue.Number(_))
        case c if isIdentStart(c)        =>
          val ident = readIdentifier()
          ident match {
            case "true"  => Right(NodeValue.Boolean(true))
            case "false" => Right(NodeValue.Boolean(false))
            case "null"  => Right(NodeValue.Null)
            case other   => Left(error("Unexpected identifier in value position: " + other))
          }
        case c => Left(error("Unexpected character '" + c + "' in value position"))
      }
    }

    private def parseArrayValue(depth: Int): Either[SmithyError, NodeValue] = {
      expectChar('[')
      skipWsAndComments()
      if (!atEnd && peekChar() == ']') {
        advance()
        return Right(NodeValue.Array(Nil))
      }

      val values = ListBuffer.empty[NodeValue]
      var first  = true
      while (!atEnd && peekChar() != ']') {
        if (!first) {
          skipWsAndComments()
          // Optional comma
          if (!atEnd && peekChar() == ',') {
            advance()
            skipWsAndComments()
          }
        }
        first = false
        if (!atEnd && peekChar() == ']') {
          // trailing comma case
        } else {
          parseNodeValue(depth) match {
            case Right(v)  => values += v
            case Left(err) => return Left(err)
          }
        }
        skipWsAndComments()
      }
      if (atEnd) return Left(error("Unterminated array"))
      expectChar(']')
      Right(NodeValue.Array(values.toList))
    }

    private def parseObjectValue(depth: Int): Either[SmithyError, NodeValue] = {
      expectChar('{')
      skipWsAndComments()
      if (!atEnd && peekChar() == '}') {
        advance()
        return Right(NodeValue.Object(Nil))
      }

      parseObjectFields(depth) match {
        case Right(fields) =>
          skipWsAndComments()
          expectChar('}')
          Right(NodeValue.Object(fields))
        case Left(err) => Left(err)
      }
    }

    private def parseObjectFields(depth: Int = 0): Either[SmithyError, List[(String, NodeValue)]] = {
      val fields = ListBuffer.empty[(String, NodeValue)]
      var first  = true
      while (!atEnd && peekChar() != '}' && peekChar() != ')') {
        if (!first) {
          skipWsAndComments()
          // Optional comma
          if (!atEnd && peekChar() == ',') {
            advance()
            skipWsAndComments()
          }
        }
        first = false
        skipWsAndComments()
        if (!atEnd && peekChar() != '}' && peekChar() != ')') {
          // Read key
          val key = if (peekChar() == '"') {
            readQuotedString() match {
              case Right(k)  => k
              case Left(err) => return Left(err)
            }
          } else {
            readIdentifier()
          }
          if (key.isEmpty) return Left(error("Expected object key"))
          skipWsInline()
          expectChar(':')
          skipWsInline()
          parseNodeValue(depth) match {
            case Right(v)  => fields += (key -> v)
            case Left(err) => return Left(err)
          }
        }
        skipWsAndComments()
      }
      Right(fields.toList)
    }

    // -----------------------------------------------------------------------
    // Simple shape factory
    // -----------------------------------------------------------------------

    private def createSimpleShape(
      keyword: String,
      name: String,
      traits: List[TraitApplication],
      mixins: List[ShapeId]
    ): Shape =
      keyword match {
        case "blob"       => BlobShape(name, traits, mixins)
        case "boolean"    => BooleanShape(name, traits, mixins)
        case "string"     => StringShape(name, traits, mixins)
        case "byte"       => ByteShape(name, traits, mixins)
        case "short"      => ShortShape(name, traits, mixins)
        case "integer"    => IntegerShape(name, traits, mixins)
        case "long"       => LongShape(name, traits, mixins)
        case "float"      => FloatShape(name, traits, mixins)
        case "double"     => DoubleShape(name, traits, mixins)
        case "bigInteger" => BigIntegerShape(name, traits, mixins)
        case "bigDecimal" => BigDecimalShape(name, traits, mixins)
        case "timestamp"  => TimestampShape(name, traits, mixins)
        case "document"   => DocumentShape(name, traits, mixins)
        case _            => StringShape(name, traits, mixins) // fallback, should not happen
      }

    // -----------------------------------------------------------------------
    // Lexer helpers
    // -----------------------------------------------------------------------

    private def atEnd: Boolean = pos >= input.length

    private def peekChar(): Char =
      if (atEnd) '\u0000'
      else input.charAt(pos)

    private def advance(): Char = {
      val c = input.charAt(pos)
      pos += 1
      if (c == '\n') {
        line += 1
        column = 1
      } else {
        column += 1
      }
      c
    }

    private def expectChar(expected: Char): Unit = {
      if (atEnd) throw new SmithyParseException("Expected '" + expected + "' but reached end of input", line, column)
      val c = peekChar()
      if (c != expected)
        throw new SmithyParseException("Expected '" + expected + "' but found '" + c + "'", line, column)
      advance()
    }

    private def expectString(expected: String): Unit = {
      var i = 0
      while (i < expected.length) {
        if (atEnd || peekChar() != expected.charAt(i)) {
          throw new SmithyParseException("Expected '" + expected + "'", line, column)
        }
        advance()
        i += 1
      }
    }

    private def lookingAt(s: String): Boolean = {
      if (pos + s.length > input.length) return false
      var i = 0
      while (i < s.length) {
        if (input.charAt(pos + i) != s.charAt(i)) return false
        i += 1
      }
      // Make sure this is not a prefix of a longer identifier
      if (pos + s.length < input.length) {
        val nextChar = input.charAt(pos + s.length)
        !isIdentPart(nextChar)
      } else {
        true
      }
    }

    private def skipWsInline(): Unit =
      while (!atEnd && (peekChar() == ' ' || peekChar() == '\t')) advance()

    private def skipWsAndComments(): Unit =
      while (!atEnd) {
        val c = peekChar()
        if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
          advance()
        } else if (
          c == '/' && pos + 1 < input.length && input
            .charAt(pos + 1) == '/' && (pos + 2 >= input.length || input.charAt(pos + 2) != '/')
        ) {
          // Line comment (// but not ///)
          while (!atEnd && peekChar() != '\n') advance()
        } else {
          return
        }
      }

    private def readIdentifier(): String = {
      if (atEnd || !isIdentStart(peekChar())) return ""
      val sb = new StringBuilder
      while (!atEnd && isIdentPart(peekChar())) {
        sb.append(advance())
      }
      sb.toString
    }

    private def readNamespaceId(): String = {
      // namespace identifier: identifier(.identifier)*
      val sb    = new StringBuilder
      val first = readIdentifier()
      if (first.isEmpty) return ""
      sb.append(first)
      while (!atEnd && peekChar() == '.') {
        sb.append(advance()) // dot
        val next = readIdentifier()
        if (next.isEmpty) return sb.toString
        sb.append(next)
      }
      sb.toString
    }

    private def readAbsoluteShapeId(): String = {
      // namespace#name format
      val sb = new StringBuilder
      val ns = readNamespaceId()
      if (ns.isEmpty) return ""
      sb.append(ns)
      if (!atEnd && peekChar() == '#') {
        sb.append(advance()) // #
        val name = readIdentifier()
        sb.append(name)
      }
      sb.toString
    }

    private def readTraitId(): String = {
      // A trait ID can be simple (e.g., "required") or absolute (e.g., "smithy.api#required")
      val sb    = new StringBuilder
      val first = readIdentifier()
      if (first.isEmpty) return ""
      sb.append(first)
      // Check for dots (namespace) or hash (absolute)
      while (!atEnd && (peekChar() == '.' || peekChar() == '#')) {
        sb.append(advance())
        val next = readIdentifier()
        sb.append(next)
      }
      sb.toString
    }

    private def readApplyTarget(): String = {
      val sb    = new StringBuilder
      val first = readIdentifier()
      if (first.isEmpty) return ""
      sb.append(first)
      while (!atEnd && (peekChar() == '.' || peekChar() == '#' || peekChar() == '$')) {
        sb.append(advance())
        val next = readIdentifier()
        sb.append(next)
      }
      sb.toString
    }

    private def startsWithTripleQuote: Boolean =
      pos + 2 < input.length &&
        input.charAt(pos) == '"' && input.charAt(pos + 1) == '"' && input.charAt(pos + 2) == '"'

    private def readQuotedString(): Either[SmithyError, String] =
      if (startsWithTripleQuote) readTextBlock()
      else readSimpleQuotedString()

    private def readSimpleQuotedString(): Either[SmithyError, String] = {
      if (atEnd || peekChar() != '"') return Left(error("Expected '\"'"))
      advance() // opening "
      val raw    = new StringBuilder
      var closed = false
      while (!atEnd && !closed) {
        val c = peekChar()
        if (c == '\\') {
          raw.append(advance())
          if (atEnd) return Left(error("Unterminated string escape"))
          raw.append(advance())
        } else if (c == '"') {
          advance()
          closed = true
        } else {
          raw.append(advance())
        }
      }
      val normalized = raw.toString.replace("\r\n", "\n").replace('\r', '\n')
      if (!closed) {
        interpretEscapes(normalized) match {
          case Left(err) => Left(err)
          case Right(_)  => Left(error("Unterminated string"))
        }
      } else interpretEscapes(normalized)
    }

    private def readTextBlock(): Either[SmithyError, String] = {
      advance() // first "
      advance() // second "
      advance() // third "
      if (atEnd) return Left(error("Unterminated text block"))
      if (peekChar() == '\r') {
        advance()
        if (!atEnd && peekChar() == '\n') advance()
      } else if (peekChar() == '\n') {
        advance()
      } else {
        return Left(error("Text block opening delimiter must be followed by a newline"))
      }
      val raw    = new StringBuilder
      var closed = false
      while (!atEnd && !closed) {
        if (peekChar() == '\\') {
          raw.append(advance())
          if (atEnd) return Left(error("Unterminated string escape"))
          raw.append(advance())
        } else if (startsWithTripleQuote) {
          advance()
          advance()
          advance()
          closed = true
        } else {
          raw.append(advance())
        }
      }
      if (!closed) return Left(error("Unterminated text block"))
      val normalized = raw.toString.replace("\r\n", "\n").replace('\r', '\n')
      val dedented   = stripIncidentalWhitespace(normalized)
      interpretEscapes(dedented)
    }

    private def stripIncidentalWhitespace(content: String): String = {
      val lines      = content.split("\n", -1).toList
      val lastIndex  = lines.length - 1
      val considered = lines.zipWithIndex.filter { case (line, idx) =>
        idx == lastIndex || line.trim.nonEmpty
      }
      val minIndent =
        if (considered.isEmpty) 0
        else considered.map { case (line, _) => line.takeWhile(_ == ' ').length }.min
      lines.map { line =>
        val withoutPrefix = if (minIndent > 0) line.drop(minIndent) else line
        var end           = withoutPrefix.length
        while (end > 0 && withoutPrefix.charAt(end - 1) == ' ') end -= 1
        withoutPrefix.substring(0, end)
      }
        .mkString("\n")
    }

    private def interpretEscapes(text: String): Either[SmithyError, String] = {
      val sb = new StringBuilder
      var i  = 0
      while (i < text.length) {
        val c = text.charAt(i)
        if (c == '\\') {
          i += 1
          if (i >= text.length) return Left(error("Unterminated string escape"))
          val escaped = text.charAt(i)
          i += 1
          escaped match {
            case 'n'  => sb.append('\n')
            case 't'  => sb.append('\t')
            case 'r'  => sb.append('\r')
            case '\\' => sb.append('\\')
            case '"'  => sb.append('"')
            case '/'  => sb.append('/')
            case 'b'  => sb.append('\b')
            case 'f'  => sb.append('\f')
            case '\n' => ()
            case '\r' =>
              if (i < text.length && text.charAt(i) == '\n') i += 1
            case 'u' =>
              if (i + 4 > text.length) return Left(error("Unterminated unicode escape in string"))
              var value = 0
              var j     = 0
              while (j < 4) {
                val digit = hexValue(text.charAt(i + j))
                if (digit < 0) return Left(error("Invalid unicode escape in string"))
                value = value * 16 + digit
                j += 1
              }
              i += 4
              sb.append(value.toChar)
            case other => return Left(error("Unknown string escape: \\" + other))
          }
        } else {
          sb.append(c)
          i += 1
        }
      }
      Right(sb.toString)
    }

    private def readNumber(): Either[SmithyError, BigDecimal] = {
      val sb = new StringBuilder
      if (!atEnd && peekChar() == '-') sb.append(advance())
      if (atEnd || !isDigit(peekChar())) return Left(error("Expected digit"))
      while (!atEnd && isDigit(peekChar())) sb.append(advance())
      if (!atEnd && peekChar() == '.') {
        sb.append(advance())
        if (atEnd || !isDigit(peekChar())) return Left(error("Expected digit after decimal point"))
        while (!atEnd && isDigit(peekChar())) sb.append(advance())
      }
      // Exponent
      if (!atEnd && (peekChar() == 'e' || peekChar() == 'E')) {
        sb.append(advance())
        if (!atEnd && (peekChar() == '+' || peekChar() == '-')) sb.append(advance())
        if (atEnd || !isDigit(peekChar())) return Left(error("Expected digit in exponent"))
        while (!atEnd && isDigit(peekChar())) sb.append(advance())
      }
      try Right(BigDecimal(sb.toString))
      catch { case _: NumberFormatException => Left(error("Invalid number: " + sb.toString)) }
    }

    // -----------------------------------------------------------------------
    // Character classification
    // -----------------------------------------------------------------------

    private def isIdentStart(c: Char): Boolean = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'
    private def isIdentPart(c: Char): Boolean  = isIdentStart(c) || isDigit(c)
    private def isDigit(c: Char): Boolean      = c >= '0' && c <= '9'

    private def hexValue(c: Char): Int =
      if (c >= '0' && c <= '9') c - '0'
      else if (c >= 'a' && c <= 'f') c - 'a' + 10
      else if (c >= 'A' && c <= 'F') c - 'A' + 10
      else -1

    // -----------------------------------------------------------------------
    // Error helpers
    // -----------------------------------------------------------------------

    private def error(message: String): SmithyError =
      SmithyError.ParseError(message, line, column, None)
  }

  private class SmithyParseException(message: String, val line: Int, val column: Int) extends RuntimeException(message)
}
