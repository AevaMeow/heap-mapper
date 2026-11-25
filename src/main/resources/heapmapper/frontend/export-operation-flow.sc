import io.shiftleft.codepropertygraph.generated.nodes.*
import java.nio.file.{Files, Paths}
import ujson.{Arr, Null, Num, Obj, Str, Value}

case class FlowOperation(
  call: Call,
  kind: String,
  support: String,
  operand: Option[StoredNode],
  use: Option[Identifier],
  fieldName: Option[String],
  defined: Option[StoredNode],
  definitionNode: Option[Identifier],
  origin: Option[String],
  reason: Option[String]
)

case class FlowDefinition(
  id: String,
  node: StoredNode,
  cfgNode: StoredNode,
  symbol: StoredNode,
  origin: String,
  sourceUse: Option[Identifier],
  producerOperationId: Option[String]
)

def fail(message: String): Nothing =
  throw new IllegalArgumentException(message) with scala.util.control.NoStackTrace

def pointerDepth(typeName: String): Int = typeName.count(_ == '*')

def nodeId(node: StoredNode): String = s"node:${node.id}"

def symbolId(node: StoredNode): String = s"symbol:${node.id}"

def operationId(node: StoredNode): String = s"operation:${node.id}"

def definitionId(node: StoredNode): String = s"definition:${node.id}"

def location(file: String, line: Int, column: Option[Int]): Obj = Obj(
  "file" -> Str(file),
  "line" -> Num(line),
  "column" -> column.map(value => Num(value): Value).getOrElse(Null)
)

def declarationName(declaration: StoredNode): String = declaration match {
  case parameter: MethodParameterIn => parameter.name
  case local: Local => local.name
  case _ => fail(s"unsupported symbol declaration ${declaration.label}")
}

def declarationType(declaration: StoredNode): String = declaration match {
  case parameter: MethodParameterIn => parameter.typeFullName
  case local: Local => local.typeFullName
  case _ => fail(s"unsupported symbol declaration ${declaration.label}")
}

def declarationLocation(declaration: StoredNode): (Int, Option[Int]) = declaration match {
  case parameter: MethodParameterIn =>
    (parameter.lineNumber.getOrElse(1), parameter.columnNumber)
  case local: Local => (local.lineNumber.getOrElse(1), local.columnNumber)
  case _ => fail(s"unsupported symbol declaration ${declaration.label}")
}

def declarationFor(
  identifier: Identifier,
  declarations: List[StoredNode]
): Option[StoredNode] = {
  val referenceIds = identifier.refsTo.id.toSet
  val matching = declarations.filter(declaration => referenceIds.contains(declaration.id))
  if (matching.size > 1)
    fail(s"identifier '${identifier.name}' resolves to multiple pointer declarations")
  matching.headOption
}

def isNullIdentifier(identifier: Identifier): Boolean =
  identifier.name == "NULL" && identifier.code == "<unknown> NULL"

def astAncestors(node: AstNode): List[AstNode] = node.astParent match {
  case method: Method => List(method)
  case parent => parent :: astAncestors(parent)
}

def hasAncestorOperator(node: AstNode, names: Set[String]): Boolean =
  astAncestors(node).exists {
    case call: Call => names.contains(call.name)
    case _ => false
  }

def fieldContext(call: Call): Option[String] = {
  val directWrite = call.astParent match {
    case parent: Call if parent.name.startsWith("<operator>.assignment") &&
        parent.argument.headOption.exists(_.id == call.id) => Some("FIELD_WRITE")
    case parent: Call if Set(
      "<operator>.preIncrement",
      "<operator>.postIncrement",
      "<operator>.preDecrement",
      "<operator>.postDecrement"
    ).contains(parent.name) => Some("FIELD_WRITE")
    case _ => None
  }
  directWrite.orElse {
    if (hasAncestorOperator(call, Set("<operator>.sizeOf"))) Some("UNEVALUATED_FIELD")
    else if (hasAncestorOperator(call, Set("<operator>.addressOf"))) Some("ADDRESS_OF_FIELD")
    else None
  }
}

