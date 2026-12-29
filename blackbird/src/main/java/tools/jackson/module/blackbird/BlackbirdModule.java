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
import tools.jackson.module.blackbird.codegen.CodegenFallbacks;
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
 * The paragraphs above describe codecs generated at run time.
 * {@link #withPrebakedCodecs()} generates none: it uses the codec classes that
 * {@link PrebakedCodecGenerator} generated at build time. It needs Java 25,
 * also in a native image.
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

    final boolean _strict;

    /**
     * A module that uses the codecs shipped with the application (see
     * {@link PrebakedCodecGenerator}), and generates the others at run time. In
     * a GraalVM native image, which cannot generate them, a bean without a
     * shipped codec keeps the stock (de)serializers.
     */
    public BlackbirdModule() {
        this(false);
    }

    BlackbirdModule(boolean strict) {
        _lookupSupplier = null;
        _lookupFunction = null;
        _strict = strict;
    }

    /**
     * A new module that does not leave a bean stock when Blackbird supports the
     * bean and cannot make or find its codec: each use of the bean fails. A
     * bean or property that Blackbird does not support stays stock also with
     * this module.
     *<p>
     * Experimental: can change in a minor release.
     *
     * @since 3.4
     */
    public BlackbirdModule strict() {
        return new BlackbirdModule(true);
    }

    /**
     * A module that defines no class at run time, and uses the codecs that
     * {@link PrebakedCodecGenerator} generated at build time.
     *<p>
     * Experimental: can change in a minor release.
     *
     * @since 3.4
     */
    public static PrebakedBlackbirdModule withPrebakedCodecs() {
        return new PrebakedBlackbirdModule(false);
    }

    /**
     * @deprecated Since 3.1. Use the default (no-args) constructor: since 3.3
     *    Blackbird no longer uses the lookup, so no override is needed either.
     */
    @Deprecated // @since 3.1
    public BlackbirdModule(Supplier<MethodHandles.Lookup> lookupS) {
        _lookupSupplier = lookupS;
        _lookupFunction = null;
        _strict = false;
    }

    /**
     * @deprecated Since 3.1. Use the default (no-args) constructor: since 3.3
     *    Blackbird no longer uses the lookup, so no override is needed either.
     */
    @Deprecated // @since 3.1
    public BlackbirdModule(Function<Class<?>, MethodHandles.Lookup> lookupF) {
        _lookupSupplier = null;
        _lookupFunction = lookupF;
        _strict = false;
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
            // An image has one view of the resources, whichever loader is asked.
            if ((_strict || CodegenFallbacks.FAIL_ON_ERROR
                    || PrebakedFiles.shippedWith(BlackbirdModule.class.getClassLoader()))
                    && !_yields(context)) {
                _checkJava25();
                StaticCodecs shipped = new PrebakedCodecs().shipped(_strict);
                context.addDeserializerModifier(new BBDeserializerModifier(shipped));
                context.addSerializerModifier(new BBSerializerModifier(shipped));
            }
            return;
        }
        if (_yields(context)) {
            return;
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
        StaticCodecs codecs = new StaticCodecs.Hidden(_strict, new MarkedCodecs());
        context.addDeserializerModifier(new BBDeserializerModifier(codecs));
        context.addSerializerModifier(new BBSerializerModifier(codecs));
    }

    private boolean _yields(SetupContext context) {
        BlackbirdModule inEffect = (context.getOwner() instanceof MapperBuilder<?, ?> builder)
                ? inEffect(builder) : null;
        return inEffect != null && inEffect._rank() > _rank();
    }

    // Of several Blackbird modules, whatever their order, one takes effect. Null
    // without one, also when another module calls setupModule of one.
    static BlackbirdModule inEffect(MapperBuilder<?, ?> builder) {
        BlackbirdModule[] first = { null };
        builder.withModules(m -> {
            if (m instanceof BlackbirdModule b && (first[0] == null || b._rank() > first[0]._rank())) {
                first[0] = b;
            }
        });
        return first[0];
    }

    private int _rank() {
        return (this instanceof PrebakedBlackbirdModule) ? 2 : _strict ? 1 : 0;
    }

    // Module discovery (with the id of new BlackbirdModule()) must not replace a strict one.
    @Override
    public Object getRegistrationId() {
        return _strict ? BlackbirdModule.class.getName() + "/strict" : super.getRegistrationId();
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

    // Codecs are class files of Java 25; shipped ones need no emitter.
    static void _checkJava25() {
        if (Runtime.version().feature() < 25) {
            throw _cannotRegister(_requiresJava25(), null);
        }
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

