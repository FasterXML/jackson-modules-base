package tools.jackson.module.blackbird;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ser.PropertyWriter;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.ClassFileEmitters;
import tools.jackson.module.blackbird.codegen.StaticCodecs;

/**
 * Generates, at build time, the codec classes that {@link BlackbirdModule}
 * uses at run time (Java 25 or later): a class file for each codec Blackbird
 * plans for the given types on a copy of the given mapper. A run-time mapper
 * that plans a bean differently does not find its class. {@link PrebakeCodecs}
 * runs it from the Java compiler, and {@link #main} from any build. Each class is also
 * defined and instantiated here, in a loader whose parent is the bean's, and
 * kept only if that works.
 *
 * @since 3.4
 */
public final class PrebakedCodecGenerator
{
    /** The generated codecs, and what stays with the stock (de)serializers. */
    public static final class Result
    {
        private final Map<String, byte[]> _files;
        private final Set<String> _classNames;
        private final List<Unaccelerated> _unaccelerated;

        private Result(Map<String, byte[]> files, Set<String> classNames,
                List<Unaccelerated> unaccelerated) {
            _files = Collections.unmodifiableMap(files);
            _classNames = Collections.unmodifiableSet(classNames);
            _unaccelerated = List.copyOf(unaccelerated);
        }

        /**
         * What to ship, by resource path: the class files, a marker by which
         * {@code new BlackbirdModule()} knows that there are codecs, and the
         * reachability metadata of a native image. Each class file must be
         * shipped where the bean's class loader (and, on the module path, its
         * module) defines it: with the classes of its package. Empty without
         * codecs.
         */
        public Map<String, byte[]> files() {
            return _files;
        }

        /**
         * Writes the files to a directory of class files. It deletes those that
         * an earlier call wrote there, so give all types of one directory to
         * one {@link #generate}.
         */
        public void writeTo(Path classesDir) throws IOException {
            PrebakedFiles.write(classesDir, _files);
        }

        /**
         * The class names. Where {@link #files()} does not reach a native image
         * as it is, register each for reflective instantiation.
         */
        public Set<String> classNames() {
            return _classNames;
        }

        /** What stays stock. */
        public List<Unaccelerated> unaccelerated() {
            return _unaccelerated;
        }
    }

    /** A type, or one property of a type, that no codec accelerates in one direction. */
    public static final class Unaccelerated
    {
        private final Type _root;
        private final String _typeName;
        private final Direction _direction;
        private final String _propertyName;
        private final String _reason;
        private final boolean _failure;

        private Unaccelerated(Type root, Drop drop) {
            _root = root;
            _typeName = describe(drop.bean());
            _direction = drop.direction();
            _propertyName = drop.property();
            _failure = drop.failure();
            _reason = (drop.why() instanceof Throwable) ? "failed: " + describe(drop.why())
                    : (String) drop.why();
        }

        /** The given type whose resolution met it first. */
        public Type root() {
            return _root;
        }

        public String typeName() {
            return _typeName;
        }

        public Direction direction() {
            return _direction;
        }

        /** The property, or null for the whole type. */
        public String propertyName() {
            return _propertyName;
        }

        /** Why, for people: the text can change in any release. */
        public String reason() {
            return _reason;
        }

        /**
         * True when a codec was planned and not generated, or when the type
         * did not resolve. False when Blackbird does not support the type or
         * property, which is usual.
         */
        public boolean isFailure() {
            return _failure;
        }

        @Override
        public String toString() {
            return ((_propertyName == null) ? "no " + _direction + " codec for " + _typeName
                    : _direction + " property '" + _propertyName + "' of " + _typeName
                            + " stays stock") + ": " + _reason;
        }
    }

    // A reached type (out of its containers) nested deeper than this is not
    // walked: a generic type whose property types grow (Node<T> with a
    // Node<List<T>> getter) would give the walk a new type forever.
    static final int MAX_WALK_DEPTH = 8;

    // A root whose walk reaches more types than this (property types that
    // grow in breadth) stops there.
    static final int MAX_WALKED_TYPES = 10_000;

    private PrebakedCodecGenerator() {}

