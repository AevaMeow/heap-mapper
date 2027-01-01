import io.shiftleft.codepropertygraph.generated.nodes.*
import java.nio.file.{Files, Paths}
import ujson.{Arr, Null, Num, Obj, Str, Value}

var reasonFile: Option[String] = None

def fail(message: String): Nothing =
  throw new IllegalArgumentException(message) with scala.util.control.NoStackTrace

/** Reports a typed refusal to the caller before failing: the session turns a known reason into UNSUPPORTED. */
def refuse(reason: String, message: String): Nothing = {
  reasonFile.foreach(path => Files.writeString(Paths.get(path), ujson.write(Obj("reason" -> Str(reason), "message" -> Str(message)), indent = 0)))
  fail(message)
}

def pointerDepth(typeName: String): Int = typeName.count(_ == '*')

def baseType(typeName: String): String =
  typeName
    .replaceAll("\\b(const|volatile|restrict|struct|union|enum)\\b", "")
    .replace("*", "")
    .trim
    .replaceAll("\\s+", " ")

def isBuiltin(typeName: String): Boolean = Set(
  "void", "char", "signed char", "unsigned char", "short", "unsigned short",
  "int", "unsigned int", "long", "unsigned long", "long long",
  "unsigned long long", "float", "double", "long double", "bool", "_Bool"
).contains(baseType(typeName))

def isFunctionPointer(typeName: String): Boolean =
  typeName.contains("(*)") || typeName.matches(".*\\(\\*[^)]*\\).*")

def isFieldAccess(call: Call): Boolean =
  call.name == "<operator>.indirectFieldAccess" || call.name == "<operator>.fieldAccess"

def isAddressOf(call: Call): Boolean = call.name == "<operator>.addressOf"

def isLocalObjectBase(identifier: Identifier, locals: List[Local]): Boolean = {
  val ids = identifier.refsTo.id.toSet
  locals.exists(local => ids.contains(local.id) && pointerDepth(local.typeFullName) == 0 &&
    !isBuiltin(local.typeFullName) && !isFunctionPointer(local.typeFullName))
}

def isLocalObjectFieldAccess(call: Call, locals: List[Local]): Boolean =
  call.name == "<operator>.fieldAccess" && call.argument.l.size == 2 && (call.argument.head match {
    case identifier: Identifier => isLocalObjectBase(identifier, locals)
    case _ => false
  })

def isNullIdentifier(identifier: Identifier): Boolean =
  identifier.name == "NULL" && identifier.code == "<unknown> NULL"

def isNullLiteral(literal: Literal): Boolean =
  literal.typeFullName == "std.nullptr_t"

def declaredFunctionPointers(declaration: TypeDecl): List[Local] =
  declaration.ast.isLocal.l.filter { local =>
    local.astParent.isTypeDecl && local.astParent.id == declaration.id
  }

def hasFields(declaration: TypeDecl): Boolean =
  declaration.member.nonEmpty || declaredFunctionPointers(declaration).exists(local => isFunctionPointer(local.typeFullName))

def resolveDeclaration(typeName: String, declarations: List[TypeDecl]): Option[TypeDecl] = {
  val base = baseType(typeName)
  val candidates = declarations
    .filter(hasFields)
    .filter { declaration =>
      declaration.fullName == base ||
        declaration.name == base ||
        declaration.aliasTypeFullName.contains(base)
    }
  val exact = candidates.filter(_.fullName == base)
  if (exact.size > 1) fail(s"ambiguous type declaration for '$base'")
  if (exact.size == 1) exact.headOption
  else {
    if (candidates.size > 1) fail(s"ambiguous type alias for '$base'")
    candidates.headOption
  }
}

def declarationTypeId(declaration: TypeDecl): String = s"type:${declaration.fullName}"

def semanticTypeId(typeName: String, declarations: List[TypeDecl]): String = {
  val base = baseType(typeName)
  if (isBuiltin(base)) s"builtin:$base"
  else resolveDeclaration(base, declarations).map(declarationTypeId).getOrElse(s"unresolved:$base")
}

def pointerTypeId(typeName: String, declarations: List[TypeDecl]): String =
  s"${semanticTypeId(typeName, declarations)}:pointer:${pointerDepth(typeName)}"

