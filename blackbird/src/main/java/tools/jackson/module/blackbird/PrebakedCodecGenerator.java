package tools.jackson.module.blackbird;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.ser.PropertyWriter;
import tools.jackson.databind.ser.jackson.JsonValueSerializer;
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
 *<p>
 * Experimental: can change in a minor release.
 *
 * @since 3.4
 */
public final class PrebakedCodecGenerator
{
    /** The generated codecs, and what stays with the stock (de)serializers. */
    public static final class Result
    {
        private final Map<String, byte[]> _files;
        private final Map<String, String> _codecOwners;
        private final List<Unaccelerated> _unaccelerated;

        private Result(Map<String, byte[]> files, Map<String, String> codecOwners,
                List<Unaccelerated> unaccelerated) {
            _files = Collections.unmodifiableMap(files);
            _codecOwners = Collections.unmodifiableMap(new TreeMap<>(codecOwners));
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
            return _codecOwners.keySet();
        }

        /**
         * The name of the class that each codec class belongs to, by the name of
         * the codec class: the bean class, or the builder class for the reader of
         * a bean with a builder. With more than one class loader, define each
         * codec class in the loader that defines its owner.
         */
        public Map<String, String> codecOwners() {
            return _codecOwners;
        }

        /**
         * What stays stock. An entry can be true only for an application whose
         * class loaders divide the types as here, or, where its reason says so,
         * for one with one class loader.
         */
        public List<Unaccelerated> unaccelerated() {
            return _unaccelerated;
        }
    }

