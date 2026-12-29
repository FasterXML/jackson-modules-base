package tools.jackson.module.blackbird.internal;

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.SerializableString;

/**
 * The write helpers STATIC writers call: those of the {@code WriteHelpers}
 * class Blackbird defines at run time for HIDDEN writers, without its nop
 * padding (code shape, not semantics). Not API.
 */
public final class WriteHelpers
{
    private WriteHelpers() {}

    public static void $str(JsonGenerator g, SerializableString name, String value) {
        g.writeName(name);
        if (value == null) {
            g.writeNull();
        } else {
            g.writeString(value);
        }
    }

    public static void $int(JsonGenerator g, SerializableString name, int value) {
        g.writeName(name);
        g.writeNumber(value);
    }

    public static void $long(JsonGenerator g, SerializableString name, long value) {
        g.writeName(name);
        g.writeNumber(value);
    }

    public static void $bool(JsonGenerator g, SerializableString name, boolean value) {
        g.writeName(name);
        g.writeBoolean(value);
    }

    public static void $name(JsonGenerator g, SerializableString name) {
        g.writeName(name);
    }
}
