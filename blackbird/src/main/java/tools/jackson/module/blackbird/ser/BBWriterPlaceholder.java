package tools.jackson.module.blackbird.ser;

import com.fasterxml.jackson.annotation.JsonFormat;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.jsontype.TypeSerializer;
import tools.jackson.databind.ser.BeanSerializer;
import tools.jackson.databind.ser.bean.BeanSerializerBase;
import tools.jackson.module.blackbird.codegen.CodegenDebug;

/**
 * Takes the place of a stock bean serializer from the modifier on: it is a
 * copy of that serializer (as a {@link BeanSerializer}), so databind's own
 * checks see a bean serializer, and it behaves as stock until resolution.
 * Resolving it resolves the stock state and generates the writer. Unless
 * wrapped, contextualization then hands out the writer, or the original
 * serializer when none was generated.
 */
final class BBWriterPlaceholder extends BeanSerializer
{
    // The serializer this copies (BeanSerializer or UnrolledBeanSerializer).
    // The copy shares its property writers, and resolution only assigns
    // serializers to those writers, so resolving this resolves the original
    // serializer as well.
    private final BeanSerializerBase _original;

    // In the wrapper of another modifier. This instance then stays there and
    // calls the writer: another delegatee would make databind replace the
    // resolved wrapper with a copy that it does not resolve.
    private final boolean _wrapped;

    private volatile ValueSerializer<Object> _codec;

    // Set once resolution generated no writer
    private volatile boolean _demoted;

    BBWriterPlaceholder(BeanSerializerBase src, boolean wrapped) {
        super(src);
        _original = src;
        _wrapped = wrapped;
    }

    @Override
    public void resolve(SerializationContext ctxt) {
        CodegenDebug.log(() -> "writer resolve " + handledType().getName());
        super.resolve(ctxt);
        ValueSerializer<Object> codec = BBWriterFactory.tryGenerate(this, _props, _filteredProps,
                _typeId != null, _serializationShape == JsonFormat.Shape.ARRAY, ctxt);
        _codec = codec;
        _demoted = (codec == null);
    }

    @Override
    public ValueSerializer<?> createContextual(SerializationContext ctxt, BeanProperty property) {
        ValueSerializer<?> contextual = super.createContextual(ctxt, property);
        if (contextual != this || _wrapped) {
            return contextual;
        }
        ValueSerializer<Object> codec = _codec;
        if (codec != null) {
            return codec;
        }
        return _demoted ? _original : this;
    }

    private ValueSerializer<Object> _writer() {
        ValueSerializer<Object> codec = _codec;
        return (codec != null) ? codec : _original;
    }

    @Override
    public void serialize(Object value, JsonGenerator g, SerializationContext ctxt) {
        _writer().serialize(value, g, ctxt);
    }

    @Override
    public void serializeWithType(Object value, JsonGenerator g, SerializationContext ctxt,
            TypeSerializer typeSer) {
        _writer().serializeWithType(value, g, ctxt, typeSer);
    }
}