    /**
     * Generates the codecs of the given types as a copy of {@code mapper} (with
     * Blackbird in place of any registered BlackbirdModule) resolves them, and
     * of the declared property types their serializers reach. Values of other
     * run-time types must be given as types. A reached type nested more than
     * 8 levels deep is not walked, and a root's walk stops past 10,000 types.
     * The files do not depend on the order of the types.
     *<p>
     * A type that fails to resolve costs only its own codecs, and is reported
     * in {@link Result#unaccelerated()} like everything else that stays stock.
     * The report has each entry once, under the first given type that meets
     * it. It does not include a stack overflow inside Blackbird. The JVM's own
     * errors other than a stack overflow propagate.
     *
     * @throws IllegalStateException when this runtime cannot emit codecs (before Java 25)
     */
    public static Result generate(ObjectMapper mapper, Collection<? extends Type> types) {
        if (!ClassFileEmitters.available()) {
            throw new IllegalStateException("Prebaked Blackbird codecs need Java 25 or later"
                    + " at build time, and this runtime is Java " + Runtime.version(),
                    ClassFileEmitters.initFailure());
        }
        Definer definer = new Definer();
        ObjectMapper copy = mapper.rebuild()
                .addModule(new PrebakedBlackbirdModule(definer)).build();
        Set<JavaType> walked = new HashSet<>();
        Map<JavaType, Type> tooDeep = new LinkedHashMap<>();
        Set<Drop> reported = new HashSet<>();
        List<Unaccelerated> unaccelerated = new ArrayList<>();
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
                        walked.add(javaType);
                    }
                } catch (Throwable e) {
                    definer.drop(side, type, recoverable(e));
                }
            }
            definer.tooDeep().forEach(deep -> tooDeep.putIfAbsent(deep, type));
            for (Drop drop : definer.dropped()) {
                // By content: a failure met again is another exception. A type
                // that is not a class by name: its hashCode() can be user code.
                Unaccelerated u = new Unaccelerated(type, drop);
                if (reported.add(new Drop(u._direction,
                        (drop.bean() instanceof Class) ? drop.bean() : u._typeName,
                        u._propertyName, u._reason, u._failure))) {
                    unaccelerated.add(u);
                }
            }
        }
        // One that is given too is walked as a root. Not a failure: a generic
        // type can grow without end.
        tooDeep.keySet().removeAll(walked);
        tooDeep.forEach((deep, type) -> unaccelerated.add(new Unaccelerated(type,
                new Drop(Direction.SERIALIZER, deep, null, "nested deeper than "
                        + MAX_WALK_DEPTH + " levels: give it as a type to walk it", false))));
        synchronized (definer) {
            Set<String> classNames = new TreeSet<>(definer._defined);
            return new Result(PrebakedFiles.complete(definer._files, classNames, List.of()),
                    classNames,
                    unaccelerated);
        }
    }

    /**
     * Generates the codecs that classes with {@link PrebakeCodecs} ask for, and
     * writes them with {@link Result#writeTo}. Run it with the class path (or
     * module path) of the application.
     *
     * @param args the directory of the class files, then the names of the classes
     * @throws IllegalStateException when nothing was written, because of a failure
     */
    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Give the directory of the class files, then the"
                    + " name of each class with @PrebakeCodecs");
        }
        boolean[] failed = { false };
        bake(Path.of(args[0]), List.of(args).subList(1, args.length), List.of(), (kind, message) -> {
            failed[0] |= kind.equals("ERROR");
            System.out.println(kind + ": " + message);
        });
        if (failed[0]) {
            throw new IllegalStateException("No prebaked Blackbird codecs were written:"
                    + " correct each ERROR of the output");
        }
    }

    // Called by PrebakeProcessor, by reflection from another class loader: only
    // the JDK's types, and the names of Diagnostic.Kind. A compilation can leave
    // out some of the classes that asked before. The files of all of them are
    // replaced, since their types can be new.
    static void bakeCompiled(Path classesDir, List<String> classNames,
            BiConsumer<String, String> report) throws IOException {
        bake(classesDir, classNames, PrebakedFiles.requesters(classesDir), report);
    }

    private static void bake(Path classesDir, List<String> classNames, List<String> earlier,
            BiConsumer<String, String> report) throws IOException {
        Map<String, byte[]> classFiles = new TreeMap<>();
        Set<String> codecs = new TreeSet<>();
        boolean failed = false;
        Set<String> requesters = new TreeSet<>(classNames);
        requesters.addAll(earlier);
        for (String name : List.copyOf(requesters)) {
            try {
                Class<?> cls = Class.forName(name, false,
                        Thread.currentThread().getContextClassLoader());
                PrebakeCodecs prebake = cls.getAnnotation(PrebakeCodecs.class);
                if (prebake == null && !classNames.contains(name)) {
                    requesters.remove(name);
                    continue;
                }
                if (prebake == null) {
                    throw new IllegalArgumentException("it has no @PrebakeCodecs");
                }
                Result result = generate(mapper(cls), List.of(prebake.value()));
                for (Unaccelerated u : result.unaccelerated()) {
                    boolean error = u.isFailure() && prebake.strict();
                    failed |= error;
                    report.accept(error ? "ERROR" : u.isFailure() ? "WARNING" : "NOTE",
                            "Blackbird: " + u);
                }
                codecs.addAll(result.classNames());
                result.files().forEach((path, bytes) -> {
                    if (path.endsWith(".class")) {
                        classFiles.put(path, bytes);
                    }
                });
            } catch (Throwable e) {
                failed = true;
                Throwable cause = (e instanceof InvocationTargetException && e.getCause() != null)
                        ? e.getCause() : e;
                report.accept("ERROR", "Blackbird cannot generate the codecs of " + name + ": "
                        + recoverable(cause));
            }
        }
        if (!failed) {
            PrebakedFiles.write(classesDir, PrebakedFiles.complete(classFiles, codecs,
                    requesters));
            report.accept("NOTE", "Blackbird: " + codecs.size() + " prebaked codecs");
        }
    }

    private static ObjectMapper mapper(Class<?> cls) throws ReflectiveOperationException {
        if (!Supplier.class.isAssignableFrom(cls)) {
            throw new IllegalArgumentException("it does not implement Supplier<ObjectMapper>");
        }
        Constructor<?> constructor = cls.getDeclaredConstructor();
        constructor.setAccessible(true);
        return (ObjectMapper) ((Supplier<?>) constructor.newInstance()).get();
    }

    // bean is a type or a text, why a reason or a failure.
    private record Drop(Direction direction, Object bean, String property, Object why,
            boolean failure) {}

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
            enqueue(root, seen, reached, definer);
        } else {
            seen.add(root);
            enqueuePropertyTypes(copy, root, seen, reached, definer);
        }
        while (!reached.isEmpty()) {
            if (seen.size() > MAX_WALKED_TYPES) {
                definer.drop(Direction.SERIALIZER, "types " + root.toCanonical() + " reaches beyond "
                        + MAX_WALKED_TYPES, "not walked");
                return;
            }
            JavaType javaType = reached.poll();
            try {
                enqueuePropertyTypes(copy, javaType, seen, reached, definer);
            } catch (Throwable e) {
                definer.drop(Direction.SERIALIZER, javaType, recoverable(e));
            }
        }
    }

    private static void enqueuePropertyTypes(ObjectMapper copy, JavaType beanType,
            Set<JavaType> seen, Deque<JavaType> reached, Definer definer) {
        Iterator<PropertyWriter> props =
                copy._serializationContext().findValueSerializer(beanType).properties();
        while (props.hasNext()) {
            enqueue(props.next().getType(), seen, reached, definer);
        }
    }

    // Containers are seen too: a container that contains itself ends here.
    private static void enqueue(JavaType type, Set<JavaType> seen, Deque<JavaType> reached,
            Definer definer) {
        if (type == null || type.isPrimitive() || type.hasRawClass(Object.class)
                || !seen.add(type)) {
            return;
        }
        if (type.isContainerType()) {
            enqueue(type.getContentType(), seen, reached, definer);
        } else if (type.isReferenceType()) {
            enqueue(type.getReferencedType(), seen, reached, definer);
        } else if (deeperThan(type, MAX_WALK_DEPTH)) {
            definer._tooDeep.add(type);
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
        final Set<String> _defined = new HashSet<>();
        final Map<String, byte[]> _files = new TreeMap<>();
        // What stays stock, since the last dropped().
        private final List<Drop> _dropped = new ArrayList<>();
        // The types that the current walk does not enter, for their depth.
        private final Set<JavaType> _tooDeep = new LinkedHashSet<>();

        @Override
        public synchronized Object codec(Plan plan) throws ReflectiveOperationException {
            if (_defined.contains(plan.className())) {
                return null;
            }
            ClassFileEmitters.StaticClass emitted;
            if (plan.beanClass().isHidden()) {
                // Its name differs from one JVM to the next.
                drop(plan.direction(), plan.beanClass(), "hidden class");
            } else if ((emitted = ClassFileEmitters.emit(plan)) == null) {
                drop(plan.direction(), plan.beanClass(), "a method over the size limit");
            } else if (plan.instantiate(new CodecLoader(plan.beanClass().getClassLoader())
                    .define(plan.className(), emitted.bytes())) == null) {
                drop(plan.direction(), plan.beanClass(),
                        "its class loader resolves a class it links to another class");
            } else {
                _defined.add(plan.className());
                _files.put(plan.className().replace('.', '/') + ".class", emitted.bytes());
                for (String property : emitted.leftToStock()) {
                    stockProperty(plan.beanClass(), plan.direction(), property,
                            "a method would be over the size limit");
                }
            }
            return null;
        }

        // A failure is reported, and the types after it still get their codecs.
        @Override
        public boolean strict() {
            return false;
        }

        @Override
        public void failed(Class<?> beanClass, Direction direction, Throwable failure) {
            drop(direction, beanClass, recoverable(failure));
        }

        @Override
        public synchronized void gated(Class<?> beanClass, Direction direction, String reason) {
            _dropped.add(new Drop(direction, beanClass, null, reason, false));
        }

        @Override
        public synchronized void stockProperty(Class<?> beanClass, Direction direction,
                String property, String reason) {
            _dropped.add(new Drop(direction, beanClass, property, reason, false));
        }

        List<JavaType> tooDeep() {
            List<JavaType> types = List.copyOf(_tooDeep);
            _tooDeep.clear();
            return types;
        }

        synchronized void drop(Direction direction, Object bean, Object why) {
            _dropped.add(new Drop(direction, bean, null, why, true));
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
            PrebakedCodecs.exportInternal(getUnnamedModule());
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
