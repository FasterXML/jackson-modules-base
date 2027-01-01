package tools.jackson.module.blackbird.ser;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.introspect.AnnotatedField;
import tools.jackson.databind.introspect.AnnotatedMethod;
import tools.jackson.databind.ser.BeanPropertyWriter;
import tools.jackson.databind.ser.PropertyWriter;
import tools.jackson.databind.ser.bean.BeanSerializerBase;
import tools.jackson.databind.ser.impl.FilteredBeanPropertyWriter;
import tools.jackson.databind.ser.jdk.BooleanSerializer;
import tools.jackson.databind.ser.jdk.NumberSerializers;
import tools.jackson.databind.ser.jdk.StringSerializer;
import tools.jackson.databind.ser.std.NullSerializer;
import tools.jackson.databind.MapperFeature;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.StaticCodecs;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.ViewStrategy;
import tools.jackson.module.blackbird.codegen.WriterCodegen.GenWProp;
import tools.jackson.module.blackbird.codegen.WriterCodegen.WKind;
import tools.jackson.module.blackbird.codegen.MemberHandles;
import tools.jackson.module.blackbird.codegen.StaticLinkage;
import tools.jackson.module.blackbird.codegen.StaticLinkage.Link;
import tools.jackson.module.blackbird.internal.GeneratedWriterBase;
import tools.jackson.module.blackbird.internal.IndexMasks;
import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.CodegenFallbacks;

/**
 * Builds a generated serializer from a resolved stock bean serializer, or
 * returns null when the bean does not qualify. Same philosophy as the
 * deserializer side: anything not cheaply verifiable rides the stock
 * PropertyWriter from generated code. In a writer generated at run time,
 * member access goes through {@link MemberHandles}; what it cannot reach
 * demotes to stock. A STATIC writer links what {@link StaticLinkage} accepts; another
 * member is a STOCK arm.
 */
final class BBWriterFactory
{
    // Exact classes, per kind: a subclass may write differently, and the
    // serializer of another kind (registered for the type, say) writes the
    // value its own way, or fails.
    private static final Map<WKind, Class<?>> STOCK_SCALAR_SERS = Map.of(
            WKind.STRING, StringSerializer.class,
            WKind.INT, NumberSerializers.IntegerSerializer.class,
            WKind.LONG, NumberSerializers.LongSerializer.class,
            WKind.DOUBLE, NumberSerializers.DoubleSerializer.class,
            WKind.BOOLEAN, BooleanSerializer.class);

    private BBWriterFactory() {}

    // props and filtered: the resolved _props and _filteredProps of delegate,
    // which are protected. asArray: the bean's own shape is ARRAY.
    static ValueSerializer<Object> tryGenerate(BeanSerializerBase delegate,
            BeanPropertyWriter[] props, BeanPropertyWriter[] filtered, boolean hasTypeId,
            boolean asArray, SerializationContext ctxt, StaticCodecs staticCodecs) {
        // Asked before the stack can run out.
        boolean strict = staticCodecs.strict();
        ValueSerializer<Object> codec;
        try {
            codec = shipped(delegate, props, filtered, hasTypeId, asArray, ctxt, staticCodecs);
            if (codec == null) {
                codec = generate(delegate, props, filtered, hasTypeId, asArray, ctxt,
                        staticCodecs);
            }
        } catch (StackOverflowError e) {
            // Generation ran out of stack deep in a recursive resolution: the
            // stock path, which needs no generation, can still complete the
            // call. Nothing more (not even logging) runs on the nearly
            // exhausted stack.
            staticCodecs.stackOverflowed();
            if (strict) {
                throw e;
            }
            return null;
        } catch (VirtualMachineError | StaticCodecs.StrictModeException e) {
            // Out of memory or a broken JVM, not a generator bug: never demote.
            throw e;
        } catch (Throwable t) {
            if (CodegenDebug.ENABLED) {
                CodegenDebug.log(() -> "writer tryGenerate " + delegate.handledType().getName() + " threw:");
                t.printStackTrace();
            }
            staticCodecs.failed(delegate.handledType(), Direction.SERIALIZER, t);
            CodegenFallbacks.generationFailure(delegate.handledType(), t);
            if (strict) {
                throw StaticCodecs.StrictModeException.of(delegate.handledType(),
                        Direction.SERIALIZER, t);
            }
            return null;
        }
        // Outside the try: tracing must not turn into a demotion of a codec
        // that generated fine.
        ValueSerializer<Object> result = codec;
        CodegenDebug.log(() -> "writer tryGenerate " + delegate.handledType().getName()
                + " -> " + (result == null ? "null (gated)" : result.getClass().getName()));
        return result;
    }

