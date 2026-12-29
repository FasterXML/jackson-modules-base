package tools.jackson.module.blackbird;

import tools.jackson.module.blackbird.codegen.StaticCodecs;
import tools.jackson.module.blackbird.deser.BBDeserializerModifier;
import tools.jackson.module.blackbird.ser.BBSerializerModifier;

/**
 * A module that defines no class at run time: each bean uses the codec class
 * that {@link PrebakedCodecGenerator} generated for its plan, loaded through
 * the bean's own class loader, and otherwise the stock (de)serializer. Made by
 * {@link BlackbirdModule#withPrebakedCodecs()}.
 *<p>
 * Nothing is read from the calling thread, and the module keeps no class
 * loader. Module discovery, before or after it, adds a module that installs
 * nothing next to it. The codec classes are trusted code of the application,
 * like its own classes: a lookup checks a class's name, base class and the
 * classes it links, not its bytes.
 *<p>
 * It needs a single Blackbird among the application's class loaders. With
 * another copy, a run-time module of that copy (from module discovery, say)
 * registered after this one gives beans that copy's run-time codecs, and a
 * codec class whose loader resolves Blackbird's internal classes to that copy
 * is not found.
 *
 * @since 3.4
 */
public final class PrebakedBlackbirdModule extends BlackbirdModule
{
    private static final long serialVersionUID = 1L;

    private final boolean _failOnMissing;

    // Transient: a module read back from a JDK stream is a new one.
    private final transient PrebakedCodecs _prebaked = new PrebakedCodecs();

    private final transient StaticCodecs _codecs;

    PrebakedBlackbirdModule(boolean failOnMissing) {
        _failOnMissing = failOnMissing;
        _codecs = _prebaked.shipped(failOnMissing);
    }

    // For PrebakedCodecGenerator: codecs come from it, and are not recorded.
    PrebakedBlackbirdModule(StaticCodecs codecs) {
        _failOnMissing = false;
        _codecs = codecs;
    }

    /**
     * A new module that does not leave a bean stock when its codec is missing
     * or not usable: databind's first use of the bean fails with an exception
     * that names the codec. A bean or property that Blackbird does not support
     * stays stock also with this module. The generator reports those.
     */
    public PrebakedBlackbirdModule failOnMissingCodec() {
        return new PrebakedBlackbirdModule(true);
    }

    /** The record of the codecs that mappers with this module looked up. */
    public PrebakedCodecs prebakedCodecs() {
        return _prebaked;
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
        return new PrebakedBlackbirdModule(_failOnMissing);
    }
}
