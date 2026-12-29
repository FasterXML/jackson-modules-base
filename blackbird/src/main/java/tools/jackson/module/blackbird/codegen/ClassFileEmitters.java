package tools.jackson.module.blackbird.codegen;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/**
 * Locates the class-file emitters, {@code BeanReaderGenerator} and
 * {@code BeanWriterGenerator}, and the shared write helpers that
 * {@code BeanWriterGenerator} emits. They use the ClassFile API
 * ({@code java.lang.classfile}) and compile at release 25 into
 * {@code META-INF/versions/25} of the multi-release jar, so the rest of the
 * module can stay at release 17. On an older runtime the JVM does not see
 * them, and Blackbird cannot generate codecs (see
 * {@code BlackbirdModule.setupModule}). The base classes find them by name
 * because they cannot reference them at compile time.
 */
public final class ClassFileEmitters
{
    /**
     * The largest generated method, in bytecode bytes, that the emitters
     * return; a larger class comes back as {@code null} and the bean keeps
     * the stock (de)serializer. HotSpot does not JIT-compile methods over
     * 8000 bytes ({@code -XX:+DontCompileHugeMethods}, the default), and an
     * interpreted codec is several times slower than stock; the margin
     * leaves room for the HotSpot limit to be counted differently.
     */
    public static final int MAX_METHOD_BYTES = 7000;

    private static final MethodHandle READER = find("BeanReaderGenerator", "emit",
            MethodType.methodType(byte[].class, ReaderCodegen.Plan.class));
    private static final MethodHandle WRITER = find("BeanWriterGenerator", "emit",
            MethodType.methodType(byte[].class, WriterCodegen.Plan.class));

    private static final LinkageError INIT_FAILURE = initialize(READER, WRITER);

    private ClassFileEmitters() {}

    /**
     * Whether this runtime can use the release-25 emitters: false on Java 17
     * to 24, on any Java version when the jar was repackaged without its
     * {@code META-INF/versions/25} entries, and when an emitter class failed
     * to initialize (see {@link #initFailure()}).
     */
    public static boolean available() {
        return (READER != null) && (WRITER != null) && (INIT_FAILURE == null);
    }

    /**
     * The error that the initialization of an emitter class threw, for
     * example a {@link NoClassDefFoundError} for a class that a jackson-core
     * or jackson-databind of another version does not have; or null.
     */
    public static LinkageError initFailure() {
        return INIT_FAILURE;
    }

    /** An emitted class, and the form of the plan that it implements. */
    record Emitted<P>(P plan, byte[] bytes) {}

    // The first form of the plan whose methods are all within
    // MAX_METHOD_BYTES, or null when none is.
    static Emitted<ReaderCodegen.Plan> emit(ReaderCodegen.Plan plan) {
        return emit(READER, plan.forms());
    }

    static Emitted<WriterCodegen.Plan> emit(WriterCodegen.Plan plan) {
        return emit(WRITER, plan.forms());
    }

    private static <P> Emitted<P> emit(MethodHandle emitter, List<P> forms) {
        for (P form : forms) {
            try {
                byte[] bytes = invoke(emitter, form);
                if (bytes != null) {
                    return new Emitted<>(form, bytes);
                }
            } catch (IllegalArgumentException e) {
                // Over the 64 KiB that the ClassFile API refuses
                if (!String.valueOf(e.getMessage()).startsWith("Code length ")) {
                    throw e;
                }
            }
        }
        return null;
    }

    // The class of a STATIC plan, or null over MAX_METHOD_BYTES. Only
    // StaticCodecGenerator and tests call it: no run-time path reaches it.
    public static byte[] emit(StaticCodecs.Plan plan) {
        Emitted<?> emitted = (plan.emitted() instanceof ReaderCodegen.Plan reader)
                ? emit(reader) : emit((WriterCodegen.Plan) plan.emitted());
        if (emitted == null) {
            return null;
        }
        CodegenDump.dump(plan.className(), emitted.bytes());
        return emitted.bytes();
    }

    private static byte[] invoke(MethodHandle emitter, Object... args) {
        if (!available()) {
            throw new IllegalStateException("Blackbird class-file emitters are not available"
                    + " on this runtime", INIT_FAILURE);
        }
        try {
            return (byte[]) emitter.invokeWithArguments(args);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    // A class from META-INF/versions/25 is absent on Java 17-24
    // (ClassNotFoundException); if a repackaged jar moved it to the base
    // directory, loading it there fails with UnsupportedClassVersionError.
    private static MethodHandle find(String simpleName, String method, MethodType type) {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        try {
            Class<?> emitter = lookup.findClass(
                    ClassFileEmitters.class.getPackageName() + "." + simpleName);
            return lookup.findStatic(emitter, method, type);
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    // Found emitters are initialized here, on the shallow stack of module
    // registration (the first use of this class), not inside the first
    // generation: a throwable there (say, a StackOverflowError deep in a
    // recursive resolution) would leave the emitter class unusable for the
    // rest of the JVM. A LinkageError makes Blackbird unavailable, so that it
    // cannot fail module discovery for every other module; a
    // VirtualMachineError propagates.
    private static LinkageError initialize(MethodHandle... emitters) {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        try {
            for (MethodHandle emitter : emitters) {
                if (emitter != null) {
                    lookup.ensureInitialized(lookup.revealDirect(emitter).getDeclaringClass());
                }
            }
            return null;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        } catch (LinkageError e) {
            return e;
        }
    }
}
