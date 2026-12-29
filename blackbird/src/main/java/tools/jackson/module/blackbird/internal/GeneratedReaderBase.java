package tools.jackson.module.blackbird.internal;

import java.util.ArrayList;
import java.util.List;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.ReadableObjectId;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.UnresolvedForwardReference;
import tools.jackson.databind.deser.bean.BeanDeserializer;
import tools.jackson.databind.deser.bean.BeanPropertyMap;
import tools.jackson.databind.deser.bean.PropertyValueBuffer;
import tools.jackson.databind.deser.std.StdValueInstantiator;
import tools.jackson.databind.introspect.AnnotatedMember;
import tools.jackson.databind.util.NameTransformer;
import tools.jackson.databind.util.TokenBuffer;

/**
 * Superclass for generated POJO and record codecs (builder codecs extend
 * {@link GeneratedBuilderBase}). A codec is a copy of the resolved stock
 * {@link BeanDeserializer} whose {@code deserialize} method the generated
 * class overrides with the per-bean loop: everything else, and every input
 * the loop does not model, is the stock implementation, and databind sees a
 * {@code BeanDeserializer} wherever it checks for one. The helpers below are
 * the cold paths of the generated loop; each one calls the stock code for
 * the same situation. Not API.
 */
public abstract class GeneratedReaderBase extends BeanDeserializer
{
    // One "name=KIND" entry per arm, for diagnostics and tests.
    private final String _layout;

    private final ViewMasks _viewMasks = new ViewMasks(this::_computeViewMask);

