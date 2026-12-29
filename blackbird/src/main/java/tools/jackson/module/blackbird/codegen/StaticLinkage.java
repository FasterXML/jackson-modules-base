package tools.jackson.module.blackbird.codegen;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import tools.jackson.module.blackbird.PackageVersion;

/**
 * STATIC linkage: the member accesses of a codec that is an ordinary class in
 * another package and class loader (a prebaked codec), as direct instructions
 * instead of class-data handles. Only what any class in another package can
 * link qualifies: public members of public, exported, non-hidden classes. A
 * member that does not becomes a STOCK arm, or takes the fallback HIDDEN takes
 * on an IllegalAccessException. {@link Class#getModifiers()} gives source
 * modifiers, so a protected member class counts as not linkable.
 */
public final class StaticLinkage
{
    private static final String CODEC_PACKAGE = "tools.jackson.module.blackbird.generated";

    // The start of every plan key: a codec built with another release of
    // Blackbird is not found. Jackson components are released together.
    static final String KEY_START = "blackbird=" + PackageVersion.VERSION;

    private StaticLinkage() {}

    /**
     * One linked member access. owner is the member's declaring class (for NEW,
     * the class constructed): through a subclass, a field reference could
     * resolve to a static field or interface constant declared nearer to it,
     * and a receiver cast to the declaring class admits every object the
     * reflective member accepts. member: the reflective member, whose classes
     * a lookup checks.
     */
    public record Link(Op op, ClassDesc owner, boolean ownerInterface, String name,
            MethodTypeDesc methodType, ClassDesc fieldType, Member member)
    {
        /** INVOKE: invokevirtual, or invokeinterface on an interface owner. */
        public enum Op { INVOKE, GET_FIELD, PUT_FIELD, NEW }

        /** The canonical form for plan keys: everything the instruction encodes. */
        String key() {
            String member = (op == Op.GET_FIELD || op == Op.PUT_FIELD)
                    ? framed(name) + ":" + fieldType.descriptorString()
                    : framed(name) + methodType.descriptorString();
            return op + (ownerInterface ? "I" : "") + " " + owner.descriptorString() + "." + member;
        }

        ClassDesc storedType() {
            return (op == Op.PUT_FIELD) ? fieldType : methodType.parameterType(0);
        }
    }

