package tools.jackson.module.blackbird.testutil;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.constantpool.NameAndTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.codegen.ClassFileEmitters;
import tools.jackson.module.blackbird.codegen.StaticCodecs;
import tools.jackson.module.blackbird.deser.BBDeserializerModifier;
import tools.jackson.module.blackbird.ser.BBSerializerModifier;

/**
 * Test-only switch that runs a suite with STATIC (prebaked-style) codecs.
 * With the system property {@value #PROPERTY} set to {@code true},
 * {@link #module()} returns a {@link BlackbirdModule} whose provider emits
 * each planned codec in STATIC linkage, defines it in this JVM as an
 * ordinary class in the bean's package, and serves it as a prebaked codec would be served. Without
 * the property it returns {@code new BlackbirdModule()} (HIDDEN), so the
 * default test run is unchanged.
 *<p>
 * The same plan (class name) is defined once per bean class and shared by
 * every later mapper; a second plan with the same class name fails. It is
 * {@code Serializable} (resolving to the shared instance) so that the suites'
 * JDK-serialization tests can run in this mode.
 *<p>
 * A copy of the class of the same name in the blackbird module's tests
 * (separate test tree).
 */
public final class StaticCodecsTestMode implements StaticCodecs, java.io.Serializable
{
    private static final long serialVersionUID = 1L;

    public static final String PROPERTY = "tools.jackson.module.blackbird.test.staticCodecs";

    private static final boolean ENABLED = Boolean.getBoolean(PROPERTY);
    private static final StaticCodecsTestMode INSTANCE = new StaticCodecsTestMode();

    private record Entry(String key, Class<?> codecClass, byte[] bytes) {}

    private final transient ClassValue<Map<String, Entry>> _byBean = new ClassValue<>() {
        @Override
        protected Map<String, Entry> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private StaticCodecsTestMode() { }

    // A mapper serialized in this mode comes back with the one shared provider.
    private Object readResolve() {
        return INSTANCE;
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /** The Blackbird module the test suites use: STATIC in this test mode, else HIDDEN. */
    public static BlackbirdModule module() {
        return ENABLED ? new StaticModule() : new BlackbirdModule();
    }

    // A BlackbirdModule whose modifiers take their codecs from this provider.
    private static final class StaticModule extends BlackbirdModule
    {
        private static final long serialVersionUID = 1L;

        @Override
        public Object getRegistrationId() {
            return BlackbirdModule.class.getName();
        }

        @Override
        public void setupModule(SetupContext context) {
            context.addDeserializerModifier(new BBDeserializerModifier(INSTANCE));
            context.addSerializerModifier(new BBSerializerModifier(INSTANCE));
        }
    }

    @Override
    public synchronized Object codec(Plan plan) throws ReflectiveOperationException {
        Class<?> beanClass = plan.beanClass();
        Map<String, Entry> plans = _byBean.get(beanClass);
        Entry entry = plans.get(plan.className());
        if (entry == null) {
            ClassFileEmitters.StaticClass emitted = ClassFileEmitters.emit(plan);
            if (emitted == null) {
                return null;
            }
            byte[] bytes = emitted.bytes();
            checkNamed(plan, bytes);
            Class<?> codecClass = define(beanClass, bytes);
            if (codecClass == null) {
                return null;
            }
            entry = new Entry(plan.key(), codecClass, bytes);
            plans.put(plan.className(), entry);
        } else if (!entry.key().equals(plan.key())) {
            throw new IllegalStateException("two plans share the codec class name "
                    + plan.className() + ":\n  " + entry.key() + "\n  " + plan.key());
        } else {
            // Plan-key completeness: an equal key must emit the same bytes.
            byte[] again = ClassFileEmitters.emit(plan).bytes();
            if (!java.util.Arrays.equals(entry.bytes(), again)) {
                throw new IllegalStateException("plan key incomplete: two plans with the key of "
                        + plan.className() + " emit different bytes:\n  " + plan.key());
            }
        }
        // The checks and the instantiation of the shipped path (null: a miss).
        return plan.instantiate(entry.codecClass());
    }

    // Null for a bean of a named module that is not open to this one, as those
    // of databind: no build can add a codec class to it either.
    private static Class<?> define(Class<?> beanClass, byte[] bytes)
            throws ReflectiveOperationException {
        Module module = beanClass.getModule();
        if (!module.isOpen(beanClass.getPackageName(), StaticCodecsTestMode.class.getModule())) {
            return null;
        }
        StaticCodecsTestMode.class.getModule().addReads(module);
        return MethodHandles.privateLookupIn(beanClass, MethodHandles.lookup()).defineClass(bytes);
    }

    private static final Pattern CLASS_IN_DESCRIPTOR = Pattern.compile("L([^;]*);");

    // Every class the codec names is the JDK's (java.*, which no other loader
    // can define), the codec's own, or one its plan links: one that the
    // identity check of the shipped path covers.
    static void checkNamed(Plan plan, byte[] bytes) {
        Set<String> covered = new HashSet<>(List.of(plan.className()));
        // An array class by its element class, as the identity check resolves it.
        for (Class<?> c : plan.linked()) {
            while (c.isArray()) {
                c = c.getComponentType();
            }
            covered.add(c.getName());
        }
        ClassModel model = ClassFile.of().parse(bytes);
        List<String> descriptors = new ArrayList<>();
        for (PoolEntry e : model.constantPool()) {
            if (e instanceof ClassEntry c) {
                String name = c.asInternalName();
                descriptors.add(name.startsWith("[") ? name : "L" + name + ";");
            } else if (e instanceof NameAndTypeEntry nt) {
                descriptors.add(nt.type().stringValue());
            } else if (e instanceof MethodTypeEntry mt) {
                descriptors.add(mt.descriptor().stringValue());
            }
        }
        model.fields().forEach(f -> descriptors.add(f.fieldType().stringValue()));
        model.methods().forEach(m -> descriptors.add(m.methodType().stringValue()));
        for (String descriptor : descriptors) {
            Matcher m = CLASS_IN_DESCRIPTOR.matcher(descriptor);
            while (m.find()) {
                String name = m.group(1).replace('/', '.');
                if (!name.startsWith("java.") && !covered.contains(name)) {
                    throw new IllegalStateException(plan.className() + " names " + name
                            + ", which its plan does not link");
                }
            }
        }
    }
}
