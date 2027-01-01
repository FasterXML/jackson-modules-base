package tools.jackson.module.blackbird.prebaked;

import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationConfig;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.BeanPropertyWriter;
import tools.jackson.databind.ser.ValueSerializerModifier;
import tools.jackson.databind.type.CollectionLikeType;
import tools.jackson.databind.type.TypeBindings;
import tools.jackson.databind.type.TypeFactory;
import tools.jackson.databind.type.TypeModifier;
import tools.jackson.module.blackbird.testutil.Prebake;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PrebakedCodecGenerator.generate accepts any type: a root it cannot give a
 * codec gets none, and never fails the call. One test per category; each
 * also passes {@link GenerateModels.Good}, which must keep its two codecs.
 */
public class GenerateAnyTypeTest
{
    private static final String GOOD = GenerateModels.Good.class.getName();

    // This test's reports, of every generation; a second reason for a type
    // is appended.
    private final Map<Type, String> skipped = new LinkedHashMap<>();

    private List<String> generate(Type... roots) {
        return generate(JsonMapper.builder().build(), roots);
    }

    private List<String> generate(ObjectMapper mapper, Type... roots) {
        List<Type> types = new ArrayList<>(List.of(roots));
        types.add(GenerateModels.Good.class);
        PrebakedCodecGenerator.Result r = Prebake.generate(mapper, types,
                (type, reason) -> skipped.merge(type, reason.lines().findFirst().orElse(""),
                        (a, b) -> a + "; " + b));
        List<String> beans = Prebake.beans(r);
        assertEquals(2, beans.stream().filter(GOOD::equals).count(), "Good: " + beans);
        return beans;
    }

    private static void assertOnlyGood(List<String> beans) {
        assertEquals(List.of(GOOD, GOOD), beans);
    }

    // As for a List<Bean> root, the element bean of an array root is reached
    // (its writer too, which the array root's serializer does not resolve).
    @Test
    public void arrayOfBeans() {
        String only = GenerateModels.ArrayOnly.class.getName();
        assertEquals(List.of(only, GOOD, only, GOOD), generate(GenerateModels.ArrayOnly[].class));
    }

    @Test
    public void typeThatFailsToIntrospect() throws Exception {
        Class<?> broken = new HidingLoader().loadClass(GenerateModels.HasMissing.class.getName());
        assertNotSame(GenerateModels.HasMissing.class, broken);
        assertOnlyGood(generate(broken));
        assertTrue(skipped.containsKey(broken), skipped.toString());
    }

    // Its name differs from one JVM to the next: no class can be shipped for it.
    @Test
    public void hiddenClass() throws Exception {
        Class<?> hidden = hiddenGood();
        assertTrue(hidden.isHidden());
        assertOnlyGood(generate(hidden));
        assertEquals(Map.of(hidden, "no SERIALIZER codec for " + hidden.getName() + ": hidden class; "
                + "no DESERIALIZER codec for " + hidden.getName() + ": hidden class"), skipped);
    }

    // Nor when it is reached: here as the element type of a root collection,
    // which is reported with both codecs.
    @Test
    public void hiddenClassReached() throws Exception {
        Class<?> hidden = hiddenGood();
        JavaType list = TypeFactory.createDefaultInstance().constructCollectionType(List.class,
                hidden);
        assertOnlyGood(generate(list));
        assertEquals(Map.of(list, "no SERIALIZER codec for " + hidden.getName() + ": hidden class; "
                + "no DESERIALIZER codec for " + hidden.getName() + ": hidden class"), skipped);
    }

    // A callback that throws is called once, and its exception propagates.
    @Test
    public void throwingCallbackCalledOnce() throws Exception {
        Class<?> hidden = hiddenGood();
        List<String> reasons = new ArrayList<>();
        IllegalStateException thrown = new IllegalStateException("callback");
        assertSame(thrown, assertThrows(IllegalStateException.class,
                () -> Prebake.generate(JsonMapper.builder().build(), List.of(hidden),
                        (type, reason) -> {
                            reasons.add(reason);
                            throw thrown;
                        })));
        assertEquals(List.of("no SERIALIZER codec for " + hidden.getName() + ": hidden class"), reasons);
    }