    protected GeneratedReaderBase(BeanDeserializer src, BeanPropertyMap props, String layout) {
        // Built from the resolved deserializer, with the bean property map
        // whose name matcher is initialized.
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

    // A copy of a resolved deserializer: nothing left to resolve.
    @Override
    public void resolve(DeserializationContext ctxt) { }

    // The generated deserialize hands inputs it does not model here.
    protected final Object _stockDeserialize(JsonParser p, DeserializationContext ctxt) {
        return super.deserialize(p, ctxt);
    }

    // BeanDeserializer unwraps only for its exact class (subclasses "MUST
    // override"); an exact-class copy of this state does what it would. The
    // field guards against recursive unwrapping, as in stock.
    @Override
    public ValueDeserializer<Object> unwrappingDeserializer(DeserializationContext ctxt,
            NameTransformer transformer) {
        if (_currentlyTransforming == transformer) {
            return this;
        }
        _currentlyTransforming = transformer;
        try {
            return withBeanProperties(_beanProperties).unwrappingDeserializer(ctxt, transformer);
        } finally {
            _currentlyTransforming = null;
        }
    }

    /*
    /**********************************************************************
    /* Failures
    /**********************************************************************
     */

    // The no-arg constructor handle threw: what StdValueInstantiator
    // .createUsingDefault does (the factory uses the handle only with exactly
    // that instantiator). Returns a problem handler's replacement value.
    protected final Object _instantiationFailure(DeserializationContext ctxt, Throwable t) {
        return ReaderSupport.creatorProblem((StdValueInstantiator) _valueInstantiator, ctxt,
                null, t);
    }

    // Called from the generated exception handler that covers every property
    // arm: the stock loop's wrapAndThrow, so property errors carry the
    // reference path. inputName is the name the generated arm read, or null
    // for a bean without aliases or case-insensitive matching, where it always
    // is the property's own name; resolved here, so the arms pay nothing for
    // such beans. Always throws; the return type only satisfies the generated
    // athrow.
    protected final RuntimeException _propertyException(Throwable t, Object beanOrNull,
            SettableBeanProperty prop, String inputName, DeserializationContext ctxt) {
        Object ref = (beanOrNull == null) ? handledType() : beanOrNull;
        throw wrapAndThrow(t, ref, _failedPropertyName(inputName, prop), ctxt);
    }

    // A generated store (setter call or field write) threw: what the stock
    // property throws for it, through the stock loop's wrapAndThrow.
    protected final RuntimeException _storeFailure(Throwable t, Object bean,
            Object childValue, SettableBeanProperty prop, JsonParser p,
            String inputName, DeserializationContext ctxt) {
        throw wrapAndThrow(ReaderSupport.storeException(t, childValue, prop, p), bean,
                _failedPropertyName(inputName, prop), ctxt);
    }

    /*
    /**********************************************************************
    /* POJO loop helpers
    /**********************************************************************
     */

    // Right after construction, before the property loop: the placement
    // stock deserializeFromObject uses, so values from the document override
    // injected values exactly like stock.
    protected final void _injectValues(DeserializationContext ctxt, Object bean) {
        injectValuesBeforeInput(ctxt, bean);
    }

    // A name the matcher does not know: stock handleUnknownVanilla (ignored
    // names, then the any-setter, then unknown-property handling).
    protected final void _handleUnknown(JsonParser p, DeserializationContext ctxt,
            Object bean) {
        String name = p.currentName();
        p.nextToken();
        handleUnknownVanilla(p, ctxt, bean, name);
    }

    // Non-Jackson exceptions (like ones from a DeserializationProblemHandler) get
    // the property as their path; stock lets them through as they are. All routes
    // to unknown-property handling come here, including those of stock code the
    // codec inherits, and buffered unknown properties of beans with a creator.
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

    // Neither a name nor the end of the object where a name was expected.
    protected final Object _unexpectedToken(JsonParser p, DeserializationContext ctxt,
            Object bean) {
        return _handleUnexpectedWithin(p, ctxt, bean);
    }

    /*
    /**********************************************************************
    /* Creator loop helpers (a component is an argument of the creator)
    /**********************************************************************
     */

    // A name no component takes: the order of the stock property-based
    // loop. An ignored component of a record is still a bean property, so a
    // view can hide it. Ignored names go through ignored-property handling at once;
    // other names are skipped when stock would skip them, and otherwise
    // buffered, to be reported against the bean once it exists (see
    // _creatorFinish). Returns the buffer, created on first use.
    protected final Object _creatorUnknown(JsonParser p, DeserializationContext ctxt,
            Object buffered) {
        String name = p.currentName();
        p.nextToken();
        Class<?> activeView = _needViewProcesing ? ctxt.getActiveView() : null;
        if (activeView != null) {
            int ix = _propNameMatcher.matchName(name);
            if (ix >= 0 && !_propsByIndex[ix].visibleInView(activeView)) {
                handleUnexpectedView(p, ctxt, _propsByIndex[ix], activeView);
                return buffered;
            }
        }
        if (_isIgnoredName(name)) {
            handleIgnoredProperty(p, ctxt, handledType(), name);
            return buffered;
        }
        if (_shouldSkipUnknowns(ctxt)) {
            p.skipChildren();
            return buffered;
        }
        TokenBuffer tb = (buffered == null) ? ctxt.bufferForInputBuffering(p)
                : (TokenBuffer) buffered;
        tb.writeName(name);
        tb.copyCurrentStructure(p);
        return tb;
    }

    // A component value that is a forward Object Id reference: what the
    // stock property-based loop does ([databind#3030]). The component gets
    // null, and the reference resolves against the bean once it exists
    // (see _creatorFinish). Returns the referrings, a list
    // created on first use.
    protected final Object _creatorForwardRef(DeserializationContext ctxt,
            SettableBeanProperty prop, UnresolvedForwardReference ref, Object referrings) {
        CreatorReferring referring = new CreatorReferring(ctxt, ref, prop);
        ref.getRoid().appendReferring(referring);
        @SuppressWarnings("unchecked")
        List<CreatorReferring> list = (referrings == null) ? new ArrayList<>()
                : (List<CreatorReferring>) referrings;
        list.add(referring);
        return list;
    }

    // After construction, with forward-reference referrings and/or buffered
    // unknown properties (either may be null): what stock
    // _deserializeUsingPropertyBased does. For a built bean the references
    // resolve against it, then the unknown properties replay. For a null one
    // (a creator or problem handler returned null), as stock
    // _handleNullFromPropsBasedCreator, the unknown properties are handled
    // first, and a reference that resolved before construction is dropped
    // ([databind#6325]).
    @SuppressWarnings("unchecked")
    protected final Object _creatorFinish(DeserializationContext ctxt, Object bean,
            Object referrings, Object buffered) {
        if (bean == null && buffered != null) {
            handleUnknownProperties(ctxt, null, (TokenBuffer) buffered);
        }
        if (referrings != null) {
            for (CreatorReferring referring : (List<CreatorReferring>) referrings) {
                referring.setBean(bean);
            }
        }
        if (bean == null || buffered == null) {
            return bean;
        }
        // A factory method can return a subclass.
        if (bean.getClass() != handledType()) {
            return handlePolymorphic(null, ctxt, bean, (TokenBuffer) buffered);
        }
        return handleUnknownProperties(ctxt, bean, (TokenBuffer) buffered);
    }

    // The stock BeanDeserializer.BeanReferring, which is not accessible; keep
    // in step with it (BBCodecStockChecksTest compares the two).
    private static final class CreatorReferring extends ReadableObjectId.Referring {
        private final DeserializationContext _context;
        private final SettableBeanProperty _prop;
        private Object _bean;
        private Object _resolvedValue;

        CreatorReferring(DeserializationContext ctxt, UnresolvedForwardReference ref,
                SettableBeanProperty prop) {
            super(ref, prop.getType());
            _context = ctxt;
            _prop = prop;
        }

        void setBean(Object bean) {
            _bean = bean;
            // [databind#6325]: no bean (the creator returned null) to apply
            // the reference to, so it is dropped.
            if (bean == null) {
                _resolvedValue = null;
                return;
            }
            if (_resolvedValue != null) {
                _prop.set(_context, _bean, _resolvedValue);
                _resolvedValue = null;
            }
        }

        @Override
        public void handleResolvedForwardReference(DeserializationContext ctxt,
                Object id, Object value) {
            if (_bean == null) {
                _resolvedValue = value;
            } else {
                _prop.set(ctxt, _bean, value);
            }
        }
    }

    // Creator codecs call the constructor or factory method directly only when every
    // component was supplied or has its absent value without the stock
    // creator (not required, FAIL_ON_MISSING_CREATOR_PROPERTIES off), every
    // primitive component received its exact wrapper (not null or another
    // type from a custom deserializer), and FAIL_ON_NULL_CREATOR_PROPERTIES
    // is off. Everything else ends here: values holds the components (boxed,
    // or the raw stock value, in creator-index order) and seen marks the ones
    // the document supplied or the generated code filled with their absent
    // value. Without a failure, the stock creator completes the arguments
    // (absent values, required and FAIL_ON_MISSING /
    // FAIL_ON_NULL_CREATOR_PROPERTIES checks) and constructs. A failure with a
    // component missing is that of the first missing one's absent value. Any
    // other failure is the constructor's, and goes where StdValueInstantiator
    // sends it. Either way a failure ends in wrapInstantiationProblem, as in
    // the stock loop. If a problem handler gives a value there, that value is
    // the result as it is, without _creatorFinish.
    protected final Object _creatorBuild(JsonParser p, DeserializationContext ctxt, long seen,
            Object[] values, Throwable failure, Object referrings, Object buffered) {
        SettableBeanProperty[] props = _propertyBasedCreator.allPropertiesInOrder();
        int firstAbsent = Long.numberOfTrailingZeros(~seen);
        if (firstAbsent < props.length && failure != null) {
            if (failure instanceof RawAbsentValue raw) {
                values[firstAbsent] = raw._value;
                seen |= 1L << firstAbsent;
            } else {
                return _absentValueProblem(ctxt, props[firstAbsent], failure);
            }
        } else if (failure != null) {
            Object bean;
            try {
                bean = ReaderSupport.creatorProblem((StdValueInstantiator) _valueInstantiator,
                        ctxt, values, failure);
            } catch (Exception e) {
                return wrapInstantiationProblem(ctxt, e);
            }
            return _creatorFinish(ctxt, bean, referrings, buffered);
        }
        PropertyValueBuffer buffer = _propertyBasedCreator.startBuilding(p, ctxt, null, false);
        for (int i = 0; i < props.length; i++) {
            if (IndexMasks.isSet(seen, i)) {
                buffer.assignParameter(props[i], values[i]);
            }
        }
        Object bean;
        try {
            bean = _propertyBasedCreator.build(ctxt, buffer);
        } catch (Exception e) {
            return wrapInstantiationProblem(ctxt, e);
        }
        return _creatorFinish(ctxt, bean, referrings, buffered);
    }

    // As stock PropertyValueBuffer._findMissing and the stock loop. The provider
    // must not be asked again.
    private Object _absentValueProblem(DeserializationContext ctxt, SettableBeanProperty prop,
            Throwable failure) {
        if (failure instanceof JacksonException e) {
            AnnotatedMember member = prop.getMember();
            if (member != null) {
                e.prependPath(member.getDeclaringClass(), prop.getName());
            }
        }
        return wrapInstantiationProblem(ctxt, failure);
    }

    // Thrown by a generated absent-value method: the value is not the exact
    // wrapper of its primitive component.
    protected static RuntimeException _rawAbsentValue(Object value) {
        return new RawAbsentValue(value);
    }

    @SuppressWarnings("serial")
    private static final class RawAbsentValue extends RuntimeException {
        private final transient Object _value;

        RawAbsentValue(Object value) {
            super(null, null, false, false);
            _value = value;
        }
    }

    /*
    /**********************************************************************
    /* Views and class data
    /**********************************************************************
     */

    // Called by generated code once per view-active call.
    protected final long _viewMask(Class<?> view) {
        return _viewMasks.maskFor(view);
    }

    // Overridden by generated codecs that filter per view: bit i reports
    // whether property arm i is visible in the given view. Codecs that
    // delegate view-active calls whole (more than 64 properties) never call
    // the mask machinery.
    protected long _computeViewMask(Class<?> view) {
        throw new UnsupportedOperationException("codec has no view mask");
    }

    // An arm hidden in the active view, the parser on the value token.
    protected final void _hiddenView(JsonParser p, DeserializationContext ctxt,
            SettableBeanProperty prop) {
        handleUnexpectedView(p, ctxt, prop, ctxt.getActiveView());
    }
}
