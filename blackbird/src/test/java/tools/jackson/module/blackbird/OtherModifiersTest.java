package tools.jackson.module.blackbird;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIdentityInfo;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonMerge;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.annotation.JsonView;
import com.fasterxml.jackson.annotation.ObjectIdGenerators;

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.*;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonPOJOBuilder;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.deser.bean.BeanDeserializer;
import tools.jackson.databind.deser.std.DelegatingDeserializer;
import tools.jackson.databind.deser.std.StdDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.TypeSerializer;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.BeanSerializer;
import tools.jackson.databind.ser.UnrolledBeanSerializer;
import tools.jackson.databind.ser.ValueSerializerModifier;
import tools.jackson.databind.ser.std.DelegatingSerializer;
import tools.jackson.databind.ser.std.StdSerializer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Blackbird next to modules that replace or wrap bean (de)serializers
 * [modules-base#402]: their effect is that on a stock mapper, whatever the
 * registration order, and wrapped beans still accelerate.
 */
public class OtherModifiersTest extends BlackbirdTestBase
{
    /** Ways to register Blackbird next to another module. */
    enum Order {
        BLACKBIRD_LAST(b -> b, b -> b.addModule(new BlackbirdModule())),
        BLACKBIRD_FIRST(b -> b.addModule(new BlackbirdModule()), b -> b),
        // Discovery registers Blackbird again, which moves it to the end
        FIRST_THEN_DISCOVERED(b -> b.addModule(new BlackbirdModule()), b -> b.findAndAddModules());

        private final UnaryOperator<JsonMapper.Builder> before, after;

        Order(UnaryOperator<JsonMapper.Builder> before, UnaryOperator<JsonMapper.Builder> after) {
            this.before = before;
            this.after = after;
        }

        JsonMapper mapperWith(JacksonModule other) {
            return after.apply(before.apply(JsonMapper.builder()).addModule(other)).build();
        }
    }

    public static class Account {
        public String user = "u";
        public String password = "p";
    }

    public static class Node {
        public int id;
        public Node next;
        public List<Node> children;
    }

    @JsonDeserialize(builder = BuiltBuilder.class)
    public static class Built {
        final String name;
        Built(String name) { this.name = name; }
    }

    @JsonPOJOBuilder(withPrefix = "")
    public static class BuiltBuilder {
        private String name;
        public BuiltBuilder name(String n) { name = n; return this; }
        public Built build() { return new Built(name); }
    }

    /** Keeps the stock deserializer: it has a delegating creator. */
    public static class Created {
        final String name;
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public Created(Map<String, String> values) { this.name = values.get("name"); }
    }

    /*
    /**********************************************************
    /* Modules under test
    /**********************************************************
     */

    /** Replaces the (de)serializer of Account only if its class is exactly a stock one. */
    private static SimpleModule redactStock() {
        return new SimpleModule("redact")
            .setSerializerModifier(new ValueSerializerModifier() {
                private static final long serialVersionUID = 1L;
                @Override
                public ValueSerializer<?> modifySerializer(SerializationConfig config,
                        BeanDescription.Supplier ref, ValueSerializer<?> s) {
                    if (ref.getBeanClass() != Account.class
                            || (s.getClass() != BeanSerializer.class
                                    && s.getClass() != UnrolledBeanSerializer.class)) {
                        return s;
                    }
                    return new StdSerializer<Account>(Account.class) {
                        @Override
                        public void serialize(Account v, JsonGenerator g, SerializationContext ctxt) {
                            g.writeString("redacted");
                        }
                    };
                }
            })
            .setDeserializerModifier(new ValueDeserializerModifier() {
                private static final long serialVersionUID = 1L;
                @Override
                public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                        BeanDescription.Supplier ref, ValueDeserializer<?> d) {
                    if (ref.getBeanClass() != Account.class || d.getClass() != BeanDeserializer.class) {
                        return d;
                    }
                    return new StdDeserializer<Account>(Account.class) {
                        @Override
                        public Account deserialize(JsonParser p, DeserializationContext ctxt) {
                            p.skipChildren();
                            Account a = new Account();
                            a.user = "redacted";
                            return a;
                        }
                    };
                }
            });
    }

    /** Writes {"tag":value} around each bean. */
    static class TagSerializer extends DelegatingSerializer {
        private final String tag;

        TagSerializer(String tag, ValueSerializer<?> delegatee) {
            super(delegatee);
            this.tag = tag;
        }

        @Override
        protected ValueSerializer<Object> newDelegatingInstance(ValueSerializer<?> delegatee) {
            return new TagSerializer(tag, delegatee);
        }

        @Override
        public void serialize(Object value, JsonGenerator g, SerializationContext ctxt) {
            g.writeStartObject();
            g.writeName(tag);
            super.serialize(value, g, ctxt);
            g.writeEndObject();
        }
    }

    /** Reads what {@link TagSerializer} writes. */
    static class TagDeserializer extends DelegatingDeserializer {
        private final String tag;

        TagDeserializer(String tag, ValueDeserializer<?> delegatee) {
            super(delegatee);
            this.tag = tag;
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegatee) {
            return new TagDeserializer(tag, delegatee);
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) {
            assertEquals(tag, p.nextName());
            p.nextToken();
            Object value = super.deserialize(p, ctxt);
            p.nextToken();
            return value;
        }
    }

    /** Wraps the (de)serializers of the given beans. */
    private static SimpleModule wrap(Set<Class<?>> types,
            UnaryOperator<ValueSerializer<?>> ser, UnaryOperator<ValueDeserializer<?>> deser) {
        return new SimpleModule()
            .setSerializerModifier(new ValueSerializerModifier() {
                private static final long serialVersionUID = 1L;
                @Override
                public ValueSerializer<?> modifySerializer(SerializationConfig config,
                        BeanDescription.Supplier ref, ValueSerializer<?> s) {
                    return types.contains(ref.getBeanClass()) ? ser.apply(s) : s;
                }
            })
            .setDeserializerModifier(new ValueDeserializerModifier() {
                private static final long serialVersionUID = 1L;
                @Override
                public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                        BeanDescription.Supplier ref, ValueDeserializer<?> d) {
                    return types.contains(ref.getBeanClass()) ? deser.apply(d) : d;
                }
            });
    }

    private static SimpleModule tag(String tag, Class<?> type) {
        return wrap(Set.of(type), s -> new TagSerializer(tag, s), d -> new TagDeserializer(tag, d));
    }

    /*
    /**********************************************************
    /* Test methods
    /**********************************************************
     */

    @ParameterizedTest
    @EnumSource(Order.class)
    public void replacementOfStockClassApplies(Order order) {
        JsonMapper mapper = order.mapperWith(redactStock());

        assertEquals(q("redacted"), mapper.writeValueAsString(new Account()));
        assertEquals("redacted",
                mapper.readValue(a2q("{'user':'x','password':'y'}"), Account.class).user);
    }

    // The bean refers to itself, directly and through a list: generated code
    // for the outer value must call the wrapper for the inner ones
    @ParameterizedTest
    @EnumSource(Order.class)
    public void wrapperAppliesAtEachLevelAndDelegateeAccelerates(Order order) {
        JsonMapper mapper = order.mapperWith(tag("node", Node.class));
        String json = a2q("{'node':{'children':[{'node':{'children':null,'id':3,'next':null}}],"
                + "'id':1,'next':{'node':{'children':null,'id':2,'next':null}}}}");

        Node node = mapper.readValue(json, Node.class);
        assertEquals(1, node.id);
        assertEquals(2, node.next.id);
        assertEquals(3, node.children.get(0).id);
        assertEquals(json, mapper.writeValueAsString(node));

        assertTrue(hasGeneratedCodec(rootReader(mapper, Node.class).getDelegatee()));
        assertTrue(hasGeneratedCodec(rootWriter(mapper, Node.class).getDelegatee()));
    }

    @Test
    public void nestedWrappersKeepTheirOrder() {
        JsonMapper mapper = JsonMapper.builder()
                .addModule(tag("outer", Account.class))
                .addModule(new BlackbirdModule())
                .addModule(tag("inner", Account.class))
                .build();
        String json = a2q("{'outer':{'inner':{'password':'y','user':'x'}}}");

        Account account = mapper.readValue(json, Account.class);
        assertEquals("x", account.user);
        assertEquals(json, mapper.writeValueAsString(account));

        assertTrue(hasGeneratedCodec(rootReader(mapper, Account.class).getDelegatee().getDelegatee()));
        assertTrue(hasGeneratedCodec(rootWriter(mapper, Account.class).getDelegatee().getDelegatee()));
    }

    @Test
    public void wrappedBuilderBasedBeanAccelerates() {
        JsonMapper mapper = Order.BLACKBIRD_LAST.mapperWith(tag("built", BuiltBuilder.class));

        assertEquals("x", mapper.readValue(a2q("{'built':{'name':'x'}}"), Built.class).name);
        assertTrue(hasGeneratedCodec(rootReader(mapper, Built.class).getDelegatee()));
    }

    @Test
    public void wrappedBeanWithoutCodecKeepsStockDelegatee() {
        JsonMapper mapper = Order.BLACKBIRD_LAST.mapperWith(tag("created", Created.class));

        assertEquals("x", mapper.readValue(a2q("{'created':{'name':'x'}}"), Created.class).name);
        assertFalse(hasGeneratedCodec(rootReader(mapper, Created.class).getDelegatee()));
    }

    /** Keeps the stock serializer: it has an Object Id. */
    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator.class, property = "@id")
    public static class Identified {
        public int a = 1;
    }

    /** Never contextualizes its delegatee. */
    static class UncontextualizedSerializer extends DelegatingSerializer {
        UncontextualizedSerializer(ValueSerializer<?> delegatee) {
            super(delegatee);
        }

        @Override
        protected ValueSerializer<Object> newDelegatingInstance(ValueSerializer<?> delegatee) {
            return new UncontextualizedSerializer(delegatee);
        }

        @Override
        public ValueSerializer<?> createContextual(SerializationContext ctxt, BeanProperty property) {
            return this;
        }
    }

    // The original serializer is an UnrolledBeanSerializer, which does not
    // need the contextualized Object Id writer that a BeanSerializer reads
    @ParameterizedTest
    @EnumSource(Order.class)
    public void wrappedBeanWithoutCodecWritesWithOriginalSerializer(Order order) {
        SimpleModule module = wrap(Set.of(Identified.class),
                UncontextualizedSerializer::new, d -> d);
        String json = JsonMapper.builder().addModule(module).build()
                .writeValueAsString(new Identified());
        assertEquals(a2q("{'a':1}"), json);

        JsonMapper mapper = order.mapperWith(module);
        assertEquals(json, mapper.writeValueAsString(new Identified()));
        assertFalse(hasGeneratedCodec(rootWriter(mapper, Identified.class).getDelegatee()));
    }

    public static class Pet {
        public String name = "n";
        public int age;

        public int getNext() {
            if (age < 0) {
                throw new IllegalStateException("age: " + age);
            }
            return age + 1;
        }

        public void setNext(int next) { }
    }

    public static class Owner {
        public Pet pet = new Pet();
        @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        public Object typed = new Pet();
    }

    /** Needs what it gets in resolve(), which databind calls once. */
    static class ResolvedDeserializer extends DelegatingDeserializer {
        private String prefix;

        ResolvedDeserializer(ValueDeserializer<?> delegatee) {
            super(delegatee);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegatee) {
            return new ResolvedDeserializer(delegatee);
        }

        @Override
        public void resolve(DeserializationContext ctxt) {
            super.resolve(ctxt);
            prefix = "read:";
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) {
            Pet pet = (Pet) super.deserialize(p, ctxt);
            pet.name = prefix.concat(pet.name);
            return pet;
        }
    }

    static class ResolvedSerializer extends DelegatingSerializer {
        private String name;

        ResolvedSerializer(ValueSerializer<?> delegatee) {
            super(delegatee);
        }

        @Override
        protected ValueSerializer<Object> newDelegatingInstance(ValueSerializer<?> delegatee) {
            return new ResolvedSerializer(delegatee);
        }

        @Override
        public void resolve(SerializationContext ctxt) {
            super.resolve(ctxt);
            name = "written";
        }

        @Override
        public void serialize(Object value, JsonGenerator g, SerializationContext ctxt) {
            ((Pet) value).name = name.toString();
            super.serialize(value, g, ctxt);
        }

        @Override
        public void serializeWithType(Object value, JsonGenerator g, SerializationContext ctxt,
                TypeSerializer typeSer) {
            ((Pet) value).name = name.toString();
            super.serializeWithType(value, g, ctxt, typeSer);
        }
    }

    private static SimpleModule resolved() {
        return wrap(Set.of(Pet.class), ResolvedSerializer::new, ResolvedDeserializer::new);
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    public void wrapperThatNeedsResolveWorksAsWithoutBlackbird(Order order) {
        JsonMapper stock = JsonMapper.builder().addModule(resolved()).build();
        assertEquals("read:x", stock.readValue(a2q("{'name':'x'}"), Pet.class).name);

        // The wrapper changes the bean it writes, so each mapper gets its own
        List<Supplier<Object>> values = List.of(Pet::new, Owner::new,
                OtherModifiersTest::failingPet,
                () -> {
                    Owner owner = new Owner();
                    owner.pet = failingPet();
                    return owner;
                },
                () -> {
                    Owner owner = new Owner();
                    owner.typed = failingPet();
                    return owner;
                });
        JsonMapper mapper = order.mapperWith(resolved());
        for (Supplier<Object> value : values) {
            assertEquals(outcome(() -> stock.writeValueAsString(value.get())),
                    outcome(() -> mapper.writeValueAsString(value.get())));
        }
        String typed = "'typed':{'@class':'" + Pet.class.getName() + "','name':'y'";
        for (String doc : List.of("{'pet':{'name':'x','age':3}," + typed + "}}",
                "{'pet':{'name':'x','age':'?'}}", "{'pet':{'unknown':1}}", "{'pet':[1]}",
                "{'pet':null}", "{" + typed + ",'age':{}}}")) {
            assertEquals(outcome(() -> name(stock.readValue(a2q(doc), Owner.class))),
                    outcome(() -> name(mapper.readValue(a2q(doc), Owner.class))), doc);
        }
        assertTrue(hasGeneratedCodec(rootReader(mapper, Pet.class).getDelegatee()));
        assertTrue(hasGeneratedCodec(rootWriter(mapper, Pet.class).getDelegatee()));
    }

    private static Pet failingPet() {
        Pet pet = new Pet();
        pet.age = -1;
        return pet;
    }

    private static String name(Owner owner) {
        return ((owner.pet == null) ? null : owner.pet.name) + " " + ((Pet) owner.typed).name;
    }

    // Exceptions by class, message and path.
    private static String outcome(Supplier<String> call) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            return e.toString();
        }
    }

    static class Shown { }
    static class Hidden { }

    @JsonPropertyOrder({ "x", "y", "z" })
    public static class Point {
        @JsonView({ Shown.class, Hidden.class })
        public int x = 1;
        @JsonView({ Shown.class, Hidden.class })
        public int y = 2;
        @JsonView(Hidden.class)
        public int z = 3;
    }

    public static class Merging {
        @JsonMerge
        public Point point = new Point();
    }

    @JsonPropertyOrder({ "before", "point", "after" })
    public static class Unwrapping {
        public int before = 8;
        @JsonUnwrapped(prefix = "p_")
        public Point point = new Point();
        public int after = 9;
    }

    public static class Ignoring {
        @JsonIgnoreProperties("x")
        public Point point = new Point();
    }

    public static class Formatting {
        @JsonFormat(shape = JsonFormat.Shape.ARRAY)
        public Point array = new Point();
        @JsonFormat(with = JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
        public Point anyCase = new Point();
    }

    static class CountingSerializer extends DelegatingSerializer {
        private final AtomicInteger calls;

        CountingSerializer(AtomicInteger calls, ValueSerializer<?> delegatee) {
            super(delegatee);
            this.calls = calls;
        }

        @Override
        protected ValueSerializer<Object> newDelegatingInstance(ValueSerializer<?> delegatee) {
            return new CountingSerializer(calls, delegatee);
        }

        @Override
        public void serialize(Object value, JsonGenerator g, SerializationContext ctxt) {
            calls.incrementAndGet();
            super.serialize(value, g, ctxt);
        }
    }

    static class CountingDeserializer extends DelegatingDeserializer {
        private final AtomicInteger calls;

        CountingDeserializer(AtomicInteger calls, ValueDeserializer<?> delegatee) {
            super(delegatee);
            this.calls = calls;
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegatee) {
            return new CountingDeserializer(calls, delegatee);
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) {
            calls.incrementAndGet();
            return super.deserialize(p, ctxt);
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt, Object intoValue) {
            calls.incrementAndGet();
            return super.deserialize(p, ctxt, intoValue);
        }
    }

    // With and without Blackbird: the same result, and as many calls of the wrapper
    private static void assertWrapped(Order order, String expected,
            Function<JsonMapper, String> action) {
        AtomicInteger stockCalls = new AtomicInteger();
        assertEquals(a2q(expected), action.apply(
                JsonMapper.builder().addModule(counting(stockCalls)).build()));

        AtomicInteger calls = new AtomicInteger();
        JsonMapper mapper = order.mapperWith(counting(calls));
        assertEquals(a2q(expected), action.apply(mapper));
        assertTrue(calls.get() > 0);
        assertEquals(stockCalls.get(), calls.get());
        assertTrue(hasGeneratedCodec(rootReader(mapper, Point.class).getDelegatee()));
        assertTrue(hasGeneratedCodec(rootWriter(mapper, Point.class).getDelegatee()));
    }

    private static SimpleModule counting(AtomicInteger calls) {
        return wrap(Set.of(Point.class, Merging.class, Unwrapping.class,
                        Ignoring.class, Formatting.class),
                s -> new CountingSerializer(calls, s), d -> new CountingDeserializer(calls, d));
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    public void wrappedBeanUpdatesExistingValue(Order order) {
        assertWrapped(order, "{'x':1,'y':7,'z':3}", mapper -> {
            Point point = new Point();
            assertSame(point, mapper.readerForUpdating(point).readValue(a2q("{'y':7}")));
            return mapper.writeValueAsString(point);
        });
        assertWrapped(order, "{'point':{'x':1,'y':7,'z':3}}", mapper -> {
            Merging merging = new Merging();
            Point point = merging.point;
            mapper.readerForUpdating(merging).readValue(a2q("{'point':{'y':7}}"));
            assertSame(point, merging.point);
            return mapper.writeValueAsString(merging);
        });
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    public void wrappedBeanUnwraps(Order order) {
        String json = "{'before':4,'p_x':5,'p_y':6,'p_z':7,'after':8}";
        assertWrapped(order, json, mapper ->
                mapper.writeValueAsString(mapper.readValue(a2q(json), Unwrapping.class)));
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    public void wrappedBeanAppliesActiveView(Order order) {
        String json = "{'x':5,'y':6,'z':7}";
        assertWrapped(order, "{'x':1,'y':2}", mapper ->
                mapper.writerWithView(Shown.class).writeValueAsString(new Point()));
        assertWrapped(order, "{'x':1,'y':2,'z':3}", mapper ->
                mapper.writerWithView(Hidden.class).writeValueAsString(new Point()));
        assertWrapped(order, "{'x':5,'y':6,'z':3}", mapper -> mapper.writeValueAsString(
                mapper.readerWithView(Shown.class).forType(Point.class).readValue(a2q(json))));
        assertWrapped(order, json, mapper -> mapper.writeValueAsString(
                mapper.readerWithView(Hidden.class).forType(Point.class).readValue(a2q(json))));
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    public void wrappedBeanAppliesPropertyOverrides(Order order) {
        assertWrapped(order, "{'point':{'y':5,'z':3}}", mapper -> mapper.writeValueAsString(
                mapper.readValue(a2q("{'point':{'x':4,'y':5}}"), Ignoring.class)));
        assertWrapped(order, "[{'x':6,'y':7,'z':8},{'x':9,'y':2,'z':3}]", mapper -> {
            Formatting read = mapper.readValue(
                    a2q("{'array':[6,7,8],'anyCase':{'X':9}}"), Formatting.class);
            return mapper.writeValueAsString(List.of(read.array, read.anyCase));
        });
    }
}
