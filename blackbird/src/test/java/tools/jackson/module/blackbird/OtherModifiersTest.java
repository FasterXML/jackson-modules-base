package tools.jackson.module.blackbird;

import java.util.List;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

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
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.BeanSerializer;
import tools.jackson.databind.ser.UnrolledBeanSerializer;
import tools.jackson.databind.ser.ValueSerializerModifier;
import tools.jackson.databind.ser.std.DelegatingSerializer;
import tools.jackson.databind.ser.std.StdSerializer;

import tools.jackson.module.blackbird.internal.GeneratedBuilderBase;
import tools.jackson.module.blackbird.internal.GeneratedReaderBase;
import tools.jackson.module.blackbird.internal.GeneratedWriterBase;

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

    /** Keeps the stock deserializer: it has a properties-based creator. */
    public static class Created {
        final String name;
        @JsonCreator
        public Created(@JsonProperty("name") String name) { this.name = name; }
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

    private static SimpleModule tag(String tag, Class<?> type) {
        return new SimpleModule(tag)
            .setSerializerModifier(new ValueSerializerModifier() {
                private static final long serialVersionUID = 1L;
                @Override
                public ValueSerializer<?> modifySerializer(SerializationConfig config,
                        BeanDescription.Supplier ref, ValueSerializer<?> s) {
                    return (ref.getBeanClass() == type) ? new TagSerializer(tag, s) : s;
                }
            })
            .setDeserializerModifier(new ValueDeserializerModifier() {
                private static final long serialVersionUID = 1L;
                @Override
                public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                        BeanDescription.Supplier ref, ValueDeserializer<?> d) {
                    return (ref.getBeanClass() == type) ? new TagDeserializer(tag, d) : d;
                }
            });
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

        assertInstanceOf(GeneratedReaderBase.class, rootReader(mapper, Node.class).getDelegatee());
        assertInstanceOf(GeneratedWriterBase.class, rootWriter(mapper, Node.class).getDelegatee());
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

        assertInstanceOf(GeneratedReaderBase.class,
                rootReader(mapper, Account.class).getDelegatee().getDelegatee());
        assertInstanceOf(GeneratedWriterBase.class,
                rootWriter(mapper, Account.class).getDelegatee().getDelegatee());
    }

    @Test
    public void wrappedBuilderBasedBeanAccelerates() {
        JsonMapper mapper = Order.BLACKBIRD_LAST.mapperWith(tag("built", BuiltBuilder.class));

        assertEquals("x", mapper.readValue(a2q("{'built':{'name':'x'}}"), Built.class).name);
        assertInstanceOf(GeneratedBuilderBase.class, rootReader(mapper, Built.class).getDelegatee());
    }

    @Test
    public void wrappedBeanWithoutCodecKeepsStockDelegatee() {
        JsonMapper mapper = Order.BLACKBIRD_LAST.mapperWith(tag("created", Created.class));

        assertEquals("x", mapper.readValue(a2q("{'created':{'name':'x'}}"), Created.class).name);
        assertEquals(BeanDeserializer.class, rootReader(mapper, Created.class).getDelegatee().getClass());
    }
}
