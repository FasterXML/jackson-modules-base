package tools.jackson.module.blackbird;

import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ser.PropertyWriter;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.ClassFileEmitters;
import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.StaticCodecs;

/**
 * Generates, at build time, the codec classes that
 * {@link BlackbirdModule#withPrebakedCodecs()} uses at run time (Java 25 or
 * later): a class file for each codec Blackbird plans for the given types on
 * a copy of the given mapper. A run-time mapper that plans a bean differently
 * does not find its class, and the bean stays stock. Each class is also
 * defined and instantiated here, in a loader whose parent is the bean's, and
 * kept only if that works.
 *
 * @since 3.4
 */
public final class StaticCodecGenerator
{
    /**
     * The class files, by resource path, and the names of those classes
     * (which a native image must register for reflective instantiation),
     * each mapped to the class whose loader
     * {@link BlackbirdModule#withPrebakedCodecs()} loads it through: its bean
     * class (a builder-based reader's builder), or a Blackbird class for a
     * bean of the JDK. Each must be defined by that class's loader.
     */
    public record Result(Map<String, byte[]> files, Map<String, String> classNames) {}

    // A reached type (out of its containers) nested deeper than this is not
    // walked: a generic type whose property types grow (Node<T> with a
    // Node<List<T>> getter) would give the walk a new type forever.
    static final int MAX_WALK_DEPTH = 8;

    // A root whose walk reaches more types than this (property types that
    // grow in breadth) stops there.
    static final int MAX_WALKED_TYPES = 10_000;

    private StaticCodecGenerator() {}

    /**
     * Generates the codecs of the given types as a copy of {@code mapper} (with
     * Blackbird in place of any registered BlackbirdModule) resolves them, and
     * of the declared property types their serializers reach (values of other
     * run-time types must be given as types; a reached type nested more than
     * 8 levels deep is not walked, and a root's walk stops past 10,000
     * types). The files do not depend on the order of the types.
     *<p>
     * {@code skipped} gets the root type and, once per distinct text,
     * {@code "no SERIALIZER codec for <type>: <why>"} (or DESERIALIZER) for:
     * the root's side that fails to resolve (the other side is unaffected) or
     * is a hidden class; a type the walk reaches whose serializer fails to
     * resolve; the types beyond a walk that stops; and each codec Blackbird
     * plans and does not generate (a hidden class, a method over the size
     * limit, a class loader that resolves a class the codec links to another
     * class) or fails to plan or generate (in Blackbird's strict mode that
     * also fails the resolution in progress). A failure reads
     * {@code failed: <its toString()>}, made only when reported. Each is
     * reported under the root whose resolution, during this call and on its
     * thread, met it: databind resolves a (de)serializer once, so a codec
     * comes under the first root that reaches it. Not reported: a bean that a
     * gate leaves stock (no codec is planned), a type nested too deep to walk,
     * and a stack overflow inside Blackbird outside strict mode. The JVM's
     * own errors other than a stack overflow propagate.
     *
     * @throws IllegalStateException when this runtime cannot emit codecs (before Java 25)
     */
    public static Result generate(ObjectMapper mapper, Collection<? extends Type> types,
            BiConsumer<Type, String> skipped) {
        if (!ClassFileEmitters.available()) {
            throw new IllegalStateException("Prebaked Blackbird codecs need Java 25 or later"
                    + " at build time, and this runtime is Java " + Runtime.version(),
                    ClassFileEmitters.initFailure());
        }
        Definer definer = new Definer();
        ObjectMapper copy = mapper.rebuild()
                .addModule(new BlackbirdModule.PrebakedModule(definer)).build();
        for (Type type : types) {
            // Each side alone: one that fails costs only its own codecs.
            for (Direction side : Direction.values()) {
                try {
                    JavaType javaType = copy.constructType(type);
                    if (javaType.getRawClass().isHidden()) {
                        definer.drop(side, type, "hidden class");
                    } else if (side == Direction.DESERIALIZER) {
                        copy._deserializationContext().findRootValueDeserializer(javaType);
                    } else {
                        copy._serializationContext().findRootValueSerializer(javaType);
                        walk(copy, javaType, definer);
                    }
                } catch (Throwable e) {
                    definer.drop(side, type, recoverable(e));
                }
            }
            // Outside the attempts: a callback that throws is called once.
            Set<String> reported = new HashSet<>();
            for (Drop drop : definer.dropped()) {
                String text = drop.text();
                if (reported.add(text)) {
                    skipped.accept(type, text);
                }
            }
        }
        synchronized (definer) {
            return new Result(Collections.unmodifiableMap(new TreeMap<>(definer._files)),
                    Collections.unmodifiableMap(new TreeMap<>(definer._defined)));
        }
    }

    // A codec not generated: bean is a type, why a reason or a failure.
    private record Drop(Direction direction, Object bean, Object why) {
        String text() {
            return "no " + direction + " codec for " + describe(bean) + ": "
                    + ((why instanceof Throwable) ? "failed: " + describe(why) : why);
        }
    }

    // The failure, unless it is the JVM's own error other than a stack
    // overflow, which propagates.
    private static Throwable recoverable(Throwable e) {
        if (e instanceof VirtualMachineError vme && !(e instanceof StackOverflowError)) {
            throw vme;
        }
        return e;
    }

    // Its name, or its toString(), which can be user code: its class name
    // when that fails.
    private static String describe(Object o) {
        try {
            return (o instanceof Class<?> c) ? c.getName()
                    : (o instanceof JavaType t) ? t.toCanonical() : o.toString();
        } catch (Throwable e) {
            recoverable(e);
            return o.getClass().getName();
        }
    }

