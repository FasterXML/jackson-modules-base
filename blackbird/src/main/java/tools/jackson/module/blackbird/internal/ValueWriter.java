package tools.jackson.module.blackbird.internal;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.ser.BeanPropertyWriter;
import tools.jackson.databind.ser.impl.PropertySerializerMap;

/**
 * What a generated value arm needs from its stock writer, whose state is
 * protected: the serializer for a value (stock finds it by the value's class
 * when the declared type is not final), and the handling of a value that is
 * the bean itself. Not API.
 */
public final class ValueWriter extends BeanPropertyWriter
{
    private static final long serialVersionUID = 1L;

    private record Entry(Class<?> type, ValueSerializer<Object> serializer) {}

    private final transient BeanPropertyWriter _original;

    // The first value class seen. Racy on purpose: an Entry is immutable, and
    // a lost update only repeats a lookup.
    private transient Entry _first;

    public ValueWriter(BeanPropertyWriter base) {
        super(base);
        _original = base;
    }

    public ValueSerializer<Object> serializerFor(Object value, SerializationContext ctxt) {
        Entry e = _first;
        return (e != null && e.type() == value.getClass()) ? e.serializer() : _find(value, ctxt);
    }

    // As BeanPropertyWriter.serializeAsProperty and _findAndAddDynamic, for
    // the original property.
    private ValueSerializer<Object> _find(Object value, SerializationContext ctxt) {
        Class<?> cls = value.getClass();
        PropertySerializerMap map = _dynamicSerializers;
        ValueSerializer<Object> ser = map.serializerFor(cls);
        if (ser == null) {
            JavaType type = (_nonTrivialBaseType != null)
                    ? ctxt.constructSpecializedType(_nonTrivialBaseType, cls)
                    : ctxt.constructType(cls);
            PropertySerializerMap.SerializerAndMapResult result =
                    map.findAndAddPrimarySerializer(type, ctxt, _original);
            if (map != result.map) {
                _dynamicSerializers = result.map;
            }
            ser = result.serializer;
        }
        if (_first == null) {
            _first = new Entry(cls, ser);
        }
        return ser;
    }

    /**
     * The rest of stock {@code serializeAsProperty} for a value that is the
     * bean itself: the generated arm has read the value, which stock reads once.
     */
    public void serializeSelf(Object bean, JsonGenerator g, SerializationContext ctxt,
            ValueSerializer<Object> ser) {
        if (!_handleSelfReference(bean, g, ctxt, ser)) {
            g.writeName(_name);
            ser.serialize(bean, g, ctxt);
        }
    }
}
