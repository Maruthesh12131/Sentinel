package io.sentinel.impact;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

final class BuildChanges {
    private record Entry(String value, boolean showVersion) {}
    private static List<Element> children(Element e, String name) {
        if (e == null) return List.of();
        List<Element> out = new ArrayList<>();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element child && (name == null || child.getLocalName().equals(name))) out.add(child);
        return out;
    }
    private static Element child(Element e, String name) {
        return children(e, name).stream().findFirst().orElse(null);
    }
    private static String value(Element e, String name) {
        Element c = child(e, name);
        return c == null ? "" : c.getTextContent().trim();
    }
    private static String canonical(Element e) {
        if (e == null) return "";
        List<Element> kids = children(e, null);
        if (kids.isEmpty()) return e.getLocalName() + "=" + e.getTextContent().trim();
        return e.getLocalName() + "[" + kids.stream().map(BuildChanges::canonical).toList() + "]";
    }
    private static Map<String, Entry> read(Path pom) throws Exception {
        Map<String, Entry> result = new TreeMap<>();
        if (!Files.exists(pom)) return result;
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        Element project;
        try (InputStream in = Files.newInputStream(pom)) { project = f.newDocumentBuilder().parse(in).getDocumentElement(); }
        dependencies(result, child(project, "dependencies"), "dependency");
        dependencies(result, child(child(project, "dependencyManagement"), "dependencies"), "managed dependency");
        Element props = child(project, "properties");
        for (Element p : children(props, null))
            result.put("property " + p.getLocalName(), new Entry(canonical(p), false));
        Element build = child(project, "build");
        plugins(result, child(build, "plugins"), "plugin");
        plugins(result, child(child(build, "pluginManagement"), "plugins"), "managed plugin");
        for (Element profile : children(child(project, "profiles"), "profile")) {
            String prefix = "profile " + value(profile, "id") + " ";
            dependencies(result, child(profile, "dependencies"), prefix + "dependency");
            dependencies(result, child(child(profile, "dependencyManagement"), "dependencies"), prefix + "managed dependency");
            for (Element p : children(child(profile, "properties"), null))
                result.put(prefix + "property " + p.getLocalName(), new Entry(canonical(p), false));
            plugins(result, child(child(profile, "build"), "plugins"), prefix + "plugin");
            plugins(result, child(child(child(profile, "build"), "pluginManagement"), "plugins"), prefix + "managed plugin");
        }
        return result;
    }
    private static void dependencies(Map<String, Entry> out, Element deps, String prefix) {
        for (Element d : children(deps, "dependency")) {
            String key = value(d, "groupId") + ":" + value(d, "artifactId") + ":"
                    + (value(d, "type").isEmpty() ? "jar" : value(d, "type")) + ":" + value(d, "classifier");
            String details = children(d, null).stream().filter(c -> !c.getLocalName().equals("version"))
                    .map(BuildChanges::canonical).toList().toString();
            out.put(prefix + " " + key, new Entry(details, false));
            if (!value(d, "version").isEmpty())
                out.put(prefix + " version " + key, new Entry(value(d, "version"), true));
        }
    }
    private static void plugins(Map<String, Entry> out, Element plugins, String prefix) {
        for (Element p : children(plugins, "plugin")) {
            String key = value(p, "groupId") + ":" + value(p, "artifactId");
            out.put(prefix + " " + key, new Entry(canonical(p), false));
        }
    }
    private static String safe(Entry e) {
        if (e == null) return null;
        if (e.showVersion && e.value.matches("[0-9]+(?:[.][0-9A-Za-z_-]+)*")) return e.value;
        return "[redacted]";
    }
    static List<ApplicationChange> compare(Path baseline, Path modified) throws Exception {
        var a = read(baseline.resolve("pom.xml"));
        var b = read(modified.resolve("pom.xml"));
        Set<String> keys = new TreeSet<>(a.keySet()); keys.addAll(b.keySet());
        List<ApplicationChange> out = new ArrayList<>();
        for (String key : keys) {
            Entry x = a.get(key), y = b.get(key);
            if (Objects.equals(x, y)) continue;
            out.add(new ApplicationChange("BUILD_DEPENDENCY", x == null ? "ADDED" : y == null ? "REMOVED" : "MODIFIED",
                    "pom.xml " + key, "declared", safe(x), safe(y), Set.of(), Set.of(),
                    "Declared Maven model changed; external dependency impact is uncertain"));
        }
        return out;
    }
    /** Accept Maven dependency:list output generated independently for each version. */
    static List<ApplicationChange> resolved(Path baselineList, Path modifiedList) throws IOException {
        var a = readResolved(baselineList); var b = readResolved(modifiedList);
        Set<String> keys = new TreeSet<>(a.keySet()); keys.addAll(b.keySet());
        List<ApplicationChange> out = new ArrayList<>();
        for (String key : keys) {
            String x = a.get(key), y = b.get(key);
            if (Objects.equals(x, y)) continue;
            out.add(new ApplicationChange("BUILD_DEPENDENCY", x == null ? "ADDED" : y == null ? "REMOVED" : "MODIFIED",
                    "Maven resolved " + key, "resolved", x == null ? null : safe(new Entry(x, true)),
                    y == null ? null : safe(new Entry(y, true)), Set.of(), Set.of(),
                    "Maven dependency:list output differs; method impact is uncertain"));
        }
        return out;
    }
    private static Map<String, String> readResolved(Path path) throws IOException {
        Map<String, String> result = new TreeMap<>();
        List<String> lines = Files.readAllLines(path);
        for (String line : lines) {
            String s = line.trim().replaceFirst("^\\[INFO\\]\\s*", "").split(" \\u2014 | -- ")[0].trim();
            String[] parts = s.split(":");
            if ((parts.length == 5 || parts.length == 6) && Set.of("compile", "runtime", "test", "provided", "system", "import").contains(parts[parts.length-1])) {
                String key = String.join(":", Arrays.copyOf(parts, parts.length-2));
                result.put(key + ":" + parts[parts.length-1], parts[parts.length-2]);
            }
        }
        boolean explicitlyEmpty = lines.stream().anyMatch(line -> line.trim().equalsIgnoreCase("none"));
        if (result.isEmpty() && !explicitlyEmpty)
            throw new IOException("No dependency:list coordinates found in " + path);
        return result;
    }
}
