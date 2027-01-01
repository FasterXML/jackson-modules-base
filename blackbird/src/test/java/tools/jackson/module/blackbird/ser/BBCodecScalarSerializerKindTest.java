package tools.jackson.module.blackbird.ser;

import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.jdk.BooleanSerializer;
import tools.jackson.databind.ser.jdk.NumberSerializers;
import tools.jackson.databind.ser.jdk.StringSerializer;
import tools.jackson.module.blackbird.BlackbirdTestBase;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A String, int, long or boolean property gets a generated scalar arm only
 * when its resolved serializer is the stock serializer of that same kind.
 * With another of the stock scalar serializers (here registered for the
 * property type), stock writes the value through that serializer, or fails
 * in it, and so does the generated writer: the property keeps the stock
 * arm. Every case compares against a vanilla mapper with the same
 * registration.
 */
public class BBCodecScalarSerializerKindTest extends BlackbirdTestBase
{
    public static class StringBean { public String x = "s"; }

    public static class IntBean { public int x = 7; }

    // Out of int range
    public static class LongBean { public long x = 1099511627776L; }

    public static class BooleanBean { public boolean x = true; }

    private static final List<ValueSerializer<?>> SCALAR_SERS = List.of(
            new StringSerializer(),
            new NumberSerializers.IntegerSerializer(Integer.TYPE),
            new NumberSerializers.LongSerializer(Long.TYPE),
            new BooleanSerializer(true));

    @Test
    public void testStringProperty() throws Exception {
        _assertSameAsStock(String.class, new StringBean(), StringSerializer.class, "STRING");
    }

    @Test
    public void testIntProperty() throws Exception {
        _assertSameAsStock(Integer.TYPE, new IntBean(),
                NumberSerializers.IntegerSerializer.class, "INT");
    }

    @Test
    public void testLongProperty() throws Exception {
        _assertSameAsStock(Long.TYPE, new LongBean(),
                NumberSerializers.LongSerializer.class, "LONG");
    }

    @Test
    public void testBooleanProperty() throws Exception {
        _assertSameAsStock(Boolean.TYPE, new BooleanBean(), BooleanSerializer.class, "BOOLEAN");
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private void _assertSameAsStock(Class<?> type, Object bean, Class<?> ownSer, String ownKind)
            throws Exception
    {
        for (ValueSerializer<?> ser : SCALAR_SERS) {
            SimpleModule custom = new SimpleModule("custom")
                    .addSerializer((Class) type, (ValueSerializer) ser);
            ObjectMapper vanilla = JsonMapper.builder().addModule(custom).build();
            ObjectMapper module = mapperBuilder().addModule(custom).build();
            String desc = type.getName() + " property, " + ser.getClass().getSimpleName();
            _assertSameOutcome(vanilla, module, bean, desc);
            // Another serializer than the own one: called for the value, or, for
            // a primitive, left to the stock property.
            String otherKind = type.isPrimitive() ? "STOCK" : "VALUE";
            assertEquals("x=" + (ser.getClass() == ownSer ? ownKind : otherKind),
                    assertGeneratedWriter(module, bean.getClass()), desc);
        }
    }

    private static void _assertSameOutcome(ObjectMapper vanilla, ObjectMapper module,
            Object bean, String desc) throws Exception
    {
        String expected;
        try {
            expected = vanilla.writeValueAsString(bean);
        } catch (Exception e) {
            Exception actual = assertThrows(Exception.class,
                    () -> module.writeValueAsString(bean), desc + ": stock threw " + e);
            assertEquals(e.getClass(), actual.getClass(), desc);
            assertEquals(e.getMessage(), actual.getMessage(), desc);
            return;
        }
        assertEquals(expected, module.writeValueAsString(bean), desc);
    }
}
