package heapmapper.extractor

import heapmapper.cpg.CpgExpression
import heapmapper.cpg.CpgMethod
import heapmapper.cpg.CpgNode
import heapmapper.cpg.CpgSlice
import heapmapper.cpg.CpgTarget
import heapmapper.cpg.CpgTypeDecl
import heapmapper.cpg.SourceLocation
import heapmapper.cpg.TargetPoint
import heapmapper.model.FieldModel
import spock.lang.Specification
import spock.lang.Unroll

import static heapmapper.extractor.UnsupportedCpgStructureException.Reason

class CpgStructureExtractorSpec extends Specification {

    private static final String FILE = "fixture.c"
    private static final SourceLocation TYPE_LOCATION = new SourceLocation(FILE, 1, 1)
    private static final SourceLocation METHOD_LOCATION = new SourceLocation(FILE, 20, 1)
    private static final SourceLocation TARGET_LOCATION = new SourceLocation(FILE, 30, 12)

    @Unroll
    def "extracts recursive type #typeName without classifying heap shape"() {
        given:
        def typeId = "type:${typeName}"
        def declaration = structure(typeId, typeName, fieldFactory(typeId))

        when:
        def model = new CpgStructureExtractor().extract(slice(
            [declaration],
            [parameter("root", typeId, 1, 0)]
        ))

        then:
        model.name() == typeName
        model.fields() == expectedFields

        where:
        typeName       | fieldFactory                                      | expectedFields
        "Cell"         | { id -> [integer("payload"), pointer("link", id)] } |
            [FieldModel.intField("payload"), FieldModel.pointerField("link", "Cell")]
        "Entry"        | { id -> [integer("id"), pointer("previous", id), pointer("following", id)] } |
            [FieldModel.intField("id"), FieldModel.pointerField("previous", "Entry"), FieldModel.pointerField("following", "Entry")]
        "Vertex"       | { id -> [integer("payload"), pointer("childA", id), pointer("childB", id)] } |
            [FieldModel.intField("payload"), FieldModel.pointerField("childA", "Vertex"), FieldModel.pointerField("childB", "Vertex")]
        "QuasarBucket" | { id -> [integer("spectralIndex"), pointer("wormholePort", id), pointer("echoSpine", id)] } |
            [FieldModel.intField("spectralIndex"), FieldModel.pointerField("wormholePort", "QuasarBucket"), FieldModel.pointerField("echoSpine", "QuasarBucket")]
    }

    def "extracts one shared root type from multiple pointer parameters"() {
        when:
        def model = new CpgStructureExtractor().extract(multipleRootsSlice())

        then:
        model.name() == "Pair"
        model.fields() == [
            FieldModel.intField("value"),
            FieldModel.pointerField("next", "Pair")
        ]
    }

    @Unroll
    def "reports #expectedReason for #label"() {
        when:
        new CpgStructureExtractor().extract(inputSlice)

        then:
        def error = thrown(UnsupportedCpgStructureException)
        error.reason() == expectedReason
        error.reasonCode() == expectedReason.name()

        where:
        label                         | inputSlice                                      | expectedReason
        "no pointer parameter"        | noRootPointerSlice()                           | Reason.NO_ROOT_POINTER
        "multiple root types"         | differentRootsSlice()                         | Reason.MULTIPLE_ROOT_POINTERS
        "root pointer depth two"      | rootDepthTwoSlice()                            | Reason.POINTER_DEPTH_GT_ONE
        "field pointer depth two"     | fieldDepthTwoSlice()                           | Reason.POINTER_DEPTH_GT_ONE
        "unsupported scalar field"    | unsupportedFieldSlice()                        | Reason.UNSUPPORTED_FIELD_TYPE
        "array field"                 | arrayFieldSlice()                              | Reason.ARRAY_FIELD
        "union root"                  | unionRootSlice()                               | Reason.UNION_TYPE
        "pointer to union"            | pointerToUnionSlice()                          | Reason.UNION_TYPE
        "function pointer field"      | functionPointerSlice()                         | Reason.FUNCTION_POINTER_FIELD
        "foreign struct pointer"      | foreignPointerSlice()                          | Reason.FOREIGN_STRUCT_POINTER
        "heterogeneous recursion"     | heterogeneousRecursionSlice()                  | Reason.HETEROGENEOUS_RECURSION
        "three-type recursion"        | threeTypeRecursionSlice()                      | Reason.HETEROGENEOUS_RECURSION
        "unresolved root type"        | unresolvedTypeSlice()                          | Reason.UNRESOLVED_TYPE
        "no recursive pointer field"  | noRecursionSlice()                             | Reason.NO_RECURSIVE_POINTER_FIELD
        "target outside slice method" | targetMethodMismatchSlice()                    | Reason.AMBIGUOUS_TARGET_METHOD
    }

