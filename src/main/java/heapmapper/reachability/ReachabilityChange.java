package heapmapper.reachability;

import heapmapper.model.AllocationFamily;
import heapmapper.model.LifetimeEndReason;
import heapmapper.model.LifetimeState;
import heapmapper.model.MemoryOrigin;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

public record ReachabilityChange(
        Roots policy,
        String point,
        String basis,
        Status status,
        Set<Integer> rootsBefore,
        Set<Integer> rootsAtTarget,
        ReachabilityAnalyzer.Snapshot before,
        ReachabilityAnalyzer.Snapshot atTarget,
        List<ObjectChange> objects) {

    public static final String TARGET_POINT = "TARGET_OPERATION";
    public static final String TARGET_MOMENT =
            "state after the target operation: a read does not change the state, a violated"
                    + " operation has no effect, a deallocation target has already ended the lifetime";
    public static final String MAPPER_STATE =
            "MAPPER_STATE_PARTIALLY_DEFINED: fields without a value in the mapper are undetermined"
                    + " links; the defaults of the generator (NULL, 0) are not assumed";

    public enum Roots {
        ENTRY_ROOT,
        FUNCTION_STATE
    }

    public enum Status {
        CONCLUSIVE,
        INCONCLUSIVE,
        UNDETERMINED_ROOTS
    }

    public ReachabilityChange {
        Objects.requireNonNull(policy, "root policy");
        Objects.requireNonNull(point, "analysis point");
        Objects.requireNonNull(basis, "analysis basis");
        Objects.requireNonNull(status, "status");
        rootsBefore = sorted(rootsBefore);
        rootsAtTarget = sorted(rootsAtTarget);
        objects = List.copyOf(Objects.requireNonNull(objects, "objects"));
        if (status == Status.UNDETERMINED_ROOTS ? before != null || atTarget != null
                : before == null || atTarget == null) {
            throw new IllegalArgumentException("snapshots must be present exactly when the roots are known");
        }
    }

    public List<ObjectChange> inputObjects() {
        return objects.stream().filter(ObjectChange::input).toList();
    }

    public List<ObjectChange> stayedReachable() {
        return objects.stream().filter(ObjectChange::stayedReachable).toList();
    }

    public List<ObjectChange> becameUnreachable() {
        return objects.stream().filter(ObjectChange::becameUnreachable).toList();
    }

    public List<ObjectChange> becameReachable() {
        return objects.stream().filter(ObjectChange::becameReachable).toList();
    }

    public List<ObjectChange> endedByDeallocation() {
        return objects.stream().filter(ObjectChange::endedByDeallocation).toList();
    }

    public List<ObjectChange> endedByScopeExit() {
        return objects.stream().filter(ObjectChange::endedByScopeExit).toList();
    }

    public List<ObjectChange> createdOnPath() {
        return objects.stream().filter(ObjectChange::createdOnPath).toList();
    }

    public List<ObjectChange> undetermined() {
        return objects.stream().filter(ObjectChange::undetermined).toList();
    }

    public List<ObjectChange> heapObjectsOutsideRoots() {
        return objects.stream().filter(object -> object.outsideRootsAtTarget()
                && object.origin() == MemoryOrigin.HEAP).toList();
    }

    public List<ObjectChange> nonHeapObjectsOutsideRoots() {
        return objects.stream().filter(object -> object.outsideRootsAtTarget()
                && object.origin() != MemoryOrigin.HEAP).toList();
    }

    public List<Integer> addresses(List<ObjectChange> selected) {
        return selected.stream().map(ObjectChange::address).toList();
    }

    public record ObjectChange(
            int address,
            MemoryOrigin origin,
            AllocationFamily allocationFamily,
            boolean input,
            boolean createdOnPath,
            LifetimeState lifetime,
            LifetimeEndReason endReason,
            Optional<Boolean> reachableBefore,
            Optional<Boolean> reachableAtTarget) {

        public ObjectChange {
            Objects.requireNonNull(origin, "object origin");
            Objects.requireNonNull(allocationFamily, "object allocation family");
            Objects.requireNonNull(lifetime, "object lifetime");
            Objects.requireNonNull(reachableBefore, "reachability before");
            Objects.requireNonNull(reachableAtTarget, "reachability at the target point");
            if (input == createdOnPath) {
                throw new IllegalArgumentException(
                        "an object either belonged to the initial input structure or was created on the path");
            }
        }

        public boolean stayedReachable() {
            return known(reachableBefore, true) && known(reachableAtTarget, true);
        }

        public boolean becameUnreachable() {
            return known(reachableBefore, true) && known(reachableAtTarget, false)
                    && lifetime == LifetimeState.LIVE;
        }

        public boolean becameReachable() {
            return known(reachableBefore, false) && known(reachableAtTarget, true);
        }

        public boolean endedLifetime() {
            return lifetime == LifetimeState.EXPIRED;
        }

        public boolean endedByDeallocation() {
            return endedLifetime() && endReason == LifetimeEndReason.DEALLOCATED;
        }

        public boolean endedByScopeExit() {
            return endedLifetime() && endReason == LifetimeEndReason.SCOPE_EXIT;
        }

        public boolean outsideRootsAtTarget() {
            return lifetime == LifetimeState.LIVE && known(reachableAtTarget, false);
        }

        public boolean undetermined() {
            return reachableAtTarget.isEmpty() || input && reachableBefore.isEmpty();
        }

        private static boolean known(Optional<Boolean> value, boolean expected) {
            return value.isPresent() && value.get() == expected;
        }
    }

    static Set<Integer> sorted(Set<Integer> addresses) {
        var copy = new TreeSet<Integer>();
        Objects.requireNonNull(addresses, "addresses").forEach(
                address -> Objects.requireNonNull(address, "address"));
        copy.addAll(addresses);
        return Collections.unmodifiableSet(copy);
    }
}
