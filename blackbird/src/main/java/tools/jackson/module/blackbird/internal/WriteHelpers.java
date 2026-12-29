package tools.jackson.module.blackbird.internal;

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.SerializableString;

/**
 * The write helpers that every generated writer calls. Not API.
 *<p>
 * The switch at the start of each does nothing: its jump table makes the
 * method larger than HotSpot's inline limits, so that a writer calls the
 * helper instead of inlining the generator's write methods once per property,
 * which spills the enclosing frames' registers. One class for all writers:
 * with a copy per writer, each copy is compiled again.
 */
public final class WriteHelpers
{
    private WriteHelpers() {}

    public static void $str(JsonGenerator g, SerializableString name, String value) {
        switch (0) {
        case 0, 1, 2, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95:
        default:
        }
        g.writeName(name);
        if (value == null) {
            g.writeNull();
        } else {
            g.writeString(value);
        }
    }

    public static void $int(JsonGenerator g, SerializableString name, int value) {
        switch (0) {
        case 0, 1, 2, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95:
        default:
        }
        g.writeName(name);
        g.writeNumber(value);
    }

    public static void $long(JsonGenerator g, SerializableString name, long value) {
        switch (0) {
        case 0, 1, 2, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95:
        default:
        }
        g.writeName(name);
        g.writeNumber(value);
    }

    public static void $double(JsonGenerator g, SerializableString name, double value) {
        switch (0) {
        case 0, 1, 2, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95:
        default:
        }
        g.writeName(name);
        g.writeNumber(value);
    }

    public static void $bool(JsonGenerator g, SerializableString name, boolean value) {
        switch (0) {
        case 0, 1, 2, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95:
        default:
        }
        g.writeName(name);
        g.writeBoolean(value);
    }

    public static void $name(JsonGenerator g, SerializableString name) {
        switch (0) {
        case 0, 1, 2, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95:
        default:
        }
        g.writeName(name);
    }
}
