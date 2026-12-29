package tools.jackson.module.blackbird.deser;

import com.fasterxml.jackson.annotation.JsonFormat;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.bean.BeanDeserializerBase;
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer;
import tools.jackson.databind.jsontype.TypeDeserializer;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.StaticCodecs;

/**
 * The builder-based counterpart of {@link BBReaderPlaceholder}: a copy of
 * the stock {@link BuilderBasedDeserializer} that generates the builder
 * codec when resolved, and hands out an exact-class copy of the resolved
 * stock state when no codec is generated.
 */
final class BBBuilderPlaceholder extends BuilderBasedDeserializer
{
    private final boolean _declaresViews;

    // StaticCodecs.Hidden (codecs generated at run time) or the source of STATIC codecs
    private final StaticCodecs _staticCodecs;

    private volatile ValueDeserializer<Object> _codec;

    // Set once resolution generated no codec
    private volatile boolean _demoted;

    // Strict mode: why resolution failed. Databind drops this placeholder
    // then, but a type in a cycle with this one can keep it.
    private volatile Throwable _failure;

    // A plain BuilderBasedDeserializer with this placeholder's resolved and
    // contextualized state, made on first demoted contextualization
    private volatile BeanDeserializerBase _stock;

    BBBuilderPlaceholder(BuilderBasedDeserializer src, boolean declaresViews, StaticCodecs staticCodecs) {
        super(src);
        _declaresViews = declaresViews;
        _staticCodecs = staticCodecs;
    }

    @Override
    public void resolve(DeserializationContext ctxt) {
        if (!_staticCodecs.strict()) {
            resolveCodec(ctxt);
            return;
        }
        try {
            resolveCodec(ctxt);
        } catch (Throwable e) {
            _failure = e;
            throw e;
        }
    }

    private void checkResolved() {
        Throwable failure = _failure;
        if (failure != null) {
            throw StaticCodecs.StrictModeException.of(handledType(), Direction.DESERIALIZER, failure);
        }
    }

    private void resolveCodec(DeserializationContext ctxt) {
        CodegenDebug.log(() -> "reader resolve " + handledType().getName());
        super.resolve(ctxt);
        // A builder without a build method (the builder is the value) keeps
        // the stock path.
        ValueDeserializer<Object> codec = null;
        if (_buildMethod == null) {
            CodegenDebug.log("reader gate: builder without build method");
            _staticCodecs.gated(handledType(), Direction.DESERIALIZER,
                    "builder without build method");
        } else {
            codec = BBReaderFactory.tryGenerate(new BBReaderFactory.Source(this, _anySetter,
                    _injectables != null, _beanProperties, _propertyBasedCreator,
                    _nonStandardCreation,
                    (_delegateDeserializer != null) || (_arrayDelegateDeserializer != null),
                    _externalTypeIdHandler != null, _unwrappedPropertyHandler != null,
                    _serializationShape == JsonFormat.Shape.ARRAY, _buildMethod),
                    ctxt, _declaresViews, _staticCodecs);
        }
        _codec = codec;
        _demoted = (codec == null);
    }

    // As in BBReaderPlaceholder: contextualize this resolved instance, then
    // hand out the codec or the stock copy (made after contextualization)
    // when that leaves it as it is.
    @Override
    public ValueDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property) {
        checkResolved();
        ValueDeserializer<?> contextual = super.createContextual(ctxt, property);
        if (contextual != this) {
            return contextual;
        }
        ValueDeserializer<Object> codec = _codec;
        if (codec != null) {
            return codec;
        }
        if (!_demoted) {
            return this;
        }
        BeanDeserializerBase stock = _stock;
        if (stock == null) {
            stock = withBeanProperties(_beanProperties);
            _stock = stock;
        }
        return stock;
    }

    // Stock createContextual initializes the name matcher of the property
    // map on every contextualization; generation already did, for this map
    // and this mapper's stream factory (BBReaderFactory), so with a codec
    // the map is not rebuilt: only this instance's cached view of it is set.
    @Override
    protected void initNameMatcher(DeserializationContext ctxt) {
        if (_codec == null) {
            super.initNameMatcher(ctxt);
            return;
        }
        _propertyNameMatcher = _beanProperties.getNameMatcher();
        _propertiesByIndex = _beanProperties.getNameMatcherProperties();
    }

    @Override
    public Object deserialize(JsonParser p, DeserializationContext ctxt) {
        ValueDeserializer<Object> codec = _codec;
        if (codec != null) {
            return codec.deserialize(p, ctxt);
        }
        checkResolved();
        return super.deserialize(p, ctxt);
    }

    @Override
    public Object deserialize(JsonParser p, DeserializationContext ctxt, Object bean) {
        checkResolved();
        return super.deserialize(p, ctxt, bean);
    }

    @Override
    public Object deserializeWithType(JsonParser p, DeserializationContext ctxt,
            TypeDeserializer typeDeserializer) {
        checkResolved();
        return super.deserializeWithType(p, ctxt, typeDeserializer);
    }
}
