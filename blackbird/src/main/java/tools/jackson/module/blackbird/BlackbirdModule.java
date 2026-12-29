package tools.jackson.module.blackbird;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

import tools.jackson.core.Version;

import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.databind.util.NativeImageUtil;

import tools.jackson.module.blackbird.codegen.ClassFileEmitters;
import tools.jackson.module.blackbird.codegen.StaticCodecs;
import tools.jackson.module.blackbird.deser.BBDeserializerModifier;
import tools.jackson.module.blackbird.internal.DiscoveredBlackbirdModule;
import tools.jackson.module.blackbird.ser.BBSerializerModifier;

/**
 * Registers Blackbird's generated per-bean codecs. No access configuration is
 * needed: generated codecs reach members through handles unreflected after
 * databind's own access checks, so whatever stock databind can read or write
 * accelerates (on the module path, the same {@code opens ... to
 * tools.jackson.databind} stock needs). The lookup-supplying constructors and
 * the {@code findLookup}/{@code findLookupSupplier} overrides remain for
 * source compatibility, but no acceleration requires a lookup any more, and
 * module setup no longer calls them.
 *<p>
 * Code generation needs Java 25 or later: the generators use the ClassFile
 * API (final in Java 24) and compile at release 25. On Java 17 to 24, and
 * where the generators fail to initialize (for example with a jackson-core or
 * jackson-databind of another version), module discovery
 * ({@code MapperBuilder.findAndAddModules()}) skips this module with one
 * logged warning, so that discovery still registers every other module.
 * An explicit registration fails with an {@link IllegalStateException},
 * whether or not discovery runs too.
 *<p>
 * Prebaked codecs: {@link #withPrebakedCodecs()} generates no class; it uses
 * the codec classes {@link StaticCodecGenerator} generated, which link only
 * public members, or the stock (de)serializer (the paragraphs above describe
 * codecs generated at run time). It needs Java 25, also in a native image.
 */
