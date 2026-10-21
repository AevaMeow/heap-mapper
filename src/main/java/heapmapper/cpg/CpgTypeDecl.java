package heapmapper.cpg;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

public record CpgTypeDecl(
        String id,
        String name,
        Kind kind,
        SourceLocation location,
        List<Field> fields) {

    public enum Kind {
        STRUCT,
        UNION,
        ENUM,
        TYPEDEF,
        BUILTIN,
        OTHER
    }

    public enum FieldKind {
        INTEGER,
        POINTER,
        ARRAY,
        UNION,
        FUNCTION_POINTER,
        OTHER
    }

    public CpgTypeDecl {
        requireText(id, "type id");
        requireText(name, "type name");
        Objects.requireNonNull(kind, "type kind");
        Objects.requireNonNull(location, "type location");
        Objects.requireNonNull(fields, "type fields");
        fields = List.copyOf(fields);

        var names = new HashSet<String>();
        for (Field field : fields) {
            if (!names.add(field.name())) {
                throw new IllegalArgumentException(
                        "duplicate field '" + field.name() + "' in type " + id);
            }
        }
    }

    public record Field(
            String name,
            FieldKind kind,
            String typeId,
            String referencedTypeId,
            int pointerDepth,
            SourceLocation location) {

        public Field(
                String name,
                FieldKind kind,
                String typeId,
                String referencedTypeId,
                SourceLocation location) {
            this(
                    name,
                    kind,
                    typeId,
                    referencedTypeId,
                    kind == FieldKind.POINTER || kind == FieldKind.FUNCTION_POINTER ? 1 : 0,
                    location);
        }

        public Field {
            requireText(name, "field name");
            Objects.requireNonNull(kind, "field kind");
            requireText(typeId, "field type id");
            Objects.requireNonNull(location, "field location");
            if (kind == FieldKind.POINTER) {
                requireText(referencedTypeId, "pointer field referenced type id");
            } else if (referencedTypeId != null) {
                throw new IllegalArgumentException(
                        "non-pointer field '" + name + "' must not reference another type");
            }
            if ((kind == FieldKind.POINTER || kind == FieldKind.FUNCTION_POINTER)
                    && pointerDepth < 1) {
                throw new IllegalArgumentException(
                        "pointer field '" + name + "' requires positive pointer depth");
            }
            if (kind != FieldKind.POINTER
                    && kind != FieldKind.FUNCTION_POINTER
                    && pointerDepth != 0) {
                throw new IllegalArgumentException(
                        "non-pointer field '" + name + "' must have pointer depth 0");
            }
        }
    }

    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
