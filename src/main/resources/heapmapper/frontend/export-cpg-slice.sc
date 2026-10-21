import io.shiftleft.codepropertygraph.generated.nodes.*
import java.nio.file.{Files, Paths}
import ujson.{Arr, Null, Num, Obj, Str, Value}

def fail(message: String): Nothing =
  throw new IllegalArgumentException(message) with scala.util.control.NoStackTrace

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

def symbolId(parameter: MethodParameterIn): String = s"symbol:${parameter.id}"

def parameterFor(identifier: Identifier, parameters: List[MethodParameterIn]): MethodParameterIn = {
  val declarationIds = identifier.refsTo.l.collect {
    case parameter: MethodParameterIn => parameter.id
  }.toSet
  parameters.find(parameter => declarationIds.contains(parameter.id)).getOrElse(
    fail(s"unsupported non-parameter symbol '${identifier.name}'")
  )
}

def symbol(parameter: MethodParameterIn, declarations: List[TypeDecl]): Obj =
  Obj(
    "id" -> Str(symbolId(parameter)),
    "declaration_id" -> Str(parameterId(parameter)),
    "name" -> Str(parameter.name),
    "type_id" -> Str(semanticTypeId(parameter.typeFullName, declarations)),
    "pointer_depth" -> Num(pointerDepth(parameter.typeFullName))
  )

def fieldTypeId(typeName: String, declarations: List[TypeDecl]): String =
  if (pointerDepth(typeName) > 0) pointerTypeId(typeName, declarations)
  else semanticTypeId(typeName, declarations)

def directField(
  call: Call,
  parameters: List[MethodParameterIn],
  declarations: List[TypeDecl]
): (MethodParameterIn, String, String, String) = {
  val arguments = call.argument.l
  if (arguments.size != 2) fail(s"unsupported field access '${call.code}'")
  val base = arguments.head match {
    case identifier: Identifier => parameterFor(identifier, parameters)
    case _ => fail(s"only one-level field access is supported: '${call.code}'")
  }
  val fieldName = arguments(1) match {
    case field: FieldIdentifier => field.canonicalName
    case _ => fail(s"field access has no field identifier: '${call.code}'")
  }
  val declaration = resolveDeclaration(base.typeFullName, declarations).getOrElse(
    fail(s"missing type declaration for '${baseType(base.typeFullName)}'")
  )
  val member = declaration.member.nameExact(fieldName).headOption.getOrElse(
    fail(s"type '${declaration.name}' has no field '$fieldName'")
  )
  (base, fieldName, declarationTypeId(declaration), fieldTypeId(member.typeFullName, declarations))
}

def expression(
  value: Expression,
  parameters: List[MethodParameterIn],
  declarations: List[TypeDecl]
): Value = value match {
  case identifier: Identifier if identifier.code.contains("NULL") =>
    Obj("kind" -> Str("NULL"))
  case identifier: Identifier =>
    val parameter = parameterFor(identifier, parameters)
    Obj("kind" -> Str("SYMBOL"), "symbol_id" -> Str(symbolId(parameter)))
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
      "left" -> expression(arguments.head, parameters, declarations),
      "right" -> expression(arguments(1), parameters, declarations)
    )
  case call: Call if call.name == "<operator>.indirectFieldAccess" =>
    val (base, fieldName, ownerType, resultType) = directField(call, parameters, declarations)
    Obj(
      "kind" -> Str("FIELD"),
      "base_symbol_id" -> Str(symbolId(base)),
      "field_name" -> Str(fieldName),
      "owner_type_id" -> Str(ownerType),
      "result_type_id" -> Str(resultType)
    )
  case other => fail(s"unsupported expression '${other.code}' (${other.label})")
}

def usedParameters(value: Expression, parameters: List[MethodParameterIn]): List[MethodParameterIn] =
  value.ast.isIdentifier.l
    .filterNot(_.code.contains("NULL"))
    .map(identifier => parameterFor(identifier, parameters))
    .distinctBy(_.id)

