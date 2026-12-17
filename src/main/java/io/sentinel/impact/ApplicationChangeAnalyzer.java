package io.sentinel.impact;

import java.nio.file.Path;
import java.util.*;
import static io.sentinel.impact.TreeApiAnalyzer.*;

/** Coordinates independent detection and version-specific reverse traversal. */
public final class ApplicationChangeAnalyzer {
    public static void main(String[] args) throws Exception {
        if (args.length != 4 && args.length != 6) {
            System.err.println("Usage: ApplicationChangeAnalyzer <baseline-project> <modified-project> <baseline-classpath> <modified-classpath> [baseline-dependency-list modified-dependency-list]");
            System.exit(2);
        }
        Path left = Path.of(args[0]), right = Path.of(args[1]);
        Analysis a = analyze(left.resolve("src/main/java"), args[2]);
        Analysis b = analyze(right.resolve("src/main/java"), args[3]);
        if (!a.errors().isEmpty() || !b.errors().isEmpty()) {
            System.err.println("Compiler errors in baseline=" + a.errors().size() + " modified=" + b.errors().size()
                    + ". Analysis stopped to avoid presenting incomplete symbol resolution as reliable.");
            a.errors().forEach(error -> System.err.println("Baseline: " + error));
            b.errors().forEach(error -> System.err.println("Modified: " + error));
            System.exit(1);
        }
        List<ApplicationChange> changes = new ArrayList<>(JavaSourceChanges.compare(a, b));
        changes.addAll(SpringWiringChanges.compare(a, b));
        changes.addAll(ConfigurationChanges.compare(left, right, a, b));
        changes.addAll(BuildChanges.compare(left, right));
        if (args.length == 6) changes.addAll(BuildChanges.resolved(Path.of(args[4]), Path.of(args[5])));
        List<ApplicationChange.Impact> impacts = changes.stream().map(c -> impact(c, a, b)).toList();
        System.out.println("[");
        for (int i = 0; i < impacts.size(); i++)
            System.out.println(json(impacts.get(i)) + (i + 1 < impacts.size() ? "," : ""));
        System.out.println("]");
    }

    private static ApplicationChange.Impact impact(ApplicationChange change, Analysis before, Analysis after) {
        SortedSet<String> methods = new TreeSet<>(), endpoints = new TreeSet<>(), evidence = new TreeSet<>();
        boolean[] bridge = {change.category().equals("SPRING_WIRING")};
        traverse("baseline", change.baselineSeeds(), before, methods, endpoints, evidence, bridge);
        traverse("modified", change.modifiedSeeds(), after, methods, endpoints, evidence, bridge);
        String status = methods.isEmpty() ? "UNKNOWN" : bridge[0] ? "POTENTIAL" : "RESOLVED";
        evidence.add(change.evidence());
        if (!methods.isEmpty()) evidence.add("Static source relationships indicate potential runtime impact only");
        return new ApplicationChange.Impact(change, status, List.copyOf(methods), List.copyOf(endpoints), List.copyOf(evidence));
    }

    private static void traverse(String version, Set<MethodKey> seeds, Analysis graph, Set<String> methods,
                                 Set<String> endpoints, Set<String> evidence, boolean[] bridge) {
        Map<MethodKey, Set<MethodKey>> callers = new HashMap<>();
        graph.calls().forEach((caller, targets) -> targets.forEach(target ->
                callers.computeIfAbsent(target, k -> new LinkedHashSet<>()).add(caller)));
        Map<MethodKey, List<SpringDependencies.DispatchEdge>> dispatch = new HashMap<>();
        graph.dispatch().forEach(edge -> dispatch.computeIfAbsent(edge.implementation(), k -> new ArrayList<>()).add(edge));
        Deque<MethodKey> queue = new ArrayDeque<>(seeds);
        Set<MethodKey> visited = new HashSet<>();
        for (MethodKey seed : seeds) evidence.add(version + " seed " + seed.display());
        while (!queue.isEmpty()) {
            MethodKey current = queue.removeFirst();
            if (!visited.add(current)) continue;
            MethodInfo info = graph.methods().get(current);
            if (info != null) {
                methods.add(current.display());
                if (info.restEndpoint()) endpoints.add(current.display() + " " + info.route());
            }
            for (MethodKey caller : callers.getOrDefault(current, Set.of())) {
                evidence.add(version + " call " + caller.display() + " -> " + current.display());
                queue.addLast(caller);
            }
            for (SpringDependencies.DispatchEdge edge : dispatch.getOrDefault(current, List.of())) {
                bridge[0] = true;
                evidence.add(version + " " + (edge.frameworkSupported() ? "framework-supported dispatch " : "possible dispatch ")
                        + edge.caller().display() + " -> " + current.display() + " [" + edge.evidence() + "]");
                queue.addLast(edge.caller());
            }
        }
    }

    private static String quote(String s) {
        if (s == null) return "null";
        StringBuilder out = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> { if (c < 32) out.append(String.format("\\u%04x", (int)c)); else out.append(c); }
            }
        }
        return out.append('"').toString();
    }
    private static String array(List<String> list) {
        return "[" + String.join(",", list.stream().map(ApplicationChangeAnalyzer::quote).toList()) + "]";
    }
    private static String json(ApplicationChange.Impact impact) {
        var c = impact.change();
        return "  {\"category\":" + quote(c.category()) + ",\"type\":" + quote(c.type())
                + ",\"subject\":" + quote(c.subject()) + ",\"aspect\":" + quote(c.aspect())
                + ",\"previous\":" + quote(c.previous()) + ",\"current\":" + quote(c.current())
                + ",\"status\":" + quote(impact.status()) + ",\"methods\":" + array(impact.methods())
                + ",\"endpoints\":" + array(impact.endpoints()) + ",\"evidence\":" + array(impact.evidence()) + "}";
    }
}