    // The bean's shipped codec, or null: one is made at run time.
    private static ValueSerializer<Object> shipped(BeanSerializerBase delegate,
            BeanPropertyWriter[] props, BeanPropertyWriter[] filtered, boolean hasTypeId,
            boolean asArray, SerializationContext ctxt, StaticCodecs staticCodecs) {
        try {
            StaticCodecs shipped = staticCodecs.shippedFirst(delegate.handledType());
            return (shipped == null) ? null : generate(delegate, props, filtered, hasTypeId, asArray, ctxt, shipped);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            CodegenFallbacks.generationFailure(delegate.handledType(), t);
            return null;
        }
    }

    private static ValueSerializer<Object> gate(StaticCodecs staticCodecs, Class<?> beanClass,
            String reason) {
        CodegenDebug.log(() -> "writer gate: " + reason);
        staticCodecs.gated(beanClass, Direction.SERIALIZER, reason);
        return null;
    }

    private static ValueSerializer<Object> generate(BeanSerializerBase delegate,
            BeanPropertyWriter[] beanProps, BeanPropertyWriter[] filtered, boolean hasTypeId,
            boolean asArray, SerializationContext ctxt, StaticCodecs staticCodecs)
            throws ReflectiveOperationException {
        // Stock contextualizes an array-shaped bean to its as-array
        // serializer, which writes with its own loop and calls back into the
        // placeholder only on stock paths (unwrapping, copies), never into a
        // writer codec.
        if (asArray) {
            return gate(staticCodecs, delegate.handledType(), "array shape");
        }
        if (delegate.usesObjectId() || delegate.getFilterId() != null) {
            return gate(staticCodecs, delegate.handledType(), "object id or filter id");
        }
        Class<?> beanClass = delegate.handledType();
        if (staticCodecs.linksStatically() && StaticLinkage.ofPlatform(beanClass)) {
            return gate(staticCodecs, delegate.handledType(), "class of the JDK");
        }
        List<GenWProp> props = new ArrayList<>();
        for (Iterator<PropertyWriter> it = delegate.properties(); it.hasNext(); ) {
            PropertyWriter writer = it.next();
            props.add(classify(writer, staticCodecs.linksStatically() ? beanClass : null,
                    staticCodecs.oneLoader()));
        }
        if (props.isEmpty()) {
            return gate(staticCodecs, delegate.handledType(), "no props");
        }
        boolean includeByDefault = ctxt.isEnabled(MapperFeature.DEFAULT_VIEW_INCLUSION);
        // A @JsonTypeId property replaces the resolver-computed type id, which
        // the generated serializeWithType does not model; such beans keep the
        // base class's whole-call forwarding for typed writes.
        boolean nativePolyWrites = !hasTypeId;
        // STATIC: the writer from staticCodecs, or null (stock). HIDDEN: null
        // when the writer would be too large to JIT-compile.
        return staticCodecs.writer(beanClass, props, delegate,
                viewStrategy(beanProps, filtered, props, includeByDefault), includeByDefault,
                nativePolyWrites);
    }

