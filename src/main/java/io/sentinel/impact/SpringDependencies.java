package io.sentinel.impact;

import com.sun.source.tree.*;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import javax.lang.model.element.*;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.beans.Introspector;
import java.util.*;
import static io.sentinel.impact.TreeApiAnalyzer.MethodKey;
import static io.sentinel.impact.TreeApiAnalyzer.methodKey;

/** Source evidence for direct constructor injection into final fields. */
final class SpringDependencies {
    record DispatchEdge(MethodKey caller, int site, MethodKey declaration, MethodKey implementation,
                        boolean frameworkSupported, String evidence) {}
    record Resolution(List<DispatchEdge> dispatch, Map<String, Boolean> primary,
                      Map<String, Set<MethodKey>> consumers) {}
    private record Bean(TypeElement type, String name, List<String> interfaces, boolean primary, boolean supported) {}
    private record Injection(VariableElement parameter, String qualifier) {}
    private record Site(MethodKey caller, int index, MethodKey declaration, VariableElement field) {}
    private final Map<String, Bean> beans = new LinkedHashMap<>();
    private final Map<VariableElement, Injection> injections = new HashMap<>();
    private final Set<VariableElement> invalidFields = new HashSet<>();
    private final Set<String> manuallyConstructed = new HashSet<>();
    private final List<Site> sites = new ArrayList<>();
    private final Map<MethodKey, Integer> siteCounts = new HashMap<>();
    private boolean factoryPresent;
    private static final Set<String> STEREOTYPES = Set.of(
            "org.springframework.stereotype.Service", "org.springframework.stereotype.Component",
            "org.springframework.stereotype.Repository", "org.springframework.stereotype.Controller",
            "org.springframework.web.bind.annotation.RestController", "org.springframework.context.annotation.Configuration");
    private static final String QUALIFIER = "org.springframework.beans.factory.annotation.Qualifier";
    private static final String PRIMARY = "org.springframework.context.annotation.Primary";

    private static String annotationName(AnnotationMirror annotation) {
        return ((TypeElement) annotation.getAnnotationType().asElement()).getQualifiedName().toString();
    }

    private static String stringValue(AnnotationMirror annotation, Elements elements) {
        for (var entry : elements.getElementValuesWithDefaults(annotation).entrySet())
            if (entry.getKey().getSimpleName().contentEquals("value") && entry.getValue().getValue() instanceof String s)
                return s;
        return "";
    }

    private static String qualifier(VariableElement parameter, Elements elements) {
        if (parameter.getAnnotationMirrors().size() != 1) return null;
        for (AnnotationMirror annotation : parameter.getAnnotationMirrors())
            if (annotationName(annotation).equals(QUALIFIER)) {
                String value = stringValue(annotation, elements);
                return value.isBlank() ? null : value;
            }
        return null;
    }

