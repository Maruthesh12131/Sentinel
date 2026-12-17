package io.sentinel.impact;

import java.util.*;
import static io.sentinel.impact.TreeApiAnalyzer.*;

final class JavaSourceChanges {
    static List<ApplicationChange> compare(Analysis before, Analysis after) {
        var a = before.metadata().declarations;
        var b = after.metadata().declarations;
        Set<String> keys = new TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        List<ApplicationChange> changes = new ArrayList<>();
        for (String key : keys) {
            var left = a.get(key);
            var right = b.get(key);
            if (left == null || right == null) {
                add(changes, "JAVA_SOURCE", key, left == null ? right.file() : left.file(), "declaration",
                        left == null ? null : fingerprint(left), right == null ? null : fingerprint(right), before, after);
                continue;
            }
            String file = right.file();
            if (!left.signature().equals(right.signature()))
                add(changes, "JAVA_SOURCE", key, file, "signature", left.signature(), right.signature(), before, after);
            if (!left.implementation().equals(right.implementation()))
                add(changes, "JAVA_SOURCE", key, file, left.kind().equals("field") ? "initialization" : "implementation",
                        left.implementation(), right.implementation(), before, after);
            if (!left.rest().equals(right.rest()))
                add(changes, "REST_CONTRACT", key, file, "mapping", left.rest(), right.rest(), before, after);
            boolean primaryOnly = key.startsWith("class:")
                    && !Objects.equals(before.spring().primary().get(key.substring(6)), after.spring().primary().get(key.substring(6)))
                    && left.frameworkWithoutPrimary().equals(right.frameworkWithoutPrimary());
            if (!left.framework().equals(right.framework()) && !primaryOnly)
                add(changes, "ANNOTATION", key, file, "framework metadata",
                        left.frameworkNames() + " " + left.framework(),
                        right.frameworkNames() + " " + right.framework(), before, after);
            if (!left.otherAnnotations().equals(right.otherAnnotations()))
                add(changes, "ANNOTATION", key, file, "annotations",
                        left.otherAnnotations(), right.otherAnnotations(), before, after);
        }
        return changes;
    }
    private static String fingerprint(SourceMetadata.Declaration d) {
        return SourceMetadata.digest(d.signature() + d.implementation() + d.annotations());
    }
    private static Set<MethodKey> seeds(String key, Analysis a) {
        Set<MethodKey> result = new LinkedHashSet<>();
        if (key.startsWith("method:")) {
            a.methods().keySet().stream().filter(m -> ("method:" + m.display()).equals(key)).forEach(result::add);
        } else if (key.startsWith("field:")) {
            result.addAll(a.metadata().readers(key.substring(6)));
            // Field injection affects methods using the field. Constructor assignment may also be a reader.
        } else if (key.startsWith("class:")) {
            String owner = key.substring(6);
            a.methods().keySet().stream().filter(m -> m.owner().equals(owner)).forEach(result::add);
        }
        return result;
    }
    private static void add(List<ApplicationChange> out, String category, String key, String file, String aspect,
                            String oldValue, String newValue, Analysis a, Analysis b) {
        String type = oldValue == null ? "ADDED" : newValue == null ? "REMOVED" : "MODIFIED";
        out.add(new ApplicationChange(category, type, file + " " + key, aspect, oldValue, newValue,
                seeds(key, a), seeds(key, b), "Compiler declaration or field reference"));
    }
}
