/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE and NOTICE files at the root of the source
 * tree and available online at
 *
 * http://www.dspace.org/license/
 */
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.ICoverageVisitor;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.IMethodCoverage;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.analysis.ILine;
import org.jacoco.core.tools.ExecFileLoader;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataStore;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.Handle;
import org.objectweb.asm.ConstantDynamic;

/**
 * Single-file tool that builds and queries a test/class dependency graph for
 * change-impact analysis. Run with {@code java TestGraph.java <cmd> [options]}.
 *
 * <p>Commands:
 * <ul>
 *   <li>{@code static}   - extract DSpace-only static reference edges via ASM</li>
 *   <li>{@code config}   - extract property/bean references + config/bean declarations</li>
 *   <li>{@code build}    - combine per-test .exec coverage + static edges + config into an impact index (SQLite)</li>
 *   <li>{@code impacted} - given a changed source file / property / config / bean, list the tests to re-run</li>
 *   <li>{@code validate} - sanity-check the generated graph</li>
 *   <li>{@code aggregate}- merge per-module indexes into a single repo-wide index</li>
 * </ul>
 */
public class TestGraph {

    /**
     * On-disk index format, stored as {@code meta.format_version} and mirrored in
     * {@code PRAGMA user_version}. Bump it whenever the logical schema or the
     * meaning of a table changes: readers reject anything else with exit code 3
     * so callers can force the full reactor instead of trusting a stale index.
     *
     * <p>Purely additive, optional tables do not bump it: {@code reflection_sites}
     * was added the same way, and {@code test_modules} (module identity of each
     * test class) follows that precedent. Old readers ignore a table they never
     * query, and new readers must tolerate its absence (an old index simply has
     * no module identity, see {@code impacted --with-module}).</p>
     */
    private static final int FORMAT_VERSION = 1;

    /** Provenance values written to {@code meta.source_commit}. */
    private static final String SOURCE_UNKNOWN = "unknown";
    private static final String SOURCE_MIXED = "mixed";

    /**
     * Fallback namespace of this project's classes when no source tree is
     * visible. Cross-module references are kept for every discovered project
     * package (see {@link #projectPackages(Path)}), so impact is not truncated
     * to the module being indexed (SPEC 2 objective 2).
     */
    private static final String PROJECT_PACKAGE = "org.dspace.";

    /**
     * Tables that make up the logical content hashed into {@code meta.content_hash}.
     * An optional table contributes its "absent" marker when an index predates it,
     * so old and new indexes never collide by accident.
     */
    private static final String[] HASHED_TABLES = {
        "class_refs", "cov_test", "cov_class", "cov_data", "property_refs", "bean_refs",
        "config_keys", "bean_decls", "property_impact", "config_consumers", "reflection_sites",
        "test_modules"
    };

    // ---------------------------------------------------------------- static

    private static void staticCmd(Map<String, String> opts) throws IOException {
        Path module = Paths.get(require(opts, "module"));
        Path classes = module.resolve("target/classes");
        Path testClasses = module.resolve("target/test-classes");
        Path out = Paths.get(opts.getOrDefault("out",
                module.resolve("target/test-graph/edges.tsv").toString()));
        Files.createDirectories(out.getParent());

        Set<String> allClasses = new HashSet<>();
        collectClasses(classes, allClasses);
        collectClasses(testClasses, allClasses);

        Set<String> projectPrefixes = projectPackages(module);
        Set<String> edges = new HashSet<>();
        extractRefs(classes, allClasses, edges, projectPrefixes);
        extractRefs(testClasses, allClasses, edges, projectPrefixes);

        StringBuilder sb = new StringBuilder();
        for (String e : new TreeSet<>(edges)) {
            sb.append(e).append('\n');
        }
        Files.writeString(out, sb.toString());
        System.out.println("static: " + allClasses.size() + " classes, "
                + edges.size() + " edges -> " + out);
    }

