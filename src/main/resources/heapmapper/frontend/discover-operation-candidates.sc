import io.shiftleft.codepropertygraph.generated.nodes.*
import java.nio.file.{Files, Paths}
import ujson.{Arr, Num, Obj, Str}

def isDirectSymbol(identifier: Identifier): Boolean =
  identifier.refsTo.l.exists {
    case _: MethodParameterIn | _: Local => true
    case _ => false
  }

def astAncestors(node: AstNode): List[AstNode] = node.astParent match {
  case method: Method => List(method)
  case parent => parent :: astAncestors(parent)
}

def hasAncestorOperator(node: AstNode, names: Set[String]): Boolean =
  astAncestors(node).exists {
    case call: Call => names.contains(call.name)
    case _ => false
  }

def isWriteOrUnevaluated(field: Call): Boolean = {
  val directWrite = field.astParent match {
    case parent: Call if parent.name.startsWith("<operator>.assignment") =>
      parent.argument.headOption.exists(_.id == field.id)
    case parent: Call if Set(
      "<operator>.preIncrement",
      "<operator>.postIncrement",
      "<operator>.preDecrement",
      "<operator>.postDecrement"
    ).contains(parent.name) => true
    case _ => false
  }
  directWrite || hasAncestorOperator(
    field,
    Set("<operator>.addressOf", "<operator>.sizeOf")
  )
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

def fieldRead(call: Call, functionName: String, sourceFile: String): Option[Obj] = {
  val arguments = call.argument.l
  if (
    call.name != "<operator>.indirectFieldAccess" ||
      arguments.size != 2 ||
      isWriteOrUnevaluated(call)
  ) None
  else (arguments.head, arguments(1), call.lineNumber, call.columnNumber) match {
    case (
      base: Identifier,
      field: FieldIdentifier,
      Some(line),
      Some(column)
    ) if isDirectSymbol(base) => Some(Obj(
      "kind" -> Str("FIELD_READ"),
      "function" -> Str(functionName),
      "location" -> Obj(
        "file" -> Str(sourceFile),
        "line" -> Num(line),
        "column" -> Num(column)
      ),
      "code" -> Str(call.code),
      "base_symbol" -> Str(base.name),
      "field_name" -> Str(field.canonicalName)
    ))
    case _ => None
  }
}

def directFree(
  call: Call,
  functionName: String,
  sourceFile: String,
  internalMethodFullNames: Set[String]
): Option[Obj] = {
  val arguments = call.argument.l
  if (
    call.name != "free" ||
      call.methodFullName != "free" ||
      internalMethodFullNames.contains(call.methodFullName) ||
      isUnevaluated(call) ||
      arguments.size != 1
  ) None
  else (arguments.head, call.lineNumber, call.columnNumber) match {
    case (argument: Identifier, Some(line), Some(column)) if isDirectSymbol(argument) =>
      Some(Obj(
        "kind" -> Str("FREE"),
        "function" -> Str(functionName),
        "location" -> Obj(
          "file" -> Str(sourceFile),
          "line" -> Num(line),
          "column" -> Num(column)
        ),
        "code" -> Str(call.code),
        "argument_symbol" -> Str(argument.name)
      ))
    case _ => None
  }
}

@main def main(
  sourceFile: String,
  cpgSourceFile: String,
  cpgRoot: String,
  outputFile: String
) = {
  val requestedPath = Paths.get(cpgSourceFile).toAbsolutePath.normalize
  val requestedRoot = Paths.get(cpgRoot).toAbsolutePath.normalize
  val cpgRoots = cpg.metaData.root.l.map(root => Paths.get(root).toAbsolutePath.normalize)
  if (cpgRoots != List(requestedRoot))
    throw new IllegalArgumentException(
      s"CPG source root does not match requested root: ${cpgRoots.mkString(", ")}"
    )
  val sourceDirectory = if (Files.isDirectory(requestedRoot)) requestedRoot else requestedRoot.getParent
  val methods = cpg.method.internal.l
    .filterNot(_.name == "<global>")
    .filter { method =>
      val file = Paths.get(method.filename)
      val resolved = if (file.isAbsolute) file.normalize else sourceDirectory.resolve(file).normalize
      resolved == requestedPath
    }
  val internalMethodFullNames = methods.map(_.fullName).toSet
  val candidates = methods.flatMap { method =>
    val graphNodes = (method.ast.l ++ List(method.methodReturn)).distinctBy(_.id)
    val graphNodeIds = graphNodes.map(_.id).toSet
    val cfgOutgoing = graphNodes.map { current =>
      current.id -> current.out("CFG").id.l.filter(graphNodeIds.contains)
    }.toMap
    method.ast.isCall.l.filter(call => reaches(method.id, call.id, cfgOutgoing)).flatMap { call =>
      fieldRead(call, method.name, sourceFile).orElse(
        directFree(call, method.name, sourceFile, internalMethodFullNames)
      )
    }
  }.sortBy { candidate =>
    val location = candidate("location")
    (
      location("file").str,
      candidate("function").str,
      location("line").num.toInt,
      location("column").num.toInt,
      candidate("kind").str,
      candidate("code").str
    )
  }

  val result = Obj(
    "schema_version" -> Num(1),
    "candidates" -> Arr.from(candidates)
  )
  Files.writeString(Paths.get(outputFile), ujson.write(result, indent = 2))
}
