package io.sentinel.impact;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Java compiler tree extraction and symbol resolution. */
public final class TreeApiAnalyzer {
    record MethodKey(String owner, String name, List<String> parameters) {
        String display() {
            return owner + "#" + name + "(" + String.join(", ", parameters) + ")";
        }
    }

    record MethodInfo(MethodKey key, String body, boolean restEndpoint, boolean interfaceMethod,
                              String mapping, String route, String source) {}
    record Analysis(Map<MethodKey, MethodInfo> methods,
                            Map<MethodKey, Set<MethodKey>> calls,
                            Map<MethodKey, Set<MethodKey>> overriddenMethods,
                            List<String> unresolved,
                            List<String> unresolvedSymbols,
                            List<String> errors,
                            int parsedFiles, SourceMetadata metadata, SpringDependencies.Resolution spring) {
        List<SpringDependencies.DispatchEdge> dispatch() { return spring.dispatch(); }
    }

    static Analysis analyze(Path sourceRoot, String classpath) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("A full JDK is required; no system Java compiler found.");
        List<Path> sources;
        try (Stream<Path> walk = Files.walk(sourceRoot)) {
            sources = walk.filter(path -> path.toString().endsWith(".java")).sorted().toList();
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        Map<MethodKey, MethodInfo> methods = new LinkedHashMap<>();
        Map<MethodKey, Set<MethodKey>> calls = new LinkedHashMap<>();
        Map<MethodKey, ExecutableElement> executableMethods = new LinkedHashMap<>();
        List<String> unresolved = new ArrayList<>();
        SourceMetadata metadata = new SourceMetadata();
        SpringDependencies spring = new SpringDependencies();
        Elements elementUtils;
        Types typeUtils;
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, null, null)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(sources);
            List<String> options = List.of("-proc:none", "-source", "21", "-target", "21", "-classpath", classpath);
            JavacTask task = (JavacTask) compiler.getTask(null, fileManager, diagnostics, options, null, units);
            List<Tree> parsed = new ArrayList<>();
            task.parse().forEach(parsed::add);
            task.analyze();
            Trees trees = Trees.instance(task);
            typeUtils = task.getTypes();
            elementUtils = task.getElements();
            for (Tree unit : parsed) {
                metadata.scanUnit(unit, trees, typeUtils, sourceRoot);
                spring.scanUnit(unit, trees, typeUtils, elementUtils);
                new TreePathScanner<Void, Void>() {
                    private final Deque<MethodKey> methodStack = new ArrayDeque<>();

                    @Override
                    public Void visitMethod(MethodTree node, Void unused) {
                        TreePath path = getCurrentPath();
                        Element element = trees.getElement(path);
                        ExecutableElement executable = element instanceof ExecutableElement found ? found : null;
                        MethodKey key = executable != null ? methodKey(executable, typeUtils) : null;
                        if (key != null) {
                            List<? extends AnnotationTree> methodMappings = node.getModifiers().getAnnotations().stream()
                                    .filter(TreeApiAnalyzer::isRestMapping).toList();
                            List<String> mappings = new ArrayList<>(methodMappings.stream().map(Object::toString).toList());
                            List<? extends AnnotationTree> classMappings = List.of();
                            TreePath parentPath = path.getParentPath();
                            if (parentPath != null && parentPath.getLeaf() instanceof ClassTree classTree) {
                                classMappings = classTree.getModifiers().getAnnotations().stream()
                                        .filter(TreeApiAnalyzer::isRestMapping).toList();
                                classMappings.stream().map(Object::toString).forEach(mappings::add);
                            }
                            boolean endpoint = node.getModifiers().getAnnotations().stream()
                                    .anyMatch(TreeApiAnalyzer::isRestMapping);
                            String body = node.getBody() == null ? "<no-body>" : node.getBody().toString();
                            String route = combineRoute(classMappings, methodMappings);
                            boolean interfaceMethod = element.getEnclosingElement().getKind() == ElementKind.INTERFACE;
                            methods.put(key, new MethodInfo(key, body, endpoint, interfaceMethod,
                                    String.join(" + ", mappings), route,
                                    path.getCompilationUnit().getSourceFile().getName()));
                            executableMethods.put(key, executable);
                            methodStack.push(key);
                            try { return super.visitMethod(node, unused); }
                            finally { methodStack.pop(); }
                        }
                        return super.visitMethod(node, unused);
                    }

                    @Override
                    public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                        TreePath invocationPath = new TreePath(getCurrentPath(), node);
                        Element element = trees.getElement(invocationPath);
                        String location = invocationPath.getCompilationUnit().getSourceFile().getName()
                                + ":" + trees.getSourcePositions().getStartPosition(
                                invocationPath.getCompilationUnit(), node);
                        if (element instanceof ExecutableElement executable) {
                            if (!methodStack.isEmpty()) {
                                MethodKey target = methodKey(executable, typeUtils);
                                calls.computeIfAbsent(methodStack.peek(), ignored -> new LinkedHashSet<>()).add(target);
                            }
                        } else {
                            unresolved.add(location + " call '" + node + "' (compiler element unavailable)");
                        }
                        return super.visitMethodInvocation(node, unused);
                    }

                    @Override
                    public Void visitNewClass(NewClassTree node, Void unused) {
                        Element element = trees.getElement(getCurrentPath());
                        if (element instanceof ExecutableElement executable && !methodStack.isEmpty()) {
                            calls.computeIfAbsent(methodStack.peek(), ignored -> new LinkedHashSet<>())
                                    .add(methodKey(executable, typeUtils));
                        }
                        return super.visitNewClass(node, unused);
                    }

                    @Override
                    public Void visitMemberReference(MemberReferenceTree node, Void unused) {
                        TreePath referencePath = new TreePath(getCurrentPath(), node);
                        Element element = trees.getElement(referencePath);
                        String location = referencePath.getCompilationUnit().getSourceFile().getName()
                                + ":" + trees.getSourcePositions().getStartPosition(
                                referencePath.getCompilationUnit(), node);
                        if (element instanceof ExecutableElement executable) {
                            if (!methodStack.isEmpty()) {
                                MethodKey target = methodKey(executable, typeUtils);
                                calls.computeIfAbsent(methodStack.peek(), ignored -> new LinkedHashSet<>()).add(target);
                            }
                        } else {
                            unresolved.add(location + " member reference '" + node + "' (compiler element unavailable)");
                        }
                        return super.visitMemberReference(node, unused);
                    }
                }.scan(unit, null);
            }
        }
        List<Diagnostic<? extends JavaFileObject>> errorDiagnostics = diagnostics.getDiagnostics().stream()
                .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                .toList();
        List<String> errors = errorDiagnostics.stream().map(TreeApiAnalyzer::formatDiagnostic).toList();
        List<String> unresolvedSymbols = errorDiagnostics.stream()
                .filter(TreeApiAnalyzer::isUnresolvedSymbolDiagnostic)
                .map(TreeApiAnalyzer::formatDiagnostic).toList();
        Map<MethodKey, Set<MethodKey>> overriddenMethods = new LinkedHashMap<>();
        for (Map.Entry<MethodKey, ExecutableElement> implementation : executableMethods.entrySet()) {
            if (!(implementation.getValue().getEnclosingElement() instanceof TypeElement implementationType)) continue;
            for (Map.Entry<MethodKey, ExecutableElement> candidate : executableMethods.entrySet()) {
                if (implementation.getKey().equals(candidate.getKey())) continue;
                if (elementUtils.overrides(implementation.getValue(), candidate.getValue(), implementationType)) {
                    overriddenMethods.computeIfAbsent(implementation.getKey(), ignored -> new LinkedHashSet<>())
                            .add(candidate.getKey());
                }
            }
        }
        return new Analysis(methods, calls, overriddenMethods, unresolved, unresolvedSymbols, errors, sources.size(),
                metadata, spring.resolve(overriddenMethods, typeUtils));
    }

    private static boolean isRestMapping(AnnotationTree annotation) {
        String name = annotation.getAnnotationType().toString();
        return name.endsWith("Mapping") && (name.endsWith("RequestMapping") || name.endsWith("GetMapping")
                || name.endsWith("PostMapping") || name.endsWith("PutMapping")
                || name.endsWith("DeleteMapping") || name.endsWith("PatchMapping"));
    }

    private static String combineRoute(List<? extends AnnotationTree> classMappings,
                                       List<? extends AnnotationTree> methodMappings) {
        String base = classMappings.stream().map(TreeApiAnalyzer::firstStringArgument)
                .filter(value -> !value.isBlank()).findFirst().orElse("");
        String suffix = methodMappings.stream().map(TreeApiAnalyzer::firstStringArgument)
                .filter(value -> !value.isBlank()).findFirst().orElse("");
        String joined = (base + "/" + suffix).replaceAll("/+/", "/");
        if (joined.isBlank()) return "/";
        if (joined.length() > 1 && joined.endsWith("/")) joined = joined.substring(0, joined.length() - 1);
        return joined.startsWith("/") ? joined : "/" + joined;
    }

    private static String firstStringArgument(AnnotationTree annotation) {
        String text = annotation.toString();
        int firstQuote = text.indexOf('"');
        if (firstQuote < 0) return "";
        int secondQuote = text.indexOf('"', firstQuote + 1);
        return secondQuote < 0 ? "" : text.substring(firstQuote + 1, secondQuote);
    }

    static MethodKey methodKey(ExecutableElement method, Types typeUtils) {
        Element enclosing = method.getEnclosingElement();
        String owner = enclosing instanceof TypeElement type ? type.getQualifiedName().toString() : enclosing.toString();
        List<String> parameters = method.getParameters().stream()
                .map(parameter -> eraseType(parameter.asType(), typeUtils)).toList();
        return new MethodKey(owner, method.getSimpleName().toString(), parameters);
    }

    private static String eraseType(TypeMirror type, Types typeUtils) {
        return typeUtils.erasure(type).toString().replaceAll("\\s+", "");
    }

    private static String formatDiagnostic(Diagnostic<? extends JavaFileObject> diagnostic) {
        return diagnostic.getSource() + ":" + diagnostic.getLineNumber() + ": " + diagnostic.getMessage(null);
    }

    private static boolean isUnresolvedSymbolDiagnostic(Diagnostic<? extends JavaFileObject> diagnostic) {
        String message = diagnostic.getMessage(null).toLowerCase();
        return message.contains("cannot find symbol") || message.contains("does not exist")
                || message.contains("not found");
    }
}