    private static CpgSlice noRootPointerSlice() {
        def type = structure("type:Scalar", "Scalar", [integer("value")])
        slice([type], [parameter("value", "type:Scalar", 0, 0)])
    }

    private static CpgSlice multipleRootsSlice() {
        def type = recursive("type:Pair", "Pair")
        slice([type], [
            parameter("first", type.id(), 1, 0),
            parameter("second", type.id(), 1, 1)
        ])
    }

    private static CpgSlice differentRootsSlice() {
        def first = recursive("type:First", "First")
        def second = recursive("type:Second", "Second")
        slice([first, second], [
            parameter("first", first.id(), 1, 0),
            parameter("second", second.id(), 1, 1)
        ])
    }

    private static CpgSlice rootDepthTwoSlice() {
        def type = recursive("type:Deep", "Deep")
        slice([type], [parameter("root", type.id(), 2, 0)])
    }

    private static CpgSlice fieldDepthTwoSlice() {
        def id = "type:DeepField"
        def type = structure(id, "DeepField", [pointer("nested", id, 2)])
        slice([type], [parameter("root", id, 1, 0)])
    }

    private static CpgSlice unsupportedFieldSlice() {
        def id = "type:OddScalar"
        def type = structure(id, "OddScalar", [
            field("ratio", CpgTypeDecl.FieldKind.OTHER, "builtin:double", null, 0),
            pointer("again", id)
        ])
        slice([type], [parameter("root", id, 1, 0)])
    }

    private static CpgSlice arrayFieldSlice() {
        def id = "type:ArrayHolder"
        def type = structure(id, "ArrayHolder", [
            field("values", CpgTypeDecl.FieldKind.ARRAY, "builtin:int:array", null, 0),
            pointer("again", id)
        ])
        slice([type], [parameter("root", id, 1, 0)])
    }

    private static CpgSlice unionRootSlice() {
        def id = "type:Variant"
        def type = new CpgTypeDecl(
            id,
            "Variant",
            CpgTypeDecl.Kind.UNION,
            TYPE_LOCATION,
            [pointer("again", id)]
        )
        slice([type], [parameter("root", id, 1, 0)])
    }

    private static CpgSlice functionPointerSlice() {
        def id = "type:CallbackHolder"
        def type = structure(id, "CallbackHolder", [
            field("callback", CpgTypeDecl.FieldKind.FUNCTION_POINTER, "function:int", null, 1),
            pointer("again", id)
        ])
        slice([type], [parameter("root", id, 1, 0)])
    }

    private static CpgSlice pointerToUnionSlice() {
        def rootId = "type:UnionCarrier"
        def unionId = "type:Choice"
        def root = structure(rootId, "UnionCarrier", [
            pointer("again", rootId),
            pointer("choice", unionId)
        ])
        def union = new CpgTypeDecl(
            unionId,
            "Choice",
            CpgTypeDecl.Kind.UNION,
            TYPE_LOCATION,
            [integer("selected")]
        )
        slice([root, union], [parameter("root", rootId, 1, 0)])
    }

    private static CpgSlice foreignPointerSlice() {
        def rootId = "type:Carrier"
        def metadataId = "type:Metadata"
        def root = structure(rootId, "Carrier", [
            integer("value"),
            pointer("next", rootId),
            pointer("metadata", metadataId)
        ])
        def metadata = structure(metadataId, "Metadata", [integer("id")])
        slice([root, metadata], [parameter("root", rootId, 1, 0)])
    }

