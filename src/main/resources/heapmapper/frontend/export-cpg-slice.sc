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

def typeId(typeName: String): String = {
  val base = baseType(typeName)
  val builtins = Set(
    "void", "char", "signed char", "unsigned char", "short", "unsigned short",
    "int", "unsigned int", "long", "unsigned long", "long long",
    "unsigned long long", "float", "double", "long double", "bool", "_Bool"
  )
  if (builtins.contains(base)) s"builtin:$base" else s"type:$base"
}

def pointerTypeId(typeName: String): String =
  s"${typeId(typeName)}:pointer:${pointerDepth(typeName)}"

def location(file: String, line: Int, column: Option[Int]): Obj =
  Obj(
    "file" -> Str(file),
    "line" -> Num(line),
    "column" -> column.map(value => Num(value): Value).getOrElse(Null)
  )

def parameterId(parameter: MethodParameterIn): String = s"parameter:${parameter.id}"

def symbolId(parameter: MethodParameterIn): String = s"symbol:${parameter.id}"

def parameterFor(name: String, parameters: List[MethodParameterIn]): MethodParameterIn =
  parameters.find(_.name == name).getOrElse(fail(s"unsupported symbol '$name'"))

def symbol(parameter: MethodParameterIn): Obj =
  Obj(
    "id" -> Str(symbolId(parameter)),
    "declaration_id" -> Str(parameterId(parameter)),
    "name" -> Str(parameter.name),
    "type_id" -> Str(typeId(parameter.typeFullName)),
    "pointer_depth" -> Num(pointerDepth(parameter.typeFullName))
  )

def directField(
  call: Call,
  parameters: List[MethodParameterIn],
  declarations: Map[String, TypeDecl]
): (MethodParameterIn, String, String, String) = {
  val arguments = call.argument.l
  if (arguments.size != 2) fail(s"unsupported field access '${call.code}'")
  val base = arguments.head match {
    case identifier: Identifier => parameterFor(identifier.name, parameters)
    case _ => fail(s"only one-level field access is supported: '${call.code}'")
  }
  val fieldName = arguments(1) match {
    case field: FieldIdentifier => field.canonicalName
    case _ => fail(s"field access has no field identifier: '${call.code}'")
  }
  val ownerName = baseType(base.typeFullName)
  val declaration = declarations.getOrElse(
    ownerName,
    fail(s"missing type declaration for '$ownerName'")
  )
  val member = declaration.member.nameExact(fieldName).headOption.getOrElse(
    fail(s"type '$ownerName' has no field '$fieldName'")
  )
  val resultType =
    if (pointerDepth(member.typeFullName) > 0) pointerTypeId(member.typeFullName)
    else typeId(member.typeFullName)
  (base, fieldName, s"type:$ownerName", resultType)
}

def expression(
  value: Expression,
  parameters: List[MethodParameterIn],
  declarations: Map[String, TypeDecl]
): Value = value match {
  case identifier: Identifier if identifier.code.contains("NULL") =>
    Obj("kind" -> Str("NULL"))
  case identifier: Identifier =>
    val parameter = parameterFor(identifier.name, parameters)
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
    .map(identifier => parameterFor(identifier.name, parameters))
    .distinctBy(_.id)

def fieldAccesses(
  value: Expression,
  parameters: List[MethodParameterIn],
  declarations: Map[String, TypeDecl]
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
  declarations: Map[String, TypeDecl]
): Obj = {
  val line = value.lineNumber.getOrElse(fail(s"node '${value.code}' has no source line"))
  val resultType = value match {
    case call: Call if call.name == "<operator>.indirectFieldAccess" =>
      directField(call, parameters, declarations)._4
    case _: Call if kind == "CONTROL" => "builtin:bool"
    case _ => typeId("int")
  }
  Obj(
    "id" -> Str(s"node:${value.id}"),
    "kind" -> Str(kind),
    "code" -> Str(value.code),
    "type_id" -> Str(resultType),
    "location" -> location(sourceFile, line, value.columnNumber),
    "definitions" -> Arr(),
    "uses" -> Arr.from(usedParameters(value, parameters).map(symbol)),
    "field_accesses" -> Arr.from(fieldAccesses(value, parameters, declarations)),
    "expression" -> expression(value, parameters, declarations),
    "call" -> Null
  )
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

  val targetCandidates = method.ast.isCall.l.filter { call =>
    call.lineNumber.contains(targetLine) &&
      (targetColumn == 0 || call.columnNumber.contains(targetColumn))
  }
  if (targetCandidates.isEmpty)
    fail(s"no call expression at $sourceFile:$targetLine:${if (targetColumn == 0) "*" else targetColumn}")
  val target = targetCandidates.sortBy(call => (call.columnNumber.getOrElse(Int.MaxValue), call.id)).head

  val requiredTypes = parameters
    .filter(parameter => pointerDepth(parameter.typeFullName) > 0)
    .map(parameter => baseType(parameter.typeFullName))
    .toSet
  val declarations = requiredTypes.map { name =>
    val candidates = cpg.typeDecl.nameExact(name).l.filter(_.member.nonEmpty)
    val declaration = candidates.find(_.fullName == name).orElse(candidates.headOption).getOrElse(
      fail(s"missing type declaration for '$name'")
    )
    name -> declaration
  }.toMap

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

  val types = declarations.toList.sortBy(_._1).map { case (name, declaration) =>
    val line = declaration.lineNumber.getOrElse(1)
    val fields = declaration.member.l.map { member =>
      val depth = pointerDepth(member.typeFullName)
      val kind = if (depth > 0) "POINTER" else if (typeId(member.typeFullName).startsWith("builtin:")) "INTEGER" else "OTHER"
      val json = Obj(
        "name" -> Str(member.name),
        "kind" -> Str(kind),
        "type_id" -> Str(if (depth > 0) pointerTypeId(member.typeFullName) else typeId(member.typeFullName)),
        "location" -> location(sourceFile, member.lineNumber.getOrElse(line), member.columnNumber)
      )
      if (depth > 0) json("referenced_type_id") = Str(typeId(member.typeFullName))
      json
    }
    Obj(
      "id" -> Str(s"type:$name"),
      "name" -> Str(name),
      "kind" -> Str("STRUCT"),
      "location" -> location(sourceFile, line, declaration.columnNumber),
      "fields" -> Arr.from(fields)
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
      "return_type_id" -> Str(typeId(method.methodReturn.typeFullName)),
      "location" -> location(
        sourceFile,
        method.lineNumber.getOrElse(1),
        method.columnNumber
      ),
      "parameters" -> Arr.from(parameters.map { parameter =>
        Obj(
          "id" -> Str(parameterId(parameter)),
          "name" -> Str(parameter.name),
          "type_id" -> Str(typeId(parameter.typeFullName)),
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
