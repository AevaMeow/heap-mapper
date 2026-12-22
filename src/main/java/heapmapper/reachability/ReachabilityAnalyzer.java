package heapmapper.reachability;

import heapmapper.model.FieldModel;
import heapmapper.model.LifetimeState;
import heapmapper.model.MemoryObject;
import heapmapper.model.PointerValue;
import heapmapper.model.StructureModel;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class ReachabilityAnalyzer {

    private static final Comparator<UndeterminedLink> LINK_ORDER =
            Comparator.comparingInt(UndeterminedLink::address)
                    .thenComparing(UndeterminedLink::field);

    private ReachabilityAnalyzer() {}

    public static Snapshot analyse(
            StructureModel structure,
            Map<Integer, MemoryObject> objects,
            Collection<Integer> roots) {
        Objects.requireNonNull(structure, "structure");
        Objects.requireNonNull(objects, "objects");
        Objects.requireNonNull(roots, "roots");
        objects.forEach((address, object) -> {
            if (address == null || object == null || object.address() != address) {
                throw new IllegalArgumentException(
                        "object " + address + " is not stored under its own address");
            }
        });
        List<String> declaredFields = structure.pointerFields().stream()
                .map(FieldModel::name).sorted().toList();

        var rootSet = new TreeSet<Integer>();
        roots.forEach(root -> Objects.requireNonNull(root, "root"));
        rootSet.addAll(roots);

        var seen = new HashSet<Integer>();
        var reachable = new TreeSet<Integer>();
        var referencedExpired = new TreeSet<Integer>();
        var missing = new TreeSet<Integer>();
        var undetermined = new TreeSet<UndeterminedLink>(LINK_ORDER);
        Deque<Integer> pending = new ArrayDeque<>(rootSet);
        while (!pending.isEmpty()) {
            int address = pending.removeFirst();
            if (!seen.add(address)) continue;
            MemoryObject object = objects.get(address);
            if (object == null) {
                missing.add(address);
                continue;
            }
            if (object.lifetime() == LifetimeState.EXPIRED) {
                referencedExpired.add(address);
                continue;
            }
            reachable.add(address);
            links(object, declaredFields).forEach((field, value) -> {
                if (value == null) {
                    undetermined.add(new UndeterminedLink(address, field, UndeterminedReason.ABSENT));
                } else {
                    switch (value) {
                        case PointerValue.NullPtr ignored -> {}
                        case PointerValue.KnownPtr(var target) -> pending.add(target);
                        case PointerValue.UnknownPtr ignored -> undetermined.add(
                                new UndeterminedLink(address, field, UndeterminedReason.UNKNOWN));
                        case PointerValue.UninitializedPtr ignored -> undetermined.add(
                                new UndeterminedLink(address, field, UndeterminedReason.UNINITIALIZED));
                    }
                }
            });
        }

        var expired = new TreeSet<Integer>();
        objects.values().forEach(object -> {
            if (object.lifetime() == LifetimeState.EXPIRED) expired.add(object.address());
        });
        var outside = new TreeSet<>(objects.keySet());
        outside.removeAll(reachable);
        outside.removeAll(expired);
        if (!missing.isEmpty() || !outside.isEmpty() && !undetermined.isEmpty()) {
            return new Snapshot.Inconclusive(
                    rootSet, reachable, expired, referencedExpired, missing, undetermined);
        }
        return new Snapshot.Conclusive(
                rootSet, reachable, outside, expired, referencedExpired, undetermined);
    }

    public static Change compare(Snapshot.Conclusive before, Snapshot.Conclusive after) {
        Objects.requireNonNull(before, "snapshot before");
        Objects.requireNonNull(after, "snapshot after");
        if (!before.roots().equals(after.roots())) {
            throw new IllegalArgumentException("snapshots must be analysed from the same roots");
        }
        var beforeObjects = described(before);
        var afterObjects = described(after);
        var appeared = new TreeSet<>(afterObjects);
        appeared.removeAll(beforeObjects);
        var disappeared = new TreeSet<>(beforeObjects);
        disappeared.removeAll(afterObjects);
        var common = new TreeSet<>(beforeObjects);
        common.retainAll(afterObjects);

        var stayedReachable = new TreeSet<>(before.reachable());
        stayedReachable.retainAll(after.reachable());
        var becameReachable = new TreeSet<>(after.reachable());
        becameReachable.removeAll(before.reachable());
        becameReachable.retainAll(common);
        var becameUnreachable = new TreeSet<>(before.reachable());
        becameUnreachable.retainAll(after.unreachable());
        var lifetimeEnded = new TreeSet<>(before.reachable());
        lifetimeEnded.addAll(before.unreachable());
        lifetimeEnded.retainAll(after.expired());
        return new Change(
                before.roots(),
                stayedReachable,
                becameReachable,
                becameUnreachable,
                lifetimeEnded,
                appeared,
                disappeared);
    }

    private static Set<Integer> described(Snapshot.Conclusive snapshot) {
        var result = new TreeSet<>(snapshot.reachable());
        result.addAll(snapshot.unreachable());
        result.addAll(snapshot.expired());
        return result;
    }

    private static Map<String, PointerValue> links(MemoryObject object, List<String> declaredFields) {
        var links = new TreeMap<String, PointerValue>();
        declaredFields.forEach(field -> links.put(field, object.pointerFields().get(field)));
        object.pointerFields().forEach(links::putIfAbsent);
        return links;
    }

    public enum UndeterminedReason {
        ABSENT,
        UNKNOWN,
        UNINITIALIZED
    }

    public record UndeterminedLink(int address, String field, UndeterminedReason reason) {

        public UndeterminedLink {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(reason, "reason");
        }
    }

    public sealed interface Snapshot permits Snapshot.Conclusive, Snapshot.Inconclusive {

        Set<Integer> roots();

        Set<Integer> reachable();

        Set<Integer> expired();

        Set<Integer> referencedExpired();

        Set<UndeterminedLink> undetermined();

        record Conclusive(
                Set<Integer> roots,
                Set<Integer> reachable,
                Set<Integer> unreachable,
                Set<Integer> expired,
                Set<Integer> referencedExpired,
                Set<UndeterminedLink> undetermined) implements Snapshot {

            public Conclusive {
                roots = sorted(roots);
                reachable = sorted(reachable);
                unreachable = sorted(unreachable);
                expired = sorted(expired);
                referencedExpired = sorted(referencedExpired);
                undetermined = ordered(undetermined);
            }
        }

        record Inconclusive(
                Set<Integer> roots,
                Set<Integer> reachable,
                Set<Integer> expired,
                Set<Integer> referencedExpired,
                Set<Integer> missing,
                Set<UndeterminedLink> undetermined) implements Snapshot {

            public Inconclusive {
                roots = sorted(roots);
                reachable = sorted(reachable);
                expired = sorted(expired);
                referencedExpired = sorted(referencedExpired);
                missing = sorted(missing);
                undetermined = ordered(undetermined);
            }
        }
    }

    public record Change(
            Set<Integer> roots,
            Set<Integer> stayedReachable,
            Set<Integer> becameReachable,
            Set<Integer> becameUnreachable,
            Set<Integer> lifetimeEnded,
            Set<Integer> appeared,
            Set<Integer> disappeared) {

        public Change {
            roots = sorted(roots);
            stayedReachable = sorted(stayedReachable);
            becameReachable = sorted(becameReachable);
            becameUnreachable = sorted(becameUnreachable);
            lifetimeEnded = sorted(lifetimeEnded);
            appeared = sorted(appeared);
            disappeared = sorted(disappeared);
        }

        public boolean unchanged() {
            return becameReachable.isEmpty() && becameUnreachable.isEmpty()
                    && lifetimeEnded.isEmpty() && appeared.isEmpty() && disappeared.isEmpty();
        }
    }

    private static Set<Integer> sorted(Set<Integer> source) {
        var copy = new TreeSet<Integer>();
        Objects.requireNonNull(source, "addresses").forEach(
                address -> Objects.requireNonNull(address, "address"));
        copy.addAll(source);
        return Collections.unmodifiableSet(copy);
    }

    private static Set<UndeterminedLink> ordered(Set<UndeterminedLink> source) {
        Objects.requireNonNull(source, "undetermined links");
        var copy = new TreeSet<UndeterminedLink>(LINK_ORDER);
        copy.addAll(source);
        return Collections.unmodifiableSet(copy);
    }
}