public class BlackbirdModule extends JacksonModule
    implements java.io.Serializable // @since 3.1
{
    private static final long serialVersionUID = 3L;

    private static final AtomicBoolean WARNED_INACTIVE = new AtomicBoolean();

    // 13-Feb-2026, tatu: [blackbird#334] This is a mess due to need for
    //    backwards-compatibility... but has to be

    private final Supplier<MethodHandles.Lookup> _lookupSupplier;

    private final Function<Class<?>, MethodHandles.Lookup> _lookupFunction;

    public BlackbirdModule() {
        _lookupSupplier = null;
        _lookupFunction = null;
    }

    /**
     * A module that defines no class at run time: each bean uses the codec
     * class that {@link StaticCodecGenerator} generated for its plan, loaded
     * through the bean class's own class loader (Blackbird's for a class of
     * the bootstrap or platform loader), and otherwise the stock
     * (de)serializer. Nothing is read from the calling thread, and the module
     * keeps no class loader. Module discovery, before or after it, adds a
     * module that installs nothing next to it. The codec classes are trusted
     * code of the application, like its own classes: a lookup checks a class's
     * name, base class and the classes it links, not its bytes.
     *<p>
     * It needs a single Blackbird among the application's class loaders. With
     * another copy, a run-time module of that copy (from module discovery, say)
     * registered after this one gives beans that copy's run-time codecs, and a
     * codec class whose loader resolves Blackbird's internal classes to that
     * copy is not found.
     *
     * @since 3.4
     */
    public static BlackbirdModule withPrebakedCodecs() {
        return new PrebakedModule(null);
    }

    // A module with prebaked codecs. Its own setupModule installs the STATIC
    // modifiers only: PrebakedReachabilityTest finds no call from it to the
    // generators, the emitters or a class definer.
    static final class PrebakedModule extends BlackbirdModule
    {
        private static final long serialVersionUID = 1L;

        // Transient: a module read back from a JDK stream is a new one.
        private final transient PrebakedCodecs _prebaked = new PrebakedCodecs();

        private final transient StaticCodecs _codecs;

        // codecs: StaticCodecGenerator's, not recorded; null: the shipped ones.
        PrebakedModule(StaticCodecs codecs) {
            _codecs = (codecs != null) ? codecs : _prebaked.recording(PrebakedCodecs.shipped());
        }

        @Override
        public void setupModule(SetupContext context) {
            // Codecs are class files of Java 25; they need no emitter, also
            // in a native image.
            if (Runtime.version().feature() < 25) {
                throw _cannotRegister(_requiresJava25(), null);
            }
            context.addDeserializerModifier(new BBDeserializerModifier(_codecs));
            context.addSerializerModifier(new BBSerializerModifier(_codecs));
        }

        @Override
        public PrebakedCodecs prebakedCodecs() {
            return _prebaked;
        }

        // Module discovery (with the id of new BlackbirdModule()) must not replace it.
        @Override
        public Object getRegistrationId() {
            return PrebakedCodecs.class.getName();
        }

        @Override
        public String getModuleName() {
            return BlackbirdModule.class.getSimpleName();
        }

        private Object readResolve() {
            return withPrebakedCodecs();
        }
    }

    /**
     * The prebaked codecs of a module from {@link #withPrebakedCodecs()},
     * with the record of their use; null for any other module.
     *
     * @since 3.4
     */
    public PrebakedCodecs prebakedCodecs() {
        return null;
    }

    /**
     * @deprecated Since 3.1. Use the default (no-args) constructor: since 3.3
     *    Blackbird no longer uses the lookup, so no override is needed either.
     */
    @Deprecated // @since 3.1
    public BlackbirdModule(Supplier<MethodHandles.Lookup> lookupS) {
        _lookupSupplier = lookupS;
        _lookupFunction = null;
    }

    /**
     * @deprecated Since 3.1. Use the default (no-args) constructor: since 3.3
     *    Blackbird no longer uses the lookup, so no override is needed either.
     */
    @Deprecated // @since 3.1
    public BlackbirdModule(Function<Class<?>, MethodHandles.Lookup> lookupF) {
        _lookupSupplier = null;
        _lookupFunction = lookupF;
    }

    /**
     * Overridable method module used to access {@code MethodHandles.Lookup} supplier;
     * needed to keep module itself {@link java.io.Serializable}.
     *
     * @since 3.1
     * @deprecated Since 3.3: module setup no longer calls it, and overriding it
     *    has no effect.
     */
    @Deprecated // @since 3.3
    protected Function<Class<?>, Lookup> findLookup() {
        if (_lookupFunction != null) {
            return _lookupFunction;
        }
        return _wrapWithJdkClassCheck(findLookupSupplier());
    }

    /**
     * Overridable method module used to access {@code MethodHandles.Lookup} supplier
     * used to create actual lookup {@code Function}.
     *
     * @since 3.1
     * @deprecated Since 3.3: module setup no longer calls it, and overriding it
     *    has no effect.
     */
    @Deprecated // @since 3.3
    protected Supplier<MethodHandles.Lookup> findLookupSupplier() {
        return (_lookupSupplier != null)
                ? _lookupSupplier
                : MethodHandles::lookup;
        
    }

    /**
     * Helper {@link #findLookup()} uses to wrap the lookup supplier.
     *
     * @deprecated Since 3.3: only {@link #findLookup()} called it, and module
     *    setup no longer calls that.
     */
    @Deprecated // @since 3.3
    protected Function<Class<?>, Lookup> _wrapWithJdkClassCheck(Supplier<MethodHandles.Lookup> lookup)
    {
        return c -> {
            final String className = c.getName();
            return (className.startsWith("java.")
                    // 23-Apr-2021, tatu: [modules-base#131] "sun.misc" problematic too
                    || className.startsWith("sun.misc."))
                ? null : lookup.get();
        };
    }

    @Override
    public void setupModule(SetupContext context)
    {
        // [modules-base#191] Since 2.16, Native image detection 
        if (NativeImageUtil.isInNativeImage())
        {
            return;
        }
        // Next to a prebaked module (registered before or after), nothing.
        if (context.getOwner() instanceof MapperBuilder<?, ?> builder) {
            boolean[] prebaked = { false };
            builder.withModules(m -> prebaked[0] |= m instanceof PrebakedModule);
            if (prebaked[0]) {
                return;
            }
        }
        if (!ClassFileEmitters.available()) {
            // Discovery finds the jar wherever it is on the path, also where
            // nobody asked for Blackbird; an explicit registration did ask.
            if (this instanceof DiscoveredBlackbirdModule) {
                if (WARNED_INACTIVE.compareAndSet(false, true)) {
                    System.getLogger("tools.jackson.module.blackbird").log(
                            System.Logger.Level.WARNING,
                            "jackson-module-blackbird, found through module discovery, is inactive: "
                                    + _unavailableReason() + ". Mappers work without it.",
                            ClassFileEmitters.initFailure());
                }
                return;
            }
            throw _cannotRegister(_unavailableReason(), ClassFileEmitters.initFailure());
        }
        context.addDeserializerModifier(new BBDeserializerModifier());
        context.addSerializerModifier(new BBSerializerModifier());
    }

    private static String _unavailableReason() {
        LinkageError initFailure = ClassFileEmitters.initFailure();
        if (initFailure != null) {
            return "its Java 25 classes failed to initialize (" + initFailure
                    + "); jackson-core or jackson-databind probably does not match its version, "
                    + PackageVersion.VERSION;
        }
        Runtime.Version version = Runtime.version();
        if (version.feature() < 25) {
            return _requiresJava25();
        }
        return "its Java 25 classes (META-INF/versions/25 of the jar) are not visible on Java "
                + version + "; the jar was probably repackaged without multi-release support";
    }

    private static String _requiresJava25() {
        return "it requires Java 25 or later, and this runtime is Java " + Runtime.version();
    }

    private static IllegalStateException _cannotRegister(String reason, Throwable cause) {
        return new IllegalStateException("Cannot register BlackbirdModule: " + reason
                + ". Remove the registration on this runtime"
                + " (jackson-module-afterburner supports Java 17 and later).", cause);
    }

    @Override
    public String getModuleName() {
        return getClass().getSimpleName();
    }

    @Override
    public Version version() {
        return PackageVersion.VERSION;
    }
}

