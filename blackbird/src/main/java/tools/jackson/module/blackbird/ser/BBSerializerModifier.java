package tools.jackson.module.blackbird.ser;

import java.lang.reflect.Modifier;

import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.SerializationConfig;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.ser.BeanSerializer;
import tools.jackson.databind.ser.UnrolledBeanSerializer;
import tools.jackson.databind.ser.ValueSerializerModifier;
import tools.jackson.databind.ser.bean.BeanSerializerBase;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.StaticCodecs;
import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.CodegenFallbacks;

/**
 * Wraps eligible stock bean serializers in a placeholder that gets a per-bean
 * writer at resolve time (one it generates, or a prebaked one). Every gate
 * that fails leaves the stock serializer in place.
 */
public class BBSerializerModifier extends ValueSerializerModifier
{
    private static final long serialVersionUID = 1L;

    // StaticCodecs.Hidden: HIDDEN linkage (generate); otherwise the source of STATIC codecs
    private final StaticCodecs _staticCodecs;

    // Member access rides databind's own fixAccess (see MemberHandles), so
    // no lookup is needed.
    public BBSerializerModifier() {
        _staticCodecs = new StaticCodecs.Hidden();
    }

    public BBSerializerModifier(StaticCodecs staticCodecs) {
        _staticCodecs = staticCodecs;
    }

    @Override
    public ValueSerializer<?> modifySerializer(SerializationConfig config,
            BeanDescription.Supplier beanDescRef, ValueSerializer<?> serializer)
    {
        // Gate failures of any kind leave the stock serializer in place. The
        // reflective gates can throw for exotic classes (a bean from a foreign
        // classloader with inconsistent InnerClasses metadata raises
        // IncompatibleClassChangeError from getEnclosingClass), and an
        // acceleration modifier must not break a bean stock databind handles,
        // except in strict mode.
        try {
            return doModify(config, beanDescRef, serializer);
        } catch (RuntimeException | LinkageError e) {
            CodegenFallbacks.gateFailure(beanDescRef.getBeanClass(), e);
            _staticCodecs.failed(beanDescRef.getBeanClass(), Direction.SERIALIZER, e);
            if (_staticCodecs.strict()) {
                throw StaticCodecs.StrictModeException.of(beanDescRef.getBeanClass(),
                        Direction.SERIALIZER, e);
            }
            return serializer;
        }
    }

    private ValueSerializer<?> doModify(SerializationConfig config,
            BeanDescription.Supplier beanDescRef, ValueSerializer<?> serializer)
    {
        if (serializer.getClass() != BeanSerializer.class
                && serializer.getClass() != UnrolledBeanSerializer.class) {
            // Databind asks for every type: only a bean loses acceleration here.
            return (serializer instanceof BeanSerializerBase)
                    ? skip(beanDescRef, serializer, serializer.getClass().getName())
                    : serializer;
        }
        // Non-static inner classes stay stock for symmetry with the reader
        // side; no other class-shape gate remains here: a writer generated at
        // run time never names the bean class, and a STATIC one names only
        // classes StaticLinkage accepts. The static check runs first: for a
        // static member class redefined in a foreign classloader,
        // getEnclosingClass raises IncompatibleClassChangeError (its
        // InnerClasses metadata resolves to the parent-loaded owner), and
        // such beans accelerate now.
        Class<?> beanClass = beanDescRef.getBeanClass();
        if (!Modifier.isStatic(beanClass.getModifiers())
                && beanClass.getEnclosingClass() != null) {
            return skip(beanDescRef, serializer, "non-static inner class");
        }
        _staticCodecs.planning(config, beanDescRef, Direction.SERIALIZER);
        return new BBWriterPlaceholder((BeanSerializerBase) serializer, _staticCodecs);
    }

    private ValueSerializer<?> skip(BeanDescription.Supplier beanDescRef,
            ValueSerializer<?> serializer, String reason) {
        CodegenDebug.logSkip("writer", beanDescRef.getBeanClass(), reason);
        _staticCodecs.gated(beanDescRef.getBeanClass(), Direction.SERIALIZER, reason);
        return serializer;
    }

}