def isUnevaluated(call: Call): Boolean =
  hasAncestorOperator(call, Set("<operator>.sizeOf"))

def reaches(start: Long, target: Long, outgoing: Map[Long, List[Long]]): Boolean = {
  val pending = scala.collection.mutable.ArrayDeque(start)
  val visited = scala.collection.mutable.Set.empty[Long]
  while (pending.nonEmpty) {
    val current = pending.removeHead()
    if (current == target) return true
    if (visited.add(current)) pending.appendAll(outgoing.getOrElse(current, List.empty))
  }
  false
}

def reachesAvoiding(
  start: Long,
  target: Long,
  excluded: Long,
  outgoing: Map[Long, List[Long]]
): Boolean = {
  if (start == excluded) return false
  val pending = scala.collection.mutable.ArrayDeque(start)
  val visited = scala.collection.mutable.Set.empty[Long]
  while (pending.nonEmpty) {
    val current = pending.removeHead()
    if (current == target) return true
    if (visited.add(current)) {
      pending.appendAll(outgoing.getOrElse(current, List.empty).filterNot(_ == excluded))
    }
  }
  false
}

def dominates(
  entry: Long,
  candidate: Long,
  target: Long,
  outgoing: Map[Long, List[Long]]
): Boolean = reaches(candidate, target, outgoing) &&
  !reachesAvoiding(entry, target, candidate, outgoing)

def nearestRetained(
  start: Long,
  retained: Set[Long],
  outgoing: Map[Long, List[Long]]
): Set[Long] = {
  val pending = scala.collection.mutable.ArrayDeque(start)
  val visited = scala.collection.mutable.Set.empty[Long]
  val result = scala.collection.mutable.Set.empty[Long]
  while (pending.nonEmpty) {
    val current = pending.removeHead()
    if (retained.contains(current)) result.add(current)
    else if (visited.add(current)) pending.appendAll(outgoing.getOrElse(current, List.empty))
  }
  result.toSet
}

def classifyField(
  call: Call,
  declarations: List[StoredNode]
): FlowOperation = {
  fieldContext(call) match {
    case Some(reason) => FlowOperation(
      call, "UNSUPPORTED", "UNSUPPORTED", None, None, None,
      None, None, None, Some(reason)
    )
    case None =>
      val arguments = call.argument.l
      if (arguments.size != 2) FlowOperation(
        call, "FIELD_READ", "UNSUPPORTED", None, None, None,
        None, None, None, Some("MALFORMED_FIELD_ACCESS")
      )
      else (arguments.head, arguments(1)) match {
        case (base: Identifier, field: FieldIdentifier) =>
          declarationFor(base, declarations) match {
            case Some(declaration) => FlowOperation(
              call, "FIELD_READ", "SUPPORTED", Some(declaration), Some(base),
              Some(field.canonicalName), None, None, None, None
            )
            case None => FlowOperation(
              call, "FIELD_READ", "UNSUPPORTED", None, None,
              Some(field.canonicalName), None, None, None, Some("UNRESOLVED_FIELD_BASE")
            )
          }
        case (_, field: FieldIdentifier) => FlowOperation(
          call, "FIELD_READ", "UNSUPPORTED", None, None, Some(field.canonicalName),
          None, None, None, Some("COMPLEX_FIELD_BASE")
        )
        case _ => FlowOperation(
          call, "FIELD_READ", "UNSUPPORTED", None, None, None,
          None, None, None, Some("MALFORMED_FIELD_ACCESS")
        )
      }
  }
}

