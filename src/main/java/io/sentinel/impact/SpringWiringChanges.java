package io.sentinel.impact;

import java.util.*;
import static io.sentinel.impact.TreeApiAnalyzer.*;

/** Compare primary metadata and the resulting version-specific call-site selections. */
final class SpringWiringChanges {
    private record Target(int site, MethodKey declaration, MethodKey implementation) {}
    private record Selection(Set<Target> targets, boolean uncertain) {}

    private static Selection selection(Analysis analysis, MethodKey caller) {
        Set<Target> targets = new LinkedHashSet<>();
        boolean uncertain = false;
        for (var edge : analysis.dispatch()) {
            if (!edge.caller().equals(caller)) continue;
            targets.add(new Target(edge.site(), edge.declaration(), edge.implementation()));
            uncertain |= !edge.frameworkSupported();
        }
        return new Selection(targets, uncertain);
    }

    private static String state(Boolean primary) {
        return primary == null ? null : primary ? "primary" : "non-primary";
    }

    static List<ApplicationChange> compare(Analysis before, Analysis after) {
        var left = before.spring().primary();
        var right = after.spring().primary();
        Set<String> beans = new TreeSet<>(left.keySet());
        beans.addAll(right.keySet());
        List<ApplicationChange> changes = new ArrayList<>();
        for (String bean : beans) {
            Boolean old = left.get(bean), now = right.get(bean);
            if (Objects.equals(old, now) || !Boolean.TRUE.equals(old) && !Boolean.TRUE.equals(now)) continue;
            Set<MethodKey> callers = new LinkedHashSet<>(before.spring().consumers().getOrDefault(bean, Set.of()));
            callers.addAll(after.spring().consumers().getOrDefault(bean, Set.of()));
            Set<MethodKey> oldSeeds = new LinkedHashSet<>(), newSeeds = new LinkedHashSet<>();
            List<String> evidence = new ArrayList<>();
            for (MethodKey caller : callers) {
                Selection a = selection(before, caller), b = selection(after, caller);
                if (a.equals(b) && !a.uncertain()) continue;
                if (before.methods().containsKey(caller)) oldSeeds.add(caller);
                if (after.methods().containsKey(caller)) newSeeds.add(caller);
                selectionEvidence("baseline", before, caller, evidence);
                selectionEvidence("modified", after, caller, evidence);
            }
            changes.add(new ApplicationChange("SPRING_WIRING", old == null ? "ADDED" : now == null ? "REMOVED" : "MODIFIED",
                    bean + " @Primary", "primary", state(old), state(now), oldSeeds, newSeeds,
                    "Source @Primary metadata changed. Call-site selections compared independently in each version. "
                            + String.join("; ", evidence)));
        }
        return changes;
    }

    private static void selectionEvidence(String version, Analysis analysis, MethodKey caller, List<String> out) {
        analysis.dispatch().stream().filter(edge -> edge.caller().equals(caller)).forEach(edge ->
                out.add(version + (edge.frameworkSupported() ? " framework-supported dispatch " : " possible dispatch ")
                        + caller.display() + " -> " + edge.implementation().display() + " [" + edge.evidence() + "]"));
    }
}