    // Under an active view stock writes the resolved filtered-writer array
    // (_filteredProps, or every property when there is none). The generated
    // code derives visibility from each property's views instead, which is
    // only the same as long as the array is the one processViews builds:
    // with no array, views cannot affect the output at all (NONE); an array
    // anything else built (a filtered writer replaced, nulled or added by
    // updateBuilder, a processViews or constructFilteredBeanWriter override)
    // DELEGATEs the view-active call to stock. Otherwise, as processViews:
    // no property declares a view, so with default inclusion off an active
    // view hides every property and the rare view-active call DELEGATEs to
    // stock's write-nothing path, keeping the no-view hot path free of
    // per-property tests. Properties with views take MASK (fast path under
    // views) up to 64 properties, DELEGATE beyond. Visibility is read per
    // property from BeanPropertyWriter.getViews.
    private static ViewStrategy viewStrategy(BeanPropertyWriter[] beanProps,
            BeanPropertyWriter[] filtered, List<GenWProp> props, boolean includeByDefault) {
        if (filtered == null) {
            return ViewStrategy.NONE;
        }
        if (!isStockViewArray(beanProps, filtered, includeByDefault)) {
            CodegenDebug.log("writer views: non-stock filtered writers, delegating");
            return ViewStrategy.DELEGATE;
        }
        boolean viewsFound = false;
        for (GenWProp p : props) {
            if (p.stock() instanceof BeanPropertyWriter bpw
                    && bpw.getViews() != null && bpw.getViews().length > 0) {
                viewsFound = true;
                break;
            }
        }
        if (!viewsFound) {
            return includeByDefault ? ViewStrategy.NONE : ViewStrategy.DELEGATE;
        }
        return IndexMasks.fits(props.size()) ? ViewStrategy.MASK : ViewStrategy.DELEGATE;
    }

    // Whether filtered is what BeanSerializerFactory.processViews builds
    // from props: an unannotated property as itself (default inclusion on)
    // or left out (off), one with views as a stock FilteredBeanPropertyWriter
    // with the same name and views. Which writer a stock filtered writer
    // wraps is not visible (its delegate field is in a private class of a
    // package that databind does not open), so one built by
    // constructViewBased around a different writer for the same property
    // (say, a wrapper that changes the value) is taken as stock: under an
    // active view the generated writer then writes props[i], not the wrapper.
    private static boolean isStockViewArray(BeanPropertyWriter[] props,
            BeanPropertyWriter[] filtered, boolean includeByDefault) {
        if (filtered.length != props.length) {
            return false;
        }
        for (int i = 0; i < props.length; i++) {
            BeanPropertyWriter prop = props[i];
            BeanPropertyWriter f = filtered[i];
            Class<?>[] views = prop.getViews();
            if (views == null || views.length == 0) {
                if (f != (includeByDefault ? prop : null)) {
                    return false;
                }
            } else if (f == null
                    || f.getClass().getEnclosingClass() != FilteredBeanPropertyWriter.class
                    || !f.getName().equals(prop.getName())
                    || !Arrays.equals(f.getViews(), views)) {
                return false;
            }
        }
        return true;
    }