def classifyFree(
  call: Call,
  declarations: List[StoredNode],
  internalMethodFullNames: Set[String]
): FlowOperation = {
  val external = call.methodFullName == "free" &&
    !internalMethodFullNames.contains(call.methodFullName)
  val arguments = call.argument.l
  if (isUnevaluated(call)) FlowOperation(
    call, "UNSUPPORTED", "UNSUPPORTED", None, None, None,
    None, None, None, Some("UNEVALUATED_FREE")
  )
  else if (!external) FlowOperation(
    call, "FREE", "UNSUPPORTED", None, None, None,
    None, None, None, Some("NON_EXTERNAL_FREE")
  )
  else if (arguments.size != 1 || !arguments.head.isInstanceOf[Identifier]) FlowOperation(
    call, "FREE", "UNSUPPORTED", None, None, None,
    None, None, None, Some("COMPLEX_FREE_ARGUMENT")
  )
  else {
    val argument = arguments.head.asInstanceOf[Identifier]
    declarationFor(argument, declarations) match {
      case Some(declaration) => FlowOperation(
        call, "FREE", "SUPPORTED", Some(declaration), Some(argument), None,
        None, None, None, None
      )
      case None => FlowOperation(
        call, "FREE", "UNSUPPORTED", None, None, None,
        None, None, None, Some("UNRESOLVED_FREE_ARGUMENT")
      )
    }
  }
}

def classifyAssignment(
  call: Call,
  declarations: List[StoredNode]
): Option[FlowOperation] = {
  val arguments = call.argument.l
  if (arguments.size != 2 || !arguments.head.isInstanceOf[Identifier]) None
  else {
    val destination = arguments.head.asInstanceOf[Identifier]
    declarationFor(destination, declarations).map { defined =>
      val source = arguments(1)
      source match {
        case identifier: Identifier if isNullIdentifier(identifier) => FlowOperation(
          call, "POINTER_ASSIGNMENT", "SUPPORTED", None, None, None,
          Some(defined), Some(destination), Some("NULL"), None
        )
        case identifier: Identifier => declarationFor(identifier, declarations) match {
          case Some(operand) => FlowOperation(
            call, "POINTER_ASSIGNMENT", "SUPPORTED", Some(operand), Some(identifier), None,
            Some(defined), Some(destination), Some("ALIAS"), None
          )
          case None => FlowOperation(
            call, "POINTER_ASSIGNMENT", "UNSUPPORTED", None, None, None,
            Some(defined), Some(destination), Some("UNKNOWN"),
            Some("UNRESOLVED_ASSIGNMENT_SOURCE")
          )
        }
        case field: Call if field.name == "<operator>.indirectFieldAccess" &&
            field.argument.headOption.exists(_.isInstanceOf[Identifier]) => FlowOperation(
          call, "POINTER_ASSIGNMENT", "SUPPORTED", None, None, None,
          Some(defined), Some(destination), Some("FIELD_READ"), None
        )
        case _ => FlowOperation(
          call, "POINTER_ASSIGNMENT", "UNSUPPORTED", None, None, None,
          Some(defined), Some(destination), Some("UNKNOWN"),
          Some("UNSUPPORTED_ASSIGNMENT_SOURCE")
        )
      }
    }
  }
}