def location(file: String, line: Int, column: Option[Int]): Obj =
  Obj(
    "file" -> Str(file),
    "line" -> Num(line),
    "column" -> column.map(value => Num(value): Value).getOrElse(Null)
  )

def parameterId(parameter: MethodParameterIn): String = s"parameter:${parameter.id}"

def nodeId(node: StoredNode): String = s"node:${node.id}"

def symbolId(declaration: StoredNode): String = s"symbol:${declaration.id}"

def declarationFor(
  identifier: Identifier,
  parameters: List[MethodParameterIn],
  locals: List[Local]
): StoredNode = {
  val declarationIds = identifier.refsTo.id.toSet
  parameters.find(parameter => declarationIds.contains(parameter.id))
    .orElse(locals.find(local => declarationIds.contains(local.id)))
    .getOrElse(fail(s"unsupported unresolved symbol '${identifier.name}'"))
}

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

def declarationId(declaration: StoredNode): String = declaration match {
  case parameter: MethodParameterIn => parameterId(parameter)
  case local: Local => nodeId(local)
  case _ => fail(s"unsupported symbol declaration ${declaration.label}")
}

def symbol(
  declaration: StoredNode,
  declarations: List[TypeDecl],
  occurrence: Option[Identifier],
  sourceFile: String
): Obj =
  Obj(
    "id" -> Str(symbolId(declaration)),
    "declaration_id" -> Str(declarationId(declaration)),
    "name" -> Str(declarationName(declaration)),
    "type_id" -> Str(semanticTypeId(declarationType(declaration), declarations)),
    "pointer_depth" -> Num(pointerDepth(declarationType(declaration))),
    "location" -> occurrence
      .map(identifier =>
        location(sourceFile, identifier.lineNumber.getOrElse(1), identifier.columnNumber)
      )
      .getOrElse(Null)
  )

def usedSymbols(
  value: Expression,
  parameters: List[MethodParameterIn],
  locals: List[Local],
  declarations: List[TypeDecl],
  sourceFile: String
): List[Obj] =
  usedIdentifiers(value)
    .map(identifier => (identifier, declarationFor(identifier, parameters, locals)))
    .distinctBy { case (_, declaration) => declaration.id }
    .map { case (identifier, declaration) =>
      symbol(declaration, declarations, Some(identifier), sourceFile)
    }

def definedSymbols(
  value: Expression,
  parameters: List[MethodParameterIn],
  locals: List[Local],
  declarations: List[TypeDecl],
  sourceFile: String
): List[Obj] =
  definedIdentifiers(value).map(identifier =>
    symbol(
      declarationFor(identifier, parameters, locals),
      declarations,
      Some(identifier),
      sourceFile
    )
  )

def fieldTypeId(typeName: String, declarations: List[TypeDecl]): String =
  if (pointerDepth(typeName) > 0) pointerTypeId(typeName, declarations)
  else semanticTypeId(typeName, declarations)

def directField(
  call: Call,
  parameters: List[MethodParameterIn],
  locals: List[Local],
  declarations: List[TypeDecl]
): (StoredNode, String, String, String) = {
  val arguments = call.argument.l
  if (arguments.size != 2) fail(s"unsupported field access '${call.code}'")
  val base = arguments.head match {
    case identifier: Identifier => declarationFor(identifier, parameters, locals)
    case _ => fail(s"only one-level field access is supported: '${call.code}'")
  }
  val fieldName = arguments(1) match {
    case field: FieldIdentifier => field.canonicalName
    case _ => fail(s"field access has no field identifier: '${call.code}'")
  }
  val baseTypeName = declarationType(base)
  val declaration = resolveDeclaration(baseTypeName, declarations).getOrElse(
    fail(s"missing type declaration for '${baseType(baseTypeName)}'")
  )
  val member = declaration.member.nameExact(fieldName).headOption.getOrElse(
    fail(s"type '${declaration.name}' has no field '$fieldName'")
  )
  (base, fieldName, declarationTypeId(declaration), fieldTypeId(member.typeFullName, declarations))
}