    void scanUnit(Tree unit, Trees trees, Types types, Elements elements) {
        new TreePathScanner<Void, Void>() {
            final Deque<ExecutableElement> methods = new ArrayDeque<>();

            @Override public Void visitClass(ClassTree node, Void unused) {
                Element element = trees.getElement(getCurrentPath());
                if (element instanceof TypeElement type && type.getKind() == ElementKind.CLASS) {
                    List<? extends AnnotationMirror> annotations = type.getAnnotationMirrors();
                    if (annotations.stream().anyMatch(a -> Set.of(
                            "org.springframework.context.annotation.ComponentScan",
                            "org.springframework.context.annotation.ComponentScans",
                            "org.springframework.context.annotation.Import",
                            "org.springframework.context.annotation.ImportResource").contains(annotationName(a))
                            || annotationName(a).equals("org.springframework.boot.autoconfigure.SpringBootApplication")
                            && !a.getElementValues().isEmpty())) factoryPresent = true;
                    List<? extends AnnotationMirror> stereotypes = annotations.stream()
                            .filter(a -> STEREOTYPES.contains(annotationName(a))).toList();
                    if (!stereotypes.isEmpty()) {
                        String name = stringValue(stereotypes.getFirst(), elements);
                        if (name.isBlank()) name = Introspector.decapitalize(type.getSimpleName().toString());
                        boolean primary = annotations.stream().anyMatch(a -> annotationName(a).equals(PRIMARY));
                        // Unknown annotations may change registration or selection.
                        boolean supported = stereotypes.size() == 1 && annotations.stream()
                                .allMatch(a -> STEREOTYPES.contains(annotationName(a)) || annotationName(a).equals(PRIMARY));
                        List<String> interfaces = type.getInterfaces().stream().map(Object::toString).toList();
                        beans.put(type.getQualifiedName().toString(), new Bean(type, name, interfaces, primary, supported));
                    }
                }
                return super.visitClass(node, unused);
            }

            @Override public Void visitMethod(MethodTree node, Void unused) {
                Element element = trees.getElement(getCurrentPath());
                if (element instanceof ExecutableElement method) {
                    if (method.getAnnotationMirrors().stream().anyMatch(a ->
                            annotationName(a).equals("org.springframework.context.annotation.Bean"))) factoryPresent = true;
                    methods.push(method);
                    try { return super.visitMethod(node, unused); } finally { methods.pop(); }
                }
                return super.visitMethod(node, unused);
            }

            @Override public Void visitVariable(VariableTree node, Void unused) {
                Element element = trees.getElement(getCurrentPath());
                if (element instanceof VariableElement field && field.getKind() == ElementKind.FIELD
                        && node.getInitializer() != null) invalidFields.add(field);
                return super.visitVariable(node, unused);
            }

            @Override public Void visitAssignment(AssignmentTree node, Void unused) {
                Element target = trees.getElement(new TreePath(getCurrentPath(), node.getVariable()));
                Element value = trees.getElement(new TreePath(getCurrentPath(), node.getExpression()));
                if (target instanceof VariableElement field && field.getKind() == ElementKind.FIELD) {
                    TreePath p = getCurrentPath().getParentPath();
                    boolean direct = p != null && p.getLeaf() instanceof ExpressionStatementTree
                            && p.getParentPath() != null && p.getParentPath().getLeaf() instanceof BlockTree
                            && p.getParentPath().getParentPath() != null
                            && p.getParentPath().getParentPath().getLeaf() instanceof MethodTree;
                    ExecutableElement constructor = methods.peek();
                    if (direct && constructor != null && constructor.getKind() == ElementKind.CONSTRUCTOR
                            && field.getModifiers().contains(Modifier.FINAL)
                            && field.getEnclosingElement().equals(constructor.getEnclosingElement())
                            && value instanceof VariableElement parameter && parameter.getKind() == ElementKind.PARAMETER
                            && parameter.getEnclosingElement().equals(constructor)) {
                        long constructors = constructor.getEnclosingElement().getEnclosedElements().stream()
                                .filter(e -> e.getKind() == ElementKind.CONSTRUCTOR).count();
                        String qualifier = qualifier(parameter, elements);
                        boolean supportedParameter = parameter.getAnnotationMirrors().isEmpty() || qualifier != null;
                        if (constructors == 1 && supportedParameter && !injections.containsKey(field))
                            injections.put(field, new Injection(parameter, qualifier));
                        else invalidFields.add(field);
                    } else invalidFields.add(field);
                }
                return super.visitAssignment(node, unused);
            }

            VariableElement receiverField(Tree expression, TreePath expressionPath) {
                boolean direct = expression instanceof IdentifierTree
                        || expression instanceof MemberSelectTree s && s.getExpression().toString().equals("this");
                if (!direct || methods.isEmpty()) return null;
                Element e = trees.getElement(expressionPath);
                if (e instanceof VariableElement field && field.getKind() == ElementKind.FIELD
                        && field.getEnclosingElement().equals(methods.peek().getEnclosingElement())) return field;
                return null;
            }

            void site(Element element, VariableElement field) {
                if (element instanceof ExecutableElement target && target.getKind() == ElementKind.METHOD && !methods.isEmpty()) {
                    MethodKey caller = methodKey(methods.peek(), types);
                    int index = siteCounts.merge(caller, 1, Integer::sum) - 1;
                    sites.add(new Site(caller, index, methodKey(target, types), field));
                }
            }

            @Override public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                VariableElement field = null;
                if (node.getMethodSelect() instanceof MemberSelectTree select) {
                    TreePath selectPath = new TreePath(getCurrentPath(), select);
                    field = receiverField(select.getExpression(), new TreePath(selectPath, select.getExpression()));
                }
                site(trees.getElement(getCurrentPath()), field);
                return super.visitMethodInvocation(node, unused);
            }

            @Override public Void visitNewClass(NewClassTree node, Void unused) {
                Element constructor = trees.getElement(getCurrentPath());
                if (constructor != null && constructor.getEnclosingElement() instanceof TypeElement type)
                    manuallyConstructed.add(type.getQualifiedName().toString());
                return super.visitNewClass(node, unused);
            }

            @Override public Void visitMemberReference(MemberReferenceTree node, Void unused) {
                Tree expression = node.getQualifierExpression();
                site(trees.getElement(getCurrentPath()), receiverField(expression, new TreePath(getCurrentPath(), expression)));
                return super.visitMemberReference(node, unused);
            }
        }.scan(unit, null);
    }

    Resolution resolve(Map<MethodKey, Set<MethodKey>> overrides, Types types) {
        Map<MethodKey, Set<MethodKey>> implementations = new HashMap<>();
        overrides.forEach((implementation, declarations) -> declarations.forEach(declaration ->
                implementations.computeIfAbsent(declaration, k -> new LinkedHashSet<>()).add(implementation)));
        List<DispatchEdge> result = new ArrayList<>();
        Map<String, Boolean> primary = new LinkedHashMap<>();
        beans.forEach((owner, bean) -> primary.put(owner, bean.primary()));
        Map<String, Set<MethodKey>> consumers = new LinkedHashMap<>();
        for (Site site : sites) {
            Set<MethodKey> candidates = implementations.getOrDefault(site.declaration(), Set.of());
            if (candidates.isEmpty()) continue;
            for (MethodKey candidate : candidates)
                consumers.computeIfAbsent(candidate.owner(), k -> new LinkedHashSet<>()).add(site.caller());
            Injection injection = site.field() == null || invalidFields.contains(site.field()) ? null : injections.get(site.field());
            MethodKey selected = null;
            Bean selectedBean = null;
            String reason = "no supported direct constructor injection";
            String selection = "";
            String receiverOwner = site.field() != null && site.field().getEnclosingElement() instanceof TypeElement owner
                    ? owner.getQualifiedName().toString() : "";
            if (factoryPresent) reason = "bean factory or custom registration is unsupported";
            else if (injection != null && (!beans.containsKey(receiverOwner) || manuallyConstructed.contains(receiverOwner)))
                reason = "receiver is not an exclusively source-managed component";
            else if (injection != null && !types.isSameType(types.erasure(site.field().asType()),
                    types.erasure(injection.parameter().asType()))) reason = "field and parameter types differ";
            else if (injection != null) {
                TypeMirror required = types.erasure(injection.parameter().asType());
                List<Bean> compatible = beans.values().stream()
                        .filter(b -> types.isAssignable(types.erasure(b.type().asType()), required)).toList();
                // Every possible source override must be a recognized, unconditional bean.
                boolean complete = candidates.stream().allMatch(c -> beans.containsKey(c.owner()) && beans.get(c.owner()).supported())
                        && compatible.stream().allMatch(Bean::supported);
                List<Bean> eligible = injection.qualifier() == null ? compatible : compatible.stream()
                        .filter(b -> b.name().equals(injection.qualifier())).toList();
                if (!complete) reason = "candidate registration or implementation is unsupported";
                else if (injection.qualifier() != null
                        && beans.values().stream().filter(b -> b.name().equals(injection.qualifier())).count() != 1)
                    reason = "qualifier has no unique source bean name";
                else if (eligible.isEmpty()) reason = "no eligible source bean";
                else {
                    List<Bean> primaries = eligible.stream().filter(Bean::primary).toList();
                    if (eligible.size() == 1) {
                        selectedBean = eligible.getFirst();
                        selection = injection.qualifier() == null ? "Spring single candidate"
                                : "Spring @Qualifier(\"" + injection.qualifier() + "\")";
                    } else if (primaries.size() == 1) {
                        selectedBean = primaries.getFirst();
                        selection = "Spring @Primary";
                    } else reason = primaries.size() > 1 ? "multiple eligible primary beans"
                            : "multiple eligible beans without a unique primary";
                }
                if (selectedBean != null) {
                    String owner = selectedBean.type().getQualifiedName().toString();
                    List<MethodKey> matching = candidates.stream().filter(c -> c.owner().equals(owner)).toList();
                    if (matching.size() == 1) selected = matching.getFirst();
                    else reason = "selected bean implementation is not directly available";
                }
            }
            if (selected != null) {
                result.add(new DispatchEdge(site.caller(), site.index(), site.declaration(), selected, true,
                        selection + " selects source bean "
                                + selectedBean.name() + " (" + selected.owner() + "; interfaces "
                                + selectedBean.interfaces() + ")"));
            } else {
                for (MethodKey candidate : candidates)
                    result.add(new DispatchEdge(site.caller(), site.index(), site.declaration(), candidate, false,
                            "Possible Java override dispatch; Spring selection unavailable: " + reason));
            }
        }
        return new Resolution(result, primary, consumers);
    }
}
