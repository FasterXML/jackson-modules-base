package tools.jackson.module.blackbird.codegen;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import tools.jackson.databind.ObjectMapper;

/**
 * Member access for generated code: every member is unreflected and adapted
 * to an erased shape (primitives kept, references widened to Object), so
 * generated descriptors never name a bean class. Databind calls fixAccess on
 * every member before any modifier runs, and unreflection of a member whose
 * accessible flag is set does no access check, so this reaches exactly what
 * stock databind can invoke - private members, non-public classes, foreign
 * classloaders, and JPMS packages open only to tools.jackson.databind
 * included. A member that nobody made accessible unreflects only when it
 * is public in an exported package of a module that databind reads. An
 * IllegalAccessException here means
 * databind could not open the member either (CAN_OVERRIDE_ACCESS_MODIFIERS
 * disabled, or a module not open to databind); the caller demotes to the
 * stock path, which fails the same way at first use.
 *<p>
 * Varargs members unreflect to variable-arity handles, whose {@code asType}
 * would collect an erased trailing {@code Object} into a fresh array instead
 * of passing the array through; generated code always passes the array, as
 * stock does, so such handles are made fixed-arity first.
 */
public final class MemberHandles
{
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.publicLookup();

    private static final Module DATABIND = ObjectMapper.class.getModule();

    private MemberHandles() {}

    // Whether databind's fixAccess opened the member, or databind's own lookup
    // reaches it: that lookup, unlike a public one, needs a module it reads.
    @SuppressWarnings("deprecation") // canAccess() needs an instance, and checks this caller
    static boolean openToDatabind(Member m) {
        Class<?> declaring = m.getDeclaringClass();
        return ((AccessibleObject) m).isAccessible()
                || (Modifier.isPublic(m.getModifiers()) && Modifier.isPublic(declaring.getModifiers())
                        && DATABIND.canRead(declaring.getModule())
                        && declaring.getModule().isExported(declaring.getPackageName(), DATABIND));
    }

    private static <M extends Member> M open(M member) throws IllegalAccessException {
        if (!openToDatabind(member)) {
            throw new IllegalAccessException("databind cannot access " + member);
        }
        return member;
    }

    public static Class<?> erase(Class<?> type) {
        return type.isPrimitive() ? type : Object.class;
    }

    /** Setter adapted to {@code (Object, eV)void}; a fluent return is discarded. */
    public static MethodHandle setter(Method setter, Class<?> valueType)
            throws IllegalAccessException {
        return LOOKUP.unreflect(open(setter)).asFixedArity()
                .asType(MethodType.methodType(void.class, Object.class, erase(valueType)));
    }

    /**
     * Builder setter adapted to {@code (Object, eV)Object}: the fluent return
     * when there is one, the receiver for a void setter, so generated code
     * applies every setter uniformly. Generated code keeps the receiver when
     * a fluent setter returns null, as stock does.
     */
    public static MethodHandle builderSetter(Method setter, Class<?> valueType)
            throws IllegalAccessException {
        MethodHandle raw = LOOKUP.unreflect(open(setter)).asFixedArity();
        Class<?> ev = erase(valueType);
        if (setter.getReturnType() == void.class) {
            MethodHandle keepReceiver = MethodHandles.dropArguments(
                    MethodHandles.identity(Object.class), 1, ev);
            return MethodHandles.foldArguments(keepReceiver,
                    raw.asType(MethodType.methodType(void.class, Object.class, ev)));
        }
        return raw.asType(MethodType.methodType(Object.class, Object.class, ev));
    }

    /** Field store adapted to {@code (Object, eV)void}. */
    public static MethodHandle fieldSetter(Field field) throws IllegalAccessException {
        return LOOKUP.unreflectSetter(open(field))
                .asType(MethodType.methodType(void.class, Object.class, erase(field.getType())));
    }

    /** Getter adapted to {@code (Object)eV}. */
    public static MethodHandle getter(Method getter) throws IllegalAccessException {
        return LOOKUP.unreflect(open(getter)).asType(
                MethodType.methodType(erase(getter.getReturnType()), Object.class));
    }

    /** Field load adapted to {@code (Object)eV}. */
    public static MethodHandle fieldGetter(Field field) throws IllegalAccessException {
        return LOOKUP.unreflectGetter(open(field))
                .asType(MethodType.methodType(erase(field.getType()), Object.class));
    }

    /** No-arg constructor adapted to {@code ()Object}. */
    public static MethodHandle defaultConstructor(Constructor<?> ctor)
            throws IllegalAccessException {
        return LOOKUP.unreflectConstructor(open(ctor))
                .asType(MethodType.methodType(Object.class));
    }

    /** Constructor or static factory method adapted to {@code (e1..en)Object}. */
    public static MethodHandle creator(Executable creator) throws IllegalAccessException {
        MethodHandle raw = ((creator instanceof Constructor<?> ctor)
                ? LOOKUP.unreflectConstructor(open(ctor)) : LOOKUP.unreflect(open((Method) creator)))
                .asFixedArity();
        Class<?>[] params = creator.getParameterTypes();
        Class<?>[] erased = new Class<?>[params.length];
        for (int i = 0; i < params.length; i++) {
            erased[i] = erase(params[i]);
        }
        return raw.asType(MethodType.methodType(Object.class, erased));
    }

    /** Method adapted to {@code (Object)Object} (build methods). */
    public static MethodHandle unary(Method method) throws IllegalAccessException {
        return LOOKUP.unreflect(open(method))
                .asType(MethodType.methodType(Object.class, Object.class));
    }
}