def expression(
  value: Expression,
  parameters: List[MethodParameterIn],
  locals: List[Local],
  declarations: List[TypeDecl]
): Value = value match {
  case identifier: Identifier if isNullIdentifier(identifier) =>
    Obj("kind" -> Str("NULL"))
  case identifier: Identifier =>
    val declaration = declarationFor(identifier, parameters, locals)
    Obj("kind" -> Str("SYMBOL"), "symbol_id" -> Str(symbolId(declaration)))
  case literal: Literal if isNullLiteral(literal) =>
    Obj("kind" -> Str("NULL"))
  case literal: Literal =>
    val number = literal.code.trim.toIntOption.getOrElse(
      fail(s"unsupported literal '${literal.code}'")
    )
    Obj("kind" -> Str("INTEGER"), "value" -> Num(number))
  case call: Call if call.name == "<operator>.equals" || call.name == "<operator>.notEquals" =>
    val arguments = call.argument.l
    if (arguments.size != 2) fail(s"binary expression has ${arguments.size} operands")
    Obj(
      "kind" -> Str("BINARY"),
      "operator" -> Str(if (call.name.endsWith("notEquals")) "NOT_EQUALS" else "EQUALS"),
      "left" -> expression(arguments.head, parameters, locals, declarations),
      "right" -> expression(arguments(1), parameters, locals, declarations)
    )
  case call: Call if call.name == "<operator>.assignment" =>
    val arguments = call.argument.l
    if (arguments.size != 2) fail(s"assignment has ${arguments.size} operands")
    Obj(
      "kind" -> Str("BINARY"),
      "operator" -> Str("ASSIGN"),
      "left" -> expression(arguments.head, parameters, locals, declarations),
      "right" -> expression(arguments(1), parameters, locals, declarations)
    )
  case call: Call if isFieldAccess(call) =>
    val (base, fieldName, ownerType, resultType) =
      directField(call, parameters, locals, declarations)
    Obj(
      "kind" -> Str("FIELD"),
      "base_symbol_id" -> Str(symbolId(base)),
      "field_name" -> Str(fieldName),
      "owner_type_id" -> Str(ownerType),
      "result_type_id" -> Str(resultType)
    )
  case call: Call if isAddressOf(call) =>
    val arguments = call.argument.l
    if (arguments.size != 1) fail(s"address-of has ${arguments.size} operands")
    arguments.head match {
      case identifier: Identifier =>
        Obj("kind" -> Str("ADDRESS_OF"), "symbol_id" -> Str(symbolId(
          declarationFor(identifier, parameters, locals)
        )))
      case other => fail(s"address of '${other.code}' is not a symbol")
    }
  case other => fail(s"unsupported expression '${other.code}' (${other.label})")
}

def usedIdentifiers(value: Expression): List[Identifier] = {
  val assignmentDestination = value match {
    case call: Call if call.name == "<operator>.assignment" => call.argument.headOption.map(_.id)
    case _ => None
  }
  value.ast.isIdentifier.l
    .filterNot(isNullIdentifier)
    .filterNot(identifier => assignmentDestination.contains(identifier.id))
}

def definedIdentifiers(value: Expression): List[Identifier] = value match {
  case call: Call if call.name == "<operator>.assignment" =>
    call.argument.headOption.toList.collect { case identifier: Identifier => identifier }
  case _ => List.empty
}

def writtenFields(value: Expression, locals: List[Local]): List[Call] = value match {
  case assignment: Call if assignment.name == "<operator>.assignment" =>
    assignment.argument.headOption.toList.collect {
      case field: Call if field.name == "<operator>.indirectFieldAccess" => field
      case field: Call if isLocalObjectFieldAccess(field, locals) => field
    }
  case _ => List.empty
}

def readFields(value: Expression, locals: List[Local]): List[Call] = {
  val writtenIds = writtenFields(value, locals).map(_.id).toSet
  value.ast.isCall.l
    .filter(field => field.name == "<operator>.indirectFieldAccess" ||
      isLocalObjectFieldAccess(field, locals))
    .filterNot(field => writtenIds.contains(field.id))
}

def fieldAccesses(
  value: Expression,
  parameters: List[MethodParameterIn],
  locals: List[Local],
  declarations: List[TypeDecl]
): List[Obj] =
  value.ast.isCall.l
    .filter(field => field.name == "<operator>.indirectFieldAccess" ||
      isLocalObjectFieldAccess(field, locals))
    .map { call =>
    val (base, fieldName, ownerType, resultType) =
      directField(call, parameters, locals, declarations)
    val write = value match {
      case assignment: Call if assignment.name == "<operator>.assignment" =>
        assignment.argument.headOption.exists(_.id == call.id)
      case _ => false
    }
    Obj(
      "base_symbol_id" -> Str(symbolId(base)),
      "field_name" -> Str(fieldName),
      "owner_type_id" -> Str(ownerType),
      "result_type_id" -> Str(resultType),
      "access" -> Str(if (write) "WRITE" else "READ")
    )
  }

