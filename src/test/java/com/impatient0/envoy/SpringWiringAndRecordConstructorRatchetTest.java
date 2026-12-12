package com.impatient0.envoy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
