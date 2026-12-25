package com.impatient0.envoy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.reflect.AccessFlag;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Architectural ratchet enforcing {@code AGENTS.md} "Spring wiring & record shape discipline":
 *
 * <ul>
 *   <li>Every {@code src/main} Java {@code record} declares only its canonical constructor
 *       (compact constructors compile to that single canonical constructor).</li>
 *   <li>Every {@code src/main} Spring-managed class (carrying {@code @Component} directly or via
 *       meta-annotation, {@code @ConfigurationProperties}, or registered via a {@code @Bean}
 *       method on a {@code @Configuration} class — including concrete implementations of
 *       {@code @Bean}-returned interfaces and {@code FilterRegistrationBean<T>} targets) declares
 *       exactly one constructor.</li>
 *   <li>Every {@code src/main} {@code ObjectProvider.getIfAvailable(...)} (and
 *       {@code ifAvailable} / {@code getIfUnique} / {@code ifUnique}) usage targets only an
 *       explicitly allowlisted conditional bean registration ({@code @ConditionalOnProperty},
 *       {@code @Profile}, or conditional Spring Boot auto-configuration) — never an
 *       unconditionally registered or {@code @ConditionalOnMissingBean}-defaulted bean.</li>
 *   <li>Every overloaded {@code public} method (including interface {@code default} methods and
 *       {@code static} methods, whenever a class or interface declares {@code >= 2} {@code public}
 *       methods with the same name) compiled into {@code target/classes} under
 *       {@code com.impatient0.envoy..*} is reachable from a non-self {@code src/main} call site
 *       (including {@code invokedynamic} / lambda metafactory method handles), excluding framework
 *       entrypoints ({@code @Bean}, MVC {@code @RequestMapping} and meta-annotations,
 *       {@code @McpTool}, {@code main(String[])}) and {@code Object} / {@code Record} / external
 *       supertype overrides.</li>
 * </ul>
 *
 * <p>Pre-existing violators are frozen in shrink-only allowlists below: adding a new violator or
 * leaving a fixed class in the allowlist both fail the test.
 */
class SpringWiringAndRecordConstructorRatchetTest {

    private static final String BASE_PACKAGE = "com.impatient0.envoy";
    private static final Path MAIN_JAVA_ROOT = Path.of("src/main/java");

    private static final Pattern OBJECT_PROVIDER_START = Pattern.compile("\\bObjectProvider\\s*<");
    private static final Pattern OPTIONAL_GET_CALL = Pattern.compile(
            "(?:(\\bthis\\s*\\.\\s*)?([A-Za-z0-9_$]+)\\s*\\.\\s*)?\\b(getIfAvailable|getIfUnique|ifAvailable|ifUnique)\\s*\\(");
    private static final Pattern OPTIONAL_GET_METHOD_REF =
            Pattern.compile("::\\s*(getIfAvailable|getIfUnique|ifAvailable|ifUnique)\\b");

    /**
     * Pre-existing {@code src/main} records with non-canonical constructors.
     * Shrink-only: remove entries as cleanup slices fix them; never add new entries.
     */
    private static final Set<String> ALLOWED_MULTI_CTOR_RECORDS = Set.of();

    /**
     * Pre-existing {@code src/main} Spring-managed classes with more than one constructor.
     * Shrink-only: remove entries as cleanup slices fix them; never add new entries.
     */
    private static final Set<String> ALLOWED_MULTI_CTOR_SPRING_CLASSES = Set.of();

    /**
     * Pre-existing {@code src/main} overloaded {@code public} methods with zero non-self
     * {@code src/main} callers. Kept empty so every overloaded {@code public} method stays live in
     * production (AGENTS.md).
     */
    private static final Set<String> ALLOWED_UNUSED_PUBLIC_OVERLOADS = Set.of();

