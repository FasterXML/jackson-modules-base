package tools.jackson.module.blackbird.internal;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.bean.BeanPropertyMap;
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer;

/**
 * Superclass for generated builder codecs: a copy of the resolved stock
 * {@link BuilderBasedDeserializer} whose {@code deserialize} method the
 * generated class overrides; the counterpart of {@link GeneratedReaderBase},
 * whose comments apply. Not API.
 */
public abstract class GeneratedBuilderBase extends BuilderBasedDeserializer
{
    private final String _layout;

    private final ViewMasks _viewMasks = new ViewMasks(this::_computeViewMask);

    protected GeneratedBuilderBase(BuilderBasedDeserializer src, BeanPropertyMap props,
            String layout) {
        super(src, props);
        _layout = layout;
        _propertiesContextualized = true;
    }

    /** The generated arms, as "name=KIND" entries in arm order. */
    public final String codecLayout() {
        return _layout;
    }

    @Override
    public String toString() {
        return "BBReader[" + handledType().getName() + ": " + _layout + "]";
    }

    @Override
    public void resolve(DeserializationContext ctxt) { }

    protected final Object _stockDeserialize(JsonParser p, DeserializationContext ctxt) {
        return super.deserialize(p, ctxt);
    }

    // The build method threw: what BuilderBasedDeserializer.finishBuild does.
    protected final Object _buildFailure(DeserializationContext ctxt, Throwable t) {
        return wrapInstantiationProblem(ctxt, t);
    }

    // The generated code calls the build method itself only on an instance
    // of the builder class; anything else a with-method or a problem handler
    // produced (the built target, null, another type) goes to the stock
    // finishBuild, which returns the target as-is and reports the rest.
    protected final boolean _isBuilder(Object builder) {
        return handledType().isInstance(builder);
    }

    protected final Object _finishBuild(DeserializationContext ctxt, Object builder) {
        return finishBuild(ctxt, builder);
    }

    // As in stock, a failing property is reported under the name as written
    // in the input (an alias, another case). inputName is the name the
    // generated arm read, or null for a bean without aliases or
    // case-insensitive matching, where it always is the property's own name;
    // resolved here, so the arms pay nothing for such beans.
    protected final RuntimeException _propertyException(Throwable t, Object builder,
            SettableBeanProperty prop, String inputName, DeserializationContext ctxt) {
        throw wrapAndThrow(t, builder, _failedPropertyName(inputName, prop), ctxt);
    }

    protected final RuntimeException _storeFailure(Throwable t, Object builder,
            Object childValue, SettableBeanProperty prop, JsonParser p,
            String inputName, DeserializationContext ctxt) {
        throw wrapAndThrow(ReaderSupport.storeException(t, childValue, prop, p), builder,
                _failedPropertyName(inputName, prop), ctxt);
    }

    protected final void _injectValues(DeserializationContext ctxt, Object builder) {
        injectValuesBeforeInput(ctxt, builder);
    }

    protected final void _handleUnknown(JsonParser p, DeserializationContext ctxt,
            Object builder) {
        String name = p.currentName();
        p.nextToken();
        handleUnknownVanilla(p, ctxt, builder, name);
    }

    // Non-Jackson exceptions (like ones from a DeserializationProblemHandler) get
    // the property as their path; stock lets them through as they are. All routes
    // to unknown-property handling come here, including those of stock code the
    // codec inherits, and buffered unknown properties of records.
    @Override
    protected void handleUnknownProperty(JsonParser p, DeserializationContext ctxt,
            Object beanOrClass, String propName) {
        try {
            super.handleUnknownProperty(p, ctxt, beanOrClass, propName);
        } catch (JacksonException e) { // has its path already
            throw e;
        } catch (Exception e) {
            throw wrapAndThrow(e, (beanOrClass == null) ? handledType() : beanOrClass,
                    propName, ctxt);
        }
    }

    // As in the stock vanilla loop, whatever the unexpected-token handling
    // returns is then built.
    protected final Object _unexpectedToken(JsonParser p, DeserializationContext ctxt,
            Object builder) {
        return finishBuild(ctxt, _handleUnexpectedWithin(p, ctxt, builder));
    }

    protected final long _viewMask(Class<?> view) {
        return _viewMasks.maskFor(view);
    }

    protected long _computeViewMask(Class<?> view) {
        throw new UnsupportedOperationException("codec has no view mask");
    }

    protected final void _hiddenView(JsonParser p, DeserializationContext ctxt,
            SettableBeanProperty prop) {
        handleUnexpectedView(p, ctxt, prop, ctxt.getActiveView());
    }
}
