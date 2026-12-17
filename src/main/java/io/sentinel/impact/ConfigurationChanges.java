package io.sentinel.impact;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import static io.sentinel.impact.TreeApiAnalyzer.*;

final class ConfigurationChanges {
    private record Config(Map<String, Properties> properties, Map<String, String> yaml) {}
    private static Config read(Path root) throws IOException {
        Map<String, Properties> properties = new TreeMap<>();
        Map<String, String> yaml = new TreeMap<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.filter(Files::isRegularFile).filter(p -> !root.relativize(p).toString().contains("target" + File.separator)).toList()) {
                String name = p.getFileName().toString();
                String relative = root.relativize(p).toString();
                if (name.equals("application.properties")) {
                    Properties values = new Properties();
                    try (InputStream in = Files.newInputStream(p)) { values.load(in); }
                    properties.put(relative, values);
                } else if (name.equals("application.yml") || name.equals("application.yaml")) {
                    yaml.put(relative, SourceMetadata.digest(Base64.getEncoder().encodeToString(Files.readAllBytes(p))));
                }
            }
        }
        return new Config(properties, yaml);
    }
    static List<ApplicationChange> compare(Path baseline, Path modified, Analysis a, Analysis b) throws IOException {
        Config left = read(baseline), right = read(modified);
        List<ApplicationChange> result = new ArrayList<>();
        Set<String> files = new TreeSet<>(left.properties.keySet());
        files.addAll(right.properties.keySet());
        var oldConsumers = a.metadata().consumers();
        var newConsumers = b.metadata().consumers();
        for (String file : files) {
            Properties x = left.properties.getOrDefault(file, new Properties());
            Properties y = right.properties.getOrDefault(file, new Properties());
            Set<String> keys = new TreeSet<>(x.stringPropertyNames());
            keys.addAll(y.stringPropertyNames());
            for (String key : keys) {
                String old = x.getProperty(key), now = y.getProperty(key);
                if (Objects.equals(old, now)) continue;
                result.add(new ApplicationChange("CONFIGURATION", old == null ? "ADDED" : now == null ? "REMOVED" : "MODIFIED",
                        file + " property " + key, "property", old == null ? null : "[redacted]",
                        now == null ? null : "[redacted]", oldConsumers.getOrDefault(key, Set.of()),
                        newConsumers.getOrDefault(key, Set.of()), "Java @Value reference to " + key
                        + ". Baseline field evidence: " + a.metadata().propertyEvidence(key)
                        + ". Modified field evidence: " + b.metadata().propertyEvidence(key)
                        + ". Without a known consumer impact is unknown"));
            }
        }
        files = new TreeSet<>(left.yaml.keySet());
        files.addAll(right.yaml.keySet());
        for (String file : files) {
            String x = left.yaml.get(file), y = right.yaml.get(file);
            if (Objects.equals(x, y)) continue;
            result.add(new ApplicationChange("CONFIGURATION", x == null ? "ADDED" : y == null ? "REMOVED" : "MODIFIED",
                    file, "YAML file", x == null ? null : "[redacted]", y == null ? null : "[redacted]",
                    Set.of(), Set.of(), "YAML property-level analysis unsupported"));
        }
        return result;
    }
}
