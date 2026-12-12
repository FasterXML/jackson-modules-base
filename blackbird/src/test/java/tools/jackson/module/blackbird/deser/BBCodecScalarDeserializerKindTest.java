package tools.jackson.module.blackbird.deser;

import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.deser.jdk.NumberDeserializers;
import tools.jackson.databind.deser.jdk.StringDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.module.blackbird.BlackbirdTestBase;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A String, int, long or boolean property gets a generated scalar arm only
 * when its resolved deserializer is the stock deserializer of that same
 * kind. With another of the stock scalar deserializers (here registered for
 * the property type), stock reads the value through that deserializer, and
 * fails there or when it stores the value; so does the generated reader:
 * the property keeps the stock arm. POJOs, records and builders; every
 * document holds the token that the scalar arm of the property's own kind
 * reads, and every case compares against a vanilla mapper with the same
 * registration.
 */
public class BBCodecScalarDeserializerKindTest extends BlackbirdTestBase
{
    public static class StringBean { public String x; }

    public static class IntBean { public int x; }

    public static class LongBean { public long x; }

    public static class BooleanBean { public boolean x; }

    public record StringRecord(String x) { }

    public record IntRecord(int x) { }

    public record LongRecord(long x) { }

    public record BooleanRecord(boolean x) { }

    @JsonDeserialize(builder = StringBuilt.Builder.class)
    public static class StringBuilt {
        public String x;

        public static class Builder {
            private final StringBuilt built = new StringBuilt();
            public Builder withX(String x) { built.x = x; return this; }
            public StringBuilt build() { return built; }
        }
    }

    @JsonDeserialize(builder = IntBuilt.Builder.class)
    public static class IntBuilt {
        public int x;

        public static class Builder {
            private final IntBuilt built = new IntBuilt();
            public Builder withX(int x) { built.x = x; return this; }
            public IntBuilt build() { return built; }
        }
    }

    @JsonDeserialize(builder = LongBuilt.Builder.class)
    public static class LongBuilt {
        public long x;

        public static class Builder {
            private final LongBuilt built = new LongBuilt();
            public Builder withX(long x) { built.x = x; return this; }
            public LongBuilt build() { return built; }
        }
    }

    @JsonDeserialize(builder = BooleanBuilt.Builder.class)
    public static class BooleanBuilt {
        public boolean x;

        public static class Builder {
            private final BooleanBuilt built = new BooleanBuilt();
            public Builder withX(boolean x) { built.x = x; return this; }
            public BooleanBuilt build() { return built; }
        }
    }

    private static final List<ValueDeserializer<?>> SCALAR_DESERS = List.of(
            new StringDeserializer(),
            new NumberDeserializers.IntegerDeserializer(Integer.TYPE, 0),
            new NumberDeserializers.LongDeserializer(Long.TYPE, 0L),
            new NumberDeserializers.BooleanDeserializer(Boolean.TYPE, false));

    // Renders what was read, whatever the target type
    private static final ObjectMapper VANILLA = newVanillaJSONMapper();

    @Test
    public void testStringProperty() throws Exception {
        _assertSameAsStock(String.class, StringDeserializer.class, "STRING",
                List.of(StringBean.class, StringRecord.class, StringBuilt.class),
                a2q("{'x':'abc'}"), a2q("{'x':'12'}"), a2q("{'x':'true'}"));
    }

    @Test
    public void testIntProperty() throws Exception {
        _assertSameAsStock(Integer.TYPE, NumberDeserializers.IntegerDeserializer.class, "INT",
                List.of(IntBean.class, IntRecord.class, IntBuilt.class),
                a2q("{'x':7}"));
    }

    @Test
    public void testLongProperty() throws Exception {
        // The second value is out of int range
        _assertSameAsStock(Long.TYPE, NumberDeserializers.LongDeserializer.class, "LONG",
                List.of(LongBean.class, LongRecord.class, LongBuilt.class),
                a2q("{'x':7}"), a2q("{'x':1099511627776}"));
    }

    @Test
    public void testBooleanProperty() throws Exception {
        _assertSameAsStock(Boolean.TYPE, NumberDeserializers.BooleanDeserializer.class, "BOOLEAN",
                List.of(BooleanBean.class, BooleanRecord.class, BooleanBuilt.class),
                a2q("{'x':true}"));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private void _assertSameAsStock(Class<?> type, Class<?> ownDeser, String ownKind,
            List<Class<?>> targets, String... docs) throws Exception
    {
        for (ValueDeserializer<?> deser : SCALAR_DESERS) {
            SimpleModule custom = new SimpleModule("custom")
                    .addDeserializer((Class) type, (ValueDeserializer) deser);
            ObjectMapper vanilla = JsonMapper.builder().addModule(custom).build();
            ObjectMapper module = mapperBuilder().addModule(custom).build();
            for (Class<?> target : targets) {
                String desc = target.getSimpleName() + ", " + deser.getClass().getSimpleName();
                for (String doc : docs) {
                    _assertSameOutcome(vanilla, module, doc, target, desc + ", " + doc);
                }
                assertEquals("x=" + (deser.getClass() == ownDeser ? ownKind : "STOCK"),
                        assertGeneratedReader(module, target), desc);
            }
        }
    }

    private static void _assertSameOutcome(ObjectMapper vanilla, ObjectMapper module,
            String doc, Class<?> type, String desc) throws Exception
    {
        Object stockValue;
        try {
            stockValue = vanilla.readValue(doc, type);
        } catch (Exception e) {
            Exception actual = assertThrows(Exception.class,
                    () -> module.readValue(doc, type), desc + ": stock threw " + e);
            assertEquals(e.getClass(), actual.getClass(), desc);
            assertEquals(e.getMessage(), actual.getMessage(), desc);
            return;
        }
        assertEquals(VANILLA.writeValueAsString(stockValue),
                VANILLA.writeValueAsString(module.readValue(doc, type)), desc);
    }
}
