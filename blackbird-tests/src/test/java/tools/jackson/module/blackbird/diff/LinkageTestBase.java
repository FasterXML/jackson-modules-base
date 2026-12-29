package tools.jackson.module.blackbird.diff;

import java.util.Arrays;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.function.Function;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.module.blackbird.testutil.StaticCodecsTestMode;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Base of the member-linkage tests. A scenario compares Blackbird with stock
 * (value, or exception class and message) and asserts that the codec in use
 * is of the execution's mode and has the expected arm kinds, so it cannot
 * pass on the stock path.
 */
public abstract class LinkageTestBase extends DifferentialTestBase
{
    protected static final boolean STATIC = StaticCodecsTestMode.enabled();

    /** The generated writer in use for the type, checked for the mode; returns its layout. */
    protected static String writerLayout(Mappers m, Class<?> type) {
        String layout = assertGeneratedWriter(m.blackbird(), type);
        assertMode(rootWriter(m.blackbird(), type), type);
        return layout;
    }

    /** The generated reader in use for the type, checked for the mode; returns its layout. */
    protected static String readerLayout(Mappers m, Class<?> type) {
        String layout = assertGeneratedReader(m.blackbird(), type);
        assertMode(rootReader(m.blackbird(), type), type);
        return layout;
    }

    private static void assertMode(Object codec, Class<?> type) {
        Class<?> c = codec.getClass();
        if (STATIC) {
            assertFalse(c.isHidden(), () -> type.getSimpleName() + ": hidden codec " + c);
            assertTrue(c.getName().startsWith("tools.jackson.module.blackbird.generated."),
                    () -> type.getSimpleName() + ": not a STATIC codec class: " + c);
            assertEquals("blackbird-static-test-codec", c.getClassLoader().getName(),
                    () -> type.getSimpleName() + ": codec not defined by the test provider: " + c);
        } else {
            assertTrue(c.isHidden(), () -> type.getSimpleName() + ": not a hidden codec " + c);
        }
    }

    /** The layout has exactly these "name=KIND" arms, in any order. */
    protected static void assertArms(String layout, String... arms) {
        assertEquals(new TreeSet<>(Arrays.asList(arms)),
                new TreeSet<>(Arrays.asList(layout.split(","))), "arms of layout " + layout);
    }

    /** Writes the value with both mappers, then reads the stock JSON back with both. */
    protected static String roundTrip(Mappers m, Object value) {
        String json = assertSameWrite(m, value).get();
        assertSameRead(m, json, value.getClass());
        return json;
    }

    /** Runs the operation against both mappers; the outcomes must be equal. */
    protected static Outcome assertSame(Mappers m, String what, Function<ObjectMapper, Object> op) {
        Outcome stock = attempt(() -> op.apply(m.stock()));
        Outcome blackbird = attempt(() -> op.apply(m.blackbird()));
        assertEquals(stock.describe(), blackbird.describe(), "Blackbird and stock differ: " + what);
        return blackbird;
    }

    /** Reads each document with both mappers; every outcome must be equal. */
    protected static void assertSameReads(Mappers m, Class<?> type, String... docs) {
        for (String doc : docs) {
            assertSameRead(m, doc, type);
        }
    }

    protected static Outcome attempt(Callable<Object> op) {
        try {
            return new Outcome(op.call(), null);
        } catch (Exception | StackOverflowError e) {
            return new Outcome(null, e);
        }
    }
}
