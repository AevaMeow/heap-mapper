package heapmapper.execution;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the output of one run with LeakSanitizer enabled; it never decides whether a leak exists. */
public final class LeakSanitizerCheck {

    static final String LEAK_HEADER = "ERROR: LeakSanitizer: detected memory leaks";
    static final String UNSUPPORTED = "leaksanitizer is not supported";
    private static final Pattern LEAK_LINE = Pattern.compile(
            "^(?:Direct|Indirect) leak of (\\d+) byte\\(s\\) in (\\d+) object\\(s\\)");
    private static final Pattern SUMMARY_LINE = Pattern.compile(
            "^SUMMARY: AddressSanitizer: (\\d+) byte\\(s\\) leaked in (\\d+) allocation\\(s\\)\\.");
    private static final Pattern LOADER = Pattern.compile(
            "(?i)error while loading shared libraries|cannot open shared object file|exec format error"
                    + "|cannot execute binary file");
    static final String UNSPECIFIED_NOTE =
            "; the ownership of the input objects is not defined, so the report may concern"
                    + " input objects that the harness still holds and is not a statement about them";
    static final String HARNESS_OWNED_NOTE =
            "; HARNESS_OWNED is a user contract for the whole call, the model covers the path up to the"
                    + " target only";

    private LeakSanitizerCheck() {}

    public static boolean leakReported(String output) {
        return output.contains(LEAK_HEADER);
    }

    public static boolean unsupportedPlatform(String output) {
        return output.toLowerCase(Locale.ROOT).contains(UNSUPPORTED);
    }

    public static boolean otherDiagnostic(String output) {
        String normalized = output.toLowerCase(Locale.ROOT);
        return normalized.contains("error: addresssanitizer:")
                || normalized.contains("addresssanitizer:deadlysignal")
                || normalized.contains("runtime error:");
    }

    public static LeakCheckResult evaluate(
            LeakCheckResult pending,
            LeakSanitizerAvailability.Probe toolchain,
            boolean markerReached,
            NativeTools.Exit exit,
            String output) {
        boolean timedOut = exit.timedOut();
        boolean limited = exit.outputLimitExceeded();
        int code = exit.code();
        String notReached = markerReached ? "" : " (the target was not reached in this run)";
        if (toolchain == null || !toolchain.available()) {
            return pending.withStatus(LeakCheckStatus.UNAVAILABLE, false, unavailable(toolchain))
                    .ended(markerReached, code, timedOut, limited);
        }
        if (unsupportedPlatform(output)) {
            return pending.withStatus(LeakCheckStatus.UNAVAILABLE, false,
                    "LeakSanitizer is not supported by the sanitizer runtime of this platform; the run was not a leak check")
                    .ended(markerReached, code, timedOut, limited);
        }
        if (timedOut || limited) {
            return pending.withStatus(LeakCheckStatus.INCOMPLETE, true,
                    (timedOut ? "the test program timed out before LeakSanitizer reported"
                            : "the runtime output exceeded the configured limit before LeakSanitizer reported") + notReached)
                    .ended(markerReached, code, timedOut, limited);
        }
        if (leakReported(output)) {
            return reported(pending, output).ended(markerReached, code, timedOut, limited);
        }
        if (otherDiagnostic(output)) {
            return pending.withStatus(LeakCheckStatus.OTHER_DIAGNOSTIC, true,
                    "the run ended with an AddressSanitizer or UndefinedBehaviorSanitizer diagnostic, not a leak report"
                            + (pending.ownership() == InputOwnership.HARNESS_OWNED
                            ? "; under HARNESS_OWNED a double-free report after the call may mean that the function"
                                    + " released an input object, which the modelled path up to the target does not show"
                            : ""))
                    .ended(markerReached, code, timedOut, limited);
        }
        if (code == 0) {
            boolean unspecified = pending.ownership() == InputOwnership.UNSPECIFIED;
            return pending.withStatus(
                            unspecified ? LeakCheckStatus.OWNERSHIP_UNSPECIFIED : LeakCheckStatus.NOT_REPORTED, true,
                            (unspecified
                                    ? "LeakSanitizer reported no leak in this run, but the ownership of the input objects"
                                            + " is not defined, so this is not a statement about them"
                                    : "LeakSanitizer ran in this run and reported no leak"
                                            + (pending.ownership() == InputOwnership.HARNESS_OWNED ? HARNESS_OWNED_NOTE : ""))
                                    + "; no report is an observation of one run, not a proof that no leak exists" + notReached)
                    .ended(markerReached, code, timedOut, limited);
        }
        if (code == 126 || code == 127 || code >= 128 || LOADER.matcher(output).find()) {
            return pending.withStatus(LeakCheckStatus.INCOMPLETE, true,
                    "the test program did not run to its end (exit code " + code + ")"
                            + (code >= 128 ? ", it was terminated by a signal" : ", it did not start")
                            + firstLine(output) + notReached)
                    .ended(markerReached, code, timedOut, limited);
        }
        return pending.withStatus(LeakCheckStatus.INCOMPLETE, true,
                "the test program ended with exit code " + code + " and no sanitizer report" + notReached)
                .ended(markerReached, code, timedOut, limited);
    }

    static String unavailable(LeakSanitizerAvailability.Probe toolchain) {
        if (toolchain == null) {
            return "LeakSanitizer is not available: the toolchain was not checked; the run was not a leak check";
        }
        return "LeakSanitizer is not available (" + toolchain.status() + "): " + toolchain.detail()
                + "; the run was not a leak check";
    }

    private static String firstLine(String output) {
        for (String line : output.split("\\R", -1)) {
            if (!line.isBlank()) return "; " + line.strip();
        }
        return "";
    }

    private static LeakCheckResult reported(LeakCheckResult pending, String output) {
        long bytes = 0;
        long objects = 0;
        Long summaryBytes = null;
        Long summaryObjects = null;
        var lines = new ArrayList<String>();
        boolean inside = false;
        for (String line : output.split("\\R", -1)) {
            if (!inside && line.contains(LEAK_HEADER)) inside = true;
            if (!inside) continue;
            lines.add(line);
            Matcher leak = LEAK_LINE.matcher(line.strip());
            if (leak.matches()) {
                bytes += Long.parseLong(leak.group(1));
                objects += Long.parseLong(leak.group(2));
            }
            Matcher summary = SUMMARY_LINE.matcher(line.strip());
            if (summary.matches()) {
                summaryBytes = Long.parseLong(summary.group(1));
                summaryObjects = Long.parseLong(summary.group(2));
                break;
            }
        }
        Integer leakedBytes = summaryBytes != null ? summaryBytes.intValue() : (int) bytes;
        Integer leakedObjects = summaryObjects != null ? summaryObjects.intValue() : (int) objects;
        String diagnostic = "LeakSanitizer reported " + leakedObjects + " leaked object(s), " + leakedBytes
                + " byte(s) in this run";
        if (pending.ownership() == InputOwnership.UNSPECIFIED) {
            diagnostic += UNSPECIFIED_NOTE;
        } else if (pending.ownership() == InputOwnership.HARNESS_OWNED) {
            diagnostic += "; under HARNESS_OWNED the harness releases every input object after the call, so a report"
                    + " concerns memory that was not released by the harness; it is not attributed to a model object";
        } else {
            diagnostic += "; the report is not attributed to a model object";
        }
        return pending.withReport(leakedObjects, leakedBytes, List.copyOf(lines), diagnostic);
    }
}