@main def main(
  functionName: String,
  sourceFile: String,
  cpgSourceFile: String,
  cpgRoot: String,
  outputFile: String
) = {
  val requestedPath = Paths.get(cpgSourceFile).toAbsolutePath.normalize
  val requestedRoot = Paths.get(cpgRoot).toAbsolutePath.normalize
  val cpgRoots = cpg.metaData.root.l.map(root => Paths.get(root).toAbsolutePath.normalize)
  if (cpgRoots != List(requestedRoot))
    fail(s"CPG source root does not match requested root: ${cpgRoots.mkString(", ")}")
  val sourceDirectory = if (Files.isDirectory(requestedRoot)) requestedRoot else requestedRoot.getParent
  val namedMethods = cpg.method.nameExact(functionName).internal.l
  val methods = namedMethods.filter { method =>
    val file = Paths.get(method.filename)
    val resolved = if (file.isAbsolute) file.normalize else sourceDirectory.resolve(file).normalize
    resolved == requestedPath
  }
  if (methods.size != 1)
    fail(s"expected one internal method '$functionName' in '$sourceFile', found ${methods.size}; CPG files: ${namedMethods.map(_.filename).mkString(", ")}")
  val method = methods.head
  val parameters = method.parameter.l.filter(parameter => pointerDepth(parameter.typeFullName) > 0)
  val locals = method.local.l.filter(local => pointerDepth(local.typeFullName) > 0)
  val declarations: List[StoredNode] = parameters ++ locals
  val internalMethodFullNames = cpg.method.internal.l.filter { candidate =>
    val file = Paths.get(candidate.filename)
    val resolved = if (file.isAbsolute) file.normalize else sourceDirectory.resolve(file).normalize
    resolved == requestedPath
  }.map(_.fullName).toSet

  val fieldOperations = method.ast.isCall.nameExact("<operator>.indirectFieldAccess").l
    .map(call => classifyField(call, declarations))
  val freeOperations = method.ast.isCall.nameExact("free").l
    .map(call => classifyFree(call, declarations, internalMethodFullNames))
  val assignmentOperations = method.ast.isCall.l
    .filter(_.name.startsWith("<operator>.assignment"))
    .flatMap(call => classifyAssignment(call, declarations))
  val operations = (fieldOperations ++ freeOperations ++ assignmentOperations)
    .distinctBy(_.call.id)
    .sortBy(operation => (
      operation.call.lineNumber.getOrElse(Int.MaxValue),
      operation.call.columnNumber.getOrElse(Int.MaxValue),
      operation.call.id
    ))

  val graphNodes = (List(method) ++ method.ast.l ++ List(method.methodReturn)).distinctBy(_.id)
  val graphNodeIds = graphNodes.map(_.id).toSet
  val cfgOutgoing = graphNodes.map { current =>
    current.id -> current.out("CFG").id.l.filter(graphNodeIds.contains)
  }.toMap
  val reachingDefOutgoing = graphNodes.map { current =>
    current.id -> current.out("REACHING_DEF").id.l.filter(graphNodeIds.contains)
  }.toMap

  val parameterDefinitions = parameters.map { parameter =>
    FlowDefinition(
      definitionId(parameter), parameter, method, parameter, "PARAMETER_INPUT", None, None
    )
  }
  val assignmentDefinitions = assignmentOperations.flatMap { operation =>
    operation.definitionNode.zip(operation.defined).map { case (node, symbol) =>
      FlowDefinition(
        definitionId(node), node, operation.call, symbol, operation.origin.getOrElse("UNKNOWN"),
        if (operation.origin.contains("ALIAS")) operation.use else None,
        Some(operationId(operation.call))
      )
    }
  }
  val definitions = (parameterDefinitions ++ assignmentDefinitions).distinctBy(_.id)

  def reachingDefinitions(
    use: Identifier,
    declaration: StoredNode
  ): List[FlowDefinition] = {
    val candidates = definitions.filter { definition =>
    definition.symbol.id == declaration.id &&
      reaches(definition.node.id, use.id, reachingDefOutgoing)
    }
    val dominatingAssignments = candidates.filter { definition =>
      definition.producerOperationId.nonEmpty &&
        dominates(method.id, definition.cfgNode.id, use.id, cfgOutgoing)
    }
    if (dominatingAssignments.isEmpty) candidates
    else dominatingAssignments.filterNot { earlier =>
      dominatingAssignments.exists { later =>
        earlier.id != later.id && reaches(earlier.cfgNode.id, later.cfgNode.id, cfgOutgoing)
      }
    }
  }

  val definitionJson = definitions.sortBy(_.id).map { definition =>
    val sourceDefinitions = definition.sourceUse.toList.flatMap { use =>
      declarationFor(use, declarations).toList.flatMap(source => reachingDefinitions(use, source))
    }.map(_.id).distinct.sorted
    val origin = if (definition.origin == "ALIAS" && sourceDefinitions.isEmpty) "UNKNOWN"
      else definition.origin
    Obj(
      "id" -> Str(definition.id),
      "definition_cpg_id" -> Str(nodeId(definition.node)),
      "symbol_id" -> Str(symbolId(definition.symbol)),
      "origin" -> Str(origin),
      "source_definition_ids" -> Arr.from(sourceDefinitions.map(Str(_))),
      "producer_operation_id" -> definition.producerOperationId
        .map(value => Str(value): Value).getOrElse(Null)
    )
  }

  val operationJson = operations.map { operation =>
    val reaching = operation.use.zip(operation.operand).toList.flatMap { case (use, operand) =>
      reachingDefinitions(use, operand)
    }.map(_.id).distinct.sorted
    Obj(
      "id" -> Str(operationId(operation.call)),
      "cpg_node_id" -> Str(nodeId(operation.call)),
      "kind" -> Str(operation.kind),
      "support" -> Str(operation.support),
      "code" -> Str(operation.call.code),
      "location" -> location(
        sourceFile,
        operation.call.lineNumber.getOrElse(1),
        operation.call.columnNumber
      ),
      "entry_reachable" -> ujson.Bool(reaches(method.id, operation.call.id, cfgOutgoing)),
      "operand_symbol_id" -> operation.operand
        .map(value => Str(symbolId(value)): Value).getOrElse(Null),
      "reaching_definition_ids" -> Arr.from(reaching.map(Str(_))),
      "field_name" -> operation.fieldName.map(value => Str(value): Value).getOrElse(Null),
      "defined_symbol_id" -> operation.defined
        .map(value => Str(symbolId(value)): Value).getOrElse(Null),
      "produced_definition_id" -> operation.definitionNode
        .map(value => Str(definitionId(value)): Value).getOrElse(Null),
      "reason" -> operation.reason.map(value => Str(value): Value).getOrElse(Null)
    )
  }

  val operationIds = operations.map(_.call.id).toSet
  val retainedIds = operationIds + method.methodReturn.id
  def cfgId(id: Long): String =
    if (id == method.id) "cfg:entry"
    else if (id == method.methodReturn.id) "cfg:exit"
    else s"operation:$id"
  val cfgSources = method.id :: operations.map(_.call.id)
  val cfgEdges = cfgSources.flatMap { source =>
    cfgOutgoing.getOrElse(source, List.empty).flatMap { successor =>
      nearestRetained(successor, retainedIds, cfgOutgoing).map { target =>
        (cfgId(source), cfgId(target), "NONE")
      }
    }
  }.distinct.sortBy(edge => (edge._1, edge._2, edge._3)).map { case (source, target, branch) =>
    Obj(
      "source_id" -> Str(source),
      "target_id" -> Str(target),
      "branch" -> Str(branch)
    )
  }

  val symbolJson = declarations.distinctBy(_.id).sortBy(_.id).map { declaration =>
    val (line, column) = declarationLocation(declaration)
    Obj(
      "id" -> Str(symbolId(declaration)),
      "declaration_cpg_id" -> Str(nodeId(declaration)),
      "kind" -> Str(declaration match {
        case _: MethodParameterIn => "PARAMETER"
        case _: Local => "LOCAL"
        case _ => fail(s"unsupported pointer declaration ${declaration.label}")
      }),
      "name" -> Str(declarationName(declaration)),
      "type_name" -> Str(declarationType(declaration)),
      "pointer_depth" -> Num(pointerDepth(declarationType(declaration))),
      "location" -> location(sourceFile, line, column)
    )
  }

  val result = Obj(
    "schema_version" -> Num(1),
    "source_file" -> Str(sourceFile),
    "method" -> Obj(
      "id" -> Str(s"method:${method.id}"),
      "name" -> Str(method.name),
      "full_name" -> Str(method.fullName),
      "location" -> location(
        sourceFile, method.lineNumber.getOrElse(1), method.columnNumber
      ),
      "entry_id" -> Str("cfg:entry"),
      "exit_id" -> Str("cfg:exit")
    ),
    "symbols" -> Arr.from(symbolJson),
    "definitions" -> Arr.from(definitionJson),
    "operations" -> Arr.from(operationJson),
    "cfg_edges" -> Arr.from(cfgEdges)
  )
  Files.writeString(Paths.get(outputFile), ujson.write(result, indent = 2))
}