    /**
     * Explicitly audited conditional {@code ObjectProvider.getIfAvailable(...)} sites in
     * {@code src/main}, keyed by {@code <relativeSourcePath>#<targetBeanType>} with expected call
     * count. Every entry must correspond to a genuinely conditional bean registration with an
     * inline comment citing the conditional registration (AGENTS.md).
     *
     * <p>Introducing any new {@code getIfAvailable()} site/count outside this allowlist or leaving
     * a removed site in this allowlist both fail the test.
     */
    private static final Map<String, Integer> ALLOWED_CONDITIONAL_GET_IF_AVAILABLE_SITES = Map.of(
            "com/impatient0/envoy/observability/ObservabilityConfiguration.java#MeterRegistry", 1,
            "com/impatient0/envoy/policy/PolicyConfiguration.java#FlywayMigrationInitializer", 1);

    @Test
    void mainRecordsDeclareOnlyCanonicalConstructor() throws Exception {
        Set<Class<?>> allMainClasses = loadMainClasses();
        Set<String> actualViolators = new TreeSet<>();
        for (Class<?> clazz : allMainClasses) {
            if (clazz.isRecord() && clazz.getDeclaredConstructors().length != 1) {
                actualViolators.add(clazz.getName());
            }
        }

        Set<String> unexpected = new TreeSet<>(actualViolators);
        unexpected.removeAll(ALLOWED_MULTI_CTOR_RECORDS);

        Set<String> stale = new TreeSet<>(ALLOWED_MULTI_CTOR_RECORDS);
        stale.removeAll(actualViolators);

        assertThat(unexpected)
                .as("New src/main records with non-canonical constructors are forbidden (AGENTS.md)")
                .isEmpty();
        assertThat(stale)
                .as("Remove fixed records from ALLOWED_MULTI_CTOR_RECORDS (ratchet is shrink-only)")
                .isEmpty();
    }

    @Test
    void springManagedClassesDeclareExactlyOneConstructor() throws Exception {
        Set<Class<?>> allMainClasses = loadMainClasses();
        Set<Class<?>> springManaged = discoverSpringManagedClasses(allMainClasses);

        Set<String> actualViolators = new TreeSet<>();
        for (Class<?> clazz : springManaged) {
            if (clazz.getDeclaredConstructors().length != 1) {
                actualViolators.add(clazz.getName());
            }
        }

        Set<String> unexpected = new TreeSet<>(actualViolators);
        unexpected.removeAll(ALLOWED_MULTI_CTOR_SPRING_CLASSES);

        Set<String> stale = new TreeSet<>(ALLOWED_MULTI_CTOR_SPRING_CLASSES);
        stale.removeAll(actualViolators);

        assertThat(unexpected)
                .as("New src/main Spring-managed classes with multiple constructors are forbidden (AGENTS.md)")
                .isEmpty();
        assertThat(stale)
                .as("Remove fixed classes from ALLOWED_MULTI_CTOR_SPRING_CLASSES (ratchet is shrink-only)")
                .isEmpty();
    }