    /**
     * The final fields of a STATIC codec, which its constructor fills in this
     * order from CodecArguments, and its member links by handle name. viewed:
     * the writer arms whose property declares views, decided once for the key.
     */
    record Form(List<String> fieldNames, List<ClassDesc> fieldTypes,
            Map<String, Link> links, Set<Integer> viewed)
    {
        // Canonical form for plan keys.
        String key() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < fieldNames.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(fieldNames.get(i)).append(':')
                        .append(fieldTypes.get(i).descriptorString());
            }
            return sb.toString();
        }
    }

    // A name in a plan key, length first: a class file name may contain any
    // character the key uses to separate its parts.
    static String framed(String name) {
        return name.length() + ":" + name;
    }

    // These checks read reflection data databind already resolved (no class
    // loads); the factories' tryGenerate catches what they throw.

    /** A no-argument getter (or build method) call, or null. */
    public static Link getter(Method getter, Class<?> owner) {
        if (getter.getParameterCount() != 0 || !accessible(getter, owner)) {
            return null;
        }
        return invoke(getter);
    }

    /** An instance field read, or null. */
    public static Link fieldGet(Field field, Class<?> owner) {
        if (!accessible(field, owner)) {
            return null;
        }
        return new Link(Link.Op.GET_FIELD, describe(field.getDeclaringClass()), false,
                field.getName(), null, describe(field.getType()), field);
    }

    /**
     * A one-argument setter call, or null. A reference argument is cast to
     * the parameter type, so that type must be nameable too.
     */
    public static Link setter(Method setter, Class<?> owner) {
        if (setter.getParameterCount() != 1 || !accessible(setter, owner)
                || !canName(setter.getParameterTypes()[0])) {
            return null;
        }
        return invoke(setter);
    }

    /** A non-final instance field write, or null. */
    public static Link fieldPut(Field field, Class<?> owner) {
        if (Modifier.isFinal(field.getModifiers()) || !accessible(field, owner)
                || !canName(field.getType())) {
            return null;
        }
        return new Link(Link.Op.PUT_FIELD, describe(field.getDeclaringClass()), false,
                field.getName(), null, describe(field.getType()), field);
    }

    /** A public constructor of the concrete owner itself; arguments are cast to its types. */
    public static Link constructor(Constructor<?> ctor, Class<?> owner) {
        if (ctor.getDeclaringClass() != owner || !Modifier.isPublic(ctor.getModifiers())
                || Modifier.isAbstract(owner.getModifiers()) || owner.isInterface()
                || !canName(owner)) {
            return null;
        }
        for (Class<?> p : ctor.getParameterTypes()) {
            if (!canName(p)) {
                return null;
            }
        }
        return new Link(Link.Op.NEW, describe(owner), false, "<init>",
                methodType(void.class, ctor), null, ctor);
    }

    /**
     * Whether code in {@code owner}'s class loader resolves every class of the
     * member as the member does. True only when each is of the platform or of
     * that loader: to ask the loader about a class of another one could load a
     * second copy of it, which the stock property never does.
     */
    public static boolean sharesTypes(Link link, Class<?> owner) {
        List<Class<?>> linked = new ArrayList<>();
        StaticCodecs.addLinked(linked, link.member());
        for (Class<?> c : linked) {
            ClassLoader loader = c.getClassLoader();
            if (loader != null && loader != owner.getClassLoader()
                    && loader != ClassLoader.getPlatformClassLoader()) {
                return false;
            }
        }
        return true;
    }

    // Whether a class in another package and class loader can name it in an
    // access-checked symbolic reference (owner, checkcast, new).
    private static boolean canName(Class<?> type) {
        Class<?> c = type;
        while (c.isArray()) {
            c = c.getComponentType();
        }
        if (c.isPrimitive()) {
            return true;
        }
        return !c.isHidden() && Modifier.isPublic(c.getModifiers())
                && c.getModule().isExported(c.getPackageName());
    }

    /**
     * The codec class name of a plan: the bean's binary name ('.' to '_', '_'
     * to "__"; cut so the file name stays within 255 bytes of UTF-8) and the
     * first 128 bits of the SHA-256 of the plan key's UTF-16 code units (the
     * key holds the whole bean name).
     */
    static String className(String kind, Class<?> beanClass, String planKey) {
        String fqn = beanClass.getName();
        StringBuilder sb = new StringBuilder(CODEC_PACKAGE.length() + fqn.length() + 24);
        sb.append(CODEC_PACKAGE).append('.').append(kind).append('_');
        // kind_bean_digest.class, counting 3 bytes per surrogate
        int room = 255 - kind.length() - 2 - 32 - ".class".length();
        for (int i = 0; i < fqn.length(); i++) {
            char c = fqn.charAt(i);
            room -= (c == '_' || (c >= 0x80 && c < 0x800)) ? 2 : (c < 0x80) ? 1 : 3;
            if (room < (Character.isHighSurrogate(c) ? 3 : 0)) {
                break;
            }
            switch (c) {
                case '.' -> sb.append('_');
                case '_' -> sb.append("__");
                // A hidden bean class ("Foo/0x..."): its codec can never be
                // prebaked, but the name must still be a valid binary name.
                case '/' -> sb.append('$');
                default -> sb.append(c);
            }
        }
        // The code units as they are: a charset encoder would replace an
        // unpaired surrogate, so two keys could share their bytes.
        ByteBuffer units = ByteBuffer.allocate(2 * planKey.length());
        units.asCharBuffer().put(planKey);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(units.array());
            return sb.append('_').append(HexFormat.of().formatHex(digest, 0, 16)).toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // owner (the bean or builder class) is only checked to inherit the
    // member; the instruction names the declaring class (see Link).
    private static boolean accessible(Member m, Class<?> owner) {
        return Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers())
                && canName(m.getDeclaringClass()) && m.getDeclaringClass().isAssignableFrom(owner);
    }

    private static Link invoke(Method m) {
        Class<?> declaring = m.getDeclaringClass();
        return new Link(Link.Op.INVOKE, describe(declaring), declaring.isInterface(), m.getName(),
                methodType(m.getReturnType(), m), null, m);
    }

    private static MethodTypeDesc methodType(Class<?> ret, Executable e) {
        return MethodType.methodType(ret, e.getParameterTypes()).describeConstable().orElseThrow();
    }

    // Empty in JDK 25 only for a hidden class or an array of one.
    static ClassDesc describe(Class<?> c) {
        return c.describeConstable().orElseThrow();
    }
}