def fieldAccesses(
  value: Expression,
  parameters: List[MethodParameterIn],
  declarations: List[TypeDecl]
): List[Obj] =
  value.ast.isCall.nameExact("<operator>.indirectFieldAccess").l.map { call =>
    val (base, fieldName, ownerType, resultType) = directField(call, parameters, declarations)
    Obj(
      "base_symbol_id" -> Str(symbolId(base)),
      "field_name" -> Str(fieldName),
      "owner_type_id" -> Str(ownerType),
      "result_type_id" -> Str(resultType),
      "access" -> Str("READ")
    )
  }

def node(
  value: Expression,
  kind: String,
  sourceFile: String,
  parameters: List[MethodParameterIn],
  declarations: List[TypeDecl]
): Obj = {
  val line = value.lineNumber.getOrElse(fail(s"node '${value.code}' has no source line"))
  val resultType = value match {
    case call: Call if call.name == "<operator>.indirectFieldAccess" =>
      directField(call, parameters, declarations)._4
    case _: Call if kind == "CONTROL" => "builtin:bool"
    case _ => semanticTypeId("int", declarations)
  }
  Obj(
    "id" -> Str(s"node:${value.id}"),
    "kind" -> Str(kind),
    "code" -> Str(value.code),
    "type_id" -> Str(resultType),
    "location" -> location(sourceFile, line, value.columnNumber),
    "definitions" -> Arr(),
    "uses" -> Arr.from(usedParameters(value, parameters).map(parameter => symbol(parameter, declarations))),
    "field_accesses" -> Arr.from(fieldAccesses(value, parameters, declarations)),
    "expression" -> expression(value, parameters, declarations),
    "call" -> Null
  )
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
  targetLine: Int,
  targetColumn: Int,
  outputFile: String
) = {
  val methods = cpg.method.nameExact(functionName).internal.l
  if (methods.size != 1)
    fail(s"expected one internal method '$functionName', found ${methods.size}")
  val method = methods.head
  val parameters = method.parameter.l.sortBy(_.order)
  val declarations = cpg.typeDecl.filter(_.filename == method.filename).l

  val targetCandidates = method.ast.isCall.l.filter { call =>
    call.lineNumber.contains(targetLine) &&
      (targetColumn == 0 || call.columnNumber.contains(targetColumn))
  }
  if (targetCandidates.isEmpty)
    fail(s"no call expression at $sourceFile:$targetLine:${if (targetColumn == 0) "*" else targetColumn}")
  val target = targetCandidates.sortBy(call => (call.columnNumber.getOrElse(Int.MaxValue), call.id)).head

  val canonicalDeclarations = declarations
    .filter(hasFields)
    .flatMap(declaration => resolveDeclaration(declaration.name, declarations))
    .distinctBy(_.id)
    .sortBy(declaration => (declaration.lineNumber.getOrElse(Int.MaxValue), declaration.id))

  val enclosingControls = method.ast.isControlStructure.l.flatMap { control =>
    val trueCalls = control.whenTrue.ast.isCall.id.toSet
    val falseCalls = control.whenFalse.ast.isCall.id.toSet
    if (trueCalls.contains(target.id)) Some((control, "TRUE"))
    else if (falseCalls.contains(target.id)) Some((control, "FALSE"))
    else None
  }.sortBy(_._1.lineNumber.getOrElse(Int.MaxValue))

  val conditions = enclosingControls.map { case (control, _) =>
    control.condition.isCall.headOption.getOrElse(
      fail(s"control structure '${control.code}' has no call condition")
    )
  }
  val sliceNodes =
    conditions.map(condition => node(condition, "CONTROL", sourceFile, parameters, declarations)) :+
      node(target, "TARGET", sourceFile, parameters, declarations)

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
      "node_id" -> Str(s"node:${target.id}")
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
    "edges" -> Arr.from(enclosingControls.zip(conditions).map { case ((_, branch), condition) =>
      Obj(
        "source_id" -> Str(s"node:${condition.id}"),
        "target_id" -> Str(s"node:${target.id}"),
        "kind" -> Str("CONTROL"),
        "branch" -> Str(branch)
      )
    })
  )

  Files.writeString(Paths.get(outputFile), ujson.write(result, indent = 2))
}
