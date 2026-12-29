package tools.jackson.module.blackbird;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.LoadableConstantEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.reflect.AccessFlag;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A module from {@link BlackbirdModule#withPrebakedCodecs()} reaches none of
 * the code that generates or defines classes, by the analysis below (a
 * native image's own analysis is not run here), and on the JVM loads no
 * ClassFile API class that plain Jackson does not.
 */
public class PrebakedReachabilityTest
{
    private static final String BB = "tools/jackson/module/blackbird/";

    /**
     * Rapid type analysis over Blackbird's classes, from the prebaked
     * factory (module discovery off: its provider is the run-time module)
     * and the internal classes that prebaked codecs extend and call. A call
     * on an instance reaches the implementations of the classes that
     * reachable code instantiates (and the default methods of the interfaces
     * its lambdas implement); an instantiated class's methods that code
     * outside Blackbird can call are reachable as callbacks.
     */
    @Test
    public void prebakedModuleReachesNoClassDefinition() throws Exception {
        Rta rta = new Rta(blackbirdClasses());
        rta.reachStatic(BB + "BlackbirdModule", "withPrebakedCodecs", "()L" + BB + "BlackbirdModule;");
        for (String name : rta.classes.keySet()) {
            if (name.startsWith(BB + "internal/") && !name.endsWith("/DiscoveredBlackbirdModule")
                    && !name.endsWith("/package-info")) {
                rta.instantiateAll(name);
            }
        }
        rta.run();
        assertTrue(rta.reachedMethod(BB + "codegen/WriterCodegen", "provide"), rta.summary());
        assertTrue(rta.reachedMethod(BB + "codegen/ReaderCodegen", "provide"), rta.summary());
        assertEquals(List.of(), rta.violations, rta.summary());
    }

    // The analysis above can fail: from the run-time module, it finds the definitions.
    @Test
    public void runtimeModuleReachesClassDefinition() throws Exception {
        Rta rta = new Rta(blackbirdClasses());
        rta.reach(new MRef(BB + "BlackbirdModule", "<init>", "()V"), null);
        rta.instantiate(BB + "BlackbirdModule");
        rta.run();
        String all = String.join("\n", rta.violations);
        assertTrue(all.contains("defineHiddenClassWithClassData"), all);
        assertTrue(all.contains("ClassFileEmitters"), all);
    }

    // From the generator, it finds the build-time loader's definition: a
    // call whose owner is a ClassLoader subclass.
    @Test
    public void generatorReachesClassDefinition() throws Exception {
        Rta rta = new Rta(blackbirdClasses());
        rta.reachStatic(BB + "StaticCodecGenerator", "generate", "(Ltools/jackson/databind/ObjectMapper;"
                + "Ljava/util/Collection;Ljava/util/function/BiConsumer;)L" + BB + "StaticCodecGenerator$Result;");
        rta.run();
        String all = String.join("\n", rta.violations);
        assertTrue(all.contains("call " + BB + "StaticCodecGenerator$CodecLoader.defineClass"), all);
    }

    /**
     * On the JVM, a mapper with a prebaked module that finds the codecs of
     * Bean (generated here, on the child's class path) and the module's
     * lookup record load no ClassFile API class that the same mapper without
     * Blackbird does not.
     */
    @Test
    public void prebakedModuleLoadsNoClassFileApiClass(@TempDir Path codecs) throws Exception {
        StaticCodecGenerator.generate(JsonMapper.builder().build(), List.of(Bean.class),
                (t, why) -> fail(t + ": " + why)).files().forEach((name, bytes) -> {
                    try {
                        Files.createDirectories(codecs.resolve(name).getParent());
                        Files.write(codecs.resolve(name), bytes);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
        Set<String> plain = classFileApiLoads("plain", codecs);
        Set<String> prebaked = classFileApiLoads("prebaked", codecs);
        prebaked.removeAll(plain);
        assertEquals(Set.of(), prebaked);
    }

    public static class Bean {
        public int x = 1;
        public String name = "b";
        public List<Bean> next = new ArrayList<>();
    }

    public static class Child {
        public static void main(String[] args) throws Exception {
            BlackbirdModule module = args[0].equals("prebaked")
                    ? BlackbirdModule.withPrebakedCodecs() : null;
            ObjectMapper mapper = (module != null)
                    ? JsonMapper.builder().addModule(module).build()
                    : JsonMapper.builder().build();
            Bean bean = new Bean();
            bean.next.add(new Bean());
            Bean back = mapper.readValue(mapper.writeValueAsString(bean), Bean.class);
            if (back.next.size() != 1) {
                throw new AssertionError("round trip");
            }
            if (module != null) {
                System.out.println(module.prebakedCodecs().lookups());
                System.out.println(module.prebakedCodecs().summary());
            }
        }
    }

    private static Set<String> classFileApiLoads(String mode, Path codecs) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String path = codecs + File.pathSeparator + Stream.of(BlackbirdModule.class, Child.class,
                        ObjectMapper.class, JsonParser.class, JsonProperty.class)
                .map(PrebakedReachabilityTest::codeSource)
                .collect(Collectors.joining(File.pathSeparator));
        Process p = new ProcessBuilder(java.toString(), "-Xlog:class+load=info:stdout",
                "-cp", path, Child.class.getName(), mode)
                .redirectErrorStream(true).start();
        List<String> out;
        try (InputStream in = p.getInputStream()) {
            out = new String(in.readAllBytes()).lines().toList();
        }
        assertEquals(0, p.waitFor(), String.join("\n", out));
        assertEquals(mode.equals("prebaked"), out.contains("Blackbird prebaked codecs: 2 found,"
                + " 0 not found (distinct bean class and direction lookups)"), String.join("\n", out));
        Set<String> loaded = new TreeSet<>();
        for (String line : out) {
            int at = line.indexOf("[class,load] ");
            if (at >= 0) {
                String name = line.substring(at + 13).split(" ")[0];
                if (name.startsWith("java.lang.classfile.")
                        || name.startsWith("jdk.internal.classfile.")) {
                    loaded.add(name);
                }
            }
        }
        // The check needs the log: the JDK loads ClassFile API classes for lambdas.
        assertFalse(loaded.isEmpty(), String.join("\n", out));
        return loaded;
    }

    private static String codeSource(Class<?> cls) {
        try {
            return Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, ClassModel> blackbirdClasses() throws Exception {
        Path root = Path.of(codeSource(BlackbirdModule.class));
        assertTrue(Files.isDirectory(root), root.toString());
        Map<String, ClassModel> classes = new HashMap<>();
        try (Stream<Path> files = Files.walk(root.resolve(BB))) {
            for (Path f : (Iterable<Path>) files::iterator) {
                if (f.toString().endsWith(".class")) {
                    ClassModel cm = ClassFile.of().parse(Files.readAllBytes(f));
                    classes.put(cm.thisClass().asInternalName(), cm);
                }
            }
        }
        assertTrue(classes.containsKey(BB + "codegen/ClassFileEmitters"), classes.keySet().toString());
        return classes;
    }

    record Lambda(String type, String name, String desc, MRef impl) {}

    record MRef(String owner, String name, String desc) {
        @Override
        public String toString() {
            return owner.replace('/', '.') + "." + name + desc;
        }
    }

    private static final class Rta
    {
        final Map<String, ClassModel> classes;
        final Map<MRef, MRef> reached = new LinkedHashMap<>();
        final Deque<MRef> work = new ArrayDeque<>();
        final Set<String> instantiated = new LinkedHashSet<>();
        final Set<String> lambdaInterfaces = new LinkedHashSet<>();
        final Set<Lambda> lambdas = new LinkedHashSet<>();
        final Set<MRef> virtualSites = new LinkedHashSet<>();
        final Map<MRef, MRef> siteCaller = new HashMap<>();
        final Set<String> initialized = new HashSet<>();
        final List<String> violations = new ArrayList<>();

        Rta(Map<String, ClassModel> classes) {
            this.classes = classes;
        }

        void reachStatic(String owner, String name, String desc) {
            MRef m = new MRef(owner, name, desc);
            assertNotNull(find(m), m.toString());
            reach(m, null);
        }

        void instantiateAll(String name) {
            instantiate(name);
            for (MethodModel mm : classes.get(name).methods()) {
                if (!mm.flags().has(AccessFlag.PRIVATE)) {
                    reach(new MRef(name, mm.methodName().stringValue(),
                            mm.methodType().stringValue()), null);
                }
            }
        }

        boolean reachedMethod(String owner, String name) {
            return reached.keySet().stream().anyMatch(m -> m.owner.equals(owner) && m.name.equals(name));
        }

        String summary() {
            return reached.size() + " reached, instantiated " + instantiated;
        }

        void run() {
            int before;
            do {
                before = reached.size() + instantiated.size() + lambdaInterfaces.size();
                while (!work.isEmpty()) {
                    scan(work.pop());
                }
                for (MRef site : List.copyOf(virtualSites)) {
                    resolveVirtual(site, siteCaller.get(site));
                }
                for (String c : List.copyOf(instantiated)) {
                    callbacks(c);
                }
            } while (!work.isEmpty()
                    || before != reached.size() + instantiated.size() + lambdaInterfaces.size());
        }

        // The declaration a static or special call resolves to (Blackbird classes only).
        MethodModel find(MRef m) {
            for (String c = m.owner; c != null; c = superName(c)) {
                ClassModel cm = classes.get(c);
                if (cm == null) {
                    return null;
                }
                for (MethodModel mm : cm.methods()) {
                    if (mm.methodName().equalsString(m.name) && mm.methodType().equalsString(m.desc)) {
                        return mm;
                    }
                }
            }
            return null;
        }

        String superName(String c) {
            ClassModel cm = classes.get(c);
            return (cm == null) ? null : cm.superclass().map(ClassEntry::asInternalName).orElse(null);
        }

        boolean isSubtype(String c, String of) {
            if (c.equals(of)) {
                return true;
            }
            ClassModel cm = classes.get(c);
            if (cm == null) {
                return false;
            }
            if (cm.superclass().isPresent() && isSubtype(cm.superclass().get().asInternalName(), of)) {
                return true;
            }
            for (ClassEntry i : cm.interfaces()) {
                if (isSubtype(i.asInternalName(), of)) {
                    return true;
                }
            }
            return false;
        }

        // ClassLoader or a subclass: a call through a subclass names it as owner.
        boolean isClassLoader(String owner) {
            try {
                return ClassLoader.class.isAssignableFrom(
                        Class.forName(owner.replace('/', '.'), false, getClass().getClassLoader()));
            } catch (ClassNotFoundException e) {
                return false;
            }
        }

        void reach(MRef m, MRef from) {
            if (!classes.containsKey(m.owner)) {
                return;
            }
            MethodModel mm = find(m);
            if (mm == null) {
                return;
            }
            MRef decl = new MRef(((ClassModel) mm.parent().orElseThrow()).thisClass().asInternalName(),
                    m.name, m.desc);
            if (reached.containsKey(decl)) {
                return;
            }
            reached.put(decl, from);
            initialize(decl.owner, decl);
            work.push(decl);
        }

        void initialize(String c, MRef from) {
            if (classes.containsKey(c) && initialized.add(c)) {
                reach(new MRef(c, "<clinit>", "()V"), from);
            }
        }

        void instantiate(String c) {
            if (classes.containsKey(c) && !classes.get(c).flags().has(AccessFlag.INTERFACE)) {
                instantiated.add(c);
            }
        }

        // An instantiated class: of its instance methods (the most derived of
        // each), those that other code can call are callbacks: the public
        // ones of the API package, those that override a method of a
        // supertype outside Blackbird, and the serialization hooks.
        void callbacks(String c) {
            Set<String> external = externalMethods(c);
            Set<String> seen = new HashSet<>();
            for (String k = c; k != null && classes.containsKey(k); k = superName(k)) {
                boolean api = k.indexOf('/', BB.length()) < 0;
                for (MethodModel mm : classes.get(k).methods()) {
                    String name = mm.methodName().stringValue();
                    String sig = name + mm.methodType().stringValue();
                    boolean hook = k.equals(c) && (name.equals("writeReplace")
                            || name.equals("readResolve") || name.equals("readObject"));
                    boolean callable = hook || external.contains(sig) || (api
                            && (mm.flags().has(AccessFlag.PUBLIC) || mm.flags().has(AccessFlag.PROTECTED)));
                    if (!name.startsWith("<") && !mm.flags().has(AccessFlag.STATIC)
                            && seen.add(sig) && callable) {
                        reach(new MRef(k, name, mm.methodType().stringValue()), new MRef(c, "<new>", ""));
                    }
                }
            }
        }

        // The overridable methods (name and descriptor) of the class's supertypes outside Blackbird.
        Set<String> externalMethods(String c) {
            Set<String> sigs = new HashSet<>();
            Deque<String> todo = new ArrayDeque<>(List.of(c));
            while (!todo.isEmpty()) {
                String k = todo.pop();
                ClassModel cm = classes.get(k);
                if (cm != null) {
                    cm.superclass().ifPresent(s -> todo.push(s.asInternalName()));
                    cm.interfaces().forEach(i -> todo.push(i.asInternalName()));
                    continue;
                }
                Deque<Class<?>> types = new ArrayDeque<>();
                try {
                    types.push(Class.forName(k.replace('/', '.'), false, getClass().getClassLoader()));
                } catch (ClassNotFoundException e) {
                    throw new IllegalStateException(e);
                }
                while (!types.isEmpty()) {
                    Class<?> t = types.pop();
                    for (java.lang.reflect.Method m : t.getDeclaredMethods()) {
                        int mod = m.getModifiers();
                        if (!java.lang.reflect.Modifier.isStatic(mod)
                                && !java.lang.reflect.Modifier.isPrivate(mod)) {
                            sigs.add(m.getName() + java.lang.invoke.MethodType.methodType(
                                    m.getReturnType(), m.getParameterTypes()).toMethodDescriptorString());
                        }
                    }
                    if (t.getSuperclass() != null) {
                        types.push(t.getSuperclass());
                    }
                    for (Class<?> i : t.getInterfaces()) {
                        types.push(i);
                    }
                }
            }
            return sigs;
        }

        void resolveVirtual(MRef site, MRef from) {
            for (String c : instantiated) {
                if (isSubtype(c, site.owner)) {
                    reach(new MRef(c, site.name, site.desc), from);
                    reachDefault(c, site, from);
                }
            }
            for (String i : lambdaInterfaces) {
                if (isSubtype(i, site.owner)) {
                    reach(new MRef(i, site.name, site.desc), from);
                    reachDefault(i, site, from);
                }
            }
            for (Lambda l : lambdas) {
                if (l.name.equals(site.name) && l.desc.equals(site.desc) && isSubtype(l.type, site.owner)) {
                    reach(l.impl, from);
                }
            }
        }

        // A default method that a class or lambda does not override.
        void reachDefault(String c, MRef site, MRef from) {
            MethodModel own = find(new MRef(c, site.name, site.desc));
            if (own != null && !own.flags().has(AccessFlag.ABSTRACT)) {
                return;
            }
            ClassModel cm = classes.get(c);
            if (cm == null) {
                return;
            }
            List<String> supers = new ArrayList<>();
            cm.superclass().ifPresent(s -> supers.add(s.asInternalName()));
            cm.interfaces().forEach(i -> supers.add(i.asInternalName()));
            for (String s : supers) {
                ClassModel sm = classes.get(s);
                if (sm != null && sm.flags().has(AccessFlag.INTERFACE)) {
                    MRef d = new MRef(s, site.name, site.desc);
                    MethodModel mm = find(d);
                    if (mm != null && !mm.flags().has(AccessFlag.ABSTRACT)) {
                        reach(d, from);
                    }
                }
                reachDefault(s, site, from);
            }
        }

        void reference(String type, MRef in, String what) {
            String t = type.replace('.', '/');
            if (t.startsWith("java/lang/classfile/") || t.startsWith("jdk/internal/classfile/")
                    || t.equals(BB + "codegen/ClassFileEmitters")) {
                violations.add(what + " in " + in + "\n" + path(in));
            }
        }

        String path(MRef m) {
            StringBuilder sb = new StringBuilder();
            Set<MRef> seen = new HashSet<>();
            for (MRef k = m; k != null && seen.add(k); k = reached.get(k)) {
                sb.append("    <- ").append(k).append('\n');
            }
            return sb.toString();
        }

        void scan(MRef m) {
            MethodModel mm = find(m);
            if (mm == null || mm.code().isEmpty()) {
                return;
            }
            for (CodeElement e : mm.code().get()) {
                switch (e) {
                    case InvokeInstruction i -> {
                        String owner = i.owner().asInternalName();
                        String name = i.name().stringValue();
                        reference(owner, m, "call " + owner + "." + name);
                        if ((owner.equals("java/lang/invoke/MethodHandles$Lookup")
                                && (name.startsWith("defineHiddenClass") || name.equals("defineClass")))
                                || (name.startsWith("defineClass") && isClassLoader(owner))) {
                            violations.add("call " + owner + "." + name + " in " + m + "\n" + path(m));
                        }
                        MRef target = new MRef(owner, name, i.type().stringValue());
                        if (i.opcode() == Opcode.INVOKESTATIC || i.opcode() == Opcode.INVOKESPECIAL) {
                            initialize(owner, m);
                            reach(target, m);
                        } else if (classes.containsKey(owner)) {
                            if (virtualSites.add(target)) {
                                siteCaller.put(target, m);
                            }
                            resolveVirtual(target, m);
                        }
                    }
                    case FieldInstruction f -> {
                        reference(f.owner().asInternalName(), m, "field " + f.owner().asInternalName());
                        if (f.opcode() == Opcode.GETSTATIC || f.opcode() == Opcode.PUTSTATIC) {
                            initialize(f.owner().asInternalName(), m);
                        }
                    }
                    case NewObjectInstruction n -> {
                        reference(n.className().asInternalName(), m, "new " + n.className().asInternalName());
                        initialize(n.className().asInternalName(), m);
                        instantiate(n.className().asInternalName());
                    }
                    case TypeCheckInstruction t ->
                        reference(t.type().asInternalName(), m, "type check " + t.type().asInternalName());
                    case ConstantInstruction.LoadConstantInstruction c -> constant(c.constantEntry(), m);
                    case InvokeDynamicInstruction d -> indy(d, m);
                    default -> { }
                }
            }
        }

        // A lambda of a Blackbird interface runs only from a call on that
        // interface in Blackbird code; one of another interface, from any code.
        void indy(InvokeDynamicInstruction d, MRef in) {
            List<LoadableConstantEntry> args = d.invokedynamic().bootstrap().arguments();
            String ret = d.typeSymbol().returnType().descriptorString();
            String type = ret.startsWith("L") ? ret.substring(1, ret.length() - 1) : "";
            boolean metafactory = d.bootstrapMethod().owner().descriptorString()
                    .equals("Ljava/lang/invoke/LambdaMetafactory;");
            if (metafactory && classes.containsKey(type) && args.get(1) instanceof MethodHandleEntry mh) {
                lambdaInterfaces.add(type);
                MemberRefEntry r = mh.reference();
                reference(r.owner().asInternalName(), in, "handle " + r.owner().asInternalName());
                lambdas.add(new Lambda(type, d.name().stringValue(), ((MethodTypeEntry) args.get(0)).descriptor().stringValue(),
                        new MRef(r.owner().asInternalName(), r.name().stringValue(), r.type().stringValue())));
                for (int k = 2; k < args.size(); k++) {
                    constant(args.get(k), in);
                }
                return;
            }
            for (LoadableConstantEntry arg : args) {
                constant(arg, in);
            }
        }

        void constant(LoadableConstantEntry c, MRef in) {
            if (c instanceof ClassEntry ce) {
                reference(ce.asInternalName(), in, "constant " + ce.asInternalName());
            } else if (c instanceof MethodHandleEntry mh) {
                MemberRefEntry r = mh.reference();
                reference(r.owner().asInternalName(), in, "handle " + r.owner().asInternalName());
                reach(new MRef(r.owner().asInternalName(), r.name().stringValue(),
                        r.type().stringValue()), in);
            }
        }
    }
}