    public static class Boom {
        public int b;
    }

    // An Error whose description (user code too) throws.
    @Test
    public void errorWhoseDescriptionThrows() {
        AssertionError undescribable = new AssertionError() {
            private static final long serialVersionUID = 1L;

            @Override
            public String toString() {
                throw new IllegalStateException("no description");
            }
        };
        TypeModifier boom = new TypeModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public JavaType modifyType(JavaType type, Type jdkType, TypeBindings bindings,
                    TypeFactory f) {
                if (type.hasRawClass(Boom.class)) {
                    throw undescribable;
                }
                return type;
            }
        };
        assertOnlyGood(generate(JsonMapper.builder().addTypeModifier(boom).build(), Boom.class));
        String failed = ": failed: " + undescribable.getClass().getName();
        assertEquals(Map.of(Boom.class, "no SERIALIZER codec for " + Boom.class.getName() + failed
                + "; no DESERIALIZER codec for " + Boom.class.getName() + failed), skipped);
    }

    public static class Reached {
        public int r;
    }

    public static class HasReached {
        public Reached getReached() {
            return null;
        }
    }

    // User code that throws a checked exception (as Kotlin code can), for a
    // root (Boom) and for a type only reached from a root (Reached), which is
    // reported under that root.
    @Test
    public void checkedExceptionFromUserCode() {
        ValueSerializerModifier throwing = new ValueSerializerModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public ValueSerializer<?> modifySerializer(SerializationConfig config,
                    BeanDescription.Supplier beanDesc, ValueSerializer<?> serializer) {
                Class<?> c = beanDesc.getBeanClass();
                return (c == Boom.class || c == Reached.class)
                        ? sneakyThrow(new Exception("checked " + c.getSimpleName())) : serializer;
            }
        };
        List<String> beans = generate(JsonMapper.builder()
                .addModule(new SimpleModule().setSerializerModifier(throwing)).build(),
                Boom.class, HasReached.class);
        assertEquals(Map.of(Boom.class, "no SERIALIZER codec for " + Boom.class.getName()
                + ": failed: java.lang.Exception: checked Boom",
                HasReached.class, "no SERIALIZER codec for " + Reached.class.getName()
                + ": failed: java.lang.Exception: checked Reached"), skipped);
        // Boom's deserializer does not fail: its reader is generated.
        assertTrue(beans.contains(Boom.class.getName()), beans.toString());
        assertTrue(beans.contains(HasReached.class.getName()), beans.toString());
        assertFalse(beans.contains(Reached.class.getName()), beans.toString());
    }

    // A root whose deserializer fails still has the property types of its
    // serializer walked: each side costs only its own codecs.
    @Test
    public void rootWhoseDeserializerFails() {
        ValueDeserializerModifier throwing = new ValueDeserializerModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                    BeanDescription.Supplier beanDesc, ValueDeserializer<?> deserializer) {
                if (beanDesc.getBeanClass() == HasReached.class) {
                    throw new IllegalStateException("no deserializer");
                }
                return deserializer;
            }
        };
        List<String> beans = generate(JsonMapper.builder()
                .addModule(new SimpleModule().setDeserializerModifier(throwing)).build(),
                HasReached.class);
        assertEquals(Map.of(HasReached.class, "no DESERIALIZER codec for " + HasReached.class.getName()
                + ": failed: java.lang.IllegalStateException: no deserializer"), skipped);
        assertTrue(beans.contains(Reached.class.getName()), beans.toString());
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> ValueSerializer<?> sneakyThrow(Throwable t) throws E {
        throw (E) t;
    }

    // Has two setters for one property, which databind cannot choose between.
    public static class Conflicting {
        public int getX() {
            return 0;
        }

        @JsonProperty("x")
        public void setX(List<String> x) { }

        @JsonProperty("x")
        public void setX(Map<String, String> x) { }
    }

    // A root that keeps its writer and loses its reader: the report says which.
    @Test
    public void rootThatLosesOneSide() {
        List<String> beans = generate(Conflicting.class);
        assertEquals(List.of(Conflicting.class.getName()), beans.stream()
                .filter(b -> !b.equals(GOOD)).toList());
        String why = skipped.get(Conflicting.class);
        assertTrue(why != null && why.startsWith("no DESERIALIZER codec for "
                + Conflicting.class.getName() + ": failed: ")
                && why.contains("Conflicting setter definitions"), skipped.toString());
    }

    // Its description (user code) counts the calls.
    static final class Described extends RuntimeException {
        private static final long serialVersionUID = 1L;
        int described;

        Described(String message) {
            super(message);
        }

        @Override
        public String toString() {
            described++;
            return super.toString();
        }
    }

    // Each failure is described once, however often the report is read.
    @Test
    public void failureDescribedOnce() {
        Described ser = new Described("ser");
        Described deser = new Described("deser");
        ObjectMapper mapper = JsonMapper.builder().addModule(new SimpleModule()
                .setSerializerModifier(new ValueSerializerModifier() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public ValueSerializer<?> modifySerializer(SerializationConfig config,
                            BeanDescription.Supplier beanDesc, ValueSerializer<?> serializer) {
                        if (beanDesc.getBeanClass() == Reached.class) {
                            throw ser;
                        }
                        return serializer;
                    }
                })
                .setDeserializerModifier(new ValueDeserializerModifier() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                            BeanDescription.Supplier beanDesc, ValueDeserializer<?> deserializer) {
                        if (beanDesc.getBeanClass() == HasReached.class) {
                            throw deser;
                        }
                        return deserializer;
                    }
                })).build();
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(mapper,
                List.of(HasReached.class));
        for (int i = 0; i < 2; i++) {
            String report = r.unaccelerated().toString();
            assertTrue(report.contains("Described: ser") && report.contains("Described: deser"),
                    report);
        }
        assertEquals(1, ser.described);
        assertEquals(1, deser.described);
    }

    // The JVM's own error from a description propagates, as from the failure.
    @Test
    public void jvmErrorFromADescription() {
        InternalError jvm = new InternalError("description");
        RuntimeException undescribable = new RuntimeException() {
            private static final long serialVersionUID = 1L;

            @Override
            public String toString() {
                throw jvm;
            }
        };
        ObjectMapper mapper = JsonMapper.builder().addModule(new SimpleModule()
                .setSerializerModifier(new ValueSerializerModifier() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public ValueSerializer<?> modifySerializer(SerializationConfig config,
                            BeanDescription.Supplier beanDesc, ValueSerializer<?> serializer) {
                        if (beanDesc.getBeanClass() == Reached.class) {
                            throw undescribable;
                        }
                        return serializer;
                    }
                })).build();
        assertSame(jvm, assertThrows(InternalError.class, () -> Prebake.generate(
                mapper, List.of(HasReached.class), (t, why) -> { })));
    }

    // A type whose hashCode() fails costs only its own codecs, too.
    @Test
    public void typeWithoutAHashCode() {
        Type bad = new Type() {
            @Override
            public int hashCode() {
                throw new IllegalStateException("hashCode");
            }

            @Override
            public String getTypeName() {
                return "bad";
            }
        };
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                JsonMapper.builder().build(), List.of(bad, Reached.class));
        assertEquals(List.of(Reached.class.getName(), Reached.class.getName()), Prebake.beans(r));
        assertTrue(r.unaccelerated().stream().anyMatch(u -> u.root() == bad && u.isFailure()));
    }

    @Test
    public void typeWithoutADescription() {
        Type bad = new Type() {
            @Override
            public String toString() {
                return null;
            }
        };
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                JsonMapper.builder().build(), List.of(bad, Reached.class));
        assertEquals(List.of(Reached.class.getName(), Reached.class.getName()), Prebake.beans(r));
        assertEquals(2, r.unaccelerated().size(), r.unaccelerated().toString());
    }

    public static final class Viewed {
        public int v;
    }

    public static class HasViewed {
        public Viewed viewed;
    }

    // Blackbird's own planning fails for Viewed (a property writer that fails
    // when Blackbird asks it for its views): reported for Viewed, also when
    // Viewed is resolved inside its root's resolution. In strict mode (the
    // test suites) the failure also fails the root's side.
    @Test
    public void planningFailureReportedForItsBean() {
        ValueSerializerModifier failing = new ValueSerializerModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public List<BeanPropertyWriter> changeProperties(SerializationConfig config,
                    BeanDescription.Supplier beanDesc, List<BeanPropertyWriter> props) {
                if (beanDesc.getBeanClass() != Viewed.class) {
                    return props;
                }
                return List.of(new BeanPropertyWriter(props.get(0)) {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public Class<?>[] getViews() {
                        // Called by Blackbird (not by databind under Blackbird's frames).
                        if (StackWalker.getInstance().walk(frames -> frames.skip(1).findFirst())
                                .orElseThrow().getClassName().startsWith("tools.jackson.module.blackbird.")) {
                            throw new IllegalStateException("views");
                        }
                        return super.getViews();
                    }
                });
            }
        };
        generate(JsonMapper.builder().disable(MapperFeature.DEFAULT_VIEW_INCLUSION)
                .addModule(new SimpleModule().setSerializerModifier(failing)).build(),
                HasViewed.class);
        String why = skipped.get(HasViewed.class);
        assertTrue(why != null && why.startsWith("no SERIALIZER codec for " + Viewed.class.getName()
                + ": failed: java.lang.IllegalStateException: views"), skipped.toString());
    }

    public static class Late {
        public int l;
    }

    // Keeps the build mapper's context it is contextualized with.
    public static class KeepsContext extends ValueSerializer<Object> {
        static SerializationContext kept;

        @Override
        public ValueSerializer<?> createContextual(SerializationContext ctxt, BeanProperty property) {
            kept = ctxt;
            return this;
        }

        @Override
        public void serialize(Object value, JsonGenerator g, SerializationContext ctxt) {
            g.writeNull();
        }
    }

    public static class Keeps {
        @JsonSerialize(using = KeepsContext.class)
        public Object k;
    }

    // The result does not change when user code resolves another bean on the
    // build mapper after generate returned.
    @Test
    public void resultIsASnapshot() {
        PrebakedCodecGenerator.Result r = Prebake.generate(JsonMapper.builder().build(),
                List.of(Keeps.class), (t, why) -> fail(t + ": " + why));
        Map<String, byte[]> files = Map.copyOf(r.files());
        KeepsContext.kept.findValueSerializer(Late.class);
        assertEquals(files.keySet(), r.files().keySet());
        assertEquals(r.classNames().size(), Prebake.classFiles(r).size());
    }

    // Types whose walk recurses without end: each costs only its own codecs.
    // Growth in depth ends at the depth bound, before the count bound. The
    // deserializer of Grow fails in databind, as without Blackbird (with a
    // StackOverflowError today; the test does not depend on which failure).
    @Test
    public void growingGenericTypes() {
        generate(GenerateModels.Grow.class);
        generate(GenerateModels.GrowGetterOnly.class);
        assertTrue(PrebakedCodecGenerator.generate(JsonMapper.builder().build(),
                List.of(GenerateModels.GrowGetterOnly.class)).unaccelerated().stream()
                .anyMatch(u -> !u.isFailure() && u.reason().endsWith("to walk it")));
        assertEquals(Set.of(GenerateModels.Grow.class), skipped.keySet());
        String grow = skipped.get(GenerateModels.Grow.class);
        assertTrue(grow.startsWith("no DESERIALIZER codec for " + GenerateModels.Grow.class.getName()
                + ": failed: ") && !grow.contains("; "), grow);
    }

    public static class Leaf {
        public int v;
    }

    public static class Chain<T> {
        public T next;
    }

    // At each depth up to some past the one where the stack runs out, the bean
    // at the end has its reader, or the generator reports a failure.
    @Test
    public void stackOverflowIsReported() throws Exception {
        List<String> lost = new ArrayList<>();
        int[] failures = new int[1];
        Thread thread = new Thread(null, () -> {
            ObjectMapper mapper = JsonMapper.builder().build();
            JavaType type = mapper.constructType(Leaf.class);
            for (int depth = 0; depth < 3000 && failures[0] < 20; depth++) {
                PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(mapper,
                        List.of(type));
                boolean failed = r.unaccelerated().stream().anyMatch(u -> u.isFailure()
                        && u.direction() == Direction.DESERIALIZER);
                if (failed) {
                    failures[0]++;
                } else if (r.classNames().stream().noneMatch(n -> n.contains("BBReader_")
                        && n.contains("Leaf"))) {
                    lost.add("depth " + depth);
                }
                type = mapper.getTypeFactory().constructParametricType(Chain.class, type);
            }
        }, "small stack", 256 * 1024);
        thread.start();
        thread.join();
        assertEquals(List.of(), lost);
        assertTrue(failures[0] > 0);
    }

    public static class Box<T> {
        public T value;
    }

    public static class HasDeep {
        public Box<Box<Box<Box<Box<Box<Box<Box<Box<Reached>>>>>>>>> deep;
    }

    // A type too deep to walk is reported, unless it is given too, before or after.
    @Test
    public void tooDeepUnlessGiven() throws Exception {
        Type deep = HasDeep.class.getField("deep").getGenericType();
        for (List<Type> types : List.of(List.<Type>of(HasDeep.class),
                List.of(HasDeep.class, deep), List.of(deep, HasDeep.class))) {
            assertEquals(types.size() == 1, PrebakedCodecGenerator.generate(
                    JsonMapper.builder().build(), types).unaccelerated().stream()
                    .anyMatch(u -> u.root() == HasDeep.class && !u.isFailure()
                            && u.reason().endsWith("to walk it")), types.toString());
        }
    }

    // A type whose walk grows in breadth: the walk stops after a count of
    // types, reported for that root only.
    @Test
    @Timeout(10)
    public void genericTypesGrowingInBreadth() {
        generate(GenerateModels.Wide.class);
        assertEquals(Map.of(GenerateModels.Wide.class, "no SERIALIZER codec for types "
                + TypeFactory.createDefaultInstance().constructType(GenerateModels.Wide.class).toCanonical()
                + " reaches beyond 10000: not walked"), skipped);
    }

    @Test
    public void containerOfItselfAsPropertyType() {
        TypeFactory tf = TypeFactory.createDefaultInstance().withModifier(new TypeModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public JavaType modifyType(JavaType type, Type jdkType, TypeBindings bindings,
                    TypeFactory f) {
                return type.hasRawClass(GenerateModels.Marker.class)
                        ? new SelfList(f.constructType(Object.class)) : type;
            }
        });
        generate(JsonMapper.builder().typeFactory(tf).build(), GenerateModels.HasMarker.class);
        assertEquals(Map.of(), skipped);
    }

    // A collection type whose content type is itself.
    static final class SelfList extends CollectionLikeType {
        private static final long serialVersionUID = 1L;

        SelfList(JavaType elem) {
            super(ArrayList.class, TypeBindings.create(ArrayList.class, elem), null, null, elem,
                    null, null, false);
        }

        @Override
        public JavaType getContentType() {
            return this;
        }
    }

    // A hidden class with Good's bytes (and so its members).
    static Class<?> hiddenGood() throws Exception {
        try (InputStream in = GenerateAnyTypeTest.class.getResourceAsStream(
                "GenerateModels$Good.class")) {
            return MethodHandles.privateLookupIn(GenerateModels.class, MethodHandles.lookup())
                    .defineHiddenClass(in.readAllBytes(), true).lookupClass();
        }
    }

    // Defines HasMissing itself and cannot load Missing, so introspecting
    // HasMissing fails with NoClassDefFoundError.
    static final class HidingLoader extends ClassLoader
    {
        HidingLoader() {
            super("hiding", GenerateAnyTypeTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                if (name.equals(GenerateModels.Missing.class.getName())) {
                    throw new ClassNotFoundException(name);
                }
                if (!name.equals(GenerateModels.HasMissing.class.getName())) {
                    return super.loadClass(name, resolve);
                }
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try (InputStream in = GenerateAnyTypeTest.class.getResourceAsStream(
                            "GenerateModels$HasMissing.class")) {
                        byte[] b = in.readAllBytes();
                        c = defineClass(name, b, 0, b.length);
                    } catch (java.io.IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                return c;
            }
        }
    }
}