def callKind(name: String): String = name match {
  case "malloc" | "calloc" => "MALLOC"
  case "free" => "FREE"
  case _ => "NORMAL"
}

def callJson(
  call: Call,
  parameters: List[MethodParameterIn],
  locals: List[Local]
): Obj = {
  val argumentSymbols = call.argument.l.flatMap { argument =>
    argument.ast.isIdentifier.l
      .filterNot(isNullIdentifier)
      .map(identifier => declarationFor(identifier, parameters, locals))
  }.distinctBy(_.id)
  Obj(
    "name" -> Str(call.name),
    "full_name" -> Str(call.methodFullName),
    "kind" -> Str(callKind(call.name)),
    "argument_symbol_ids" -> Arr.from(argumentSymbols.map(value => Str(symbolId(value))))
  )
}

def allocationCall(value: Call): Option[Call] = {
  if (value.name != "<operator>.assignment") None
  else value.argument.l.lift(1).collect {
    case call: Call if call.name == "malloc" || call.name == "calloc" => call
  }
}

def supportedStructuredExpression(value: Expression, locals: List[Local]): Boolean = value match {
  case _: Identifier | _: Literal => true
  case call: Call if call.name == "<operator>.indirectFieldAccess" =>
    call.argument.l.size == 2 && call.argument.headOption.exists(_.isInstanceOf[Identifier])
  case call: Call if isAddressOf(call) =>
    call.argument.l.size == 1 && call.argument.headOption.exists(_.isInstanceOf[Identifier])
  case call: Call if call.name == "<operator>.equals" || call.name == "<operator>.notEquals" =>
    val arguments = call.argument.l
    arguments.size == 2 && arguments.forall(supportedStructuredExpression(_, locals))
  case call: Call => isLocalObjectFieldAccess(call, locals)
}

def hasDirectSymbolArgument(value: Call): Boolean = {
  val arguments = value.argument.l
  arguments.size == 1 && arguments.head.isInstanceOf[Identifier] &&
    !isNullIdentifier(arguments.head.asInstanceOf[Identifier])
}

def exportedKind(value: Call, targetId: Long, locals: List[Local]): String = {
  if (value.id == targetId) "TARGET"
  else if (value.name == "<operator>.equals" || value.name == "<operator>.notEquals") "CONTROL"
  else if (allocationCall(value).nonEmpty && value.argument.headOption.exists(_.isInstanceOf[Identifier]))
    "ALLOCATION"
  else if (value.name == "free" && hasDirectSymbolArgument(value)) "DEALLOCATION"
  else if (value.name == "free") "OTHER"
  else if (value.name == "<operator>.assignment") {
    val arguments = value.argument.l
    val supportedSource = arguments.lift(1).exists(supportedStructuredExpression(_, locals))
    arguments.headOption match {
      case Some(_: Identifier) if supportedSource => "ASSIGNMENT"
      case Some(field: Call)
          if (field.name == "<operator>.indirectFieldAccess" ||
            isLocalObjectFieldAccess(field, locals)) && supportedSource => "FIELD_WRITE"
      case _ => "OTHER"
    }
  }
  else if (value.name == "<operator>.indirectFieldAccess") "FIELD_READ"
  else if (!value.name.startsWith("<operator>.")) "CALL"
  else "OTHER"
}

