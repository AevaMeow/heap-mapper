package heapmapper.cpg;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

public record CpgMethod(
        String id,
        String name,
        String fullName,
        String returnTypeId,
        SourceLocation location,
        List<Parameter> parameters) {

    public CpgMethod {
        requireText(id, "method id");
        requireText(name, "method name");
        requireText(fullName, "method full name");
        requireText(returnTypeId, "method return type id");
        Objects.requireNonNull(location, "method location");
        Objects.requireNonNull(parameters, "method parameters");
        parameters = List.copyOf(parameters);

        var ids = new HashSet<String>();
        var indexes = new HashSet<Integer>();
        for (Parameter parameter : parameters) {
            if (!ids.add(parameter.id())) {
                throw new IllegalArgumentException(
                        "duplicate method parameter id: " + parameter.id());
            }
            if (!indexes.add(parameter.index())) {
                throw new IllegalArgumentException(
                        "duplicate method parameter index: " + parameter.index());
            }
        }
    }

    public record Parameter(
            String id,
            String name,
            String typeId,
            int pointerDepth,
            int index,
            SourceLocation location) {

        public Parameter {
            requireText(id, "parameter id");
            requireText(name, "parameter name");
            requireText(typeId, "parameter type id");
            Objects.requireNonNull(location, "parameter location");
            if (pointerDepth < 0) {
                throw new IllegalArgumentException("parameter pointer depth must not be negative");
            }
            if (index < 0) {
                throw new IllegalArgumentException("parameter index must not be negative");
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