    // A generated arm writes the value directly, so every per-property
    // feature of BeanPropertyWriter.serializeAsProperty that it skips must be
    // absent: a value type serializer (polymorphic values, default typing),
    // an applied view, suppression of values, and, for values that can be
    // null, a null serializer other than the default one (the arm writes JSON
    // null itself, or nothing when nulls are suppressed).
    // beanClass: STATIC linkage, which links the member (StaticLinkage)
    // instead of unreflecting it; null for a writer generated at run time.
    private static GenWProp classify(PropertyWriter writer, Class<?> beanClass,
            boolean oneLoader) {
        if (writer.getClass() != BeanPropertyWriter.class) {
            return stock(writer, writer.getClass().getName());
        }
        BeanPropertyWriter bpw = (BeanPropertyWriter) writer;
        if (bpw.getSuppressableValue() != null) {
            return stock(writer, "inclusion depends on the value");
        }
        if (bpw.getTypeSerializer() != null) {
            return stock(writer, "polymorphic value");
        }
        if (bpw.getApplyView() != null) {
            return stock(writer, "applied view");
        }
        Class<?> raw;
        MethodHandle handle = null;
        Link link = null;
        try {
            if (bpw.getMember() instanceof AnnotatedMethod am
                    && am.getAnnotated() != null
                    && am.getAnnotated().getParameterCount() == 0) {
                Method getter = am.getAnnotated();
                raw = getter.getReturnType();
                if (beanClass == null) {
                    handle = MemberHandles.getter(getter);
                } else {
                    link = StaticLinkage.getter(getter, beanClass, oneLoader);
                }
            } else if (bpw.getMember() instanceof AnnotatedField af
                    && af.getAnnotated() != null
                    && !Modifier.isStatic(af.getAnnotated().getModifiers())) {
                Field field = af.getAnnotated();
                raw = field.getType();
                if (beanClass == null) {
                    handle = MemberHandles.fieldGetter(field);
                } else {
                    link = StaticLinkage.fieldGet(field, beanClass, oneLoader);
                }
            } else {
                return stock(writer, NO_ACCESS);
            }
        } catch (IllegalAccessException | RuntimeException e) {
            return stock(writer, NO_ACCESS);
        }
        if (beanClass != null && link == null) {
            return stock(writer, NO_ACCESS);
        }
        if (beanClass != null && !StaticLinkage.sharesTypes(link, beanClass, oneLoader)) {
            return stock(writer, StaticCodecs.OTHER_LOADER);
        }
        // Stock skips a null value only when the property has no null serializer.
        ValueSerializer<Object> nullSer = bpw.getNullSerializer();
        boolean skipNull = bpw.willSuppressNulls() && nullSer == null && !raw.isPrimitive();
        if (!raw.isPrimitive() && !skipNull && (nullSer == null
                || nullSer.getClass() != NullSerializer.class)) {
            return stock(writer, "custom null serializer");
        }
        ValueSerializer<Object> valueSer = bpw.getSerializer();
        // STATIC: any bean serializer (as in BBReaderFactory.withValueKind).
        if (!raw.isPrimitive() && ((beanClass == null) ? valueSer instanceof GeneratedWriterBase
                : valueSer instanceof BeanSerializerBase)) {
            return new GenWProp(WKind.CHILD, writer, bpw.getSerializedName(),
                    valueSer, handle, link, skipNull, null);
        }
        WKind kind = scalarKind(raw);
        if (kind == null || valueSer == null
                || valueSer.getClass() != STOCK_SCALAR_SERS.get(kind) || skipNull) {
            return raw.isPrimitive() ? stock(writer, raw.getName() + " value written by "
                            + (valueSer == null ? "no serializer" : valueSer.getClass().getName()))
                    : new GenWProp(WKind.VALUE, writer, bpw.getSerializedName(), valueSer,
                            handle, link, skipNull, null);
        }
        return new GenWProp(kind, writer, bpw.getSerializedName(), null, handle, link, false,
                null);
    }

    private static final String NO_ACCESS = StaticCodecs.NO_GETTER;

    private static GenWProp stock(PropertyWriter writer, String reason) {
        CodegenDebug.log(() -> "writer prop stock: " + writer.getName() + ": " + reason);
        return new GenWProp(WKind.STOCK, writer, null, null, null, null, false, reason);
    }

    private static WKind scalarKind(Class<?> raw) {
        if (raw == String.class) {
            return WKind.STRING;
        }
        if (raw == int.class) {
            return WKind.INT;
        }
        if (raw == long.class) {
            return WKind.LONG;
        }
        if (raw == double.class) {
            return WKind.DOUBLE;
        }
        if (raw == boolean.class) {
            return WKind.BOOLEAN;
        }
        return null;
    }
}