def node(
  value: Expression,
  kind: String,
  sourceFile: String,
  parameters: List[MethodParameterIn],
  locals: List[Local],
  declarations: List[TypeDecl]
): Obj = {
  val line = value.lineNumber.getOrElse(fail(s"node '${value.code}' has no source line"))
  val resultType = value match {
    case call: Call if isFieldAccess(call) =>
      directField(call, parameters, locals, declarations)._4
    case call: Call if isAddressOf(call) => "unresolved:ANY"
    case _: Call if kind == "CONTROL" => "builtin:bool"
    case call: Call if call.name == "<operator>.assignment" =>
      call.argument.headOption match {
        case Some(identifier: Identifier) =>
          semanticTypeId(
            declarationType(declarationFor(identifier, parameters, locals)),
            declarations
          )
        case Some(field: Call) if isFieldAccess(field) =>
          directField(field, parameters, locals, declarations)._4
        case _ => semanticTypeId(call.typeFullName, declarations)
      }
    case call: Call => semanticTypeId(call.typeFullName, declarations)
    case _ => semanticTypeId("int", declarations)
  }
  val targetCall = kind == "TARGET" && value.isInstanceOf[Call] &&
    !value.asInstanceOf[Call].name.startsWith("<operator>.")
  Obj(
    "id" -> Str(nodeId(value)),
    "kind" -> Str(kind),
    "code" -> Str(value.code),
    "type_id" -> Str(resultType),
    "location" -> location(sourceFile, line, value.columnNumber),
    "definitions" -> Arr.from(
      definedSymbols(value, parameters, locals, declarations, sourceFile)
    ),
    "uses" -> Arr.from(
      usedSymbols(value, parameters, locals, declarations, sourceFile)
    ),
    "field_accesses" -> Arr.from(fieldAccesses(value, parameters, locals, declarations)),
    "expression" -> (if (
      kind == "ALLOCATION" || kind == "DEALLOCATION" || kind == "CALL" ||
        kind == "OTHER" || targetCall
    )
      Null
    else expression(value, parameters, locals, declarations)),
    "call" -> (if (kind == "ALLOCATION")
      callJson(allocationCall(value.asInstanceOf[Call]).get, parameters, locals)
    else if (kind == "DEALLOCATION" || kind == "CALL")
      callJson(value.asInstanceOf[Call], parameters, locals)
    else if (targetCall)
      callJson(value.asInstanceOf[Call], parameters, locals)
    else Null)
  )
}

def localNode(
  local: Local,
  sourceFile: String,
  declarations: List[TypeDecl]
): Obj = Obj(
  "id" -> Str(nodeId(local)),
  "kind" -> Str("LOCAL"),
  "code" -> Str(local.code),
  "type_id" -> Str(semanticTypeId(local.typeFullName, declarations)),
  "location" -> location(
    sourceFile,
    local.lineNumber.getOrElse(1),
    local.columnNumber
  ),
  "definitions" -> Arr(symbol(local, declarations, None, sourceFile)),
  "uses" -> Arr(),
  "field_accesses" -> Arr(),
  "expression" -> Null,
  "call" -> Null
)

def reaches(
  start: Long,
  target: Long,
  outgoing: Map[Long, List[Long]]
): Boolean = {
  val pending = scala.collection.mutable.ArrayDeque(start)
  val visited = scala.collection.mutable.Set.empty[Long]
  while (pending.nonEmpty) {
    val current = pending.removeHead()
    if (current == target) return true
    if (visited.add(current)) pending.appendAll(outgoing.getOrElse(current, List.empty))
  }
  false
}

def nearestOperations(
  start: Long,
  operationIds: Set[Long],
  outgoing: Map[Long, List[Long]]
): Set[Long] = {
  val pending = scala.collection.mutable.ArrayDeque(start)
  val visited = scala.collection.mutable.Set.empty[Long]
  val result = scala.collection.mutable.Set.empty[Long]
  while (pending.nonEmpty) {
    val current = pending.removeHead()
    if (operationIds.contains(current)) result.add(current)
    else if (visited.add(current)) pending.appendAll(outgoing.getOrElse(current, List.empty))
  }
  result.toSet
}

def fieldKind(typeName: String): String =
  if (typeName.contains("[")) "ARRAY"
  else if (isFunctionPointer(typeName)) "FUNCTION_POINTER"
  else if (pointerDepth(typeName) > 0) "POINTER"
  else if (typeName.startsWith("union")) "UNION"
  else if (baseType(typeName) == "int") "INTEGER"
  else "OTHER"

def declarationKind(declaration: TypeDecl): String = {
  // Joern 4.0.662 exposes C struct/union kind only in TYPE_DECL source text.
  val source = declaration.code.stripLeading
  if (source.startsWith("union ") || source.startsWith("typedef union ")) "UNION"
  else "STRUCT"
}

