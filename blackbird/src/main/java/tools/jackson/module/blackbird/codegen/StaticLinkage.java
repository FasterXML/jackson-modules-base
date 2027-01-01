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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import tools.jackson.module.blackbird.PackageVersion;

/**
 * STATIC linkage: the member accesses of a codec that is an ordinary class in
 * the bean's package (a prebaked codec), as direct instructions instead of
 * class-data handles. Only what the JVM lets such a class link qualifies: not
 * a private member, nor a type or a member that its package cannot access. And
 * only what databind can access, as in MemberHandles: a codec in the bean's
 * package could reach more. A member that does not qualify becomes a STOCK arm,
 * or takes the fallback HIDDEN takes on an IllegalAccessException.
 */
public final class StaticLinkage
{
    // The start of every plan key: a codec built with another release of
    // Blackbird is not found. Jackson components are released together.
    static final String KEY_START = "blackbird=" + PackageVersion.VERSION;

    private StaticLinkage() {}

    /**
     * One linked member access. ownerClass is the member's declaring class (for
     * NEW, the class constructed): through a subclass, a field reference could
     * resolve to a static field or interface constant declared nearer to it,
     * and a receiver cast to the declaring class admits every object the
     * reflective member accepts. Only a member of another class loader can
     * have a subtype there (see ownerOf). member: the reflective member, whose
     * classes a lookup checks.
     */
    public record Link(Op op, Class<?> ownerClass, String name,
            MethodTypeDesc methodType, ClassDesc fieldType, Member member)
    {
        /** INVOKE: invokevirtual, or invokeinterface on an interface owner. */
        public enum Op { INVOKE, INVOKE_STATIC, GET_FIELD, PUT_FIELD, NEW }

        public ClassDesc owner() {
            return describe(ownerClass);
        }

        public boolean ownerInterface() {
            return ownerClass.isInterface();
        }

        /** The canonical form for plan keys: everything the instruction encodes. */
        String key() {
            String member = (op == Op.GET_FIELD || op == Op.PUT_FIELD)
                    ? framed(name) + ":" + fieldType.descriptorString()
                    : framed(name) + methodType.descriptorString();
            return op + (ownerInterface() ? "I" : "") + " " + owner().descriptorString() + "." + member;
        }

        ClassDesc storedType() {
            return (op == Op.PUT_FIELD) ? fieldType : methodType.parameterType(0);
        }
    }