    @Test
    void objectProviderGetIfAvailableTargetsOnlyAllowlistedConditionalBeans() throws IOException {
        assertThat(MAIN_JAVA_ROOT).as("Main Java source directory").isDirectory();

        Map<String, Integer> actualCounts = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(MAIN_JAVA_ROOT)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String relPath = MAIN_JAVA_ROOT.relativize(file).toString().replace('\\', '/');
                String stripped = stripCommentsAndLiterals(Files.readString(file));
                scanObjectProviderOptionalGets(relPath, stripped, actualCounts);
            }
        }

        Map<String, String> unexpected = new TreeMap<>();
        for (Map.Entry<String, Integer> entry : actualCounts.entrySet()) {
            int allowed = ALLOWED_CONDITIONAL_GET_IF_AVAILABLE_SITES.getOrDefault(entry.getKey(), 0);
            if (entry.getValue() > allowed) {
                unexpected.put(entry.getKey(), "actual=" + entry.getValue() + ", allowed=" + allowed);
            }
        }

        Map<String, String> stale = new TreeMap<>();
        for (Map.Entry<String, Integer> entry : ALLOWED_CONDITIONAL_GET_IF_AVAILABLE_SITES.entrySet()) {
            int actual = actualCounts.getOrDefault(entry.getKey(), 0);
            if (actual < entry.getValue()) {
                stale.put(entry.getKey(), "actual=" + actual + ", allowed=" + entry.getValue());
            }
        }

        assertThat(unexpected)
                .as("ObjectProvider.getIfAvailable() on unconditionally registered or un-allowlisted beans is forbidden (AGENTS.md)")
                .isEmpty();
        assertThat(stale)
                .as("Remove stale entries from ALLOWED_CONDITIONAL_GET_IF_AVAILABLE_SITES (ratchet is exact-match/shrink-only)")
                .isEmpty();
    }

    @Test
    void overloadedPublicMethodsMustBeReachableFromMainCallers() throws Exception {
        Path classesRoot = Path.of(EnvoyApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String basePath = BASE_PACKAGE.replace('.', '/');
        Path baseDir = classesRoot.resolve(basePath);
        assertThat(baseDir).as("Compiled main classes directory").isDirectory();

        Map<String, ClassModel> models = new TreeMap<>();
        ClassFile classFile = ClassFile.of();
        try (Stream<Path> walk = Files.walk(baseDir)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                ClassModel model = classFile.parse(file);
                String internalName = model.thisClass().asInternalName();
                if (internalName.endsWith("/package-info") || internalName.endsWith("/module-info")) {
                    continue;
                }
                models.put(internalName, model);
            }
        }

        Map<String, Set<String>> directSupers = new HashMap<>();
        Map<String, Set<String>> directSubs = new HashMap<>();
        Map<MethodKey, MethodModel> declared = new HashMap<>();
        for (ClassModel model : models.values()) {
            String owner = model.thisClass().asInternalName();
            Set<String> supers = new LinkedHashSet<>();
            model.superclass().ifPresent(sc -> supers.add(sc.asInternalName()));
            for (ClassEntry itf : model.interfaces()) {
                supers.add(itf.asInternalName());
            }
            directSupers.put(owner, supers);
            for (String sup : supers) {
                directSubs.computeIfAbsent(sup, ignored -> new LinkedHashSet<>()).add(owner);
            }
            for (MethodModel method : model.methods()) {
                declared.put(methodKeyOf(owner, method), method);
            }
        }

        // Identify overloaded public method families (>= 2 non-synthetic, non-bridge public methods sharing a name).
        Set<MethodKey> overloadedCandidates = new LinkedHashSet<>();
        for (ClassModel model : models.values()) {
            String owner = model.thisClass().asInternalName();
            Map<String, List<MethodModel>> publicByName = new TreeMap<>();
            for (MethodModel method : model.methods()) {
                var flags = method.flags();
                if (!flags.has(AccessFlag.PUBLIC)
                        || flags.has(AccessFlag.SYNTHETIC)
                        || flags.has(AccessFlag.BRIDGE)) {
                    continue;
                }
                String name = method.methodName().stringValue();
                if ("<init>".equals(name) || "<clinit>".equals(name)) {
                    continue;
                }
                publicByName.computeIfAbsent(name, ignored -> new ArrayList<>()).add(method);
            }
            for (List<MethodModel> group : publicByName.values()) {
                if (group.size() >= 2) {
                    for (MethodModel method : group) {
                        overloadedCandidates.add(methodKeyOf(owner, method));
                    }
                }
            }
        }

        // Seed reachability from all non-overloaded src/main methods plus excluded framework/external entrypoints.
        ClassLoader cl = EnvoyApplication.class.getClassLoader();
        Set<MethodKey> live = new LinkedHashSet<>();
        Deque<MethodKey> worklist = new ArrayDeque<>();
        for (Map.Entry<MethodKey, MethodModel> entry : declared.entrySet()) {
            MethodKey key = entry.getKey();
            MethodModel method = entry.getValue();
            if (!overloadedCandidates.contains(key) || isEntrypointOrExternalOverride(key, method, cl)) {
                if (live.add(key)) {
                    worklist.add(key);
                }
            }
        }

        String basePrefix = basePath + "/";
        while (!worklist.isEmpty()) {
            MethodKey caller = worklist.poll();
            MethodModel callerModel = declared.get(caller);
            if (callerModel == null) {
                continue;
            }
            Optional<CodeModel> codeOpt = callerModel.code();
            if (codeOpt.isEmpty()) {
                continue;
            }
            for (CodeElement element : codeOpt.get()) {
                if (element instanceof InvokeInstruction inv) {
                    String owner = inv.owner().asInternalName();
                    if (!owner.startsWith(basePrefix) && !models.containsKey(owner)) {
                        continue;
                    }
                    boolean virtualDispatch = switch (inv.opcode()) {
                        case INVOKEVIRTUAL, INVOKEINTERFACE -> true;
                        default -> false;
                    };
                    MethodKey target = new MethodKey(
                            owner, inv.name().stringValue(), inv.type().stringValue());
                    enqueueTargets(
                            resolveInvokeTargets(target, virtualDispatch, directSupers, directSubs, declared),
                            live,
                            worklist);
                } else if (element instanceof InvokeDynamicInstruction indy) {
                    for (ConstantDesc bArg : indy.bootstrapArgs()) {
                        if (!(bArg instanceof DirectMethodHandleDesc dmhd)) {
                            continue;
                        }
                        if (dmhd.kind() == DirectMethodHandleDesc.Kind.GETTER
                                || dmhd.kind() == DirectMethodHandleDesc.Kind.SETTER
                                || dmhd.kind() == DirectMethodHandleDesc.Kind.STATIC_GETTER
                                || dmhd.kind() == DirectMethodHandleDesc.Kind.STATIC_SETTER
                                || dmhd.kind() == DirectMethodHandleDesc.Kind.CONSTRUCTOR) {
                            continue;
                        }
                        String desc = dmhd.owner().descriptorString();
                        if (!desc.startsWith("L") || !desc.endsWith(";")) {
                            continue;
                        }
                        String owner = desc.substring(1, desc.length() - 1);
                        if (!owner.startsWith(basePrefix) && !models.containsKey(owner)) {
                            continue;
                        }
                        boolean virtualDispatch = dmhd.kind() == DirectMethodHandleDesc.Kind.VIRTUAL
                                || dmhd.kind() == DirectMethodHandleDesc.Kind.INTERFACE_VIRTUAL;
                        MethodKey target = new MethodKey(owner, dmhd.methodName(), dmhd.lookupDescriptor());
                        enqueueTargets(
                                resolveInvokeTargets(target, virtualDispatch, directSupers, directSubs, declared),
                                live,
                                worklist);
                    }
                }
            }
        }

        Set<String> actualUnused = new TreeSet<>();
        for (MethodKey candidate : overloadedCandidates) {
            if (!live.contains(candidate)) {
                actualUnused.add(candidate.format());
            }
        }

        Set<String> unexpected = new TreeSet<>(actualUnused);
        unexpected.removeAll(ALLOWED_UNUSED_PUBLIC_OVERLOADS);

        Set<String> stale = new TreeSet<>(ALLOWED_UNUSED_PUBLIC_OVERLOADS);
        stale.removeAll(actualUnused);

        assertThat(unexpected)
                .as("Overloaded public src/main methods must have a non-self src/main caller (AGENTS.md)")
                .isEmpty();
        assertThat(stale)
                .as("Remove fixed methods from ALLOWED_UNUSED_PUBLIC_OVERLOADS (ratchet is empty/shrink-only)")
                .isEmpty();
    }

    private record MethodKey(String owner, String name, String desc) {
        String format() {
            return owner.replace('/', '.') + "#" + name + desc;
        }
    }

    private static MethodKey methodKeyOf(String owner, MethodModel method) {
        return new MethodKey(owner, method.methodName().stringValue(), method.methodType().stringValue());
    }

    private static void enqueueTargets(
            Set<MethodKey> targets, Set<MethodKey> live, Deque<MethodKey> worklist) {
        for (MethodKey target : targets) {
            if (live.add(target)) {
                worklist.add(target);
            }
        }
    }

    private static Set<MethodKey> resolveInvokeTargets(
            MethodKey target,
            boolean virtualDispatch,
            Map<String, Set<String>> directSupers,
            Map<String, Set<String>> directSubs,
            Map<MethodKey, MethodModel> declared) {
        Set<MethodKey> resolved = new LinkedHashSet<>();
        if (declared.containsKey(target)) {
            resolved.add(target);
        } else {
            Deque<String> upQueue = new ArrayDeque<>(directSupers.getOrDefault(target.owner(), Set.of()));
            Set<String> visitedUp = new HashSet<>();
            while (!upQueue.isEmpty()) {
                String sup = upQueue.poll();
                if (!visitedUp.add(sup)) {
                    continue;
                }
                MethodKey upKey = new MethodKey(sup, target.name(), target.desc());
                if (declared.containsKey(upKey)) {
                    resolved.add(upKey);
                    break;
                }
                upQueue.addAll(directSupers.getOrDefault(sup, Set.of()));
            }
        }
        if (virtualDispatch) {
            // Downward dispatch marks subtype overrides reachable when invoked via supertype.
            Deque<String> downQueue = new ArrayDeque<>(directSubs.getOrDefault(target.owner(), Set.of()));
            Set<String> visitedDown = new HashSet<>();
            while (!downQueue.isEmpty()) {
                String sub = downQueue.poll();
                if (!visitedDown.add(sub)) {
                    continue;
                }
                MethodKey downKey = new MethodKey(sub, target.name(), target.desc());
                if (declared.containsKey(downKey)) {
                    resolved.add(downKey);
                }
                downQueue.addAll(directSubs.getOrDefault(sub, Set.of()));
            }
            // Also mark internal supertype contract declarations satisfied when invoked via concrete subtype.
            if (declared.containsKey(target) && !declared.get(target).flags().has(AccessFlag.STATIC)) {
                Deque<String> superQueue = new ArrayDeque<>(directSupers.getOrDefault(target.owner(), Set.of()));
                Set<String> visitedSuper = new HashSet<>();
                while (!superQueue.isEmpty()) {
                    String sup = superQueue.poll();
                    if (!visitedSuper.add(sup)) {
                        continue;
                    }
                    MethodKey supKey = new MethodKey(sup, target.name(), target.desc());
                    MethodModel supMethod = declared.get(supKey);
                    if (supMethod != null && !supMethod.flags().has(AccessFlag.STATIC)
                            && !supMethod.flags().has(AccessFlag.PRIVATE)) {
                        resolved.add(supKey);
                    }
                    superQueue.addAll(directSupers.getOrDefault(sup, Set.of()));
                }
            }
        }
        return resolved;
    }

    private static boolean isEntrypointOrExternalOverride(
            MethodKey key, MethodModel method, ClassLoader cl) throws ClassNotFoundException {
        if (method.flags().has(AccessFlag.STATIC)
                && "main".equals(key.name())
                && "([Ljava/lang/String;)V".equals(key.desc())) {
            return true;
        }
        Optional<RuntimeVisibleAnnotationsAttribute> rva =
                method.findAttribute(Attributes.runtimeVisibleAnnotations());
        if (rva.isPresent()) {
            for (var ann : rva.get().annotations()) {
                String annDesc = ann.className().stringValue();
                if (annDesc.endsWith("/McpTool;") || "LMcpTool;".equals(annDesc)) {
                    return true;
                }
            }
        }
        Class<?> ownerClass = Class.forName(key.owner().replace('/', '.'), false, cl);
        Method reflected = findMatchingDeclaredMethod(ownerClass, key.name(), key.desc());
        if (reflected == null) {
            return false;
        }
        MergedAnnotations annotations = MergedAnnotations.from(reflected);
        if (annotations.isPresent(Bean.class) || annotations.isPresent(RequestMapping.class)) {
            return true;
        }
        return !method.flags().has(AccessFlag.STATIC) && overridesExternalSupertypeMethod(ownerClass, reflected);
    }

    private static Method findMatchingDeclaredMethod(Class<?> ownerClass, String name, String descriptor) {
        for (Method m : ownerClass.getDeclaredMethods()) {
            if (!m.getName().equals(name)) {
                continue;
            }
            if (methodDescriptor(m).equals(descriptor)) {
                return m;
            }
        }
        return null;
    }

    private static boolean overridesExternalSupertypeMethod(Class<?> ownerClass, Method candidate) {
        String basePrefix = BASE_PACKAGE + ".";
        Deque<Class<?>> queue = new ArrayDeque<>();
        Set<Class<?>> visited = new HashSet<>();
        if (ownerClass.getSuperclass() != null) {
            queue.add(ownerClass.getSuperclass());
        }
        for (Class<?> itf : ownerClass.getInterfaces()) {
            queue.add(itf);
        }
        while (!queue.isEmpty()) {
            Class<?> sup = queue.poll();
            if (!visited.add(sup)) {
                continue;
            }
            if (!sup.getName().startsWith(basePrefix)) {
                for (Method m : sup.getDeclaredMethods()) {
                    if (Modifier.isPrivate(m.getModifiers()) || Modifier.isStatic(m.getModifiers())) {
                        continue;
                    }
                    if (!m.getName().equals(candidate.getName())) {
                        continue;
                    }
                    if (java.util.Arrays.equals(m.getParameterTypes(), candidate.getParameterTypes())
                            && m.getReturnType().isAssignableFrom(candidate.getReturnType())) {
                        return true;
                    }
                }
            }
            if (sup.getSuperclass() != null) {
                queue.add(sup.getSuperclass());
            }
            for (Class<?> itf : sup.getInterfaces()) {
                queue.add(itf);
            }
        }
        return false;
    }

    private static String methodDescriptor(Method method) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> param : method.getParameterTypes()) {
            sb.append(param.descriptorString());
        }
        sb.append(')').append(method.getReturnType().descriptorString());
        return sb.toString();
    }

    private record ProviderDecl(int offset, String targetType, String varName) {}

    private static void scanObjectProviderOptionalGets(
            String relPath, String stripped, Map<String, Integer> actualCounts) {
        List<ProviderDecl> declarations = findObjectProviderDeclarations(stripped);
        boolean mentionsObjectProvider = !declarations.isEmpty() || stripped.contains("ObjectProvider");

        Matcher callMatcher = OPTIONAL_GET_CALL.matcher(stripped);
        while (callMatcher.find()) {
            String thisPrefix = callMatcher.group(1);
            String receiver = callMatcher.group(2);
            String methodName = callMatcher.group(3);
            boolean providerSpecificName =
                    "getIfAvailable".equals(methodName) || "getIfUnique".equals(methodName);

            String resolvedType = null;
            if (receiver != null && (thisPrefix != null || prevNonWhitespaceChar(stripped, callMatcher.start()) != '.')) {
                resolvedType = resolveProviderType(declarations, receiver, callMatcher.start());
            }

            if (!providerSpecificName && !mentionsObjectProvider && resolvedType == null) {
                continue;
            }

            String key = resolvedType != null && providerSpecificName && "getIfAvailable".equals(methodName)
                    ? relPath + "#" + resolvedType
                    : relPath + "#" + (resolvedType != null ? resolvedType + ":" + methodName : "<unresolved:" + methodName + ">");
            actualCounts.merge(key, 1, Integer::sum);
        }

        Matcher refMatcher = OPTIONAL_GET_METHOD_REF.matcher(stripped);
        while (refMatcher.find()) {
            String methodName = refMatcher.group(1);
            boolean providerSpecificName =
                    "getIfAvailable".equals(methodName) || "getIfUnique".equals(methodName);
            if (!providerSpecificName && !mentionsObjectProvider) {
                continue;
            }
            actualCounts.merge(relPath + "#<method-ref:" + methodName + ">", 1, Integer::sum);
        }
    }

    private static List<ProviderDecl> findObjectProviderDeclarations(String stripped) {
        List<ProviderDecl> declarations = new ArrayList<>();
        Matcher matcher = OBJECT_PROVIDER_START.matcher(stripped);
        while (matcher.find()) {
            int depth = 1;
            int i = matcher.end();
            while (i < stripped.length() && depth > 0) {
                char c = stripped.charAt(i);
                if (c == '<') {
                    depth++;
                } else if (c == '>') {
                    depth--;
                }
                i++;
            }
            if (depth != 0) {
                continue;
            }
            String rawType = stripped.substring(matcher.end(), i - 1).replaceAll("\\s+", "");
            int pos = i;
            while (pos < stripped.length() && Character.isWhitespace(stripped.charAt(pos))) {
                pos++;
            }
            int nameStart = pos;
            while (pos < stripped.length() && isJavaIdentifierPart(stripped.charAt(pos))) {
                pos++;
            }
            if (pos > nameStart) {
                String varName = stripped.substring(nameStart, pos);
                declarations.add(new ProviderDecl(matcher.start(), rawType, varName));
            }
        }
        return declarations;
    }

    private static String resolveProviderType(List<ProviderDecl> declarations, String receiver, int callOffset) {
        ProviderDecl nearestPreceding = null;
        Set<String> distinctTypesForReceiver = new LinkedHashSet<>();
        for (ProviderDecl decl : declarations) {
            if (!decl.varName().equals(receiver)) {
                continue;
            }
            distinctTypesForReceiver.add(decl.targetType());
            if (decl.offset() < callOffset) {
                nearestPreceding = decl;
            }
        }
        if (nearestPreceding != null) {
            return nearestPreceding.targetType();
        }
        if (distinctTypesForReceiver.size() == 1) {
            return distinctTypesForReceiver.iterator().next();
        }
        return null;
    }

    private static char prevNonWhitespaceChar(String text, int index) {
        for (int i = index - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c)) {
                return c;
            }
        }
        return '\0';
    }

    private static boolean isJavaIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /**
     * Replaces Java comments and string/text-block/char literal contents with whitespace so
     * source scans do not trigger on documentation or log literals while preserving token offsets.
     */
    private static String stripCommentsAndLiterals(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int len = source.length();
        int i = 0;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < len) {
                char next = source.charAt(i + 1);
                if (next == '/') {
                    out.append("  ");
                    i += 2;
                    while (i < len && source.charAt(i) != '\n') {
                        out.append(' ');
                        i++;
                    }
                    continue;
                }
                if (next == '*') {
                    out.append("  ");
                    i += 2;
                    while (i < len) {
                        char cur = source.charAt(i);
                        if (cur == '*' && i + 1 < len && source.charAt(i + 1) == '/') {
                            out.append("  ");
                            i += 2;
                            break;
                        }
                        out.append(cur == '\n' ? '\n' : ' ');
                        i++;
                    }
                    continue;
                }
            }
            if (c == '"' && i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                out.append("\"\"\"");
                i += 3;
                while (i < len) {
                    char cur = source.charAt(i);
                    if (cur == '\\' && i + 1 < len) {
                        out.append("  ");
                        i += 2;
                        continue;
                    }
                    if (cur == '"' && i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                        out.append("\"\"\"");
                        i += 3;
                        break;
                    }
                    out.append(cur == '\n' ? '\n' : ' ');
                    i++;
                }
                continue;
            }
            if (c == '"') {
                out.append('"');
                i++;
                while (i < len) {
                    char cur = source.charAt(i);
                    if (cur == '\\' && i + 1 < len) {
                        out.append("  ");
                        i += 2;
                        continue;
                    }
                    if (cur == '"') {
                        out.append('"');
                        i++;
                        break;
                    }
                    out.append(' ');
                    i++;
                }
                continue;
            }
            if (c == '\'') {
                out.append('\'');
                i++;
                while (i < len) {
                    char cur = source.charAt(i);
                    if (cur == '\\' && i + 1 < len) {
                        out.append("  ");
                        i += 2;
                        continue;
                    }
                    if (cur == '\'') {
                        out.append('\'');
                        i++;
                        break;
                    }
                    out.append(' ');
                    i++;
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static Set<Class<?>> discoverSpringManagedClasses(Set<Class<?>> allMainClasses) {
        Set<Class<?>> managed = new LinkedHashSet<>();
        Set<Class<?>> beanReturnedInterfaces = new LinkedHashSet<>();

        for (Class<?> clazz : allMainClasses) {
            if (isConcreteManagedCandidate(clazz)) {
                MergedAnnotations annotations = MergedAnnotations.from(clazz);
                if (annotations.isPresent(Component.class)
                        || annotations.isPresent(ConfigurationProperties.class)) {
                    managed.add(clazz);
                }
            }
            if (MergedAnnotations.from(clazz).isPresent(Configuration.class)) {
                for (Method method : clazz.getDeclaredMethods()) {
                    if (!MergedAnnotations.from(method).isPresent(Bean.class)) {
                        continue;
                    }
                    Class<?> returnType = method.getReturnType();
                    if (FilterRegistrationBean.class.isAssignableFrom(returnType)) {
                        Class<?> filterClass = extractFirstTypeArg(method.getGenericReturnType());
                        if (filterClass != null && isConcreteManagedCandidate(filterClass)) {
                            managed.add(filterClass);
                        }
                        continue;
                    }
                    if (!returnType.getName().startsWith(BASE_PACKAGE + ".")) {
                        continue;
                    }
                    if (returnType.isInterface()) {
                        beanReturnedInterfaces.add(returnType);
                    } else if (isConcreteManagedCandidate(returnType)) {
                        managed.add(returnType);
                    }
                }
            }
        }

        if (!beanReturnedInterfaces.isEmpty()) {
            for (Class<?> clazz : allMainClasses) {
                if (!isConcreteManagedCandidate(clazz)) {
                    continue;
                }
                for (Class<?> iface : beanReturnedInterfaces) {
                    if (iface.isAssignableFrom(clazz)) {
                        managed.add(clazz);
                        break;
                    }
                }
            }
        }

        return managed;
    }

    private static Class<?> extractFirstTypeArg(Type genericReturnType) {
        if (genericReturnType instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            if (args.length > 0 && args[0] instanceof Class<?> argClass) {
                return argClass;
            }
        }
        return null;
    }

    private static boolean isConcreteManagedCandidate(Class<?> clazz) {
        if (clazz.isInterface()
                || clazz.isRecord()
                || clazz.isEnum()
                || clazz.isAnnotation()
                || clazz.isAnonymousClass()
                || clazz.isLocalClass()
                || clazz.isSynthetic()
                || Modifier.isAbstract(clazz.getModifiers())) {
            return false;
        }
        return clazz.getName().startsWith(BASE_PACKAGE + ".");
    }

    private static Set<Class<?>> loadMainClasses() throws IOException, URISyntaxException, ClassNotFoundException {
        Path classesRoot = Path.of(EnvoyApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path baseDir = classesRoot.resolve(BASE_PACKAGE.replace('.', '/'));
        assertThat(baseDir).as("Compiled main classes directory").isDirectory();

        ClassLoader cl = EnvoyApplication.class.getClassLoader();
        Set<Class<?>> result = new LinkedHashSet<>();
        try (Stream<Path> walk = Files.walk(baseDir)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
                String rel = classesRoot.relativize(file).toString();
                String className = rel.substring(0, rel.length() - ".class".length())
                        .replace('/', '.')
                        .replace('\\', '.');
                if (className.endsWith(".package-info") || className.endsWith(".module-info")) {
                    continue;
                }
                result.add(Class.forName(className, false, cl));
            }
        }
        return result;
    }
}
