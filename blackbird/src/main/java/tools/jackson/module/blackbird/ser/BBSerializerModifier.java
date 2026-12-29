package tools.jackson.module.blackbird.ser;

import java.lang.reflect.Modifier;

import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.SerializationConfig;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.ser.BeanSerializer;
import tools.jackson.databind.ser.UnrolledBeanSerializer;
import tools.jackson.databind.ser.ValueSerializerModifier;
import tools.jackson.databind.ser.bean.BeanSerializerBase;
import tools.jackson.databind.ser.std.DelegatingSerializer;
import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.CodegenFallbacks;

/**
 * Wraps eligible stock bean serializers in a placeholder that generates a
 * per-bean writer at resolve time. Every gate that fails leaves the stock
 * serializer in place.
 */
public class BBSerializerModifier extends ValueSerializerModifier
{
    private static final long serialVersionUID = 1L;

    // Member access rides databind's own fixAccess (see MemberHandles), so
    // no lookup is needed.
    public BBSerializerModifier() { }

    @Override
    public ValueSerializer<?> modifySerializer(SerializationConfig config,
            BeanDescription.Supplier beanDescRef, ValueSerializer<?> serializer)
    {
        // Gate failures of any kind leave the stock serializer in place. The
        // reflective gates can throw for exotic classes (a bean from a foreign
        // classloader with inconsistent InnerClasses metadata raises
        // IncompatibleClassChangeError from getEnclosingClass), and an
        // acceleration modifier must never break a bean stock databind handles.
        try {
            return doModify(beanDescRef, serializer, false);
        } catch (RuntimeException | LinkageError e) {
            CodegenFallbacks.gateFailure(beanDescRef.getBeanClass(), e);
            return serializer;
        }
    }

    private ValueSerializer<?> doModify(BeanDescription.Supplier beanDescRef,
            ValueSerializer<?> serializer, boolean wrapped)
    {
        // A wrapper from another modifier stays; its delegatee accelerates
        if (serializer instanceof DelegatingSerializer) {
            ValueSerializer<?> delegatee = serializer.getDelegatee();
            ValueSerializer<?> modified = doModify(beanDescRef, delegatee, true);
            if (modified == delegatee) {
                return serializer;
            }
            // Stock databind seldom asks a wrapper for a copy, so a defect of
            // that method must not have an effect here.
            ValueSerializer<?> copy = serializer.replaceDelegatee(modified);
            return (copy != null && copy.getClass() == serializer.getClass()
                    && copy.getDelegatee() == modified) ? copy
                            : skip(beanDescRef, serializer, "wrapper that does not copy itself");
        }
        if (serializer.getClass() != BeanSerializer.class
                && serializer.getClass() != UnrolledBeanSerializer.class) {
            return skip(beanDescRef, serializer, "not a stock bean serializer");
        }
        // Non-static inner classes stay stock for symmetry with the reader
        // side; no other class-shape gate remains, since generated writers
        // never name the bean class. The static check runs first: for a
        // static member class redefined in a foreign classloader,
        // getEnclosingClass raises IncompatibleClassChangeError (its
        // InnerClasses metadata resolves to the parent-loaded owner), and
        // such beans accelerate now.
        Class<?> beanClass = beanDescRef.getBeanClass();
        if (!Modifier.isStatic(beanClass.getModifiers())
                && beanClass.getEnclosingClass() != null) {
            return skip(beanDescRef, serializer, "non-static inner class");
        }
        return new BBWriterPlaceholder((BeanSerializerBase) serializer, wrapped);
    }

    private static ValueSerializer<?> skip(BeanDescription.Supplier beanDescRef,
            ValueSerializer<?> serializer, String reason) {
        CodegenDebug.logSkip("writer", beanDescRef.getBeanClass(), reason);
        return serializer;
    }

}