    /**
     * The final fields of a STATIC codec, which its constructor fills in this
     * order from CodecArguments, and its member links by handle name. viewed:
     * the writer arms whose property declares views, decided once for the key.
     * names: the static final fields for property names, with their values.
     */
    record Form(List<String> fieldNames, List<ClassDesc> fieldTypes,
            Map<String, Link> links, Set<Integer> viewed, Map<String, String> names)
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
            sb.append("|names=");
            for (Map.Entry<String, String> e : names.entrySet()) {
                sb.append(e.getKey()).append(framed(e.getValue()));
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
    // loads); the factories' tryGenerate catches what they throw. oneLoader: see
    // StaticCodecs.oneLoader().

    /** A no-argument getter (or build method) call, or null. */
    public static Link getter(Method getter, Class<?> owner, boolean oneLoader) {
        if (getter.getParameterCount() != 0 || !accessible(getter, owner, oneLoader)) {
            return null;
        }
        return invoke(getter, owner, oneLoader);
    }

    /** An instance field read, or null. */
    public static Link fieldGet(Field field, Class<?> owner, boolean oneLoader) {
        if (!accessible(field, owner, oneLoader)) {
            return null;
        }
        return new Link(Link.Op.GET_FIELD, ownerOf(field, owner, oneLoader),
                field.getName(), null, describe(field.getType()), field);
    }

    /**
     * A one-argument setter call, or null. A reference argument is cast to
     * the parameter type, so that type must be nameable too.
     */
    public static Link setter(Method setter, Class<?> owner, boolean oneLoader) {
        if (setter.getParameterCount() != 1 || !accessible(setter, owner, oneLoader)
                || !canName(setter.getParameterTypes()[0], owner, oneLoader)) {
            return null;
        }
        return invoke(setter, owner, oneLoader);
    }

    /** A non-final instance field write, or null. */
    public static Link fieldPut(Field field, Class<?> owner, boolean oneLoader) {
        if (Modifier.isFinal(field.getModifiers()) || !accessible(field, owner, oneLoader)
                || !canName(field.getType(), owner, oneLoader)) {
            return null;
        }
        return new Link(Link.Op.PUT_FIELD, ownerOf(field, owner, oneLoader),
                field.getName(), null, describe(field.getType()), field);
    }

    /** A non-private constructor of the concrete owner itself; arguments are cast to its types. */
    public static Link constructor(Constructor<?> ctor, Class<?> owner, boolean oneLoader) {
        if (Modifier.isAbstract(owner.getModifiers()) || owner.isInterface()
                || !creates(ctor, owner, oneLoader)) {
            return null;
        }
        return new Link(Link.Op.NEW, owner, "<init>",
                methodType(void.class, ctor), null, ctor);
    }

    /** A non-private static factory method of the owner itself; arguments are cast to its types. */
    public static Link factory(Method factory, Class<?> owner, boolean oneLoader) {
        if (!Modifier.isStatic(factory.getModifiers()) || !creates(factory, owner, oneLoader)) {
            return null;
        }
        return new Link(Link.Op.INVOKE_STATIC, owner, factory.getName(),
                methodType(factory.getReturnType(), factory), null, factory);
    }

    private static boolean creates(Executable creator, Class<?> owner, boolean oneLoader) {
        if (creator.getDeclaringClass() != owner || Modifier.isPrivate(creator.getModifiers())
                || !canName(owner, owner, oneLoader) || !MemberHandles.openToDatabind(creator)) {
            return false;
        }
        for (Class<?> p : creator.getParameterTypes()) {
            if (!canName(p, owner, oneLoader)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the types of a member that {@code owner} declares or inherits
     * are the ones that {@code owner}'s class loader resolves: always so for
     * a member declared in that loader, and for one of the platform. Also for
     * a member of another loader, if the link names a type that this loader
     * resolved already and the member's signature has only platform types.
     * For another inherited member, the answer could need a class load that
     * the stock property never does, so it is false. With {@code oneLoader},
     * it is assumed.
     */
    public static boolean sharesTypes(Link link, Class<?> owner, boolean oneLoader) {
        Class<?> declaring = link.member().getDeclaringClass();
        return oneLoader || declaring.getClassLoader() == owner.getClassLoader()
                || ofPlatform(declaring)
                || (resolvedSupertypes(owner).contains(link.ownerClass())
                        && platformSignature(link.member()));
    }

    // The supertypes of other loaders that owner's loader resolved when it
    // defined owner and its supertypes: the classes come first.
    private static Set<Class<?>> resolvedSupertypes(Class<?> owner) {
        Set<Class<?>> own = new LinkedHashSet<>();
        Set<Class<?>> resolved = new LinkedHashSet<>();
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            if (c.getClassLoader() != owner.getClassLoader()) {
                resolved.add(c);
                break;
            }
            own.add(c);
        }
        Deque<Class<?>> todo = new ArrayDeque<>(own);
        while (!todo.isEmpty()) {
            for (Class<?> i : todo.poll().getInterfaces()) {
                if (i.getClassLoader() != owner.getClassLoader()) {
                    resolved.add(i);
                } else if (own.add(i)) {
                    todo.add(i);
                }
            }
        }
        return resolved;
    }

    private static boolean platformSignature(Member member) {
        List<Class<?>> types = new ArrayList<>();
        addSignature(types, member);
        for (Class<?> type : types) {
            while (type.isArray()) {
                type = type.getComponentType();
            }
            if (!ofPlatform(type)) {
                return false;
            }
        }
        return true;
    }

    /** Adds every type that the member's descriptor names. */
    static void addSignature(Collection<Class<?>> types, Member member) {
        if (member instanceof Executable e) {
            Collections.addAll(types, e.getParameterTypes());
        }
        if (member instanceof Method m) {
            types.add(m.getReturnType());
        } else if (member instanceof Field f) {
            types.add(f.getType());
        }
    }

    // The type through which an instruction names an inherited member: the
    // declaring class, or for a member of another loader, a type that the
    // owner's loader resolved already, if the JVM finds the member from there.
    private static Class<?> ownerOf(Member m, Class<?> owner, boolean oneLoader) {
        Class<?> declaring = m.getDeclaringClass();
        if (oneLoader || declaring.getClassLoader() == owner.getClassLoader()
                || ofPlatform(declaring)) {
            return declaring;
        }
        for (Class<?> c : resolvedSupertypes(owner)) {
            if (declaring.isAssignableFrom(c) && canName(c, owner, oneLoader)
                    && !(m instanceof Field && hidden(m, c))) {
                return c;
            }
        }
        return declaring;
    }

    // Whether a field reference through c can find another field than f.
    private static boolean hidden(Member f, Class<?> c) {
        for (Class<?> k = c; k != f.getDeclaringClass(); k = k.getSuperclass()) {
            for (Field other : k.getDeclaredFields()) {
                if (other.getName().equals(f.getName())) {
                    return true;
                }
            }
        }
        try {
            return !c.getField(f.getName()).equals(f); // also looks in interfaces
        } catch (NoSuchFieldException e) {
            return true;
        }
    }

    /** Whether no codec can be in the class's package, as a class of the JDK. */
    public static boolean ofPlatform(Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        return loader == null || loader == ClassLoader.getPlatformClassLoader();
    }

    // Whether a class beside owner can name type in an access-checked
    // symbolic reference (owner, checkcast, new). To the JVM, a private or
    // protected member class is a package-private or public one.
    private static boolean canName(Class<?> type, Class<?> owner, boolean oneLoader) {
        Class<?> c = type;
        while (c.isArray()) {
            c = c.getComponentType();
        }
        if (c.isPrimitive()) {
            return true;
        }
        return !c.isHidden() && (samePackage(c, owner, oneLoader)
                || (Modifier.isPublic(c.getModifiers())
                && owner.getModule().canRead(c.getModule())
                && c.getModule().isExported(c.getPackageName(), owner.getModule())));
    }

    private static boolean samePackage(Class<?> a, Class<?> b, boolean oneLoader) {
        return (oneLoader || a.getClassLoader() == b.getClassLoader())
                && a.getPackageName().equals(b.getPackageName());
    }

    /**
     * The codec class name of a plan, in the bean's package: the bean's name
     * in that package (cut so that the file name stays within 255 bytes of
     * UTF-8) and the first 128 bits of the SHA-256 of the plan key's UTF-16
     * code units (the key holds the whole bean name).
     */
    static String className(String kind, Class<?> beanClass, String planKey) {
        String fqn = beanClass.getName();
        String bean = ReaderCodegen.codecName(beanClass);
        StringBuilder sb = new StringBuilder(fqn.length() + 48);
        sb.append(fqn, 0, fqn.lastIndexOf('.') + 1).append(kind).append('_');
        // kind_bean_digest.class, counting 3 bytes per surrogate
        int room = 255 - kind.length() - 2 - 32 - ".class".length();
        for (int i = 0; i < bean.length(); i++) {
            char c = bean.charAt(i);
            room -= (c < 0x80) ? 1 : (c < 0x800) ? 2 : 3;
            if (room < (Character.isHighSurrogate(c) ? 3 : 0)) {
                break;
            }
            sb.append(c);
        }
        return sb.append('_').append(digest(planKey)).toString();
    }

    /** 32 hex digits of the text's SHA-256. */
    public static String digest(String text) {
        // The code units as they are: a charset encoder would replace an
        // unpaired surrogate, so two texts could share their bytes.
        ByteBuffer units = ByteBuffer.allocate(2 * text.length());
        units.asCharBuffer().put(text);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(units.array());
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // owner (the bean or builder class) is only checked to inherit the
    // member; ownerOf gives the class that the instruction names.
    private static boolean accessible(Member m, Class<?> owner, boolean oneLoader) {
        Class<?> declaring = m.getDeclaringClass();
        return !Modifier.isStatic(m.getModifiers()) && declaring.isAssignableFrom(owner)
                && canName(declaring, owner, oneLoader) && MemberHandles.openToDatabind(m)
                && (samePackage(declaring, owner, oneLoader)
                        ? !Modifier.isPrivate(m.getModifiers())
                        : Modifier.isPublic(m.getModifiers()));
    }

    private static Link invoke(Method m, Class<?> owner, boolean oneLoader) {
        return new Link(Link.Op.INVOKE, ownerOf(m, owner, oneLoader), m.getName(),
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