    private static CpgSlice heterogeneousRecursionSlice() {
        def firstId = "type:FirstKind"
        def secondId = "type:SecondKind"
        def first = structure(firstId, "FirstKind", [pointer("nextKind", secondId)])
        def second = structure(secondId, "SecondKind", [pointer("backKind", firstId)])
        slice([first, second], [parameter("root", firstId, 1, 0)])
    }

    private static CpgSlice threeTypeRecursionSlice() {
        def firstId = "type:FirstRing"
        def secondId = "type:SecondRing"
        def thirdId = "type:ThirdRing"
        def first = structure(firstId, "FirstRing", [pointer("toSecond", secondId)])
        def second = structure(secondId, "SecondRing", [pointer("toThird", thirdId)])
        def third = structure(thirdId, "ThirdRing", [pointer("toFirst", firstId)])
        slice([first, second, third], [parameter("root", firstId, 1, 0)])
    }

    private static CpgSlice unresolvedTypeSlice() {
        slice([], [parameter("root", "type:Missing", 1, 0)])
    }

    private static CpgSlice noRecursionSlice() {
        def type = structure("type:Flat", "Flat", [integer("value")])
        slice([type], [parameter("root", type.id(), 1, 0)])
    }

    private static CpgSlice targetMethodMismatchSlice() {
        def type = recursive("type:Detached", "Detached")
        slice(
            [type],
            [parameter("root", type.id(), 1, 0)],
            new SourceLocation("other.c", 20, 1)
        )
    }

    private static CpgTypeDecl recursive(String id, String name) {
        structure(id, name, [integer("value"), pointer("next", id)])
    }

    private static CpgTypeDecl structure(
        String id,
        String name,
        List<CpgTypeDecl.Field> fields
    ) {
        new CpgTypeDecl(id, name, CpgTypeDecl.Kind.STRUCT, TYPE_LOCATION, fields)
    }

    private static CpgTypeDecl.Field integer(String name) {
        field(name, CpgTypeDecl.FieldKind.INTEGER, "builtin:int", null, 0)
    }

    private static CpgTypeDecl.Field pointer(String name, String referencedTypeId, int depth = 1) {
        field(
            name,
            CpgTypeDecl.FieldKind.POINTER,
            "${referencedTypeId}:pointer:${depth}",
            referencedTypeId,
            depth
        )
    }

    private static CpgTypeDecl.Field field(
        String name,
        CpgTypeDecl.FieldKind kind,
        String typeId,
        String referencedTypeId,
        int pointerDepth
    ) {
        new CpgTypeDecl.Field(
            name,
            kind,
            typeId,
            referencedTypeId,
            pointerDepth,
            TYPE_LOCATION
        )
    }

    private static CpgMethod.Parameter parameter(
        String name,
        String typeId,
        int pointerDepth,
        int index
    ) {
        new CpgMethod.Parameter(
            "parameter:${name}",
            name,
            typeId,
            pointerDepth,
            index,
            METHOD_LOCATION
        )
    }

    private static CpgSlice slice(
        List<CpgTypeDecl> types,
        List<CpgMethod.Parameter> parameters,
        SourceLocation methodLocation = METHOD_LOCATION
    ) {
        def method = new CpgMethod(
            "method:inspect",
            "inspect",
            "inspect",
            "builtin:void",
            methodLocation,
            parameters
        )
        def targetNode = new CpgNode(
            "node:target",
            CpgNode.Kind.TARGET,
            "target",
            null,
            TARGET_LOCATION,
            [],
            [],
            [],
            new CpgExpression.NullLiteral(),
            null
        )
        new CpgSlice(
            CpgSlice.CURRENT_SCHEMA_VERSION,
            new CpgTarget(new TargetPoint("inspect", TARGET_LOCATION), targetNode.id()),
            method,
            types,
            [targetNode],
            []
        )
    }
}