    /**
     * Package prefixes of this repository's own sources. A module is indexed
     * with only its own compiled classes, so a cross-module target can be told
     * apart from a third-party one only by looking at the reactor: every
     * sibling directory with a {@code pom.xml} contributes the packages of its
     * Java sources (dspace-sword, for instance, owns {@code org.purl.sword}).
     * Falls back to {@link #PROJECT_PACKAGE} when no source tree is visible, so
     * the filter never becomes narrower than before.
     */
    private static Set<String> projectPackages(Path module) {
        Set<String> prefixes = new TreeSet<>();
        prefixes.add(PROJECT_PACKAGE);
        Path root = module.toAbsolutePath().normalize().getParent();
        if (root == null) return prefixes;
        try (var modules = Files.list(root)) {
            for (Path m : modules.toList()) {
                if (!Files.isRegularFile(m.resolve("pom.xml"))) continue;
                for (String rel : new String[]{"src/main/java", "src/test/java"}) {
                    Path src = m.resolve(rel);
                    if (!Files.isDirectory(src)) continue;
                    try (var files = Files.walk(src)) {
                        files.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                            String pkg = src.relativize(p.getParent()).toString()
                                    .replace(File.separatorChar, '.');
                            if (!pkg.isEmpty()) prefixes.add(pkg + ".");
                        });
                    }
                }
            }
        } catch (IOException ignored) {
            // unreadable reactor: the org.dspace. fallback still applies
        }
        return prefixes;
    }

    private static void collectClasses(Path root, Set<String> out) throws IOException {
        if (!Files.exists(root)) return;
        try (var stream = Files.walk(root)) {
            stream.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                String fqcn = classFileToFqcn(p, root);
                int dollar = fqcn.indexOf('$');
                out.add(dollar >= 0 ? fqcn.substring(0, dollar) : fqcn);
            });
        }
    }

    private static void extractRefs(Path root, Set<String> allClasses, Set<String> edges,
                                    Set<String> projectPrefixes) throws IOException {
        if (!Files.exists(root)) return;
        try (var stream = Files.walk(root)) {
            for (Path p : stream.filter(f -> f.toString().endsWith(".class")).toList()) {
                String from = classFileToFqcn(p, root);
                int dollar = from.indexOf('$');
                from = dollar >= 0 ? from.substring(0, dollar) : from;
                byte[] bytes = Files.readAllBytes(p);
                for (Ref r : referencesOf(bytes)) {
                    String to = r.to;
                    int d = to.indexOf('$');
                    to = d >= 0 ? to.substring(0, d) : to;
                    // Keep project targets even when they are compiled in
                    // another module: `aggregate` unions class_refs, so the
                    // reverse closure can cross module boundaries. Third-party
                    // and JDK types stay out of the graph.
                    if (!to.equals(from)
                            && (allClasses.contains(to) || isProjectClass(to, projectPrefixes))) {
                        edges.add(from + "\t" + to + "\t" + r.kind);
                    }
                }
            }
        }
    }

    private static List<Ref> referencesOf(byte[] bytes) {
        List<Ref> refs = new ArrayList<>();
        try {
            ClassReader cr = new ClassReader(bytes);
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature,
                                  String superName, String[] interfaces) {
                    if (superName != null) refs.add(new Ref(internalToFqcn(superName), "extends"));
                    if (interfaces != null) {
                        for (String itf : interfaces) {
                            refs.add(new Ref(internalToFqcn(itf), "implements"));
                        }
                    }
                }

                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    // Class-level annotations: the type itself is a reference and
                    // its attributes can name classes (@Import(Foo.class)).
                    addDescTypes(descriptor, refs);
                    return new AnnotationCollector(null, descriptor, refs, null);
                }

                @Override
                public FieldVisitor visitField(int access, String name, String descriptor,
                                              String signature, Object value) {
                    addDescTypes(descriptor, refs);
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    addMethodDescTypes(descriptor, refs);
                    if (exceptions != null) {
                        for (String ex : exceptions) refs.add(new Ref(internalToFqcn(ex), "throws"));
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String name,
                                                    String descriptor, boolean isInterface) {
                            refs.add(new Ref(internalToFqcn(owner), "uses"));
                            addMethodDescTypes(descriptor, refs);
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                            refs.add(new Ref(internalToFqcn(owner), "uses"));
                            addDescTypes(descriptor, refs);
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            refs.add(new Ref(internalToFqcn(type), "uses"));
                        }

                        @Override
                        public void visitLocalVariable(String name, String descriptor, String signature,
                                                      org.objectweb.asm.Label start,
                                                      org.objectweb.asm.Label end, int index) {
                            addDescTypes(descriptor, refs);
                        }

                        @Override
                        public void visitTryCatchBlock(org.objectweb.asm.Label start,
                                                      org.objectweb.asm.Label end,
                                                      org.objectweb.asm.Label handler, String type) {
                            if (type != null) refs.add(new Ref(internalToFqcn(type), "uses"));
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String name, String descriptor,
                                                           Handle bsm, Object... bsmArgs) {
                            // Dynamic-dispatch edge (Phase 4): lambdas, method references and
                            // other invokedynamic sites reference classes only at runtime; the
                            // bootstrap method and its handle/type arguments name the real targets.
                            addMethodDescTypes(descriptor, refs);
                            if (bsm != null) {
                                refs.add(new Ref(internalToFqcn(bsm.getOwner()), "indy"));
                            }
                            if (bsmArgs != null) {
                                for (Object a : bsmArgs) addValue(a, refs);
                            }
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            // Class literals, method handles and condy carry class references
                            // that are invisible to descriptor scanning.
                            addValue(value, refs);
                        }

                        @Override
                        public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                            addDescTypes(descriptor, refs);
                            // Attributes are visited for every method-level
                            // annotation, not only @DynamicPropertySource: a
                            // class literal there is a real compile-time
                            // dependency, and over-selection is safe. The
                            // @DynamicPropertySource wildcard property row is
                            // emitted by `config`, where property semantics live.
                            return new AnnotationCollector(null, descriptor, refs, null);
                        }
                    };
                }
            }, 0);
        } catch (Exception ignored) {
            // skip unreadable class files
        }
        return refs;
    }

    private static void addDescTypes(String desc, List<Ref> refs) {
        if (desc == null) return;
        try {
            Type t = Type.getType(desc);
            if (t.getSort() == Type.ARRAY) t = t.getElementType();
            // getClassName() is the dotted FQCN: internal names (a/b/C) never
            // matched a class in the graph, so descriptor-only references
            // (field types, parameters, return types) were silently lost.
            if (t.getSort() == Type.OBJECT) refs.add(new Ref(t.getClassName(), "uses"));
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static void addMethodDescTypes(String desc, List<Ref> refs) {
        if (desc == null) return;
        try {
            for (Type a : Type.getArgumentTypes(desc)) addType(a, refs);
            addType(Type.getReturnType(desc), refs);
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static void addType(Type t, List<Ref> refs) {
        if (t == null) return;
        if (t.getSort() == Type.ARRAY) t = t.getElementType();
        if (t.getSort() == Type.OBJECT) refs.add(new Ref(t.getClassName(), "uses"));
    }

    /**
     * Extract class references from an ldc/invokedynamic constant: class literals
     * ({@link Type}), method handles ({@link Handle}) and their constant-dynamic
     * ({@link ConstantDynamic}) variants. Method types are expanded so captured
     * functional-interface signatures still yield edges. Errors are ignored so a
     * malformed constant can never abort extraction.
     */
    private static void addValue(Object value, List<Ref> refs) {
        try {
            if (value instanceof Type t) {
                if (t.getSort() == Type.METHOD) {
                    addMethodDescTypes(t.getDescriptor(), refs);
                } else {
                    addType(t, refs);
                }
            } else if (value instanceof Handle h) {
                refs.add(new Ref(internalToFqcn(h.getOwner()), "indy"));
            } else if (value instanceof ConstantDynamic cd) {
                addDescTypes(cd.getDescriptor(), refs);
                Handle bsm = cd.getBootstrapMethod();
                if (bsm != null) refs.add(new Ref(internalToFqcn(bsm.getOwner()), "indy"));
                for (int i = 0; i < cd.getBootstrapMethodArgumentCount(); i++) {
                    addValue(cd.getBootstrapMethodArgument(i), refs);
                }
            }
        } catch (Exception ignored) {
            // ignore malformed constants
        }
    }

    // ------------------------------------------------- spring annotations

    /** Annotation descriptors whose attributes carry Spring test semantics. */
    private static final String A_CONTEXT_CONFIG =
            "Lorg/springframework/test/context/ContextConfiguration;";
    private static final String A_ACTIVE_PROFILES =
            "Lorg/springframework/test/context/ActiveProfiles;";
    private static final String A_TEST_PROPERTY_SOURCE =
            "Lorg/springframework/test/context/TestPropertySource;";
    private static final String A_DYNAMIC_PROPERTY_SOURCE =
            "Lorg/springframework/test/context/DynamicPropertySource;";

    /**
     * Annotation-derived facts for one class: rows for {@code property_refs}
     * ("from\tkey\tkind") and {@code config_consumers} ("file\tclass").
     * Tab-joined strings keep repeated array elements (two profiles, two
     * locations) collapsed before they reach the index.
     */
    private static final class AnnotationFacts {
        final Set<String> propertyRows = new TreeSet<>();
        final Set<String> configRows = new TreeSet<>();
    }

    /**
     * Visits an annotation and every nested value. Class literals become
     * "annotation" class references; the Spring test annotations contribute
     * the property keys and config files the annotated class consumes. Arrays,
     * nested annotations and enum values are visited without being interpreted
     * unless they are known, so an unknown annotation can never abort
     * extraction.
     */
    private static final class AnnotationCollector extends AnnotationVisitor {
        private final String owner;
        private final String annotation;
        private final List<Ref> refs;
        private final AnnotationFacts facts;
        private final String arrayName;

        AnnotationCollector(String owner, String annotation, List<Ref> refs, AnnotationFacts facts) {
            this(owner, annotation, refs, facts, null);
        }

        private AnnotationCollector(String owner, String annotation, List<Ref> refs,
                                    AnnotationFacts facts, String arrayName) {
            super(Opcodes.ASM9);
            this.owner = owner;
            this.annotation = annotation;
            this.refs = refs;
            this.facts = facts;
            this.arrayName = arrayName;
        }

        @Override
        public void visit(String name, Object value) {
            // Array elements arrive with a null name: the array visitor knows
            // which attribute they belong to.
            if (name == null) name = arrayName;
            if (value != null && value.getClass().isArray()) {
                int n = java.lang.reflect.Array.getLength(value);
                for (int i = 0; i < n; i++) {
                    visit(name, java.lang.reflect.Array.get(value, i));
                }
                return;
            }
            if (value instanceof Type t) {
                addClass(t);
            } else if (value instanceof String s) {
                visitString(name, s);
            }
        }

        @Override
        public void visitEnum(String name, String descriptor, String value) {
            addClassDescriptor(descriptor);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String descriptor) {
            addClassDescriptor(descriptor);
            return new AnnotationCollector(owner, descriptor, refs, facts);
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            return new AnnotationCollector(owner, annotation, refs, facts, name);
        }

        private void addClassDescriptor(String descriptor) {
            // ASM can hand a visitor a null descriptor for a malformed
            // attribute; Type.getType(null) throws instead of returning null.
            if (descriptor != null) addClass(Type.getType(descriptor));
        }

        private void addClass(Type t) {
            if (refs == null || t == null) return;
            if (t.getSort() == Type.ARRAY) t = t.getElementType();
            if (t.getSort() == Type.OBJECT) refs.add(new Ref(t.getClassName(), "annotation"));
        }

        private void visitString(String name, String value) {
            if (facts == null || name == null) return;
            if (A_ACTIVE_PROFILES.equals(annotation)) {
                if ("value".equals(name) || "profiles".equals(name)) {
                    facts.propertyRows.add(owner + "\tspring.profiles.active\tannotation");
                }
            } else if (A_TEST_PROPERTY_SOURCE.equals(annotation)) {
                if ("properties".equals(name)) {
                    // Spring splits at the first '=' and treats a bare token as
                    // a key with an empty value: "flag" still registers `flag`.
                    int eq = value.indexOf('=');
                    String key = (eq >= 0 ? value.substring(0, eq) : value).trim();
                    if (!key.isEmpty()) facts.propertyRows.add(owner + "\t" + key + "\tannotation");
                } else if ("locations".equals(name) || "value".equals(name)) {
                    addConfigLocation(value);
                }
            } else if (A_CONTEXT_CONFIG.equals(annotation)) {
                if ("locations".equals(name) || "value".equals(name)) addConfigLocation(value);
            }
        }

        private void addConfigLocation(String raw) {
            String path = normalizeConfigLocation(raw);
            if (!path.isEmpty()) facts.configRows.add(path + "\t" + owner);
        }
    }

    /**
     * Normalizes a Spring resource location to the form compared by
     * {@code impacted --configfile}: schemes are stripped and a top-level
     * classpath resource keeps a leading separator, so the basename match
     * ({@code %/<basename>}) hits even for {@code classpath:test.properties}.
     */
    private static String normalizeConfigLocation(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        for (String scheme : new String[]{"classpath*:", "classpath:", "file:"}) {
            if (s.startsWith(scheme)) {
                s = s.substring(scheme.length());
                break;
            }
        }
        s = s.replace('\\', '/');
        try {
            s = Paths.get(s).normalize().toString().replace('\\', '/');
        } catch (Exception ignored) {
            // keep the raw string: an unparsable location is still a hint
        }
        if (s.isEmpty()) return "";
        if (!s.startsWith("/") && s.indexOf('/') < 0) s = "/" + s;
        return s;
    }

    /**
     * Collects annotation-derived property/config rows from one compiled
     * class. {@code owner} is the top-level FQCN: the graph has no nested-class
     * nodes, so an annotation on an inner class is attributed to its outer
     * class, exactly like its coverage.
     */
    private static AnnotationFacts annotationFactsOf(byte[] bytes, String owner) {
        AnnotationFacts facts = new AnnotationFacts();
        try {
            ClassReader cr = new ClassReader(bytes);
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    return new AnnotationCollector(owner, descriptor, null, facts);
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                            if (A_DYNAMIC_PROPERTY_SOURCE.equals(descriptor)) {
                                // Any property can be registered at runtime: the
                                // documented conservative fallback.
                                facts.propertyRows.add(owner + "\t*\tdynamic");
                            }
                            return new AnnotationCollector(owner, descriptor, null, facts);
                        }
                    };
                }
            }, 0);
        } catch (Exception ignored) {
            // skip unreadable class files, like the static extractor
        }
        return facts;
    }

    // ------------------------------------------------------------- reflection

    /**
     * Reflection sites are the static graph's structural blind spot: a class loaded
     * via {@code Class.forName}/{@code ServiceLoader}/{@code ClassLoader.loadClass}
     * or instantiated through {@code java.lang.reflect} has no compile-time edge, so
     * a change to it would otherwise be invisible to the index. Phase 0 does not try
     * to resolve dynamic targets; it records the call site so {@code affected.sh} can
     * fail closed (run the full reactor) whenever a changed class is a reflection hub
     * or a named reflection target. Over-approximation only ever runs more tests.
     */
    private static void reflectionCmd(Map<String, String> opts) throws IOException {
        Path module = Paths.get(require(opts, "module"));
        Path classes = module.resolve("target/classes");
        Path testClasses = module.resolve("target/test-classes");
        Path out = Paths.get(opts.getOrDefault("out",
                module.resolve("target/test-graph/reflection_sites.tsv").toString()));
        Files.createDirectories(out.getParent());

        Set<String> rows = new TreeSet<>();
        collectReflection(classes, rows);
        collectReflection(testClasses, rows);

        StringBuilder sb = new StringBuilder();
        for (String r : rows) sb.append(r).append('\n');
        Files.writeString(out, sb.toString());
        System.out.println("reflection: " + rows.size() + " sites -> " + out);
    }

    private static void collectReflection(Path root, Set<String> rows) throws IOException {
        if (!Files.exists(root)) return;
        try (var stream = Files.walk(root)) {
            for (Path p : stream.filter(f -> f.toString().endsWith(".class")).toList()) {
                String rel = root.relativize(p).toString()
                        .replace(".class", "").replace('/', '.');
                for (String[] r : reflectionSitesOf(Files.readAllBytes(p), rel)) {
                    rows.add(r[0] + "\t" + r[1] + "\t" + r[2]);
                }
            }
        }
    }

    private static List<String[]> reflectionSitesOf(byte[] bytes, String fallbackOwner) {
        List<String[]> sites = new ArrayList<>();
        try {
            ClassReader cr = new ClassReader(bytes);
            final String owner = topLevel(cr.getClassName().replace('/', '.'));
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        private final java.util.Map<Integer, String> locals = new java.util.HashMap<>();
                        private String lastString;
                        private String lastType;
                        private String concatPrefix = "";
                        private boolean sbOpen = false;
                        private String sbPrefix = "";

                        private void clearFlow() {
                            locals.clear();
                            sbOpen = false;
                            sbPrefix = "";
                            concatPrefix = "";
                        }

                        @Override
                        public void visitLdcInsn(Object cst) {
                            if (cst instanceof String) {
                                lastString = (String) cst;
                                if (sbOpen) sbPrefix += lastString;
                            } else if (cst instanceof Type) {
                                Type t = (Type) cst;
                                if (t.getSort() == Type.ARRAY) t = t.getElementType();
                                if (t.getSort() == Type.OBJECT) lastType = t.getClassName();
                            }
                        }

                        @Override
                        public void visitVarInsn(int opcode, int var) {
                            if (opcode == Opcodes.ALOAD && locals.containsKey(var)) {
                                lastString = locals.get(var);
                                if (sbOpen) sbPrefix += lastString;
                            } else if (opcode == Opcodes.ASTORE) {
                                if (lastString != null) locals.put(var, lastString);
                                else locals.remove(var);
                            }
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            if (opcode == Opcodes.NEW && "java/lang/StringBuilder".equals(type)) {
                                sbOpen = true;
                                sbPrefix = "";
                            }
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String name, String descriptor,
                                                           org.objectweb.asm.Handle bsm, Object... bsmArgs) {
                            lastString = null;
                            if (bsm != null
                                    && "java/lang/invoke/StringConcatFactory".equals(bsm.getOwner())
                                    && bsmArgs.length > 0 && bsmArgs[0] instanceof String) {
                                String recipe = (String) bsmArgs[0];
                                int cut = recipe.indexOf('\u0001');
                                String head = cut < 0 ? recipe : recipe.substring(0, cut);
                                if (!head.isEmpty()) concatPrefix = head;
                            }
                        }

                        @Override
                        public void visitLabel(org.objectweb.asm.Label label) {
                            clearFlow();
                        }

                        @Override
                        public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
                            clearFlow();
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String callOwner, String callName,
                                                    String callDesc, boolean isInterface) {
                            if ("java/lang/StringBuilder".equals(callOwner) && "append".equals(callName)
                                    && lastString != null) {
                                sbPrefix += lastString;
                            } else if ("java/lang/StringBuilder".equals(callOwner)
                                    && "toString".equals(callName)) {
                                concatPrefix = sbPrefix;
                                sbOpen = false;
                                sbPrefix = "";
                            } else if ("java/lang/String".equals(callOwner)
                                    && "concat".equals(callName) && lastString != null) {
                                concatPrefix = lastString;
                            } else if ("java/lang/String".equals(callOwner)
                                    && "format".equals(callName) && lastString != null
                                    && lastString.indexOf('%') >= 0) {
                                // G3: String.format("org.dspace.core.%s", n) builds a dynamic
                                // target; the text before the first '%' is a namespace border.
                                String head = lastString.substring(0, lastString.indexOf('%'));
                                if (head.endsWith(".")) concatPrefix = head;
                            }

                            String kind = null;
                            String target = "";
                            if (callOwner.equals("java/lang/Class") && callName.equals("forName")) {
                                kind = "forName";
                            } else if (callOwner.startsWith("java/lang/ClassLoader")
                                    && callName.equals("loadClass")) {
                                kind = "loadClass";
                            } else if (callOwner.equals("java/util/ServiceLoader")
                                    && (callName.equals("load") || callName.equals("loadInstalled"))) {
                                kind = "serviceLoader";
                                target = normTarget(lastType);
                            } else if (callOwner.equals("java/lang/Class")
                                    && callName.equals("newInstance")) {
                                kind = "newInstance";
                            } else if (callOwner.startsWith("java/lang/reflect/")
                                    || callOwner.startsWith("java/lang/invoke/")) {
                                kind = "reflect";
                            }
                            if (kind != null) {
                                if (target.isEmpty()
                                        && (kind.equals("forName") || kind.equals("loadClass"))) {
                                    target = normTarget(lastString);
                                    if (target.isEmpty()) {
                                        String border = borderPrefix(lastString, concatPrefix);
                                        if (!border.isEmpty()) {
                                            kind = kind + "Prefix";
                                            target = border;
                                        }
                                    }
                                }
                                sites.add(new String[]{owner, kind, target});
                                concatPrefix = "";
                            }
                            lastString = null;
                        }
                    };
                }
            }, 0);
        } catch (Exception ignored) {
            // G10: an unparseable class must fail closed. Emit a dynamic site for the
            // class itself so a change to it forces the full reactor, instead of
            // silently contributing zero reflection sites.
            sites.add(new String[]{topLevel(fallbackOwner), "reflect", ""});
        }
        return sites;
    }

    /** Only a literal that already looks like a fully-qualified class name is usable. */
    private static final Pattern RE_FQCN =
            Pattern.compile("^[A-Za-z_$][\\w$]*(\\.[\\w$]+)+$");

    private static String normTarget(String s) {
        if (s == null) return "";
        return RE_FQCN.matcher(s).matches() ? topLevel(s) : "";
    }

    /**
     * Phase 2 (string/border analysis): a class name built as
     * "literal-prefix" + dynamic-part yields a namespace border. Any changed class
     * under that border could be the reflected target, so it must fail closed.
     */
    private static final Pattern RE_BORDER =
            Pattern.compile("^[A-Za-z_$][\\w$]*(\\.[\\w$]+)+\\.$");

    private static String borderPrefix(String literal, String concat) {
        String[] candidates = {concat, literal};
        for (String s : candidates) {
            if (s != null && RE_BORDER.matcher(s).matches()) return s;
        }
        return "";
    }

    /**
     * Reflection resolution used by affected.sh. Phase 0 failed closed for ANY
     * changed reflection hub or target; Phase 1 resolves the statically-known
     * edges instead and only fails closed when the target cannot be known.
     *
     * Reads changed FQCNs (one per line) on stdin and prints a plan:
     *   resolve &lt;FQCN&gt;  run this class's tests: it is a caller that names a
     *                    changed constant Class.forName/loadClass target (reverse
     *                    edge), so its tests exercise the dynamically-loaded class.
     *   dynamic &lt;FQCN&gt;  a changed class owns a non-constant / reflective /
     *                    ServiceLoader call site whose target cannot be resolved, or
     *                    falls under a Phase-2 border (a package prefix of a
     *                    dynamically-built class name), so the caller must force the
     *                    full reactor.
     * Exit 3 = the index cannot be trusted: unsupported format, or it predates
     * the reflection model (stale): force everything.
     */
    private static void reflectionResolveCmd(Map<String, String> opts) throws Exception {
        Path db = Paths.get(require(opts, "db"));
        requireExistingIndex(db);
        Class.forName("org.sqlite.JDBC");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            // Format first: an index without meta is unusable for every reason,
            // and this diagnostic names the actual cause instead of blaming the
            // reflection model (which a legacy index also predates).
            requireCurrentFormat(c, db);
            if (!hasTable(c, "reflection_sites")) {
                System.err.println("reflection-resolve: index has no reflection_sites table "
                        + "(predates the reflection model) -> forcing full reactor");
                System.exit(3);
            }
            // Constant, resolvable reverse edges: target -> call-site owners that name
            // it with a literal Class.forName / ClassLoader.loadClass target.
            Map<String, Set<String>> targetOwners = new HashMap<>();
            // Owners with at least one site whose target cannot be known statically
            // (non-constant target, ServiceLoader providers, Class.newInstance, reflect).
            Set<String> dynamicOwners = new HashSet<>();
            // Phase 2 borders: package prefixes of dynamically-built class names.
            Set<String> borders = new TreeSet<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT owner, kind, target FROM reflection_sites");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String owner = topLevel(rs.getString(1));
                    String kind = rs.getString(2);
                    String raw = rs.getString(3);
                    String target = raw == null ? "" : topLevel(raw);
                    boolean constant = ("forName".equals(kind) || "loadClass".equals(kind))
                            && !target.isEmpty();
                    if (constant) {
                        targetOwners.computeIfAbsent(target, k -> new TreeSet<>()).add(owner);
                    } else {
                        dynamicOwners.add(owner);
                        if (kind.endsWith("Prefix") && !target.isEmpty()) {
                            borders.add(target);
                        }
                    }
                }
            }
            Set<String> resolve = new TreeSet<>();
            Set<String> dynamic = new TreeSet<>();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    String cls = topLevel(line);
                    if (dynamicOwners.contains(cls)) {
                        dynamic.add(cls);
                        continue;
                    }
                    boolean inBorder = false;
                    for (String p : borders) {
                        if (cls.startsWith(p)) { inBorder = true; break; }
                    }
                    if (inBorder) {
                        dynamic.add(cls);
                        continue;
                    }
                    Set<String> owners = targetOwners.get(cls);
                    if (owners != null) resolve.addAll(owners);
                }
            }
            for (String d : dynamic) System.out.println("dynamic\t" + d);
            for (String r : resolve) System.out.println("resolve\t" + r);
            // No output = fully resolved or no reflection involvement; exit 0.
        }
    }

    // ----------------------------------------------------------------- config

    private static final Pattern RE_GETPROP =
            Pattern.compile("getProperty[A-Za-z]*\\(\\s*\"([^\"]+)\"");
    private static final Pattern RE_VALUE =
            Pattern.compile("@Value\\(\\s*\"\\$\\{([^}:]+)(?::[^}]*)?\\}\"");
    private static final Pattern RE_CFGPROPS =
            Pattern.compile("@ConfigurationProperties\\(\\s*(?:prefix\\s*=\\s*)?\"([^\"]+)\"");
    private static final Pattern RE_GETBEAN_CLASS =
            Pattern.compile("getBean\\(\\s*([\\w.$]+)\\.class\\s*\\)");
    private static final Pattern RE_GETBEAN_NAME =
            Pattern.compile("getBean\\(\\s*\"([^\"]+)\"");
    private static final Pattern RE_RESNAME =
            Pattern.compile("@Resource\\(\\s*name\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern RE_INJ =
            Pattern.compile("@(Autowired|Resource|Inject)\\b");
    private static final Pattern RE_BEAN =
            Pattern.compile("@Bean\\b");
    private static final Pattern RE_TYPE_TOKEN =
            Pattern.compile("([A-Z][\\w]*(?:\\.[A-Z][\\w]*)*(?:<[^>]*>)?)");
    private static final Pattern RE_METHOD_RET =
            Pattern.compile("(\\b[A-Z][\\w.<>\\[\\],\\s]*?)\\s+\\w+\\s*\\(");

    // Curated mapping: DSpace XML metadata/form config files -> consumer classes.
    // These files contain no <bean>/id attributes, so the generic extractor would
    // ignore them. A change to such a file is mapped to the tests impacted by its
    // consumer(s) via the existing class impact. Narrow per the registry-breadth choice.
    private static final Map<String, String[]> CONFIG_CONSUMERS_BY_BASENAME = Map.of(
            "submission-forms.xml", new String[]{
                    "org.dspace.app.util.DCInputsReader",
                    "org.dspace.app.util.DCInput",
                    "org.dspace.app.util.Util",
                    "org.dspace.content.authority.DCInputAuthority"},
            "item-submission.xml", new String[]{
                    "org.dspace.app.util.SubmissionConfigReader",
                    "org.dspace.submit.service.SubmissionConfigServiceImpl",
                    "org.dspace.content.authority.MetadataAuthorityServiceImpl",
                    "org.dspace.content.edit.service.impl.EditItemModeServiceImpl",
                    "org.dspace.validation.service.impl.ValidationServiceImpl"});
    private static final String[] REGISTRY_CONSUMERS = {
            "org.dspace.administer.MetadataImporter",
            "org.dspace.administer.RegistryLoader"};

    /**
     * Kind of config entity that changed, used to pick the precise consumer methods for
     * {@code refine --configfile} method-level narrowing. Keying by kind (not by config file)
     * means a change to ONE entity pulls only the consumer methods that read THAT entity, not
     * the whole config's method set.
     */
    private enum CfgKind { FORM, NAMEMAP, STEP, FIELD, METADATA, REGISTRY }

    /** A changed config entity: its kind plus the matched value (form/step/field/entity-type...). */
    private static final class ConfigEntity {
        final CfgKind kind;
        final String value;
        ConfigEntity(CfgKind kind, String value) { this.kind = kind; this.value = value; }
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ConfigEntity)) return false;
            ConfigEntity e = (ConfigEntity) o;
            return kind == e.kind && value.equals(e.value);
        }
        public int hashCode() { return 31 * kind.hashCode() + value.hashCode(); }
    }

    /**
     * Curated config-entity change -> consumer (class, method) map used by {@code refine --configfile}
     * for method-level narrowing. A {@code null} method means the whole class is the relevant code
     * portion (class-level). Keyed by the kind of config entity that changed. Extension point:
     * widen/narrow the method list per entity kind to trade precision against recall.
     */
    private static final Map<CfgKind, List<ClassMethod>> CONFIG_ENTITY_CONSUMERS = new EnumMap<>(CfgKind.class);
    static {
        CONFIG_ENTITY_CONSUMERS.put(CfgKind.FORM, List.of(
                new ClassMethod("org.dspace.app.util.DCInputsReader", "getInputsByFormName"),
                new ClassMethod("org.dspace.app.util.DCInputsReader", "getInputsBySubmissionName")));
        // entity-type -> submission-name binding lives in item-submission.xml <name-map> and applies
        // ONLY to workspace & workflow items (they carry a defined entity-type from their collection).
        // Consumers are the resolution path plus the workspace/workflow REST submission converters.
        CONFIG_ENTITY_CONSUMERS.put(CfgKind.NAMEMAP, List.of(
                new ClassMethod("org.dspace.app.util.SubmissionConfigReader", "getEntityTypeSubmission"),
                new ClassMethod("org.dspace.app.util.SubmissionConfigReader", "getSubmissionConfigByCollection"),
                new ClassMethod("org.dspace.app.util.SubmissionConfigReader", "processMap"),
                new ClassMethod("org.dspace.submit.service.SubmissionConfigServiceImpl", "getSubmissionConfigByCollection"),
                new ClassMethod("org.dspace.app.rest.converter.AInprogressItemConverter", "convert"),
                new ClassMethod("org.dspace.app.rest.repository.WorkspaceItemRestRepository", "convert"),
                new ClassMethod("org.dspace.app.rest.converter.WorkflowItemConverter", "convert"),
                new ClassMethod("org.dspace.app.rest.converter.ClaimedTaskConverter", "convert"),
                new ClassMethod("org.dspace.app.rest.converter.PoolTaskConverter", "convert")));
        CONFIG_ENTITY_CONSUMERS.put(CfgKind.STEP, List.of(
                new ClassMethod("org.dspace.app.util.SubmissionConfigReader", "getStepConfig"),
                new ClassMethod("org.dspace.app.util.SubmissionConfigReader", "getSubmissionConfigByInProgressSubmission")));
        // A metadata <field> (dot: dc.contributor.author) OR a comma-list of fields is consumed by the
        // metadata services: authority/choice read dot keys; security reads the comma-list
        // (metadata.publicField) with dot + .*/dc.* wildcards; validation + submission-field diff read
        // the form field. Both notations are therefore covered.
        CONFIG_ENTITY_CONSUMERS.put(CfgKind.FIELD, List.of(
                new ClassMethod("org.dspace.content.authority.MetadataAuthorityServiceImpl", "init"),
                new ClassMethod("org.dspace.content.authority.ChoiceAuthorityServiceImpl", "config2fkey"),
                new ClassMethod("org.dspace.content.authority.ChoiceAuthorityServiceImpl", "loadChoiceAuthorityConfigurations"),
                new ClassMethod("org.dspace.content.security.MetadataSecurityServiceImpl", "getPublicMetadataFromConfig"),
                new ClassMethod("org.dspace.content.security.MetadataSecurityServiceImpl", "metadataMatch"),
                new ClassMethod("org.dspace.validation.MetadataValidator", "validate"),
                new ClassMethod("org.dspace.app.util.Util", "differenceInSubmissionFields"),
                new ClassMethod("org.dspace.app.util.DCInput", "getSchema"),
                new ClassMethod("org.dspace.app.util.DCInput", "getElement"),
                new ClassMethod("org.dspace.app.util.DCInput", "getQualifier"),
                new ClassMethod("org.dspace.app.util.DCInput", "getLabel"),
                new ClassMethod("org.dspace.app.util.DCInput", "isRequired")));
        // A registry metadata-field (<dc-schema>/<dc-element>/<dc-qualifier>) change is consumed by the
        // registry importers and by the authority/choice services that read that field.
        CONFIG_ENTITY_CONSUMERS.put(CfgKind.METADATA, List.of(
                new ClassMethod("org.dspace.administer.MetadataImporter", "loadRegistry"),
                new ClassMethod("org.dspace.administer.RegistryLoader", "loadBitstreamFormats"),
                new ClassMethod("org.dspace.content.authority.MetadataAuthorityServiceImpl", "init"),
                new ClassMethod("org.dspace.content.authority.ChoiceAuthorityServiceImpl", "config2fkey")));
        CONFIG_ENTITY_CONSUMERS.put(CfgKind.REGISTRY, List.of(
                new ClassMethod("org.dspace.administer.MetadataImporter", "loadRegistry"),
                new ClassMethod("org.dspace.administer.RegistryLoader", "loadBitstreamFormats"),
                new ClassMethod("org.dspace.content.authority.MetadataAuthorityServiceImpl", "init")));
    }

    private static final class ClassMethod {
        final String cls;
        final String method; // null => whole class is relevant
        ClassMethod(String cls, String method) { this.cls = cls; this.method = method; }
    }

    private static void collectConfigConsumers(Path f, List<String[]> out) {
        String name = f.getFileName().toString();
        String[] classes = CONFIG_CONSUMERS_BY_BASENAME.get(name);
        if (classes != null) {
            for (String cls : classes) out.add(new String[]{f.toString(), cls});
        } else if (f.toString().contains("/config/registries/")
                || f.toString().contains("\\config\\registries\\")) {
            for (String cls : REGISTRY_CONSUMERS) out.add(new String[]{f.toString(), cls});
        }
    }

    private static void configCmd(Map<String, String> opts) throws IOException {
        Path module = Paths.get(require(opts, "module"));
        Path outDir = Paths.get(opts.getOrDefault("out",
                module.resolve("target/test-graph").toString()));
        Files.createDirectories(outDir);

        List<String[]> propRefs = new ArrayList<>();
        List<String[]> beanRefs = new ArrayList<>();
        List<String[]> configKeys = new ArrayList<>();
        List<String[]> beanDecls = new ArrayList<>();
        List<String[]> configConsumers = new ArrayList<>();

        // Java sources: property + bean references
        for (Path root : new Path[]{module.resolve("src/main/java"), module.resolve("src/test/java")}) {
            if (!Files.exists(root)) continue;
            try (var stream = Files.walk(root)) {
                for (Path f : stream.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String from = javaSourceToFqcn(f);
                    if (from == null) continue;
                    String src = Files.readString(f, StandardCharsets.UTF_8);
                    extractJavaConfigRefs(from, src, propRefs, beanRefs, beanDecls);
                }
            }
        }

        // Compiled classes: annotation attributes. ASM sees what source regexes
        // cannot: @ActiveProfiles, @TestPropertySource(properties/locations),
        // @ContextConfiguration(locations) and @DynamicPropertySource. Class
        // literals in annotations are emitted as static edges by `static`.
        Set<String> annPropRows = new TreeSet<>();
        Set<String> annCfgRows = new TreeSet<>();
        for (Path root : new Path[]{module.resolve("target/classes"),
                module.resolve("target/test-classes")}) {
            if (!Files.exists(root)) continue;
            try (var stream = Files.walk(root)) {
                for (Path f : stream.filter(p -> p.toString().endsWith(".class")).toList()) {
                    String from = topLevel(classFileToFqcn(f, root));
                    AnnotationFacts facts = annotationFactsOf(Files.readAllBytes(f), from);
                    annPropRows.addAll(facts.propertyRows);
                    annCfgRows.addAll(facts.configRows);
                }
            }
        }
        for (String row : annPropRows) propRefs.add(row.split("\t", -1));
        for (String row : annCfgRows) configConsumers.add(row.split("\t", -1));

        // Resources: config keys (properties/cfg/yml) + bean declarations (XML)
        for (Path root : new Path[]{module.resolve("src/main/resources"), module.resolve("src/test/resources")}) {
            if (!Files.exists(root)) continue;
            try (var stream = Files.walk(root)) {
                for (Path f : stream.filter(p -> {
                    String n = p.toString();
                    return n.endsWith(".properties") || n.endsWith(".cfg")
                            || n.endsWith(".yml") || n.endsWith(".yaml")
                            || n.endsWith(".xml");
                }).toList()) {
                    String rel = f.toString();
                    if (rel.endsWith(".xml")) {
                        extractXmlConfig(f, configKeys, beanDecls);
                        collectConfigConsumers(f, configConsumers);
                    } else {
                        extractPropertiesConfig(f, configKeys);
                    }
                }
            }
        }

        // Optional repo-wide config scan (cross-module properties / XML beans)
        String root = opts.get("root");
        if (root != null) {
            Path repo = Paths.get(root);
            try (var stream = Files.walk(repo)) {
                for (Path f : stream.filter(p -> {
                    String n = p.toString();
                    return (n.endsWith(".properties") || n.endsWith(".cfg")
                            || n.endsWith(".yml") || n.endsWith(".yaml")
                            || n.endsWith(".xml"))
                            && n.contains("config");
                }).toList()) {
                    if (f.toString().endsWith(".xml")) {
                        extractXmlConfig(f, configKeys, beanDecls);
                        collectConfigConsumers(f, configConsumers);
                    } else {
                        extractPropertiesConfig(f, configKeys);
                    }
                }
            }
        }

        writeTsv(outDir.resolve("property_refs.tsv"), propRefs);
        writeTsv(outDir.resolve("bean_refs.tsv"), beanRefs);
        writeTsv(outDir.resolve("config_keys.tsv"), configKeys);
        writeTsv(outDir.resolve("bean_decls.tsv"), beanDecls);
        writeTsv(outDir.resolve("config_consumers.tsv"), configConsumers);
        System.out.println("config: " + propRefs.size() + " property refs, " + beanRefs.size()
                + " bean refs, " + configKeys.size() + " config keys, " + beanDecls.size()
                + " bean decls, " + configConsumers.size() + " config consumers -> " + outDir);
    }

    private static void extractJavaConfigRefs(String from, String src,
                                              List<String[]> propRefs,
                                              List<String[]> beanRefs,
                                              List<String[]> beanDecls) {
        for (Matcher m = RE_GETPROP.matcher(src); m.find();) {
            propRefs.add(new String[]{from, m.group(1), "cfg-read"});
        }
        for (Matcher m = RE_VALUE.matcher(src); m.find();) {
            propRefs.add(new String[]{from, m.group(1), "value"});
        }
        for (Matcher m = RE_CFGPROPS.matcher(src); m.find();) {
            propRefs.add(new String[]{from, m.group(1), "config-props"});
        }
        for (Matcher m = RE_GETBEAN_CLASS.matcher(src); m.find();) {
            beanRefs.add(new String[]{from, m.group(1), "bean-consumer-type"});
        }
        for (Matcher m = RE_GETBEAN_NAME.matcher(src); m.find();) {
            beanRefs.add(new String[]{from, m.group(1), "bean-consumer-name"});
        }
        for (Matcher m = RE_RESNAME.matcher(src); m.find();) {
            beanRefs.add(new String[]{from, m.group(1), "bean-consumer-name"});
        }
        // @Autowired / @Resource / @Inject -> following type token(s)
        Matcher inj = RE_INJ.matcher(src);
        while (inj.find()) {
            int pos = inj.end();
            String around = src.substring(pos, Math.min(pos + 400, src.length()));
            Matcher t = RE_TYPE_TOKEN.matcher(around);
            if (t.find()) {
                beanRefs.add(new String[]{from, t.group(1), "bean-consumer-type"});
            }
        }
        // @Bean -> preceding method return type (declaration)
        Matcher bean = RE_BEAN.matcher(src);
        while (bean.find()) {
            int start = bean.start();
            String before = src.substring(Math.max(0, start - 400), start);
            Matcher r = RE_METHOD_RET.matcher(before);
            String ret = null;
            while (r.find()) ret = r.group(1).trim();
            if (ret != null && !ret.isEmpty()) {
                beanDecls.add(new String[]{from, ret, ""});
            }
        }
    }

    private static void extractPropertiesConfig(Path file, List<String[]> configKeys) throws IOException {
        String fp = file.toString();
        try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
            boolean inMultiline = false;
            for (String raw : (Iterable<String>) lines::iterator) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) continue;
                if (inMultiline && !line.endsWith("\\")) inMultiline = false;
                int eq = line.indexOf('=');
                int colon = line.indexOf(':');
                int split = -1;
                if (eq >= 0 && colon >= 0) split = Math.min(eq, colon);
                else if (eq >= 0) split = eq;
                else if (colon >= 0) split = colon;
                if (split < 0) {
                    if (line.endsWith("\\")) inMultiline = true;
                    continue;
                }
                String key = line.substring(0, split).trim();
                if (key.isEmpty()) continue;
                configKeys.add(new String[]{fp, key});
                if (line.endsWith("\\")) inMultiline = true;
            }
        }
        // file sentinel so --configfile returns tests touching the file itself
        configKeys.add(new String[]{fp, fp});
    }

    private static void extractXmlConfig(Path file, List<String[]> configKeys,
                                         List<String[]> beanDecls) throws IOException {
        String fp = file.toString();
        String text = Files.readString(file, StandardCharsets.UTF_8);
        // Spring bean declarations
        Matcher bean = Pattern.compile("<bean\\b[^>]*").matcher(text);
        while (bean.find()) {
            String tag = bean.group(0);
            String id = attr(tag, "id");
            String type = attr(tag, "class");
            if (type != null) {
                beanDecls.add(new String[]{fp, type, id == null ? "" : id});
            }
        }
        // metadata XML: id / name attributes as pseudo-keys
        Matcher attr = Pattern.compile("\\b(?:id|name)\\s*=\\s*\"([^\"]+)\"").matcher(text);
        while (attr.find()) {
            configKeys.add(new String[]{fp, attr.group(1)});
        }
        configKeys.add(new String[]{fp, fp});
    }

    private static String attr(String tag, String name) {
        Matcher m = Pattern.compile(name + "\\s*=\\s*\"([^\"]*)\"").matcher(tag);
        return m.find() ? m.group(1) : null;
    }

    // ------------------------------------------------- compact coverage codec

    /** Accumulates one class's coverage blob while tests are streamed in. */
    private static final class Buf {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int lastTest = 0;
    }

    private static void putVarint(ByteArrayOutputStream o, int v) {
        while ((v & ~0x7F) != 0) { o.write((v & 0x7F) | 0x80); v >>>= 7; }
        o.write(v);
    }

    /** @return {value, newPosition} */
    private static int[] readVarint(byte[] b, int p) {
        int v = 0, shift = 0, r;
        do {
            r = b[p++] & 0xFF;
            v |= (r & 0x7F) << shift;
            shift += 7;
        } while ((r & 0x80) != 0);
        return new int[]{v, p};
    }

    private static byte[] deflate(byte[] in) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        d.setInput(in);
        d.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        while (!d.finished()) {
            int n = d.deflate(buf);
            o.write(buf, 0, n);
        }
        d.end();
        return o.toByteArray();
    }

    private static byte[] inflate(byte[] in) {
        Inflater inf = new Inflater();
        inf.setInput(in);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break;
                }
                o.write(buf, 0, n);
            }
        } catch (DataFormatException e) {
            return new byte[0];
        } finally {
            inf.end();
        }
        return o.toByteArray();
    }

    /**
     * Query-side view of the index. The {@code impact} table is not stored: it is
     * derived on demand by walking {@code class_refs} backwards from the changed
     * class and reading the compact per-class coverage blobs.
     */
    private static final class Index {
        final Connection c;
        private Map<String, Set<String>> refs;
        private Map<String, Set<String>> preds;
        private Map<Integer, String> testNames;
        private Map<String, Integer> classIds;
        private Map<String, List<String>> testModules;
        private Set<String> tables;
        private final Map<String, Map<String, Set<Integer>>> blobCache = new HashMap<>();

        Index(Connection c) { this.c = c; }

        private void loadRefs() throws SQLException {
            if (refs != null) return;
            refs = new HashMap<>();
            preds = new HashMap<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT from_c, to_c FROM class_refs");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String f = rs.getString(1), t = rs.getString(2);
                    refs.computeIfAbsent(f, k -> new HashSet<>()).add(t);
                    preds.computeIfAbsent(t, k -> new HashSet<>()).add(f);
                }
            }
        }

        private Set<String> tables() throws SQLException {
            if (tables == null) {
                tables = new HashSet<>();
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT name FROM sqlite_master WHERE type='table'");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) tables.add(rs.getString(1));
                }
            }
            return tables;
        }

        private Map<Integer, String> testNames() throws SQLException {
            if (testNames == null) {
                testNames = new HashMap<>();
                if (tables().contains("cov_test")) {
                    try (PreparedStatement ps = c.prepareStatement("SELECT id, name FROM cov_test");
                         ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) testNames.put(rs.getInt(1), rs.getString(2));
                    }
                }
            }
            return testNames;
        }

        private Map<String, Integer> classIds() throws SQLException {
            if (classIds == null) {
                classIds = new HashMap<>();
                if (tables().contains("cov_class")) {
                    try (PreparedStatement ps = c.prepareStatement("SELECT id, name FROM cov_class");
                         ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) classIds.put(rs.getString(2), rs.getInt(1));
                    }
                }
            }
            return classIds;
        }

        /**
         * Test class FQCN -> owning module(s). Empty when the index predates
         * {@code test_modules} (old format, no module identity). A class may be
         * listed by more than one module (same FQCN compiled twice): callers keep
         * every module rather than picking one.
         */
        Map<String, List<String>> modules() throws SQLException {
            if (testModules == null) {
                testModules = new HashMap<>();
                if (tables().contains("test_modules")) {
                    try (PreparedStatement ps = c.prepareStatement(
                            "SELECT test, module FROM test_modules ORDER BY test, module");
                         ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            testModules.computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
                                    .add(rs.getString(2));
                        }
                    }
                }
            }
            return testModules;
        }

        /** test name -> covered lines, for a single class. Empty when unknown. */
        Map<String, Set<Integer>> lines(String fqcn) throws SQLException {
            Map<String, Set<Integer>> cached = blobCache.get(fqcn);
            if (cached != null) return cached;
            Map<String, Set<Integer>> out = new HashMap<>();
            Integer id = classIds().get(fqcn);
            if (id != null && tables().contains("cov_data")) {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT blob FROM cov_data WHERE class_id = ?")) {
                    ps.setInt(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            byte[] raw = rs.getBytes(1);
                            if (raw != null) decode(raw, out);
                        }
                    }
                }
            }
            blobCache.put(fqcn, out);
            return out;
        }

        private void decode(byte[] raw, Map<String, Set<Integer>> out) throws SQLException {
            decodeRaw(raw, testNames(), out);
        }

        /**
         * Tests impacted by a change to {@code fqcn}. When {@code direct} is true the
         * transitive reference closure is skipped (used for config changes, where the
         * consumer class itself is the thing that changed).
         */
        Set<String> impacted(String fqcn, boolean direct) throws SQLException {
            Set<String> scope = new HashSet<>();
            scope.add(fqcn);
            if (!direct) {
                loadRefs();
                Deque<String> stack = new ArrayDeque<>(preds.getOrDefault(fqcn, Set.of()));
                while (!stack.isEmpty()) {
                    String n = stack.pop();
                    if (!scope.add(n)) continue;
                    for (String m : preds.getOrDefault(n, Set.of())) {
                        if (!scope.contains(m)) stack.push(m);
                    }
                }
            }
            Set<String> out = new HashSet<>();
            for (String cls : scope) out.addAll(lines(cls).keySet());
            return out;
        }
    }

    /**
     * Decode one class blob into {@code out} (test name -> covered lines).
     * Shared by {@link Index#lines} and by {@code aggregate}, which merges
     * shards one class at a time instead of materialising every blob at once.
     */
    private static void decodeRaw(byte[] raw, Map<Integer, String> testNames,
                                  Map<String, Set<Integer>> out) {
        byte[] b = inflate(raw);
        int p = 0, lastTest = 0;
        while (p < b.length) {
            int[] r1 = readVarint(b, p); lastTest += r1[0]; p = r1[1];
            if (p > b.length) break;
            int[] r2 = readVarint(b, p); int n = r2[0]; p = r2[1];
            Set<Integer> ls = new TreeSet<>();
            int prev = 0;
            for (int i = 0; i < n; i++) {
                if (p > b.length) break;
                int[] r3 = readVarint(b, p); prev += r3[0]; p = r3[1];
                ls.add(prev);
            }
            String name = testNames.get(lastTest);
            if (name != null) {
                // Union, never replace: aggregate may merge inputs that each
                // observed the same (class, test) pair (a duplicate FQCN in two
                // modules, or a baseline plus a merge-patch delta). Replacing
                // keeps only the last input's lines and can drop lines the test
                // really covered - under-selection. Union can only over-select,
                // and delta/G6 pruning works on test KEYS, not lines, so it is
                // not weakened.
                Set<Integer> existing = out.get(name);
                if (existing == null) out.put(name, ls);
                else existing.addAll(ls);
            }
        }
    }

    /**
     * Encode (test -> covered lines) for one class into a deflated blob.
     * Global test ids must be assigned in test-name order, matching the TreeMap
     * iteration below, so every delta {@code id - last} stays non-negative.
     */
    private static byte[] encodeCoverage(Map<String, Set<Integer>> byTest,
                                         Map<String, Integer> testIds) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int last = 0;
        for (Map.Entry<String, Set<Integer>> e : new TreeMap<>(byTest).entrySet()) {
            Integer id = testIds.get(e.getKey());
            if (id == null) continue;
            putVarint(o, id - last);
            last = id;
            putVarint(o, e.getValue().size());
            int prev = 0;
            for (int l : e.getValue()) {
                putVarint(o, l - prev);
                prev = l;
            }
        }
        return deflate(o.toByteArray());
    }

    /**
     * FQCNs of every compiled class under the given roots (e.g.
     * {@code target/test-classes}). Used to prune per-test keys whose owning
     * class no longer exists, so a renamed or deleted test cannot leave a stale
     * key that {@code impacted} re-selects forever.
     */
    private static Set<String> compiledClasses(List<Path> dirs) {
        Set<String> names = new HashSet<>();
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) continue;
            try (var stream = Files.walk(dir)) {
                stream.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                    String rel = dir.relativize(p).toString();
                    rel = rel.substring(0, rel.length() - ".class".length());
                    names.add(rel.replace(File.separatorChar, '.').replace('/', '.'));
                });
            } catch (IOException e) {
                // unreadable root: return what we have; an empty set disables pruning
            }
        }
        return names;
    }

    /**
     * Keep only roots literally named {@code test-classes}: pruning is only safe
     * against a real compiled test tree, never against main classes (a main-class
     * root would make every test key look stale).
     */
    private static List<Path> testClassRoots(List<Path> dirs) {
        List<Path> roots = new ArrayList<>();
        for (Path d : dirs) {
            Path n = d.getFileName();
            if (n != null && n.toString().equals("test-classes")) roots.add(d);
        }
        return roots;
    }

    /**
     * The class part of a per-test key: {@code Class.method} or, since S7,
     * {@code Class.method__<jvm>_<seq>}. A name with no dot is treated as a class.
     */
    private static String testClassOf(String key) {
        int i = key.lastIndexOf('.');
        return i < 0 ? key : key.substring(0, i);
    }

    /**
     * Owning class of a test key, keeping a bare class name whole: a per-test
     * key is {@code Class.method__<digits>} (the method name may start
     * uppercase), or a legacy {@code Class.method} with a lowercase method.
     * A caller may also pass a bare {@code Class} or a nested
     * {@code Outer$Inner}. This mirrors affected.sh's add_lookup_line rule so a
     * class is never reduced to its package.
     */
    private static String ownerClassOf(String key) {
        int i = key.lastIndexOf('.');
        if (i <= 0) return key;
        String tail = key.substring(i + 1);
        int sep = tail.lastIndexOf("__");
        boolean invocation = sep > 0 && sep + 2 < tail.length();
        if (invocation) {
            for (int j = sep + 2; j < tail.length(); j++) {
                if (!Character.isDigit(tail.charAt(j))) { invocation = false; break; }
            }
        }
        if (invocation || Character.isLowerCase(tail.charAt(0))) return key.substring(0, i);
        return key;
    }

    // ------------------------------------------------------------------ build

    /**
     * Identity of a module as stored in the index: the module directory made
     * relative to the repository root (or, when no {@code .git} marker is
     * visible, to the working directory - every pipeline script cds to the
     * reactor root), with forward slashes, e.g. {@code dspace-api} or
     * {@code dspace/modules/server}. This is the same value the workflows used to
     * re-derive with {@code find}, so {@code (module, FQCN)} is directly
     * comparable. {@code --module-name} overrides it; a module outside the
     * repository and the working directory falls back to its directory name.
     */
    private static String moduleIdentity(Map<String, String> opts, Path module) {
        String explicit = opts.get("module-name");
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim().replace('\\', '/');
        }
        Path abs = module.toAbsolutePath().normalize();
        Path root = repoRoot(abs);
        if (root != null) {
            Path rel = root.relativize(abs);
            if (!rel.toString().isEmpty()) {
                return rel.toString().replace(File.separatorChar, '/');
            }
        }
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        try {
            Path rel = cwd.relativize(abs);
            if (!rel.toString().isEmpty() && !rel.startsWith("..") && !rel.isAbsolute()) {
                return rel.toString().replace(File.separatorChar, '/');
            }
        } catch (IllegalArgumentException ignored) {
            // different root (e.g. Windows drive): use the directory name below
        }
        Path name = abs.getFileName();
        return name == null ? abs.toString().replace(File.separatorChar, '/') : name.toString();
    }

    /**
     * Nearest ancestor carrying a {@code .git} entry (a directory in a normal
     * checkout, a file in a worktree), i.e. the repository root. Null when the
     * tree has no git metadata (source tarball, test fixture).
     */
    private static Path repoRoot(Path start) {
        Path cur = start;
        while (cur != null) {
            if (Files.exists(cur.resolve(".git"))) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    private static void buildCmd(Map<String, String> opts) throws Exception {
        Path module = Paths.get(require(opts, "module"));
        String moduleName = moduleIdentity(opts, module);
        Path perTest = Paths.get(opts.getOrDefault("per-test",
                module.resolve("target/per-test").toString()));
        Path edgesFile = Paths.get(opts.getOrDefault("edges",
                module.resolve("target/test-graph/edges.tsv").toString()));
        Path configDir = Paths.get(opts.getOrDefault("config",
                module.resolve("target/test-graph").toString()));
        Path db = Paths.get(opts.getOrDefault("db",
                module.resolve("target/test-graph/impact-index.sqlite").toString()));
        // Provenance of the index: the commit it was built from. Optional: an
        // index without it is still valid, it just cannot be trusted for
        // baseline-diff selection until the caller records one.
        String sourceCommit = normalizeSourceCommit(opts.get("source-commit"));
        // Compiled class roots to analyze for line coverage. Test classes live in
        // target/test-classes and routinely read property keys / intercept calls,
        // so coverage of them must be captured or aggregate loses property impact
        // (e.g. a key read only by S3BitStoreServiceIT).
        List<Path> classDirs = new ArrayList<>();
        for (String d : opts.getOrDefault("classes",
                module.resolve("target/classes").toString()).split(File.pathSeparator)) {
            if (!d.isEmpty()) classDirs.add(Paths.get(d));
        }
        Files.createDirectories(db.getParent());

        // 1) static reference graph (DSpace-only)
        Map<String, Set<String>> refs = new HashMap<>();
        // Edge kind per (from, to): the static pass distinguishes a plain
        // bytecode reference from a Spring annotation attribute. The closure
        // ignores it; the index keeps it for provenance. A pair that is both
        // keeps "annotation" so an annotation-derived selection stays visible.
        Map<String, String> edgeKinds = new HashMap<>();
        for (String line : Files.readAllLines(edgesFile)) {
            String[] parts = line.split("\t");
            if (parts.length < 2) continue;
            refs.computeIfAbsent(parts[0], k -> new HashSet<>()).add(parts[1]);
            String kind = parts.length > 2 && !parts[2].isEmpty() ? parts[2] : "reference";
            edgeKinds.merge(parts[0] + "\t" + parts[1], kind,
                    (a, b) -> "annotation".equals(a) || "annotation".equals(b) ? "annotation" : a);
        }

        // 2) per-test runtime coverage.
        //    `covered` (test -> classes) is kept in memory only; it drives the impact
        //    closure below and is never written to the index.
        //    `byClass` (class -> encoded test/line blob) is what gets stored: it
        //    replaces both the old `test_covers` and `impact` tables and additionally
        //    carries per-line detail, so `refine` no longer needs the raw .exec files.
        Map<String, Set<String>> covered = new HashMap<>();
        Map<String, Buf> byClass = new TreeMap<>();
        List<String> testNames = new ArrayList<>();
        // Classes this module can analyze (its own compiled roots). A project
        // class executed by a test but NOT in here belongs to another module:
        // only a class-level marker can be stored for it (see below).
        Set<String> ownClasses = new HashSet<>();
        for (Path dir : classDirs) collectClasses(dir, ownClasses);
        Set<String> projectPrefixes = projectPackages(module);
        if (Files.exists(perTest)) {
            List<Path> execs;
            try (var stream = Files.walk(perTest)) {
                execs = stream.filter(f -> f.toString().endsWith(".exec")).sorted().toList();
            }
            // Stale-key pruning (G6 / round-3 H4): a per-test key is the raw exec
            // filename, so a renamed or deleted test class can leave an exec file
            // whose class no longer compiles. Drop those keys instead of indexing
            // them, so `impacted` cannot re-select a class that no longer exists.
            // Pruning is skipped when we have no compiled classes to check against
            // (classDirs empty or unreadable), i.e. it never guesses.
            Set<String> compiled = compiledClasses(testClassRoots(classDirs));
            Set<String> knownClasses = compiled.isEmpty() ? null : compiled;
            int prunedTests = 0;
            for (Path exec : execs) {
                if (Files.size(exec) == 0) continue;
                String key = exec.getFileName().toString();
                key = key.substring(0, key.length() - ".exec".length());
                if (knownClasses != null && !knownClasses.contains(testClassOf(key))) {
                    prunedTests++;
                    continue;
                }
                Set<String> set = covered.computeIfAbsent(key, k -> new HashSet<>());
                ExecFileLoader loader = new ExecFileLoader();
                loader.load(exec.toFile());
                ExecutionDataStore store = loader.getExecutionDataStore();
                boolean any = false;
                for (ExecutionData ed : store.getContents()) {
                    if (!ed.hasHits()) continue;
                    String n = ed.getName().replace('/', '.');
                    int d = n.indexOf('$');
                    if (d >= 0) n = n.substring(0, d);
                    set.add(n);
                    any = true;
                }
                if (!any) continue;
                int testId = testNames.size();
                testNames.add(key);
                // Line-level detail, project classes only. Third-party classes can
                // never change, so storing their lines was pure dead weight (77% of
                // the old `impact` table).
                Map<String, Set<Integer>> lines = new TreeMap<>();
                try {
                    Analyzer an = new Analyzer(store, new ICoverageVisitor() {
                        public void visitCoverage(IClassCoverage cc) {
                            String n = cc.getName().replace('/', '.');
                            if (!isProjectClass(n, projectPrefixes)) return;
                            int d = n.indexOf('$');
                            if (d >= 0) n = n.substring(0, d);
                            TreeSet<Integer> ls = new TreeSet<>();
                            for (IMethodCoverage m : cc.getMethods()) {
                                int a = m.getFirstLine(), b = m.getLastLine();
                                if (a < 0 || b < 0) continue;
                                for (int i = a; i <= b; i++) {
                                    // Must test the COVERED counter, not the status:
                                    // a line with code that this test never executed is
                                    // NOT_COVERED, which is != EMPTY, so a status test
                                    // records every compiled class as fully covered by
                                    // every test and destroys all refinement signal.
                                    ILine ctr = m.getLine(i);
                                    if (ctr != null
                                            && ctr.getInstructionCounter().getCoveredCount() > 0) {
                                        ls.add(i);
                                    }
                                }
                            }
                            if (!ls.isEmpty()) {
                                lines.computeIfAbsent(n, k -> new TreeSet<>()).addAll(ls);
                            }
                        }
                    });
                    for (Path dir : classDirs) {
                        an.analyzeAll(dir.toFile());
                    }
                } catch (IOException e) {
                    // no/unreadable compiled classes: fall back to class-level coverage only
                }
                for (Map.Entry<String, Set<Integer>> e : lines.entrySet()) {
                    Buf buf = byClass.computeIfAbsent(e.getKey(), k -> new Buf());
                    putVarint(buf.b, testId - buf.lastTest);
                    buf.lastTest = testId;
                    putVarint(buf.b, e.getValue().size());
                    int prev = 0;
                    for (int ln : e.getValue()) {
                        putVarint(buf.b, ln - prev);
                        prev = ln;
                    }
                }
                // Class-level marker for project classes outside this module's
                // analyzed universe: the test executed them, but their lines
                // cannot be verified here. An empty line set says exactly that,
                // so `refine` keeps the test instead of dropping it for missing
                // line data (which would undo the cross-module static edges).
                // It is still one row per class inside the existing blob, never
                // a (class, test) table.
                for (String cls : set) {
                    if (!isProjectClass(cls, projectPrefixes) || ownClasses.contains(cls)) continue;
                    Buf buf = byClass.computeIfAbsent(cls, k -> new Buf());
                    putVarint(buf.b, testId - buf.lastTest);
                    buf.lastTest = testId;
                    putVarint(buf.b, 0);
                }
            }
            if (prunedTests > 0) {
                System.out.println("build: pruned " + prunedTests
                        + " stale per-test key(s) with no compiled class");
            }
        }

        // 3) config: property/bean refs + config/bean declarations
        List<String[]> propRefs = readTsv(configDir.resolve("property_refs.tsv"));
        List<String[]> beanRefs = readTsv(configDir.resolve("bean_refs.tsv"));
        List<String[]> configKeys = readTsv(configDir.resolve("config_keys.tsv"));
        List<String[]> beanDecls = readTsv(configDir.resolve("bean_decls.tsv"));
        List<String[]> configConsumers = readTsv(configDir.resolve("config_consumers.tsv"));
        List<String[]> reflectionSites = readTsv(configDir.resolve("reflection_sites.tsv"));

        // known class universe for folding bean edges
        Set<String> known = new HashSet<>();
        known.addAll(refs.keySet());
        refs.values().forEach(known::addAll);
        known.addAll(covered.keySet());

        // fold bean consumer edges (consumer -> bean type) so bean changes impact consumers
        Map<String, String> idToType = new HashMap<>();
        for (String[] d : beanDecls) {
            if (d.length >= 3 && !d[2].isEmpty()) idToType.put(d[2], d[1]);
        }
        for (String[] b : beanRefs) {
            String from = b[0], ref = b[1], kind = b[2];
            if (kind.equals("bean-consumer-type") || kind.equals("bean-decl-type")) {
                String t = topLevel(ref);
                if (known.contains(t)) refs.computeIfAbsent(from, k -> new HashSet<>()).add(t);
            } else if (kind.equals("bean-consumer-name")) {
                String t = idToType.get(ref);
                if (t != null) {
                    t = topLevel(t);
                    if (known.contains(t)) refs.computeIfAbsent(from, k -> new HashSet<>()).add(t);
                }
            }
        }

        // 4) impact closure. The old `impact` table (class -> tests) stood at 426 MB and
        //    is no longer stored: `Index.impacted()` re-derives it at query time from
        //    cov_data + class_refs, and was verified to reproduce the stored rows exactly
        //    for every project class. Here we only need the *set* of impacted class names
        //    for reporting, plus class -> tests for the property pass below.
        Map<String, Set<String>> testsByClass = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : covered.entrySet()) {
            for (String cls : e.getValue()) {
                testsByClass.computeIfAbsent(cls, k -> new HashSet<>()).add(e.getKey());
            }
        }
        Map<String, Set<String>> preds = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : refs.entrySet()) {
            for (String to : e.getValue()) {
                preds.computeIfAbsent(to, k -> new HashSet<>()).add(e.getKey());
            }
        }
        Set<String> impactedClasses = new HashSet<>();
        for (Set<String> cov : covered.values()) {
            Set<String> closure = new HashSet<>();
            Deque<String> stack = new ArrayDeque<>(cov);
            while (!stack.isEmpty()) {
                String n = stack.pop();
                if (!closure.add(n)) continue;
                Set<String> next = refs.get(n);
                if (next != null) {
                    for (String m : next) {
                        if (!closure.contains(m)) stack.push(m);
                    }
                }
            }
            impactedClasses.addAll(closure);
        }

        // 5) property_impact: key -> tests (via property_refs -> class -> tests)
        Map<String, Set<String>> propImpact = new HashMap<>();
        for (String[] pr : propRefs) {
            Set<String> tests = reverseImpact(topLevel(pr[0]), preds, testsByClass);
            if (!tests.isEmpty()) {
                propImpact.computeIfAbsent(pr[1], k -> new HashSet<>()).addAll(tests);
            }
        }

        // 6) write SQLite
        Class.forName("org.sqlite.JDBC");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            c.setAutoCommit(false);
            // test_covers/impact are legacy names from the pre-compact format; dropping
            // them keeps old indexes from being half-migrated.
            String[] drops = {"class_refs", "test_covers", "impact",
                    "cov_test", "cov_class", "cov_data",
                    "property_refs", "bean_refs", "config_keys", "bean_decls", "property_impact",
                    "config_consumers", "reflection_sites", "test_modules", "meta"};
            for (String t : drops) c.createStatement().execute("DROP TABLE IF EXISTS " + t);
            c.createStatement().execute("CREATE TABLE class_refs(from_c TEXT, to_c TEXT, kind TEXT)");
            c.createStatement().execute("CREATE TABLE cov_test(id INTEGER PRIMARY KEY, name TEXT)");
            c.createStatement().execute("CREATE TABLE cov_class(id INTEGER PRIMARY KEY, name TEXT)");
            c.createStatement().execute("CREATE TABLE cov_data(class_id INTEGER PRIMARY KEY, blob BLOB)");
            c.createStatement().execute("CREATE TABLE property_refs(from_c TEXT, key TEXT, kind TEXT)");
            c.createStatement().execute("CREATE TABLE bean_refs(from_c TEXT, ref TEXT, kind TEXT)");
            c.createStatement().execute("CREATE TABLE config_keys(file TEXT, key TEXT)");
            c.createStatement().execute("CREATE TABLE bean_decls(file TEXT, bean_type TEXT, bean_id TEXT)");
            c.createStatement().execute("CREATE TABLE property_impact(key TEXT, test TEXT)");
            c.createStatement().execute("CREATE TABLE config_consumers(file TEXT, class TEXT)");
            // Reflection sites: the phase-0 fail-closed safety net. Only created
            // when the reflection pass actually ran, so a baseline index that
            // predates it is detectable by `reflection-resolve` (exit 3).
            boolean anyReflection = !reflectionSites.isEmpty();
            if (anyReflection) {
                c.createStatement().execute(
                        "CREATE TABLE reflection_sites(owner TEXT, kind TEXT, target TEXT)");
            }
            // Module identity of each test class (SPEC 4.2-TM). Optional like
            // reflection_sites: created only when there are tests, and readers
            // must degrade when an old index does not have it. One row per
            // (test class, module) so a FQCN compiled in two modules keeps both.
            Set<String> moduleTests = new TreeSet<>();
            for (String t : testNames) moduleTests.add(ownerClassOf(t));
            if (!moduleTests.isEmpty()) {
                c.createStatement().execute(
                        "CREATE TABLE test_modules(test TEXT, module TEXT)");
            }
            // meta is always present now: it carries the format version and the
            // index provenance that every consumer checks before trusting the DB.
            c.createStatement().execute("CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT)");
                try (PreparedStatement ps1 = c.prepareStatement("INSERT INTO class_refs VALUES (?,?,?)");
                 PreparedStatement ps2 = c.prepareStatement("INSERT INTO cov_test VALUES (?,?)");
                 PreparedStatement ps3 = c.prepareStatement("INSERT INTO cov_class VALUES (?,?)");
                 PreparedStatement ps4 = c.prepareStatement("INSERT INTO cov_data VALUES (?,?)");
                 PreparedStatement ps5 = c.prepareStatement("INSERT INTO property_refs VALUES (?,?,?)");
                 PreparedStatement ps6 = c.prepareStatement("INSERT INTO bean_refs VALUES (?,?,?)");
                 PreparedStatement ps7 = c.prepareStatement("INSERT INTO config_keys VALUES (?,?)");
                 PreparedStatement ps8 = c.prepareStatement("INSERT INTO bean_decls VALUES (?,?,?)");
                 PreparedStatement ps9 = c.prepareStatement("INSERT INTO property_impact VALUES (?,?)");
                 PreparedStatement ps10 = c.prepareStatement("INSERT INTO config_consumers VALUES (?,?)")) {
                for (Map.Entry<String, Set<String>> e : refs.entrySet()) {
                    for (String to : e.getValue()) {
                        ps1.setString(1, e.getKey());
                        ps1.setString(2, to);
                        ps1.setString(3, edgeKinds.getOrDefault(e.getKey() + "\t" + to, "reference"));
                        ps1.addBatch();
                    }
                }
                for (int i = 0; i < testNames.size(); i++) {
                    ps2.setInt(1, i);
                    ps2.setString(2, testNames.get(i));
                    ps2.addBatch();
                }
                int cid = 0;
                for (Map.Entry<String, Buf> e : byClass.entrySet()) {
                    ps3.setInt(1, cid);
                    ps3.setString(2, e.getKey());
                    ps3.addBatch();
                    ps4.setInt(1, cid);
                    ps4.setBytes(2, deflate(e.getValue().b.toByteArray()));
                    ps4.addBatch();
                    cid++;
                }
                for (String[] r : propRefs) {
                    ps5.setString(1, r[0]); ps5.setString(2, r[1]); ps5.setString(3, r[2]); ps5.addBatch();
                }
                for (String[] r : beanRefs) {
                    ps6.setString(1, r[0]); ps6.setString(2, r[1]); ps6.setString(3, r[2]); ps6.addBatch();
                }
                for (String[] r : configKeys) {
                    if (r.length < 2) continue;
                    ps7.setString(1, r[0]); ps7.setString(2, r[1]); ps7.addBatch();
                }
                for (String[] r : beanDecls) {
                    ps8.setString(1, r[0]); ps8.setString(2, r[1]);
                    ps8.setString(3, r.length > 2 ? r[2] : ""); ps8.addBatch();
                }
                for (Map.Entry<String, Set<String>> e : propImpact.entrySet()) {
                    for (String test : e.getValue()) {
                        ps9.setString(1, e.getKey());
                        ps9.setString(2, test);
                        ps9.addBatch();
                    }
                }
                for (String[] r : configConsumers) {
                    if (r.length < 2) continue;
                    ps10.setString(1, r[0]); ps10.setString(2, r[1]); ps10.addBatch();
                }
                ps1.executeBatch(); ps2.executeBatch(); ps3.executeBatch(); ps4.executeBatch();
                ps5.executeBatch(); ps6.executeBatch(); ps7.executeBatch();
                ps8.executeBatch(); ps9.executeBatch(); ps10.executeBatch();
                if (anyReflection) {
                    try (PreparedStatement ps11 = c.prepareStatement(
                            "INSERT INTO reflection_sites VALUES (?,?,?)")) {
                        for (String[] r : reflectionSites) {
                            ps11.setString(1, r.length > 0 ? r[0] : "");
                            ps11.setString(2, r.length > 1 ? r[1] : "");
                            ps11.setString(3, r.length > 2 ? r[2] : "");
                            ps11.addBatch();
                        }
                        ps11.executeBatch();
                    }
                }
                if (!moduleTests.isEmpty()) {
                    try (PreparedStatement psM = c.prepareStatement(
                            "INSERT INTO test_modules VALUES (?,?)")) {
                        for (String t : moduleTests) {
                            psM.setString(1, t);
                            psM.setString(2, moduleName);
                            psM.addBatch();
                        }
                        psM.executeBatch();
                    }
                }
            }
            writeMeta(c, sourceCommit, anyReflection);
            c.commit();
        }
        System.out.println("build: " + covered.size() + " tests, " + refs.size()
                + " classes-in-graph, " + impactedClasses.size() + " impacted classes, "
                + propImpact.size() + " impacted properties, "
                + byClass.size() + " classes with line coverage -> " + db);
    }

    /** Tests whose covered set reaches {@code fqcn} through the reference graph. */
    private static Set<String> reverseImpact(String fqcn, Map<String, Set<String>> preds,
                                             Map<String, Set<String>> testsByClass) {
        Set<String> scope = new HashSet<>();
        scope.add(fqcn);
        Deque<String> stack = new ArrayDeque<>(preds.getOrDefault(fqcn, Set.of()));
        while (!stack.isEmpty()) {
            String n = stack.pop();
            if (!scope.add(n)) continue;
            for (String m : preds.getOrDefault(n, Set.of())) {
                if (!scope.contains(m)) stack.push(m);
            }
        }
        Set<String> out = new HashSet<>();
        for (String cls : scope) {
            Set<String> t = testsByClass.get(cls);
            if (t != null) out.addAll(t);
        }
        return out;
    }

    /** True for this project's own classes, wherever they are compiled. */
    private static boolean isProjectClass(String fqcn, Set<String> projectPrefixes) {
        if (fqcn == null) return false;
        for (String prefix : projectPrefixes) {
            if (fqcn.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String topLevel(String fqcn) {
        int d = fqcn.indexOf('$');
        if (d >= 0) fqcn = fqcn.substring(0, d);
        // strip generics
        int g = fqcn.indexOf('<');
        if (g >= 0) fqcn = fqcn.substring(0, g);
        return fqcn;
    }

    // --------------------------------------------------------------- impacted

    private static void impactedCmd(Map<String, String> opts) throws Exception {
        Path db = Paths.get(require(opts, "db"));
        requireExistingIndex(db);
        boolean csv = opts.containsKey("csv");
        // Opt-in: default output stays the token stream affected.sh parses.
        boolean withModule = opts.containsKey("with-module");
        Class.forName("org.sqlite.JDBC");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            requireCurrentFormat(c, db);
            Set<String> tests = new TreeSet<>();
            Index idx = new Index(c);
            if (opts.containsKey("property")) {
                String key = opts.get("property");
                addPropertyImpact(c, tests, key);
                // Documented conservative fallback: a @DynamicPropertySource can
                // register any key at runtime, so its tests run for EVERY
                // --property lookup (the wildcard is global, not per key).
                addPropertyImpact(c, tests, "*");
                emit(idx, tests, csv, withModule, "Property: " + key);
            } else if (opts.containsKey("configfile")) {
                String path = opts.get("configfile");
                Set<String> keys = fileKeys(c, path);
                // property-key based impact (cfg/properties/yml + XML id/name attributes)
                for (String k : keys) addPropertyImpact(c, tests, k);
                // A dynamic property source can consume any key of the file.
                addPropertyImpact(c, tests, "*");
                // config-file -> consumer class -> impact(class) -> tests.
                // Covers XML metadata/form files (submission-forms.xml, item-submission.xml,
                // dspace/config/registries/*.xml) that have no <bean>/id attributes to key on.
                if (hasTable(c, "config_consumers")) {
                    try (PreparedStatement psC = c.prepareStatement(
                            "SELECT class FROM config_consumers WHERE " + fileMatchSql(path))) {
                        setFileParam(psC, path);
                        try (ResultSet rsC = psC.executeQuery()) {
                            while (rsC.next()) {
                                tests.addAll(idx.impacted(rsC.getString(1), false));
                            }
                        }
                    }
                }
                emit(idx, tests, csv, withModule, "Config file: " + path);
            } else if (opts.containsKey("bean")) {
                String bean = opts.get("bean");
                String type = bean.contains(".") ? topLevel(bean) : null;
                Set<String> types = new TreeSet<>();
                if (type != null) {
                    types.add(type);
                } else {
                    // resolve bean id -> declared types
                    try (PreparedStatement ps = c.prepareStatement(
                            "SELECT bean_type FROM bean_decls WHERE bean_id = ?")) {
                        ps.setString(1, bean);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) types.add(topLevel(rs.getString(1)));
                        }
                    }
                }
                if (types.isEmpty()) {
                    if (!csv) System.err.println("Bean: " + bean + " -> (no matching bean type)");
                    return;
                }
                for (String t : types) {
                    tests.addAll(idx.impacted(t, false));
                }
                emit(idx, tests, csv, withModule, "Bean: " + bean + (type == null ? " (id)" : " (type)"));
            } else if (opts.containsKey("beanfile")) {
                String path = opts.get("beanfile");
                Set<String> types = new TreeSet<>();
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT bean_type FROM bean_decls WHERE " + fileMatchSql(path))) {
                    setFileParam(ps, path);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) types.add(topLevel(rs.getString(1)));
                    }
                }
                if (types.isEmpty()) {
                    if (!csv) System.err.println("Bean file: " + path + " -> (no bean declarations indexed)");
                    return;
                }
                for (String t : types) {
                    tests.addAll(idx.impacted(t, false));
                }
                emit(idx, tests, csv, withModule, "Bean file: " + path);
            } else {
                String file = require(opts, "file");
                String fqcn = pathToFqcn(file);
                if (fqcn == null) {
                    System.err.println("Cannot resolve '" + file + "' to a class. Pass a source path under "
                            + "src/main/java or src/test/java, or the fully-qualified class name.");
                    System.exit(1);
                }
                tests.addAll(idx.impacted(fqcn, false));
                emit(idx, tests, csv, withModule, "Changed class: " + fqcn);
            }
        }
    }

    /**
     * Prints one selection. With {@code --with-module} every test line becomes
     * {@code <module><TAB><test>} (one line per owning module; {@code -} when the
     * index has no module identity, i.e. it predates {@code test_modules}). The
     * default output is unchanged: affected.sh parses it as a token stream.
     */
    private static void emit(Index idx, Set<String> tests, boolean csv,
                             boolean withModule, String label) throws SQLException {
        Map<String, List<String>> modules = withModule ? idx.modules() : Map.of();
        if (csv) {
            for (String t : tests) printTest(t, modules, withModule, "");
            return;
        }
        System.out.println(label);
        System.out.println("Tests to re-run (" + tests.size() + "):");
        if (tests.isEmpty()) System.out.println("  (none)");
        else for (String t : tests) printTest(t, modules, withModule, "  ");
    }

    private static void printTest(String test, Map<String, List<String>> modules,
                                  boolean withModule, String indent) {
        if (!withModule) {
            System.out.println(indent + test);
            return;
        }
        List<String> owners = modules.get(ownerClassOf(test));
        if (owners == null || owners.isEmpty()) {
            System.out.println(indent + "-\t" + test);
        } else {
            for (String m : owners) System.out.println(indent + m + "\t" + test);
        }
    }

    private static Set<String> fileKeys(Connection c, String path) throws Exception {
        Set<String> keys = new TreeSet<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT key FROM config_keys WHERE " + fileMatchSql(path))) {
            setFileParam(ps, path);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) keys.add(rs.getString(1));
            }
        }
        return keys;
    }

    /** Adds every test indexed for one property key (exact match). */
    private static void addPropertyImpact(Connection c, Set<String> tests, String key) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT test FROM property_impact WHERE key = ? ORDER BY test")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) tests.add(rs.getString(1));
            }
        }
    }

    private static String fileMatchSql(String path) {
        return "file = ? OR file LIKE ?";
    }

    private static void setFileParam(PreparedStatement ps, String path) throws Exception {
        Path p = Paths.get(path).toAbsolutePath().normalize();
        ps.setString(1, p.toString());
        ps.setString(2, "%" + File.separator + p.getFileName().toString());
    }

    private static boolean hasTable(Connection c, String name) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ------------------------------------------------------- format/provenance

    /**
     * A missing index path is an input error, not a format problem: SQLite would
     * silently create an empty file, the format check would then call it
     * "legacy", and callers would quietly fall back to the full reactor. Fail
     * loudly instead (exit 1, same class as other runtime input failures).
     */
    private static void requireExistingIndex(Path db) {
        if (!Files.exists(db)) {
            System.err.println("!! test-graph index not found: " + db);
            System.exit(1);
        }
    }

    private static String normalizeSourceCommit(String v) {
        if (v == null || v.isBlank()) return SOURCE_UNKNOWN;
        return v.trim();
    }

    /** Value of a meta key, or null when the table or the key is absent. */
    private static String metaValue(Connection c, String key) throws Exception {
        if (!hasTable(c, "meta")) return null;
        try (PreparedStatement ps = c.prepareStatement("SELECT v FROM meta WHERE k = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /**
     * Reject an index written by an older or incompatible tool. Exit code 3 is
     * deliberately distinct from 1 (failure) and 2 (usage): callers treat it as
     * "index unusable" and force the full reactor (SPEC.md 5.4, 13.1).
     */
    private static void requireCurrentFormat(Connection c, Path db) throws Exception {
        String v = metaValue(c, "format_version");
        if (v == null) {
            System.err.println("!! test-graph index " + db + " is legacy (no meta.format_version)"
                    + " - rebuild it with the current tool; forcing full reactor");
            System.exit(3);
        }
        if (!String.valueOf(FORMAT_VERSION).equals(v)) {
            System.err.println("!! test-graph index " + db + " has format_version=" + v
                    + ", this tool supports " + FORMAT_VERSION
                    + " - rebuild it with the current tool; forcing full reactor");
            System.exit(3);
        }
    }

    /**
     * Stamp the index with its format, provenance and content hash, and mirror
     * the format in {@code PRAGMA user_version} for tools that do not read meta.
     * Must run on the writer connection before commit, after every content row
     * is inserted.
     */
    private static void writeMeta(Connection c, String sourceCommit, boolean anyReflection)
            throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO meta VALUES (?,?)")) {
            ps.setString(1, "format_version");
            ps.setString(2, String.valueOf(FORMAT_VERSION));
            ps.addBatch();
            ps.setString(1, "source_commit");
            ps.setString(2, normalizeSourceCommit(sourceCommit));
            ps.addBatch();
            if (anyReflection) {
                ps.setString(1, "reflection_model");
                ps.setString(2, "1");
                ps.addBatch();
            }
            ps.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO meta VALUES ('content_hash', ?)")) {
            ps.setString(1, contentHash(c));
            ps.executeUpdate();
        }
        c.createStatement().execute("PRAGMA user_version=" + FORMAT_VERSION);
    }

    /**
     * Deterministic SHA-256 over the logical index content: every row of every
     * content table, sorted, with type/length markers so distinct values cannot
     * collide by concatenation. meta is excluded (it stores this hash, and
     * source_commit must not change it). Identical content gives an identical
     * hash regardless of insertion order or SQLite file layout.
     *
     * <p>The hash is an opaque identity token: readers never recompute it to
     * check the index, they only compare it with the plan's recorded value. It
     * therefore changes across tool versions for identical selection content
     * whenever an optional table is added to {@link #HASHED_TABLES} (as
     * {@code test_modules} does): the same tests can hash differently, which is
     * expected and only invalidates plan/index pairings, never an index.</p>
     */
    private static String contentHash(Connection c) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (String t : HASHED_TABLES) {
            if (!hasTable(c, t)) {
                hashLine(md, "table " + t + ": absent");
                continue;
            }
            List<String> rows = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + t);
                 ResultSet rs = ps.executeQuery()) {
                int n = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 1; i <= n; i++) {
                        Object o = rs.getObject(i);
                        if (o == null) {
                            sb.append("N;");
                        } else if (o instanceof byte[] b) {
                            sb.append('B').append(b.length).append(':').append(toHex(b)).append(';');
                        } else {
                            String s = String.valueOf(o);
                            sb.append('S').append(s.length()).append(':').append(s).append(';');
                        }
                    }
                    rows.add(sb.toString());
                }
            }
            Collections.sort(rows);
            hashLine(md, "table " + t + ": " + rows.size() + " rows");
            for (String r : rows) hashLine(md, r);
        }
        return toHex(md.digest());
    }

    private static void hashLine(MessageDigest md, String s) {
        md.update(s.getBytes(StandardCharsets.UTF_8));
        md.update((byte) '\n');
    }

    private static String toHex(byte[] b) {
        final char[] digits = "0123456789abcdef".toCharArray();
        char[] h = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            h[i * 2] = digits[(b[i] >> 4) & 0xf];
            h[i * 2 + 1] = digits[b[i] & 0xf];
        }
        return new String(h);
    }

    // ----------------------------------------------------------------- refine

    /**
     * Method-level refinement: narrows class-level impact to the tests that actually
     * cover the changed lines/methods (from a git diff) using per-test JaCoCo line
     * coverage. Requires the module's per-test exec dir and compiled classes.
     */
    private static void refineCmd(Map<String, String> opts) throws Exception {
        Path db = Paths.get(require(opts, "db"));
        requireExistingIndex(db);
        Path perTest = opts.containsKey("per-test") ? Paths.get(opts.get("per-test")) : null;
        Path classesDir = opts.containsKey("classes") ? Paths.get(opts.get("classes")) : null;
        // Same opt-in module tagging as `impacted`: refine is the main selector
        // in affected.sh, so a workflow that wants (module, FQCN) rows needs it
        // here too. Default output is unchanged.
        boolean withModule = opts.containsKey("with-module");
        Map<String, List<String>> modules = Map.of();

        boolean configMode = opts.containsKey("configfile");
        List<String> diffLines;
        if (opts.containsKey("diff")) {
            String d = opts.get("diff");
            if (d.equals("-")) {
                diffLines = Files.readAllLines(Paths.get("/dev/stdin"), StandardCharsets.UTF_8);
            } else {
                diffLines = Files.readAllLines(Paths.get(d), StandardCharsets.UTF_8);
            }
        } else if (opts.containsKey("base")) {
            diffLines = gitDiff(opts.get("base"), opts.getOrDefault("head", "HEAD"));
        } else if (configMode) {
            diffLines = Collections.emptyList();
        } else {
            System.err.println("refine requires --diff <file|-> or --base <ref> [--head <ref>] (or --configfile for config-only refinement)");
            System.exit(2);
            return;
        }
        if (configMode) {
            // G5: scope entity parsing to the config file itself. affected.sh passes
            // --configfile together with --base/--head, so without this override the
            // whole PR diff would be parsed for every XML file (the config-file branch
            // below was dead and every XML invocation ingested the entire diff).
            diffLines = Files.readAllLines(Paths.get(opts.get("configfile")), StandardCharsets.UTF_8);
        }

        // .java changes -> method/class line ranges (existing behavior). In config mode Java
        // changes are refined once by the dedicated whole-diff call in affected.sh, so skip
        // them here to avoid re-adding every changed class per XML file.
        Map<String, Set<Integer>> javaChanged = configMode ? Collections.emptyMap() : parseDiff(diffLines);

        // config XML changes -> consumer method line ranges (item B)
        Map<String, Set<Integer>> methodLinesMap = new HashMap<>();
        Set<String> classOnly = new TreeSet<>();
        if (opts.containsKey("configfile")) {
            String cfg = opts.get("configfile");
            Set<ConfigEntity> entities = parseConfigEntities(diffLines, cfg);
            if (entities.isEmpty()) {
                // whole-file / unrecognized change -> class-level for all consumers
                classOnly.addAll(configConsumersFor(cfg));
            } else {
                boolean anyResolved = false;
                for (ConfigEntity e : entities) {
                    List<ClassMethod> cms = CONFIG_ENTITY_CONSUMERS.get(e.kind);
                    if (cms == null || cms.isEmpty()) {
                        classOnly.addAll(configConsumersFor(cfg));
                        continue;
                    }
                    anyResolved = true;
                    for (ClassMethod cm : cms) {
                        if (cm.method == null || classesDir == null) {
                            classOnly.add(cm.cls);
                        } else {
                            int[] lr = methodLines(classesDir, cm.cls, cm.method);
                            if (lr == null) classOnly.add(cm.cls);
                            else methodLinesMap.computeIfAbsent(cm.cls, k -> new TreeSet<>())
                                    .addAll(linesRange(lr[0], lr[1]));
                        }
                    }
                }
                if (!anyResolved) classOnly.addAll(configConsumersFor(cfg));
            }
        }

        Set<String> candidateClasses = new TreeSet<>();
        candidateClasses.addAll(javaChanged.keySet());
        candidateClasses.addAll(methodLinesMap.keySet());
        candidateClasses.addAll(classOnly);
        if (candidateClasses.isEmpty()) {
            // CSV mode is a machine interface: print NOTHING (not even to stderr —
            // callers treat stderr as a tool failure). A silent, empty result is the
            // correct answer when nothing changed.
            if (!opts.containsKey("csv")) {
                System.out.println("refine: no changed .java files or recognized config changes detected in diff");
            }
            return;
        }

        Class.forName("org.sqlite.JDBC");
        Set<String> candidates = new TreeSet<>();
        Set<String> inScope = new TreeSet<>();
        Map<String, Set<String>> touchedMethods = new HashMap<>();
        boolean fellBack = false;
        Set<String> configClasses = new TreeSet<>();
        configClasses.addAll(methodLinesMap.keySet());
        configClasses.addAll(classOnly);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            requireCurrentFormat(c, db);
            Index idx = new Index(c);
            if (withModule) modules = idx.modules();
            // Coverage now lives inside the index (cov_data), so refinement no longer needs
            // the raw per-test .exec files or a compiled-classes directory to narrow.
            boolean haveCoverage = idx.tables().contains("cov_data");
            for (String fqcn : candidateClasses) {
                boolean isCfg = configClasses.contains(fqcn);
                // config changes: prefer DIRECT coverage so we don't explode via the
                // transitive reference closure; fall back to the full closure when
                // nothing is directly covered.
                Set<String> ts = idx.impacted(topLevel(fqcn), isCfg);
                if (isCfg && ts.isEmpty()) ts = idx.impacted(topLevel(fqcn), false);
                candidates.addAll(ts);
            }

            if (!haveCoverage) {
            // No per-test exec / compiled classes: degrade to class-level union (same set as
            // `impacted --configfile`), never a false negative vs the class-level impact.
            if (opts.containsKey("csv")) {
                for (String t : candidates) printTest(t, modules, withModule, "");
                return;
            }
            System.out.println("refine: " + candidateClasses.size() + " changed classes, "
                    + candidates.size() + " tests (class-level union; no per-test coverage available)");
            System.out.println("Changed classes: " + candidateClasses);
            if (!methodLinesMap.isEmpty()) {
                System.out.println("Resolved consumer method line ranges (rebuild the index with per-test line coverage to narrow):");
                methodLinesMap.forEach((k, v) -> {
                    int lo = Collections.min(v), hi = Collections.max(v);
                    System.out.println("  " + k + " [" + lo + "-" + hi + "] (" + v.size() + " lines)");
                });
            }
            System.out.println("Tests to re-run (" + candidates.size() + "):");
            if (candidates.isEmpty()) System.out.println("  (none)");
            else for (String t : candidates) printTest(t, modules, withModule, "  ");
            return;
        }

            for (String test : candidates) {
                boolean hit = false;
                for (String fqcn : javaChanged.keySet()) {
                    Set<String> ms = hitsMethods(idx, classesDir, test, topLevel(fqcn), javaChanged.get(fqcn));
                    if (ms != null) {
                        hit = true;
                        if (!ms.isEmpty())
                            touchedMethods.computeIfAbsent(test, k -> new TreeSet<>()).addAll(ms);
                    }
                }
                // class-level config consumers: candidate already came from direct coverage -> include
                if (!classOnly.isEmpty()) hit = true;
                for (String fqcn : methodLinesMap.keySet()) {
                    Set<String> ms = hitsMethods(idx, classesDir, test, topLevel(fqcn), methodLinesMap.get(fqcn));
                    if (ms != null) {
                        hit = true;
                        if (!ms.isEmpty())
                            touchedMethods.computeIfAbsent(test, k -> new TreeSet<>()).addAll(ms);
                    }
                }
                if (hit) inScope.add(test);
            }

            // Fallback only when line-level narrowing dropped EVERY candidate: revert to
            // the class-level union so a stale/missing coverage blob cannot turn into
            // "0 tests to re-run". This is a floor, not a soundness guarantee: a non-empty
            // narrowed subset can still omit a class-level test that a semantics-modifying
            // change would break (G4).
            if (haveCoverage && inScope.isEmpty() && !candidates.isEmpty()) {
                inScope.addAll(candidates);
                fellBack = true;
            }
        }

        if (opts.containsKey("csv")) {
            for (String t : inScope) printTest(t, modules, withModule, "");
            return;
        }
        if (fellBack) {
            System.out.println("refine: no candidate covered the changed lines (index may be stale for "
                    + candidateClasses + "), fell back to the " + candidates.size()
                    + " class-level impacted tests");
        } else {
            System.out.println("refine: " + candidates.size() + " tests at class-level impact, "
                    + inScope.size() + " tests actually cover changed lines/methods");
        }
        System.out.println("Changed classes: " + candidateClasses);
        System.out.println("Tests to re-run (" + inScope.size() + "):");
        if (inScope.isEmpty()) System.out.println("  (none)");
        else for (String t : inScope) {
            Set<String> m = touchedMethods.get(t);
            if (withModule) {
                List<String> owners = modules.get(ownerClassOf(t));
                if (owners == null || owners.isEmpty()) {
                    System.out.println("  -\t" + t + (m != null && !m.isEmpty() ? "  -> " + m : ""));
                } else {
                    for (String mod : owners) {
                        System.out.println("  " + mod + "\t" + t
                                + (m != null && !m.isEmpty() ? "  -> " + m : ""));
                    }
                }
            } else {
                System.out.println("  " + t + (m != null && !m.isEmpty() ? "  -> " + m : ""));
            }
        }
    }

    private static final class RefineHit {
        boolean hit;
        Set<String> methods = new TreeSet<>();
    }

    private static RefineHit coversChangedLines(Path perTest, Path classesDir,
                                                String test, String fqcn, Set<Integer> changedLines) throws IOException {
        RefineHit rh = new RefineHit();
        Path exec = perTest.resolve(test + ".exec");
        if (!Files.exists(exec) || Files.size(exec) == 0) return rh;
        Path classFile = classesDir.resolve(fqcn.replace('.', File.separatorChar) + ".class");
        if (!Files.exists(classFile)) return rh;
        try {
            byte[] bytes = Files.readAllBytes(classFile);
            String internalName = new ClassReader(bytes).getClassName();
            ExecFileLoader loader = new ExecFileLoader();
            loader.load(exec.toFile());
            ExecutionDataStore dataStore = loader.getExecutionDataStore();
            ICoverageVisitor visitor = cov -> {
                if (!cov.getName().equals(internalName)) return;
                for (IMethodCoverage m : cov.getMethods()) {
                    int a = m.getFirstLine(), b = m.getLastLine();
                    if (a < 0 || b < 0) continue;
                    boolean changed = false, covered = false;
                    for (int l = a; l <= b; l++) {
                        if (!changedLines.contains(l)) continue;
                        changed = true;
                        ILine ctr = m.getLine(l);
                        if (ctr != null && ctr.getStatus() != ICounter.EMPTY) covered = true;
                    }
                    if (changed && covered) {
                        rh.hit = true;
                        rh.methods.add(m.getName());
                    }
                }
            };
            Analyzer analyzer = new Analyzer(dataStore, visitor);
            analyzer.analyzeClass(bytes, internalName);
        } catch (Exception ignored) {
            // cannot analyze this class/test; treat as not covering
        }
        return rh;
    }

    private static List<String> gitDiff(String base, String head) throws Exception {
        List<String> out = new ArrayList<>();
        ProcessBuilder pb = new ProcessBuilder("git", "diff", "--no-color", base, head);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        try (var r = new java.io.BufferedReader(
                new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) out.add(line);
        }
        p.waitFor();
        return out;
    }

    private static Map<String, Set<Integer>> parseDiff(List<String> lines) {
        Map<String, Set<Integer>> changed = new HashMap<>();
        String cur = null;
        Pattern hunk = Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@");
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.startsWith("+++ ")) {
                String p = line.substring(4).strip();
                if (p.equals("/dev/null")) { cur = null; continue; }
                if (p.startsWith("b/")) p = p.substring(2);
                cur = p;
            } else if (line.startsWith("@@")) {
                if (cur == null) continue;
                Matcher m = hunk.matcher(line);
                if (!m.find()) continue;
                int newLine = Integer.parseInt(m.group(1));
                int j = i + 1;
                while (j < lines.size()) {
                    String b = lines.get(j);
                    if (b.startsWith("@@") || b.startsWith("+++ ") || b.startsWith("--- ")) break;
                    if (b.startsWith("+") && !b.startsWith("+++")) {
                        changed.computeIfAbsent(cur, k -> new HashSet<>()).add(newLine);
                        newLine++;
                    } else if (b.startsWith("-")) {
                        // old line only
                    } else {
                        newLine++; // context line
                    }
                    j++;
                }
                i = j - 1;
            }
        }
        // keep only .java files mapped to an fqcn
        Map<String, Set<Integer>> javaChanged = new HashMap<>();
        for (Map.Entry<String, Set<Integer>> e : changed.entrySet()) {
            String fqcn = pathToFqcn(e.getKey());
            if (fqcn != null) javaChanged.put(fqcn, e.getValue());
        }
        return javaChanged;
    }

    // config-change-aware refinement helpers (item B)

    private static Set<String> configConsumersFor(String cfg) {
        Set<String> s = new TreeSet<>();
        String n = Paths.get(cfg.replace('\\', '/')).getFileName().toString();
        String[] classes = CONFIG_CONSUMERS_BY_BASENAME.get(n);
        if (classes != null) {
            for (String cls : classes) s.add(cls);
        } else if (cfg.replace('\\', '/').contains("/config/registries/")) {
            for (String cls : REGISTRY_CONSUMERS) s.add(cls);
        }
        return s;
    }

    /**
     * Extract changed config entities (field name, form name, name-map entity-type, step id,
     * registry dc-schema/element/qualifier) from the diff hunk of the given config file. Returns
     * an empty set for a whole-file add/delete or when no recognizable entity is touched -> caller
     * falls back to class-level. A single <field> value may be a comma-separated list; each entry
     * becomes its own FIELD entity (covers both dot and list notations).
     */
    private static Set<ConfigEntity> parseConfigEntities(List<String> lines, String cfgPath) {
        Set<ConfigEntity> ents = new TreeSet<>((a, b) -> {
            int c = a.kind.compareTo(b.kind);
            return c != 0 ? c : a.value.compareTo(b.value);
        });
        String want = Paths.get(cfgPath.replace('\\', '/')).getFileName().toString();
        boolean inCfg = false;
        Pattern field = Pattern.compile("<field\\b[^>]*\\bname=\"([^\"]+)\"");
        Pattern form = Pattern.compile("<form\\b[^>]*\\bname=\"([^\"]+)\"");
        Pattern namemap = Pattern.compile("<name-map\\b[^>]*\\bcollection-entity-type=\"([^\"]+)\"[^>]*\\bsubmission-name=\"([^\"]+)\"");
        Pattern namemap2 = Pattern.compile("<name-map\\b[^>]*\\bsubmission-name=\"([^\"]+)\"[^>]*\\bcollection-entity-type=\"([^\"]+)\"");
        Pattern step = Pattern.compile("<(?:step|step-definition)\\b[^>]*\\bid=\"([^\"]+)\"");
        Pattern schema = Pattern.compile("<dc-schema>([^<]+)</dc-schema>");
        Pattern element = Pattern.compile("<dc-element>([^<]+)</dc-element>");
        Pattern qualifier = Pattern.compile("<dc-qualifier>([^<]+)</dc-qualifier>");
        for (String line : lines) {
            if (line.startsWith("+++ ")) {
                String p = line.substring(4).strip();
                if (p.equals("/dev/null")) { inCfg = false; continue; }
                if (p.startsWith("b/")) p = p.substring(2);
                inCfg = Paths.get(p.replace('\\', '/')).getFileName().toString().equals(want);
            } else if (inCfg && (line.startsWith("@@") || line.startsWith("+") || line.startsWith(" "))) {
                String content = line.length() > 1 ? line.substring(1) : "";
                Matcher m;
                if ((m = field.matcher(content)).find()) {
                    for (String f : m.group(1).split(",")) {
                        String t = f.trim();
                        if (!t.isEmpty()) ents.add(new ConfigEntity(CfgKind.FIELD, t));
                    }
                }
                if ((m = form.matcher(content)).find()) ents.add(new ConfigEntity(CfgKind.FORM, m.group(1)));
                if ((m = namemap.matcher(content)).find()) ents.add(new ConfigEntity(CfgKind.NAMEMAP, m.group(1)));
                else if ((m = namemap2.matcher(content)).find()) ents.add(new ConfigEntity(CfgKind.NAMEMAP, m.group(2)));
                if ((m = step.matcher(content)).find()) ents.add(new ConfigEntity(CfgKind.STEP, m.group(1)));
                if ((m = schema.matcher(content)).find()) ents.add(new ConfigEntity(CfgKind.METADATA, m.group(1).trim()));
                if ((m = element.matcher(content)).find()) ents.add(new ConfigEntity(CfgKind.METADATA, m.group(1).trim()));
                if ((m = qualifier.matcher(content)).find()) ents.add(new ConfigEntity(CfgKind.METADATA, m.group(1).trim()));
            }
        }
        return ents;
    }

    private static int[] methodLines(Path classesDir, String fqcn, String method) {
        Path cf = classesDir.resolve(fqcn.replace('.', '/') + ".class");
        if (!Files.exists(cf)) return null;
        try {
            byte[] b = Files.readAllBytes(cf);
            ClassReader r = new ClassReader(b);
            int[] res = {-1, -1};
            r.accept(new ClassVisitor(Opcodes.ASM9) {
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    if (!name.equals(method)) return null;
                    return new MethodVisitor(Opcodes.ASM9) {
                        public void visitLineNumber(int ln, Label label) {
                            if (res[0] < 0) res[0] = ln;
                            if (ln > res[1]) res[1] = ln;
                        }
                    };
                }
            }, 0);
            return res[0] < 0 ? null : res;
        } catch (Exception e) {
            return null;
        }
    }

    private static Set<Integer> linesRange(int a, int b) {
        Set<Integer> s = new TreeSet<>();
        for (int l = a; l <= b; l++) s.add(l);
        return s;
    }

    /**
     * Does {@code test} cover any of {@code changedLines} in {@code cls}?
     *
     * @return the methods of {@code cls} containing those lines, or null when the test
     *         does not cover any changed line (i.e. it can be dropped from the run).
     */
    private static Set<String> hitsMethods(Index idx, Path classesDir, String test,
                                           String cls, Set<Integer> changedLines) throws SQLException {
        if (changedLines == null || changedLines.isEmpty()) return null;
        Set<Integer> covered = idx.lines(cls).get(test);
        if (covered == null) return null;
        // Empty set = class-level marker from `build`: the test executed a
        // project class outside its module's analyzed universe, so line detail
        // is unknown, not absent. Keeping the test is the only non-narrowing
        // answer; dropping it would lose cross-module impact.
        if (covered.isEmpty()) return Set.of();
        boolean hit = false;
        for (int l : changedLines) {
            if (covered.contains(l)) { hit = true; break; }
        }
        if (!hit) return null;
        return classesDir == null ? Set.of() : methodNamesFor(classesDir, cls, changedLines);
    }

    /** Names of the methods of {@code cls} whose line range contains any of {@code lines}. */
    private static Set<String> methodNamesFor(Path classesDir, String fqcn, Set<Integer> lines) {
        Set<String> out = new TreeSet<>();
        Path cf = classesDir.resolve(fqcn.replace('.', '/') + ".class");
        if (!Files.exists(cf)) return out;
        try {
            byte[] b = Files.readAllBytes(cf);
            new ClassReader(b).accept(new ClassVisitor(Opcodes.ASM9) {
                public MethodVisitor visitMethod(int access, String name, String desc,
                                                 String sig, String[] ex) {
                    int[] r = {-1, -1};
                    return new MethodVisitor(Opcodes.ASM9) {
                        public void visitLineNumber(int ln, Label label) {
                            if (r[0] < 0) r[0] = ln;
                            if (ln > r[1]) r[1] = ln;
                        }
                        public void visitEnd() {
                            if (r[0] < 0) return;
                            for (int l : lines) {
                                if (l >= r[0] && l <= r[1]) { out.add(name); return; }
                            }
                        }
                    };
                }
            }, 0);
        } catch (Exception e) {
            return out;
        }
        return out;
    }

    // -------------------------------------------------------------- aggregate

    private static void aggregateCmd(Map<String, String> opts) throws Exception {
        List<Path> dbs = new ArrayList<>();
        for (Map.Entry<String, String> e : opts.entrySet()) {
            if (e.getKey().equals("db") || e.getKey().matches("db[2-9]|db[1-9][0-9]+")) {
                dbs.add(Paths.get(e.getValue()));
            }
        }
        if (dbs.isEmpty()) dbs.add(Paths.get(require(opts, "db")));
        Path out = Paths.get(require(opts, "out"));
        Files.createDirectories(out.getParent());
        // Optional: compiled test-class roots. When supplied, test keys whose
        // class no longer exists are pruned before they are written (G6 / H4),
        // so a renamed/deleted test cannot survive a merge-patch union forever.
        // Callers must only pass dirs for a fully compiled reactor, otherwise a
        // not-rebuilt module's live tests would be dropped (under-selection).
        List<Path> testClassDirs = new ArrayList<>();
        if (opts.containsKey("test-classes")) {
            for (String d : opts.get("test-classes").split(File.pathSeparator)) {
                if (!d.isEmpty()) testClassDirs.add(Paths.get(d));
            }
        }

        Map<String, Set<String>> refs = new HashMap<>();
        // Edge kinds are carried through the merge: "annotation" marks an edge
        // that came from a Spring annotation attribute, and losing it here
        // would make the aggregated index indistinguishable from bytecode-only
        // references. The impact closure ignores kinds.
        Map<String, String> refKinds = new HashMap<>();
        // Deduped: when merging shards of the *same* module, the module-level
        // static/config rows are repeated in every partial index, so they must
        // collapse here. class_refs dedups via the map, coverage is merged one
        // class at a time below, and property_impact is recomputed from the
        // merged coverage instead of being carried over row by row.
        Set<List<String>> propRefs = new LinkedHashSet<>();
        Set<List<String>> beanRefs = new LinkedHashSet<>();
        Set<List<String>> configKeys = new LinkedHashSet<>();
        Set<List<String>> beanDecls = new LinkedHashSet<>();
        Set<List<String>> configConsumers = new LinkedHashSet<>();
        Set<List<String>> reflectionSites = new LinkedHashSet<>();
        // Module identity (test class -> module) is optional input metadata:
        // shards built before test_modules existed contribute none, and the
        // output keeps the table only when at least one input had it.
        Set<List<String>> testModules = new LinkedHashSet<>();
        boolean anyModules = false;
        boolean anyReflection = false;

        Class.forName("org.sqlite.JDBC");

        // Source connections stay open for both passes: pass B re-queries them
        // once per class, and reconnecting per (class x shard) would dominate.
        List<Connection> src = new ArrayList<>();
        List<Map<Integer, String>> localNames = new ArrayList<>();
        Set<String> allTests = new TreeSet<>();
        Set<String> allClasses = new TreeSet<>();
        Map<String, Set<String>> propImpact = new HashMap<>();
        int nClasses = 0;
        Set<String> inputCommits = new TreeSet<>();
        try {
            // ---- pass A: static/config rows, plus the global test/class vocabulary
            String expectedVersion = null;
            for (Path db : dbs) {
                requireExistingIndex(db);
                Connection sc = DriverManager.getConnection("jdbc:sqlite:" + db);
                src.add(sc);
                // Every input must be in the current format, and all inputs must
                // agree: merging a legacy or mismatched index would silently mix
                // incompatible coverage semantics.
                String ver = metaValue(sc, "format_version");
                String token = ver == null ? "legacy (no meta.format_version)" : "format_version=" + ver;
                if (expectedVersion == null) {
                    expectedVersion = token;
                } else if (!expectedVersion.equals(token)) {
                    System.err.println("aggregate: refusing to merge indexes with mixed formats: "
                            + expectedVersion + " vs " + token + " (" + db + ")");
                    System.exit(3);
                }
                if (!String.valueOf(FORMAT_VERSION).equals(ver)) {
                    System.err.println("aggregate: index " + db + " is " + token
                            + ", this tool supports format_version=" + FORMAT_VERSION
                            + " - rebuild it with the current tool");
                    System.exit(3);
                }
                inputCommits.add(normalizeSourceCommit(metaValue(sc, "source_commit")));
                for (String[] r : readDb(sc, "SELECT from_c, to_c, kind FROM class_refs")) {
                    refs.computeIfAbsent(r[0], k -> new HashSet<>()).add(r[1]);
                    String key = r[0] + "\t" + r[1];
                    String kind = r.length > 2 && r[2] != null && !r[2].isEmpty() ? r[2] : "reference";
                    refKinds.merge(key, kind,
                            (a, b) -> "annotation".equals(a) || "annotation".equals(b) ? "annotation" : a);
                }
                for (String[] r : readDb(sc, "SELECT from_c, key, kind FROM property_refs")) propRefs.add(Arrays.asList(r));
                for (String[] r : readDb(sc, "SELECT from_c, ref, kind FROM bean_refs")) beanRefs.add(Arrays.asList(r));
                for (String[] r : readDb(sc, "SELECT file, key FROM config_keys")) configKeys.add(Arrays.asList(r));
                for (String[] r : readDb(sc, "SELECT file, bean_type, bean_id FROM bean_decls")) beanDecls.add(Arrays.asList(r));
                for (String[] r : readDb(sc, "SELECT file, class FROM config_consumers")) configConsumers.add(Arrays.asList(r));
                if (hasTable(sc, "reflection_sites")) {
                    anyReflection = true;
                    for (String[] r : readDb(sc, "SELECT owner, kind, target FROM reflection_sites"))
                        reflectionSites.add(Arrays.asList(r));
                }
                if (hasTable(sc, "test_modules")) {
                    anyModules = true;
                    for (String[] r : readDb(sc, "SELECT test, module FROM test_modules"))
                        testModules.add(Arrays.asList(r));
                }
                Map<Integer, String> ln = new HashMap<>();
                localNames.add(ln);
                if (!hasTable(sc, "cov_data")) continue;
                for (String[] r : readDb(sc, "SELECT id, name FROM cov_test")) {
                    ln.put(Integer.parseInt(r[0]), r[1]);
                    allTests.add(r[1]);
                }
                for (String[] r : readDb(sc, "SELECT name FROM cov_class")) allClasses.add(r[0]);
            }

            // G6 / H4: drop test keys whose class is absent from the compiled
            // test-classes of the current tree. No-op when no dirs were supplied
            // (e.g. a narrowed merge-patch run where not every module was rebuilt).
            Set<String> validTests = compiledClasses(testClassRoots(testClassDirs));
            if (!validTests.isEmpty()) {
                int before = allTests.size();
                allTests.removeIf(t -> !validTests.contains(testClassOf(t)));
                int dropped = before - allTests.size();
                if (dropped > 0) {
                    System.out.println("aggregate: pruned " + dropped
                            + " stale test key(s) with no compiled class");
                }
                // Module identity follows the same pruning: a class that no
                // longer compiles must not survive in test_modules either.
                Set<String> liveClasses = new HashSet<>();
                for (String t : allTests) liveClasses.add(ownerClassOf(t));
                testModules.removeIf(r -> !liveClasses.contains(r.get(0)));
            }

            // global test ids, assigned in name order so per-class deltas stay >= 0
            Map<String, Integer> gTestIds = new HashMap<>();
            int nextId = 0;
            for (String t : allTests) gTestIds.put(t, nextId++);

            // property key -> every class whose change impacts that key. This is the
            // reverse reference closure of the classes that read the key, which is
            // exactly what the old precomputed `impact` table gave us.
            Map<String, Set<String>> predsOf = new HashMap<>();
            for (Map.Entry<String, Set<String>> e : refs.entrySet())
                for (String to : e.getValue()) predsOf.computeIfAbsent(to, k -> new HashSet<>()).add(e.getKey());
            Set<String> keys = new TreeSet<>();
            for (List<String> pr : propRefs) keys.add(pr.get(1));
            Map<String, Set<String>> closureKeys = new HashMap<>();
            for (String k : keys) {
                Deque<String> stack = new ArrayDeque<>();
                for (List<String> pr : propRefs)
                    if (pr.get(1).equals(k)) stack.push(topLevel(pr.get(0)));
                Set<String> seen = new HashSet<>();
                while (!stack.isEmpty()) {
                    String n = stack.pop();
                    if (!seen.add(n)) continue;
                    closureKeys.computeIfAbsent(n, x -> new HashSet<>()).add(k);
                    for (String m : predsOf.getOrDefault(n, Set.of()))
                        if (!seen.contains(m)) stack.push(m);
                }
            }

            // Provenance: only a single common input commit is trustworthy.
            // Disagreeing inputs - including a known commit next to an input
            // without provenance ("unknown") - are recorded as "mixed" rather
            // than picking one arbitrarily.
            String sourceCommit = inputCommits.size() == 1
                    ? inputCommits.iterator().next()
                    : SOURCE_MIXED;

            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + out)) {
                c.setAutoCommit(false);
                String[] drops = {"class_refs", "test_covers", "impact", "cov_test", "cov_class", "cov_data",
                        "property_refs", "bean_refs", "config_keys", "bean_decls", "property_impact",
                        "config_consumers", "reflection_sites", "test_modules", "meta"};
                for (String t : drops) c.createStatement().execute("DROP TABLE IF EXISTS " + t);
                c.createStatement().execute("CREATE TABLE class_refs(from_c TEXT, to_c TEXT, kind TEXT)");
                c.createStatement().execute("CREATE TABLE cov_test(id INTEGER PRIMARY KEY, name TEXT)");
                c.createStatement().execute("CREATE TABLE cov_class(id INTEGER PRIMARY KEY, name TEXT)");
                c.createStatement().execute("CREATE TABLE cov_data(class_id INTEGER PRIMARY KEY, blob BLOB)");
                c.createStatement().execute("CREATE TABLE property_refs(from_c TEXT, key TEXT, kind TEXT)");
                c.createStatement().execute("CREATE TABLE bean_refs(from_c TEXT, ref TEXT, kind TEXT)");
                c.createStatement().execute("CREATE TABLE config_keys(file TEXT, key TEXT)");
                c.createStatement().execute("CREATE TABLE bean_decls(file TEXT, bean_type TEXT, bean_id TEXT)");
                c.createStatement().execute("CREATE TABLE property_impact(key TEXT, test TEXT)");
            c.createStatement().execute("CREATE TABLE config_consumers(file TEXT, class TEXT)");
            // Reflection sites: the phase-0 fail-closed safety net. Only created
            // when the reflection pass actually ran, so a baseline index that
            // predates it is detectable by `reflection-resolve` (exit 3).
            if (anyReflection) {
                c.createStatement().execute(
                        "CREATE TABLE reflection_sites(owner TEXT, kind TEXT, target TEXT)");
            }
            if (anyModules) {
                c.createStatement().execute(
                        "CREATE TABLE test_modules(test TEXT, module TEXT)");
            }
            c.createStatement().execute("CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT)");
                try (PreparedStatement ps1 = c.prepareStatement("INSERT INTO class_refs VALUES (?,?,?)");
                     PreparedStatement ps2 = c.prepareStatement("INSERT INTO cov_test VALUES (?,?)");
                     PreparedStatement ps3 = c.prepareStatement("INSERT INTO cov_class VALUES (?,?)");
                     PreparedStatement ps4 = c.prepareStatement("INSERT INTO cov_data VALUES (?,?)");
                     PreparedStatement ps5 = c.prepareStatement("INSERT INTO property_refs VALUES (?,?,?)");
                     PreparedStatement ps6 = c.prepareStatement("INSERT INTO bean_refs VALUES (?,?,?)");
                     PreparedStatement ps7 = c.prepareStatement("INSERT INTO config_keys VALUES (?,?)");
                     PreparedStatement ps8 = c.prepareStatement("INSERT INTO bean_decls VALUES (?,?,?)");
                     PreparedStatement ps9 = c.prepareStatement("INSERT INTO property_impact VALUES (?,?)");
                     PreparedStatement ps10 = c.prepareStatement("INSERT INTO config_consumers VALUES (?,?)")) {
                    for (Map.Entry<String, Set<String>> e : refs.entrySet())
                        for (String to : e.getValue()) { ps1.setString(1, e.getKey()); ps1.setString(2, to); ps1.setString(3, refKinds.getOrDefault(e.getKey() + "\t" + to, "reference")); ps1.addBatch(); }
                    for (Map.Entry<String, Integer> e : gTestIds.entrySet()) { ps2.setInt(1, e.getValue()); ps2.setString(2, e.getKey()); ps2.addBatch(); }
                    for (List<String> r : propRefs) { ps5.setString(1, r.get(0)); ps5.setString(2, r.get(1)); ps5.setString(3, r.get(2)); ps5.addBatch(); }
                    for (List<String> r : beanRefs) { ps6.setString(1, r.get(0)); ps6.setString(2, r.get(1)); ps6.setString(3, r.get(2)); ps6.addBatch(); }
                    for (List<String> r : configKeys) { ps7.setString(1, r.get(0)); ps7.setString(2, r.get(1)); ps7.addBatch(); }
                    for (List<String> r : beanDecls) { ps8.setString(1, r.get(0)); ps8.setString(2, r.get(1)); ps8.setString(3, r.size() > 2 ? r.get(2) : ""); ps8.addBatch(); }
                    for (List<String> r : configConsumers) { ps10.setString(1, r.get(0)); ps10.setString(2, r.get(1)); ps10.addBatch(); }

                    // ---- pass B: merge coverage one class at a time, so peak memory
                    //      stays bounded by the largest single class rather than by the
                    //      whole index (decoding everything at once is ~6 GB of ints).
                    int cid = 0;
                    for (String cls : allClasses) {
                        Map<String, Set<Integer>> merged = new HashMap<>();
                        for (int i = 0; i < src.size(); i++) {
                            if (localNames.get(i).isEmpty()) continue;
                            byte[] raw = null;
                            try (PreparedStatement ps = src.get(i).prepareStatement(
                                    "SELECT d.blob FROM cov_data d JOIN cov_class k ON k.id = d.class_id WHERE k.name = ?")) {
                                ps.setString(1, cls);
                                try (ResultSet rs = ps.executeQuery()) {
                                    if (rs.next()) raw = rs.getBytes(1);
                                }
                            }
                            if (raw != null) decodeRaw(raw, localNames.get(i), merged);
                        }
                        if (merged.isEmpty()) continue;
                        ps3.setInt(1, cid);
                        ps3.setString(2, cls);
                        ps3.addBatch();
                        ps4.setInt(1, cid);
                        ps4.setBytes(2, encodeCoverage(merged, gTestIds));
                        ps4.addBatch();
                        cid++;
                        Set<String> ks = closureKeys.get(cls);
                        if (ks != null) {
                            // Only carry tests that survived pruning: a pruned
                            // name has no cov_test row, so it must not leak into
                            // property_impact either (else `impacted --property`
                            // would re-emit a class that no longer exists).
                            Set<String> live = new HashSet<>();
                            for (String t : merged.keySet())
                                if (gTestIds.containsKey(t)) live.add(t);
                            if (!live.isEmpty())
                                for (String k : ks)
                                    propImpact.computeIfAbsent(k, x -> new HashSet<>()).addAll(live);
                        }
                    }
                    nClasses = cid;
                    for (Map.Entry<String, Set<String>> e : propImpact.entrySet())
                        for (String t : e.getValue()) { ps9.setString(1, e.getKey()); ps9.setString(2, t); ps9.addBatch(); }

                    ps1.executeBatch(); ps2.executeBatch(); ps3.executeBatch(); ps4.executeBatch();
                    ps5.executeBatch(); ps6.executeBatch(); ps7.executeBatch();
                    ps8.executeBatch(); ps9.executeBatch(); ps10.executeBatch();
                    if (anyReflection) {
                        try (PreparedStatement ps11 = c.prepareStatement(
                                "INSERT INTO reflection_sites VALUES (?,?,?)")) {
                            for (List<String> r : reflectionSites) {
                                ps11.setString(1, r.size() > 0 ? r.get(0) : "");
                                ps11.setString(2, r.size() > 1 ? r.get(1) : "");
                                ps11.setString(3, r.size() > 2 ? r.get(2) : "");
                                ps11.addBatch();
                            }
                            ps11.executeBatch();
                        }
                    }
                    if (anyModules) {
                        try (PreparedStatement psM = c.prepareStatement(
                                "INSERT INTO test_modules VALUES (?,?)")) {
                            for (List<String> r : testModules) {
                                psM.setString(1, r.get(0));
                                psM.setString(2, r.get(1));
                                psM.addBatch();
                            }
                            psM.executeBatch();
                        }
                    }
                }
                writeMeta(c, sourceCommit, anyReflection);
                c.commit();
            }
        } finally {
            for (Connection sc : src) {
                try { sc.close(); } catch (Exception ignored) { }
            }
        }
        System.out.println("aggregate: " + dbs.size() + " module indexes -> " + out
                + " (" + nClasses + " classes with coverage, " + allTests.size() + " tests, "
                + propImpact.size() + " impacted properties)");
    }

    private static List<String[]> readDb(Connection c, String sql) throws Exception {
        List<String[]> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                String[] row = new String[n];
                for (int i = 0; i < n; i++) row[i] = rs.getString(i + 1);
                out.add(row);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- validate

    private static void validateCmd(Map<String, String> opts) throws Exception {
        String moduleArg = opts.get("module");
        Path perTest = Paths.get(opts.getOrDefault("per-test",
                moduleArg != null ? Paths.get(moduleArg).resolve("target/per-test").toString()
                                  : "target/per-test"));
        Path db = Paths.get(opts.getOrDefault("db",
                moduleArg != null ? Paths.get(moduleArg).resolve("target/test-graph/impact-index.sqlite").toString()
                                  : "impact-index.sqlite"));

        // 1) at least one non-empty per-test exec
        long execCount = 0;
        if (Files.exists(perTest)) {
            try (var stream = Files.walk(perTest)) {
                execCount = stream.filter(f -> f.toString().endsWith(".exec") && sizeOf(f) > 0).count();
            }
        }
        if (execCount == 0) {
            System.out.println("warn: no per-test .exec files in " + perTest
                    + " (ok for a merged root index; skipping exec check)");
        }

        Class.forName("org.sqlite.JDBC");
        requireExistingIndex(db);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            requireCurrentFormat(c, db);
            Index idx = new Index(c);
            long nTests = count(c, "SELECT COUNT(*) FROM cov_test");
            long nClasses = count(c, "SELECT COUNT(*) FROM cov_class");
            long nBlobs = count(c, "SELECT COUNT(*) FROM cov_data");
            if (nTests == 0) fail("cov_test is empty");
            if (nClasses == 0) fail("cov_class is empty");
            if (nBlobs == 0) fail("cov_data is empty");

            // round-trip: decode a stored blob, then confirm the test it names is
            // reported as impacted by that same class. This exercises exactly the
            // two calls refine() depends on.
            String cls = null, tst = null;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT name FROM cov_class ORDER BY id LIMIT 1");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) cls = rs.getString(1);
            }
            if (cls != null) {
                Map<String, Set<Integer>> lines = idx.lines(cls);
                if (!lines.isEmpty()) tst = lines.keySet().iterator().next();
            }
            if (cls == null || tst == null) fail("no decodable coverage in cov_data");
            if (!idx.impacted(cls, false).contains(tst))
                fail("Round-trip failed for class=" + cls + " test=" + tst);

            long edges = count(c, "SELECT COUNT(*) FROM class_refs");
            long propRefs = count(c, "SELECT COUNT(*) FROM property_refs");
            long beanRefs = count(c, "SELECT COUNT(*) FROM bean_refs");
            long configKeys = count(c, "SELECT COUNT(*) FROM config_keys");
            long beanDecls = count(c, "SELECT COUNT(*) FROM bean_decls");
            long propImpacts = count(c, "SELECT COUNT(*) FROM property_impact");

            if (propRefs == 0) fail("property_refs is empty");
            if (configKeys == 0) fail("config_keys is empty");
            if (beanDecls == 0) fail("bean_decls is empty");

            System.out.println("validate OK: " + execCount + " exec files, " + nTests
                    + " tests, " + nClasses + " classes with coverage, " + nBlobs
                    + " blobs, " + edges + " edges");
            System.out.println("  config: " + propRefs + " property refs, " + beanRefs
                    + " bean refs, " + configKeys + " config keys, " + beanDecls
                    + " bean decls, " + propImpacts + " property_impact rows");
        }
    }

    private static long count(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    // ----------------------------------------------------------------- helpers

    private static String classFileToFqcn(Path file, Path root) {
        String p = root.relativize(file).toString();
        if (p.endsWith(".class")) p = p.substring(0, p.length() - 6);
        return p.replace(File.separatorChar, '.').replace('/', '.');
    }

    private static String internalToFqcn(String internal) {
        return internal.replace('/', '.');
    }

    private static String javaSourceToFqcn(Path file) {
        String s = file.toString();
        String markerMain = "src" + File.separator + "main" + File.separator + "java";
        String markerTest = "src" + File.separator + "test" + File.separator + "java";
        int i = s.indexOf(markerMain);
        if (i >= 0) return toFqcn(s.substring(i + markerMain.length() + 1));
        int j = s.indexOf(markerTest);
        if (j >= 0) return toFqcn(s.substring(j + markerTest.length() + 1));
        return null;
    }

    private static String pathToFqcn(String path) {
        String s = Paths.get(path).toString();
        String markerMain = "src" + File.separator + "main" + File.separator + "java";
        String markerTest = "src" + File.separator + "test" + File.separator + "java";
        int i = s.indexOf(markerMain);
        if (i >= 0) return toFqcn(s.substring(i + markerMain.length() + 1));
        int j = s.indexOf(markerTest);
        if (j >= 0) return toFqcn(s.substring(j + markerTest.length() + 1));
        if (!s.endsWith(".java") && !s.contains(File.separator) && !s.contains("/")
                && s.contains(".")) return s; // already an fqcn (no path separators)
        return null;
    }

    private static String toFqcn(String rel) {
        if (rel.endsWith(".java")) rel = rel.substring(0, rel.length() - 5);
        return rel.replace(File.separatorChar, '.').replace('/', '.');
    }

    private static void writeTsv(Path file, List<String[]> rows) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String[] r : rows) {
            sb.append(String.join("\t", r)).append('\n');
        }
        Files.writeString(file, sb.toString());
    }

    private static List<String[]> readTsv(Path file) throws IOException {
        List<String[]> rows = new ArrayList<>();
        if (!Files.exists(file)) return rows;
        for (String line : Files.readAllLines(file)) {
            if (line.isEmpty()) continue;
            rows.add(line.split("\t", -1));
        }
        return rows;
    }

    private static long sizeOf(Path p) {
        try { return Files.size(p); } catch (IOException e) { return 0; }
    }

    private static void fail(String msg) {
        System.err.println("validate FAILED: " + msg);
        System.exit(1);
    }

    private static Map<String, String> parseArgs(String[] args, int from) {
        Map<String, String> m = new HashMap<>();
        for (int i = from; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--")) {
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    m.put(a.substring(2), args[++i]);
                } else {
                    m.put(a.substring(2), ""); // boolean flag
                }
            }
        }
        return m;
    }

    private static String require(Map<String, String> opts, String key) {
        String v = opts.get(key);
        if (v == null) {
            System.err.println("Missing required option: --" + key);
            System.exit(2);
        }
        return v;
    }

    private static void usage() {
        System.out.println("Usage: java TestGraph.java <cmd> [options]");
        System.out.println("  static      --module <dir> [--out edges.tsv]");
        System.out.println("  reflection  --module <dir> [--out reflection_sites.tsv]");
        System.out.println("  config      --module <dir> [--out dir] [--root <repo>]");
        System.out.println("  build       --module <dir> [--module-name <id>] [--per-test dir] [--edges file] [--config dir] [--db file] [--source-commit <sha>]");
        System.out.println("  impacted    --db <file> (--file <src|fqcn> | --property <key> |");
        System.out.println("                          --configfile <path> | --bean <type|id> | --beanfile <path>)");
        System.out.println("                          [--csv] [--with-module]");
        System.out.println("  refine      --db <file> (--diff <file|-> | --base <ref> [--head <ref>]) [--classes <dir>]");
        System.out.println("                          [--csv] [--with-module]   (module<TAB>test; module '-' when the index has none)");
        System.out.println("  validate    --module <dir> [--per-test dir] [--db file]");
        System.out.println("  reflection-resolve --db <file>   (reads changed FQCNs on stdin)");
        System.out.println("  aggregate   --out <file> --db <m1> [--db2 <m2> ...] [--test-classes <dirs>]");
        System.out.println("              (source_commit comes from the inputs; \"mixed\" when they disagree)");
        System.out.println("  exit codes  0 ok, 1 failure, 2 usage, 3 index unusable (unsupported format or missing reflection model) - force full");
    }

    private static final class Ref {
        final String to;
        final String kind;
        Ref(String to, String kind) { this.to = to; this.kind = kind; }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            usage();
            System.exit(2);
        }
        Map<String, String> opts = parseArgs(args, 1);
        switch (args[0]) {
            case "static":   staticCmd(opts); break;
            case "reflection": reflectionCmd(opts); break;
            case "reflection-resolve": reflectionResolveCmd(opts); break;
            case "config":   configCmd(opts); break;
            case "build":    buildCmd(opts); break;
            case "refine":   refineCmd(opts); break;
            case "impacted": impactedCmd(opts); break;
            case "validate": validateCmd(opts); break;
            case "aggregate": aggregateCmd(opts); break;
            default:
                usage();
                System.exit(2);
        }
    }
}