    // A bean serializer finds the serializer of a non-final property type
    // only when it first writes a value (deserializers resolve theirs
    // eagerly), so those of the declared property types are resolved here,
    // transitively, as run time would for values of exactly those types.
    // Each root walks alone, so what it reaches does not depend on the other
    // roots.
    private static void walk(ObjectMapper copy, JavaType root, Definer definer) {
        Set<JavaType> seen = new HashSet<>();
        Deque<JavaType> reached = new ArrayDeque<>();
        if (root.isContainerType() || root.isReferenceType()) {
            // A container serializer has no bean properties: its content
            // (or referenced) type is reached as if it were a property's.
            enqueue(root, seen, reached);
        } else {
            seen.add(root);
            enqueuePropertyTypes(copy, root, seen, reached);
        }
        while (!reached.isEmpty()) {
            if (seen.size() > MAX_WALKED_TYPES) {
                definer.drop(Direction.SERIALIZER, "types " + root.toCanonical() + " reaches beyond "
                        + MAX_WALKED_TYPES, "not walked");
                return;
            }
            JavaType javaType = reached.poll();
            try {
                enqueuePropertyTypes(copy, javaType, seen, reached);
            } catch (Throwable e) {
                definer.drop(Direction.SERIALIZER, javaType, recoverable(e));
            }
        }
    }

    private static void enqueuePropertyTypes(ObjectMapper copy, JavaType beanType,
            Set<JavaType> seen, Deque<JavaType> reached) {
        Iterator<PropertyWriter> props =
                copy._serializationContext().findValueSerializer(beanType).properties();
        while (props.hasNext()) {
            enqueue(props.next().getType(), seen, reached);
        }
    }

    // Containers are seen too: a container that contains itself ends here.
    private static void enqueue(JavaType type, Set<JavaType> seen, Deque<JavaType> reached) {
        if (type == null || type.isPrimitive() || type.hasRawClass(Object.class)
                || !seen.add(type)) {
            return;
        }
        if (type.isContainerType()) {
            enqueue(type.getContentType(), seen, reached);
        } else if (type.isReferenceType()) {
            enqueue(type.getReferencedType(), seen, reached);
        } else if (deeperThan(type, MAX_WALK_DEPTH)) {
            CodegenDebug.log(() -> "prebake: not walking " + type + ": nested deeper than "
                    + MAX_WALK_DEPTH);
        } else {
            reached.add(type);
        }
    }

    // Whether type nests more than max levels of type arguments, content and
    // referenced types (the type itself is level 1); recursion is bounded by max.
    private static boolean deeperThan(JavaType type, int max) {
        if (max <= 0) {
            return true;
        }
        for (JavaType p : type.getBindings().getTypeParameters()) {
            if (deeperThan(p, max - 1)) {
                return true;
            }
        }
        JavaType content = type.getContentType();
        if (content != null && deeperThan(content, max - 1)) {
            return true;
        }
        JavaType referenced = type.getReferencedType();
        return referenced != null && deeperThan(referenced, max - 1);
    }

    // Emits the class of each plan, and keeps it once it is known to be
    // usable here; a plan that fails goes to the factories' policy. It returns
    // no codec, so the copy keeps the stock (de)serializers: a STATIC plan
    // takes any bean (de)serializer for a property's value, so a plan is the
    // same whether the value's was planned first or not.
    private static final class Definer implements StaticCodecs
    {
        final Map<String, String> _defined = new TreeMap<>();
        final Map<String, byte[]> _files = new TreeMap<>();
        // The codecs not generated since the last dropped().
        private final List<Drop> _dropped = new ArrayList<>();

        @Override
        public synchronized Object codec(Plan plan) throws ReflectiveOperationException {
            if (_defined.containsKey(plan.className())) {
                return null;
            }
            byte[] bytes;
            if (plan.beanClass().isHidden()) {
                // Its name differs from one JVM to the next.
                drop(plan.direction(), plan.beanClass(), "hidden class");
            } else if ((bytes = ClassFileEmitters.emit(plan)) == null) {
                drop(plan.direction(), plan.beanClass(), "a method over the size limit");
            } else if (plan.instantiate(new CodecLoader(plan.beanClass().getClassLoader())
                    .define(plan.className(), bytes)) == null) {
                drop(plan.direction(), plan.beanClass(),
                        "its class loader resolves a class it links to another class");
            } else {
                _defined.put(plan.className(),
                        PrebakedCodecs.lookupClass(plan.beanClass()).getName());
                _files.put(plan.className().replace('.', '/') + ".class", bytes);
            }
            return null;
        }

        @Override
        public void failed(Class<?> beanClass, Direction direction, Throwable failure) {
            drop(direction, beanClass, recoverable(failure));
        }

        synchronized void drop(Direction direction, Object bean, Object why) {
            _dropped.add(new Drop(direction, bean, why));
        }

        synchronized List<Drop> dropped() {
            List<Drop> list = List.copyOf(_dropped);
            _dropped.clear();
            return list;
        }
    }

    // Sees the bean's classes first, then Blackbird's (and so Jackson's).
    private static final class CodecLoader extends ClassLoader
    {
        CodecLoader(ClassLoader beanLoader) {
            super("blackbird-prebaked-codec", beanLoader);
            PrebakedCodecs.exportInternal(this);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            return Class.forName(name, false, BlackbirdModule.class.getClassLoader());
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }
}
