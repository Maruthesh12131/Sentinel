package io.sentinel.impact;

import com.sun.source.tree.*;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import javax.lang.model.element.*;
import javax.lang.model.util.Types;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Compiler-derived declaration metadata. Source text is fingerprinted before it leaves extraction. */
final class SourceMetadata {
    record Declaration(String file, String kind, String signature, String implementation,
                       String annotations, String rest, String framework, String otherAnnotations, String frameworkNames,
                       String frameworkWithoutPrimary) {}
    final Map<String, Declaration> declarations = new TreeMap<>();
    final Map<String, Set<TreeApiAnalyzer.MethodKey>> propertyConsumers = new TreeMap<>();
    private final Map<String, Set<String>> fieldProperties = new HashMap<>();
    private final Map<String, Set<TreeApiAnalyzer.MethodKey>> fieldReaders = new HashMap<>();
    private final Map<Element, Set<String>> parameterProperties = new HashMap<>();
    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)(?=[:}])");
    private static final Set<String> FRAMEWORK = Set.of("Configuration", "Bean", "Service", "Component",
            "Qualifier", "Primary", "Repository", "Controller", "RestController", "Value");
    private static final Set<String> FRAMEWORK_WITHOUT_PRIMARY = Set.of("Configuration", "Bean", "Service", "Component",
            "Qualifier", "Repository", "Controller", "RestController", "Value");
    private static final Set<String> REST = Set.of("RequestMapping", "GetMapping", "PostMapping",
            "PutMapping", "DeleteMapping", "PatchMapping");

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static String name(AnnotationTree annotation) {
        String n = annotation.getAnnotationType().toString();
        return n.substring(n.lastIndexOf('.') + 1);
    }

    private static String annotations(ModifiersTree modifiers, Set<String> filter, boolean include) {
        return modifiers.getAnnotations().stream()
                .filter(a -> filter == null || filter.contains(name(a)) == include)
                .map(Object::toString).sorted().reduce("", (a,b) -> a + "\n" + b);
    }

    private static String parameterAnnotations(List<? extends VariableTree> parameters, Set<String> filter, boolean include) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < parameters.size(); i++) {
            String value = annotations(parameters.get(i).getModifiers(), filter, include);
            if (!value.isEmpty()) result.add(i + value);
        }
        return result.toString();
    }

    private static Set<String> properties(ModifiersTree modifiers) {
        Set<String> result = new TreeSet<>();
        for (AnnotationTree a : modifiers.getAnnotations()) {
            if (!name(a).equals("Value")) continue;
            new com.sun.source.util.TreeScanner<Void, Void>() {
                @Override public Void visitLiteral(LiteralTree literal, Void unused) {
                    if (literal.getValue() instanceof String s) {
                        var matcher = PROPERTY.matcher(s);
                        while (matcher.find()) result.add(matcher.group(1));
                    }
                    return null;
                }
            }.scan(a, null);
        }
        return result;
    }

    void scanUnit(Tree unit, Trees trees, Types types, java.nio.file.Path root) {
        new TreePathScanner<Void, Void>() {
            final Deque<TreeApiAnalyzer.MethodKey> methods = new ArrayDeque<>();
            String file() { return trees.getSourcePositions().getStartPosition(getCurrentPath().getCompilationUnit(), getCurrentPath().getLeaf()) < 0
                    ? "<synthetic>" : root.toAbsolutePath().normalize().relativize(java.nio.file.Path.of(getCurrentPath().getCompilationUnit().getSourceFile().toUri()).toAbsolutePath().normalize()).toString(); }
            String owner(Element e) {
                Element p = e.getEnclosingElement();
                return p instanceof TypeElement t ? t.getQualifiedName().toString() : "";
            }
            String fieldKey(Element e) { return owner(e) + "#" + e.getSimpleName(); }
            void store(String key, String kind, ModifiersTree mods, String signature, String impl) {
                store(key, kind, mods, signature, impl, List.of());
            }
            void store(String key, String kind, ModifiersTree mods, String signature, String impl,
                       List<? extends VariableTree> parameters) {
                String parameterAnnotations = parameterAnnotations(parameters, null, true);
                String parameterFramework = parameterAnnotations(parameters, FRAMEWORK, true);
                Set<String> recognized = new HashSet<>(FRAMEWORK);
                recognized.addAll(REST);
                String other = annotations(mods, recognized, false) + parameterAnnotations(parameters, recognized, false);
                String names = Stream.concat(mods.getAnnotations().stream(),
                                parameters.stream().flatMap(p -> p.getModifiers().getAnnotations().stream()))
                        .map(SourceMetadata::name).filter(FRAMEWORK::contains).distinct().sorted()
                        .map(n -> "@" + n).toList().toString();
                declarations.put(key, new Declaration(file(), kind, digest(signature), digest(impl),
                        digest(annotations(mods, null, true) + parameterAnnotations), digest(annotations(mods, REST, true)),
                        digest(annotations(mods, FRAMEWORK, true) + parameterFramework), digest(other), names,
                        digest(annotations(mods, FRAMEWORK_WITHOUT_PRIMARY, true)
                                + parameterAnnotations(parameters, FRAMEWORK_WITHOUT_PRIMARY, true))));
            }
            @Override public Void visitClass(ClassTree n, Void unused) {
                Element e = trees.getElement(getCurrentPath());
                if (e instanceof TypeElement t && !t.getQualifiedName().isEmpty() && !file().equals("<synthetic>")) {
                    store("class:" + t.getQualifiedName(), "class", n.getModifiers(),
                            n.getKind() + " " + n.getModifiers().getFlags() + " " + n.getTypeParameters()
                                    + " " + n.getExtendsClause() + " " + n.getImplementsClause(), "");
                }
                return super.visitClass(n, unused);
            }
            @Override public Void visitMethod(MethodTree n, Void unused) {
                Element e = trees.getElement(getCurrentPath());
                if (e instanceof ExecutableElement x && !file().equals("<synthetic>")) {
                    var key = TreeApiAnalyzer.methodKey(x, types);
                    String signature = n.getModifiers().getFlags() + " " + n.getTypeParameters() + " "
                            + n.getReturnType() + " " + n.getParameters().stream()
                            .map(p -> p.getType().toString() + " " + p.getName()).toList() + " " + n.getThrows();
                    store("method:" + key.display(), n.getReturnType() == null ? "constructor" : "method",
                            n.getModifiers(), signature, Objects.toString(n.getBody(), ""), n.getParameters());
                    for (String property : properties(n.getModifiers()))
                        propertyConsumers.computeIfAbsent(property, k -> new LinkedHashSet<>()).add(key);
                    for (VariableTree p : n.getParameters()) {
                        Element parameter = trees.getElement(new TreePath(getCurrentPath(), p));
                        if (parameter != null) parameterProperties.put(parameter, properties(p.getModifiers()));
                        for (String property : properties(p.getModifiers()))
                            propertyConsumers.computeIfAbsent(property, k -> new LinkedHashSet<>()).add(key);
                    }
                    methods.push(key);
                    try { return super.visitMethod(n, unused); } finally { methods.pop(); }
                }
                return super.visitMethod(n, unused);
            }
            @Override public Void visitVariable(VariableTree n, Void unused) {
                Element e = trees.getElement(getCurrentPath());
                if (e != null && e.getKind() == ElementKind.FIELD && !file().equals("<synthetic>")) {
                    String key = fieldKey(e);
                    store("field:" + key, "field", n.getModifiers(), n.getModifiers().getFlags() + " " + n.getType(),
                            Objects.toString(n.getInitializer(), ""));
                    fieldProperties.computeIfAbsent(key, k -> new TreeSet<>()).addAll(properties(n.getModifiers()));
                }
                return super.visitVariable(n, unused);
            }
            void read() {
                Element e = trees.getElement(getCurrentPath());
                TreePath parent = getCurrentPath().getParentPath();
                if (parent != null && parent.getLeaf() instanceof AssignmentTree assignment
                        && assignment.getVariable() == getCurrentPath().getLeaf()) return;
                if (e != null && e.getKind() == ElementKind.FIELD && !methods.isEmpty())
                    fieldReaders.computeIfAbsent(fieldKey(e), k -> new LinkedHashSet<>()).add(methods.peek());
            }
            @Override public Void visitAssignment(AssignmentTree n, Void unused) {
                Element target = trees.getElement(new TreePath(getCurrentPath(), n.getVariable()));
                Element value = trees.getElement(new TreePath(getCurrentPath(), n.getExpression()));
                if (target != null && target.getKind() == ElementKind.FIELD && value != null) {
                    fieldProperties.computeIfAbsent(fieldKey(target), k -> new TreeSet<>())
                            .addAll(parameterProperties.getOrDefault(value, Set.of()));
                }
                return super.visitAssignment(n, unused);
            }
            @Override public Void visitIdentifier(IdentifierTree n, Void unused) { read(); return super.visitIdentifier(n, unused); }
            @Override public Void visitMemberSelect(MemberSelectTree n, Void unused) { read(); return super.visitMemberSelect(n, unused); }
        }.scan(unit, null);
    }

    Set<TreeApiAnalyzer.MethodKey> readers(String field) { return fieldReaders.getOrDefault(field, Set.of()); }

    String propertyEvidence(String property) {
        List<String> evidence = new ArrayList<>();
        fieldProperties.forEach((field, props) -> {
            if (props.contains(property)) {
                evidence.add("field " + field + " receives @Value");
                for (var reader : readers(field)) evidence.add(field + " read by " + reader.display());
            }
        });
        return String.join(", ", new TreeSet<>(evidence));
    }

    Map<String, Set<TreeApiAnalyzer.MethodKey>> consumers() {
        Map<String, Set<TreeApiAnalyzer.MethodKey>> result = new TreeMap<>();
        propertyConsumers.forEach((p, m) -> result.put(p, new LinkedHashSet<>(m)));
        fieldProperties.forEach((field, props) -> props.forEach(p -> result.computeIfAbsent(p, k -> new LinkedHashSet<>())
                .addAll(fieldReaders.getOrDefault(field, Set.of()))));
        return result;
    }
}
