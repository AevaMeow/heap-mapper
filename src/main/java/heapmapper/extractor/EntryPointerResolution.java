package heapmapper.extractor;

import heapmapper.cpg.CpgMethod;
import heapmapper.cpg.CpgNode;

import java.util.Objects;

/** Structural link between the method entry parameter and its path symbol. */
public record EntryPointerResolution(
        CpgMethod.Parameter parameter,
        CpgNode.Symbol symbol) {

    public EntryPointerResolution {
        Objects.requireNonNull(parameter, "entry pointer parameter");
        Objects.requireNonNull(symbol, "entry pointer symbol");
        if (!parameter.id().equals(symbol.declarationId())) {
            throw new IllegalArgumentException(
                    "entry pointer symbol does not reference the resolved parameter");
        }
        if (!parameter.name().equals(symbol.name())
                || !parameter.typeId().equals(symbol.typeId())
                || parameter.pointerDepth() != symbol.pointerDepth()) {
            throw new IllegalArgumentException(
                    "entry pointer symbol metadata does not match the resolved parameter");
        }
    }

    public String symbolId() {
        return symbol.id();
    }
}