def fieldJson(
  name: String,
  typeName: String,
  sourceFile: String,
  line: Int,
  column: Option[Int],
  declarations: List[TypeDecl]
): Obj = {
  val kind = fieldKind(typeName)
  val depth = pointerDepth(typeName)
  val json = Obj(
    "name" -> Str(name),
    "kind" -> Str(kind),
    "type_id" -> Str(fieldTypeId(typeName, declarations)),
    "pointer_depth" -> Num(depth),
    "location" -> location(sourceFile, line, column)
  )
  if (kind == "POINTER") {
    json("referenced_type_id") = Str(semanticTypeId(typeName, declarations))
  }
  json
}

@main def main(
  functionName: String,
  sourceFile: String,
  cpgSourceFile: String,
  cpgRoot: String,
  targetLine: Int,
  targetColumn: Int,
  outputFile: String,
  reasonFile: String
) = {
  this.reasonFile = Option(reasonFile).filter(_.nonEmpty)
  val requestedPath = Paths.get(cpgSourceFile).toAbsolutePath.normalize
  val requestedRoot = Paths.get(cpgRoot).toAbsolutePath.normalize
  val cpgRoots = cpg.metaData.root.l.map(root => Paths.get(root).toAbsolutePath.normalize)
  if (cpgRoots != List(requestedRoot))
    fail(s"CPG source root does not match requested root: ${cpgRoots.mkString(", ")}")
  val sourceDirectory = if (Files.isDirectory(requestedRoot)) requestedRoot else requestedRoot.getParent
  val methods = cpg.method.nameExact(functionName).internal.l.filter { method =>
    val file = Paths.get(method.filename)
    val resolved = if (file.isAbsolute) file.normalize else sourceDirectory.resolve(file).normalize
    resolved == requestedPath
  }
  if (methods.size != 1)
    fail(s"expected one internal method '$functionName', found ${methods.size}")
  val method = methods.head
  val parameters = method.parameter.l.sortBy(_.order)
  val methodLocals = method.local.l
  val declarations = cpg.typeDecl.filter(_.filename == method.filename).l

  val targetCandidates = method.ast.isCall.l.filter { call =>
    call.lineNumber.contains(targetLine) &&
      (targetColumn == 0 || call.columnNumber.contains(targetColumn))
  }
  if (targetCandidates.isEmpty)
    fail(s"no call expression at $sourceFile:$targetLine:${if (targetColumn == 0) "*" else targetColumn}")
  if (targetCandidates.size > 1)
    refuse("AMBIGUOUS_TARGET", s"ambiguous target at $sourceFile:$targetLine:${if (targetColumn == 0) "*" else targetColumn}: ${targetCandidates.size} call expressions")
  val target = targetCandidates.head

  val canonicalDeclarations = declarations
    .filter(hasFields)
    .flatMap(declaration => resolveDeclaration(declaration.name, declarations))
    .distinctBy(_.id)
    .sortBy(declaration => (declaration.lineNumber.getOrElse(Int.MaxValue), declaration.id))

  val controls = method.ast.isControlStructure.l
  val conditionsByControl = controls.map { control =>
    control.condition.isCall.headOption.getOrElse(
      fail(s"control structure '${control.code}' has no call condition")
    )
  }
  val controlByCondition = controls.zip(conditionsByControl).map { case (control, condition) =>
    condition.id -> control
  }.toMap

  val graphNodes = (method.ast.l ++ List(method.methodReturn)).distinctBy(_.id)
  val cfgOutgoing = graphNodes.map { current =>
    current.id -> current.out("CFG").id.l.filter(id => graphNodes.exists(_.id == id))
  }.toMap
  val reachingDefOutgoing = graphNodes.map { current =>
    current.id -> current.out("REACHING_DEF").id.l.filter(id => graphNodes.exists(_.id == id))
  }.toMap
  val controlDependencyOutgoing = graphNodes.map { current =>
    current.id -> current.out("CDG").id.l.filter(id => graphNodes.exists(_.id == id))
  }.toMap

  val conditionIds = conditionsByControl.map(_.id).toSet
  val targetReachingOperations = method.ast.isCall.l.filter { call =>
    val topLevel = !call.astParent.isCall
    call.id == target.id || (topLevel && !conditionIds.contains(call.id))
  }.filter(call => reaches(method.id, call.id, cfgOutgoing))
    .filter(call => reaches(call.id, target.id, cfgOutgoing))
  val relevantConditions = conditionsByControl
    .filter(call => reaches(method.id, call.id, cfgOutgoing))
    .filter(call => reaches(call.id, target.id, cfgOutgoing))
    .filter { condition =>
      targetReachingOperations.exists(operation =>
        reaches(condition.id, operation.id, controlDependencyOutgoing)
      )
    }
  val operations = (targetReachingOperations ++ relevantConditions)
    .distinctBy(_.id)
  if (!operations.exists(_.id == target.id))
    fail(s"target '${target.code}' is not CFG-reachable from method entry")
  val operationIds = operations.map(_.id).toSet

  val relevantLocals = operations
    .flatMap(operation => operation.ast.isIdentifier.l)
    .filterNot(isNullIdentifier)
    .flatMap(_.refsTo.l.collect { case local: Local => local })
    .distinctBy(_.id)
  val sliceNodes = relevantLocals
    .sortBy(local => (local.lineNumber.getOrElse(Int.MaxValue), local.id))
    .map(local => localNode(local, sourceFile, declarations)) ++
    operations
      .sortBy(operation => (
        operation.lineNumber.getOrElse(Int.MaxValue),
        operation.columnNumber.getOrElse(Int.MaxValue),
        operation.id
      ))
      .map { operation =>
        node(
          operation,
          exportedKind(operation, target.id, methodLocals),
          sourceFile,
          parameters,
          methodLocals,
          declarations
        )
      }

  val cfgEdges = operations.flatMap { operation =>
    cfgOutgoing.getOrElse(operation.id, List.empty).flatMap { successor =>
      nearestOperations(successor, operationIds, cfgOutgoing).map { nextOperation =>
        val branch = controlByCondition.get(operation.id) match {
          case Some(control) =>
            val trueIds = control.whenTrue.ast.id.toSet
            if (trueIds.contains(successor)) "TRUE" else "FALSE"
          case None => "NONE"
        }
        (operation.id, nextOperation, branch)
      }
    }
  }.distinct.sortBy(edge => (edge._1, edge._2, edge._3))

  val conditionBranches = conditionsByControl.map { condition =>
    val targetSuccessors = cfgOutgoing.getOrElse(condition.id, List.empty)
      .filter(successor => reaches(successor, target.id, cfgOutgoing))
    val branches = targetSuccessors.map { successor =>
      val trueIds = controlByCondition(condition.id).whenTrue.ast.id.toSet
      if (trueIds.contains(successor)) "TRUE" else "FALSE"
    }.distinct
    condition.id -> (if (branches.size == 1) branches.head else "UNKNOWN")
  }.toMap

  val controlEdges = operations.filter(operation => conditionIds.contains(operation.id)).flatMap {
    condition =>
      val controlledIds = condition.out("CDG").id.toSet
      operations.filterNot(_.id == condition.id).filter { operation =>
        operation.ast.id.toSet.exists(controlledIds.contains)
      }.map(operation => (condition.id, operation.id, conditionBranches(condition.id)))
  }.distinct.sortBy(edge => (edge._1, edge._2, edge._3))

  val operationUses = operations.map { operation =>
    operation.id -> usedIdentifiers(operation).map { identifier =>
      identifier -> declarationFor(identifier, parameters, methodLocals)
    }
  }.toMap
  val operationDefinitions = operations.map { operation =>
    operation.id -> definedIdentifiers(operation).map { identifier =>
      identifier -> declarationFor(identifier, parameters, methodLocals)
    }
  }.toMap
  val dataEdges = operations.flatMap { producer =>
    operationDefinitions(producer.id).flatMap { case (definition, declaration) =>
      operations.filterNot(_.id == producer.id).flatMap { consumer =>
        val matchingUses = operationUses(consumer.id).filter(_._2.id == declaration.id)
        if (matchingUses.exists { case (use, _) =>
          reaches(definition.id, use.id, reachingDefOutgoing)
        }) Some((producer.id, consumer.id, symbolId(declaration)))
        else None
      }
    }
  }.distinct.sortBy(edge => (edge._1, edge._2, edge._3))
  val fieldDataEdges = operations.flatMap { producer =>
    writtenFields(producer, methodLocals).flatMap { definition =>
      val (base, fieldName, _, _) = directField(
        definition, parameters, methodLocals, declarations
      )
      operations.filterNot(_.id == producer.id).flatMap { consumer =>
        val matchingReads = readFields(consumer, methodLocals).filter { read =>
          val (readBase, readField, _, _) = directField(
            read, parameters, methodLocals, declarations
          )
          readBase.id == base.id && readField == fieldName
        }
        if (matchingReads.exists(read => reaches(
          definition.id, read.id, reachingDefOutgoing
        ))) Some((producer.id, consumer.id, symbolId(base)))
        else None
      }
    }
  }.distinct

  val edges =
    cfgEdges.map { case (source, destination, branch) =>
      Obj(
        "source_id" -> Str(s"node:$source"),
        "target_id" -> Str(s"node:$destination"),
        "kind" -> Str("CFG"),
        "branch" -> Str(branch)
      )
    } ++
    controlEdges.map { case (source, destination, branch) =>
      Obj(
        "source_id" -> Str(s"node:$source"),
        "target_id" -> Str(s"node:$destination"),
        "kind" -> Str("CONTROL"),
        "branch" -> Str(branch)
      )
    } ++
    (dataEdges ++ fieldDataEdges).distinct
      .sortBy(edge => (edge._1, edge._2, edge._3))
      .map { case (source, destination, usedSymbol) =>
      Obj(
        "source_id" -> Str(s"node:$source"),
        "target_id" -> Str(s"node:$destination"),
        "kind" -> Str("DATA"),
        "branch" -> Str("NONE"),
        "symbol_id" -> Str(usedSymbol)
      )
    }

  val types = canonicalDeclarations.map { declaration =>
    val typeLine = declaration.lineNumber.getOrElse(1)
    val memberFields = declaration.member.l.map { member =>
      member.order -> fieldJson(
        member.name,
        member.typeFullName,
        sourceFile,
        member.lineNumber.getOrElse(typeLine),
        member.columnNumber,
        declarations
      )
    }
    val functionPointerFields = declaredFunctionPointers(declaration)
      .filter(local => isFunctionPointer(local.typeFullName))
      .map { local =>
        local.order -> fieldJson(
          local.name,
          local.typeFullName,
          sourceFile,
          local.lineNumber.getOrElse(typeLine),
          local.columnNumber,
          declarations
        )
      }
    Obj(
      "id" -> Str(declarationTypeId(declaration)),
      "name" -> Str(declaration.name),
      "kind" -> Str(declarationKind(declaration)),
      "location" -> location(sourceFile, typeLine, declaration.columnNumber),
      "fields" -> Arr.from((memberFields ++ functionPointerFields).sortBy(_._1).map(_._2))
    )
  }

  val targetLocation = location(
    sourceFile,
    target.lineNumber.getOrElse(targetLine),
    target.columnNumber
  )
  val result = Obj(
    "schema_version" -> Num(1),
    "target" -> Obj(
      "function" -> Str(functionName),
      "location" -> targetLocation,
      "node_id" -> Str(nodeId(target))
    ),
    "method" -> Obj(
      "id" -> Str(s"method:${method.id}"),
      "name" -> Str(method.name),
      "full_name" -> Str(method.fullName),
      "return_type_id" -> Str(semanticTypeId(method.methodReturn.typeFullName, declarations)),
      "location" -> location(
        sourceFile,
        method.lineNumber.getOrElse(1),
        method.columnNumber
      ),
      "parameters" -> Arr.from(parameters.map { parameter =>
        Obj(
          "id" -> Str(parameterId(parameter)),
          "name" -> Str(parameter.name),
          "type_id" -> Str(semanticTypeId(parameter.typeFullName, declarations)),
          "pointer_depth" -> Num(pointerDepth(parameter.typeFullName)),
          "index" -> Num(math.max(0, parameter.order - 1)),
          "location" -> location(
            sourceFile,
            parameter.lineNumber.getOrElse(method.lineNumber.getOrElse(1)),
            parameter.columnNumber
          )
        )
      })
    ),
    "types" -> Arr.from(types),
    "nodes" -> Arr.from(sliceNodes),
    "edges" -> Arr.from(edges)
  )

  Files.writeString(Paths.get(outputFile), ujson.write(result, indent = 2))
}