    /**
     * A type, or one property of a type, that no codec accelerates in one
     * direction.
     *
     * @param root the given type whose resolution met it first
     * @param propertyName the property, or null for the whole type
     * @param reason why, for people: the text can change in any release
     * @param isFailure true when a codec was planned and not generated, or when
     *   the type did not resolve. False when Blackbird does not support the type
     *   or property, which is usual.
     */
    public record Unaccelerated(Type root, String typeName, Direction direction,
            String propertyName, String reason, boolean isFailure)
    {
        @Override
        public String toString() {
            return ((propertyName == null) ? "no " + direction + " codec for " + typeName
                    : direction + " property '" + propertyName + "' of " + typeName
                            + " stays stock") + ": " + reason;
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
     * run-time types must be given as types. The walk has a limit on the depth
     * of a reached type and on the number of types, and
     * {@link Result#unaccelerated()} reports what it left out. The files do not
     * depend on the order of the types.
     *<p>
     * A property inherited from a class of another class loader can change the
     * codec. The result has the codecs for an application whose class loaders
     * divide the types as here, and those for an application that loads all its
     * classes with one, if the loaders here agree on the classes that a codec
     * links. Another division can give a codec that the result does not have.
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
        return generate(mapper, types, null);
    }

    // With a named module, only the codecs of its beans: a codec of another
    // module's bean would put a package of that module into this one.
    private static Result generate(ObjectMapper mapper, Collection<? extends Type> types,
            Module only) {
        if (!ClassFileEmitters.available()) {
            throw new IllegalStateException("Prebaked Blackbird codecs need Java 25 or later"
                    + " at build time, and this runtime is Java " + Runtime.version(),
                    ClassFileEmitters.initFailure());
        }
        Definer definer = new Definer(only);
        Set<JavaType> walked = new HashSet<>();
        resolve(mapper, types, definer, walked);
        // Most plans are the same again, and so are their class names.
        definer.planForOneLoader(true);
        resolve(mapper, types, definer, walked);
        definer.planForOneLoader(false);
        return definer.result(walked);
    }

    // Plans the codecs on a new copy of the mapper: a copy resolves a type once.
    private static void resolve(ObjectMapper mapper, Collection<? extends Type> types,
            Definer definer, Set<JavaType> walked) {
        ObjectMapper copy = copyWith(new PrebakedBlackbirdModule(definer), mapper);
        for (Type type : types) {
            definer.root(type);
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
                definer.reportStackOverflow(side, type);
            }
        }
    }

    // In the position of the Blackbird module in effect: the modifiers of other
    // modules then see, and give to Blackbird, what they do at run time.
    private static ObjectMapper copyWith(PrebakedBlackbirdModule generator, ObjectMapper mapper) {
        MapperBuilder<?, ?> builder = mapper.rebuild();
        BlackbirdModule replaced = BlackbirdModule.inEffect(builder);
        List<JacksonModule> modules = new ArrayList<>();
        builder.withModules(m -> modules.add((m == replaced) ? generator : m));
        if (replaced == null) {
            modules.add(generator);
        }
        builder.removeAllModules();
        modules.forEach(builder::addModule);
        return builder.build();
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
                Result result = generate(mapper(cls), List.of(prebake.value()),
                        cls.getModule().isNamed() ? cls.getModule() : null);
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
        SerializationContext ctxt = copy._serializationContext();
        ValueSerializer<?> serializer = ctxt.findValueSerializer(beanType);
        if (serializer instanceof JsonValueSerializer) {
            enqueue(ctxt.introspectBeanDescription(beanType).findJsonValueAccessor().getType(),
                    seen, reached, definer);
        }
        Iterator<PropertyWriter> props = serializer.properties();
        if (!props.hasNext()) {
            enqueue(elementType(copy, beanType), seen, reached, definer);
        }
        while (props.hasNext()) {
            enqueue(props.next().getType(), seen, reached, definer);
        }
    }

    // The type of the values that databind writes for a type that holds others
    // and is neither a container nor a reference type to it, or null.
    private static JavaType elementType(ObjectMapper copy, JavaType type) {
        for (Class<?> holder : List.of(Iterator.class, Iterable.class, Stream.class)) {
            if (type.isTypeOrSubTypeOf(holder)) {
                return copy.getTypeFactory().findFirstTypeParameter(type, holder);
            }
        }
        JavaType entry = type.findSuperType(Map.Entry.class);
        return (entry == null) ? null : entry.containedType(1);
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
            definer.tooDeep(type);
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
        private final Module _only;
        // The name of the bean class, by that of its codec class.
        final Map<String, String> _defined = new TreeMap<>();
        final Map<String, byte[]> _files = new TreeMap<>();
        // The given type that resolves now.
        private Type _root;

        private volatile boolean _stackOverflowed;

        private final List<Unaccelerated> _unaccelerated = new ArrayList<>();
        private final Set<List<Object>> _reported = new HashSet<>();
        private final Set<List<Object>> _failed = new HashSet<>();
        // The types that a walk did not enter for their depth, with the root of the first.
        private final Map<JavaType, Type> _tooDeep = new LinkedHashMap<>();
        // Those whose plan can differ in the next JVM, with the reason.
        private final Map<List<Object>, String> _unordered = new HashMap<>();
        private boolean _oneLoader;

        Definer(Module only) {
            _only = only;
        }

        synchronized void root(Type root) {
            _root = root;
        }

        synchronized void planForOneLoader(boolean oneLoader) {
            _oneLoader = oneLoader;
        }

        @Override
        public synchronized boolean oneLoader() {
            return _oneLoader;
        }

        @Override
        public synchronized void planning(MapperConfig<?> config, BeanDescription.Supplier bean,
                Direction direction) {
            List<String> unfixed = PropertyOrder.unfixed(config, bean.get(), direction);
            if (!unfixed.isEmpty()) {
                _unordered.put(key(direction, bean.getBeanClass()), "the order of its properties "
                        + String.join(", ", unfixed) + " can change from one JVM to the next:"
                        + " name them in @JsonPropertyOrder, or enable"
                        + " MapperFeature.SORT_PROPERTIES_ALPHABETICALLY");
            }
        }

        @Override
        public synchronized Object codec(Plan plan) throws ReflectiveOperationException {
            if (_defined.containsKey(plan.className())) {
                return null;
            }
            Module module = plan.beanClass().getModule();
            if (_only != null && module != _only) {
                gated(plan.beanClass(), plan.direction(), "it is in " + module
                        + ": generate its codecs with a class of that module");
                return null;
            }
            String unordered = _unordered.get(key(plan.direction(), plan.beanClass()));
            ClassFileEmitters.StaticClass emitted;
            if (plan.beanClass().isHidden()) {
                // Its name differs from one JVM to the next.
                drop(plan.direction(), plan.beanClass(), "hidden class");
            } else if (unordered != null) {
                drop(plan.direction(), plan.beanClass(), unordered);
            } else if (!_oneLoader && !seesBlackbird(plan)) {
                // Not a failure: an application with one loader can use the codec.
                gated(plan.beanClass(), plan.direction(),
                        "its class loader does not see Blackbird");
            } else if ((emitted = ClassFileEmitters.emit(plan)) == null) {
                drop(plan.direction(), plan.beanClass(), "a method over the size limit");
            } else if (!works(plan, emitted.bytes())) {
                String reason =
                        "its class loader does not resolve each class it links to the same class";
                if (!_oneLoader) {
                    drop(plan.direction(), plan.beanClass(), reason);
                } else if (!failedBefore(plan.direction(), plan.beanClass())) {
                    // Not a failure: these loaders cannot show whether it works.
                    gated(plan.beanClass(), plan.direction(), reason);
                }
            } else {
                _defined.put(plan.className(), plan.beanClass().getName());
                _files.put(plan.className().replace('.', '/') + ".class", emitted.bytes());
                for (String property : emitted.leftToStock()) {
                    stockProperty(plan.beanClass(), plan.direction(), property,
                            "a method would be over the size limit");
                }
            }
            return null;
        }

        // CodecLoader finds Blackbird also for a loader that does not.
        private static boolean seesBlackbird(Plan plan) {
            try {
                Class.forName(plan.base().getName(), false, plan.beanClass().getClassLoader());
                return true;
            } catch (ClassNotFoundException e) {
                return false;
            }
        }

        private boolean works(Plan plan, byte[] bytes) throws ReflectiveOperationException {
            try {
                return plan.instantiate(new CodecLoader(plan.beanClass().getClassLoader())
                        .define(plan.className(), bytes)) != null;
            } catch (ClassNotFoundException e) {
                if (_oneLoader) {
                    return false;
                }
                throw e;
            }
        }

        @Override
        public void stackOverflowed() {
            _stackOverflowed = true;
        }

        // Which bean has no codec is not known: recording it there needs stack.
        synchronized void reportStackOverflow(Direction side, Type type) {
            boolean overflowed = _stackOverflowed;
            _stackOverflowed = false;
            if (overflowed && !_failed.contains(key(side, type))) {
                drop(side, type, "the stack overflowed in the generation of a codec"
                        + " for it or for a type in it: use a larger thread stack");
            }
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
            report(_root, direction, beanClass, null, reason, false);
        }

        @Override
        public synchronized void stockProperty(Class<?> beanClass, Direction direction,
                String property, String reason) {
            report(_root, direction, beanClass, property, reason, false);
        }

        synchronized void tooDeep(JavaType type) {
            _tooDeep.putIfAbsent(type, _root);
        }

        // bean is a type or a text, why a reason or a failure.
        synchronized void drop(Direction direction, Object bean, Object why) {
            if (failedBefore(direction, bean)) {
                return;
            }
            if (!_oneLoader) {
                _failed.add(key(direction, bean));
            }
            report(_root, direction, bean, null,
                    (why instanceof Throwable) ? "failed: " + describe(why) : (String) why, true);
        }

        // Reported for the loaders here already: the plan for one loader adds
        // nothing, and to describe the failure again can run user code.
        private boolean failedBefore(Direction direction, Object bean) {
            return _oneLoader && _failed.contains(key(direction, bean));
        }

        // A type that is not a class counts by name (or null): its hashCode() can be user code.
        private static List<Object> key(Direction direction, Object bean) {
            return Arrays.asList(direction, (bean instanceof Class) ? bean : describe(bean));
        }

        private void report(Type root, Direction direction, Object bean, String property,
                String reason, boolean failure) {
            String typeName = describe(bean);
            if (_reported.add(Arrays.asList(key(direction, bean), property, reason, failure))) {
                _unaccelerated.add(new Unaccelerated(root, typeName, direction, property,
                        _oneLoader ? reason + " (in an application with one class loader)"
                                : reason, failure));
            }
        }

        synchronized Result result(Set<JavaType> walked) {
            // One that is given too was walked as a root. Not a failure: a
            // generic type can grow without end.
            _tooDeep.keySet().removeAll(walked);
            _tooDeep.forEach((type, root) -> report(root, Direction.SERIALIZER, type, null,
                    "nested deeper than " + MAX_WALK_DEPTH
                            + " levels: give it as a type to walk it", false));
            return new Result(PrebakedFiles.complete(_files, _defined.keySet(), List.of()),
                    _defined, _unaccelerated);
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
