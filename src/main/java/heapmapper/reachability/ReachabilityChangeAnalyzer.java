package heapmapper.reachability;

import heapmapper.model.MappingResult;
import heapmapper.model.MemoryObject;
import heapmapper.model.PointerValue;
import heapmapper.model.StructureModel;
import heapmapper.reachability.ReachabilityChange.ObjectChange;
import heapmapper.reachability.ReachabilityChange.Roots;
import heapmapper.reachability.ReachabilityChange.Status;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

public final class ReachabilityChangeAnalyzer {

    private ReachabilityChangeAnalyzer() {}

    public static ReachabilityChange analyse(MappingResult mapping, Roots policy) {
        Objects.requireNonNull(mapping, "mapping result");
        Objects.requireNonNull(policy, "root policy");
        Set<Integer> entryRoots = entryRoots(mapping.entryPointer());
        if (entryRoots == null) {
            return new ReachabilityChange(policy, ReachabilityChange.TARGET_POINT,
                    ReachabilityChange.MAPPER_STATE, Status.UNDETERMINED_ROOTS,
                    Set.of(), Set.of(), null, null,
                    describe(mapping, null, null, false));
        }
        StructureModel structure = mapping.structure();
        var atTargetRoots = new TreeSet<Integer>();
        boolean unknownRoot = false;
        if (policy == Roots.ENTRY_ROOT) {
            atTargetRoots.addAll(entryRoots);
        } else {
            for (PointerValue value : mapping.variables().values()) {
                if (value instanceof PointerValue.KnownPtr known) {
                    atTargetRoots.add(known.address());
                } else if (!(value instanceof PointerValue.NullPtr)) {
                    unknownRoot = true;
                }
            }
        }
        ReachabilityAnalyzer.Snapshot before =
                ReachabilityAnalyzer.analyse(structure, mapping.inputStructure(), entryRoots);
        ReachabilityAnalyzer.Snapshot atTarget =
                ReachabilityAnalyzer.analyse(structure, mapping.objects(), atTargetRoots);
        boolean inconclusive = unknownRoot
                || !(before instanceof ReachabilityAnalyzer.Snapshot.Conclusive)
                || !(atTarget instanceof ReachabilityAnalyzer.Snapshot.Conclusive);
        return new ReachabilityChange(policy, ReachabilityChange.TARGET_POINT,
                ReachabilityChange.MAPPER_STATE,
                inconclusive ? Status.INCONCLUSIVE : Status.CONCLUSIVE,
                entryRoots, atTargetRoots, before, atTarget,
                describe(mapping, before, atTarget, !unknownRoot));
    }

    private static Set<Integer> entryRoots(PointerValue entryPointer) {
        if (entryPointer == null
                || !(entryPointer instanceof PointerValue.NullPtr)
                && !(entryPointer instanceof PointerValue.KnownPtr)) {
            return null;
        }
        return entryPointer instanceof PointerValue.KnownPtr known
                ? Set.of(known.address()) : Set.of();
    }

    private static List<ObjectChange> describe(
            MappingResult mapping,
            ReachabilityAnalyzer.Snapshot before,
            ReachabilityAnalyzer.Snapshot atTarget,
            boolean negativeAtTargetProven) {
        var addresses = new TreeSet<Integer>(mapping.objects().keySet());
        addresses.addAll(mapping.inputStructure().keySet());
        var objects = new ArrayList<ObjectChange>(addresses.size());
        for (int address : addresses) {
            MemoryObject current = mapping.object(address);
            MemoryObject initial = mapping.inputStructure().get(address);
            MemoryObject state = current != null ? current : Objects.requireNonNull(initial,
                    "input structure object " + address);
            boolean input = initial != null;
            objects.add(new ObjectChange(
                    address,
                    state.origin(),
                    state.allocationFamily(),
                    input,
                    !input,
                    state.lifetime(),
                    state.endReason(),
                    input ? reachability(before, address, true) : Optional.empty(),
                    reachability(atTarget, address, negativeAtTargetProven)));
        }
        return List.copyOf(objects);
    }

    private static Optional<Boolean> reachability(
            ReachabilityAnalyzer.Snapshot snapshot, int address, boolean negativeProven) {
        if (snapshot == null) return Optional.empty();
        if (snapshot.reachable().contains(address)) return Optional.of(true);
        boolean conclusivelyOutside = snapshot instanceof ReachabilityAnalyzer.Snapshot.Conclusive
                || snapshot.expired().contains(address);
        return negativeProven && conclusivelyOutside ? Optional.of(false) : Optional.empty();
    }
}
