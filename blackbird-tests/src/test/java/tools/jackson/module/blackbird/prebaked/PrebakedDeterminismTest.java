package tools.jackson.module.blackbird.prebaked;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationConfig;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.PropertyWriter;
import tools.jackson.databind.ser.ValueSerializerModifier;
import tools.jackson.module.blackbird.testutil.Prebake;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;

import static org.junit.jupiter.api.Assertions.*;

/** The generated files do not depend on the order of the given types, also when one fails. */
public class PrebakedDeterminismTest
{
    @Test
    public void shuffledTypesGiveIdenticalFiles() {
        List<Class<?>> types = new ArrayList<>(CycleModels.TYPES);
        types.add(GenerateModels.Good.class);
        PrebakedCodecGenerator.Result first = generate(types);
        assertFalse(first.files().isEmpty());
        Random random = new Random(42);
        for (int i = 0; i < 20; i++) {
            Collections.shuffle(types, random);
            PrebakedCodecGenerator.Result r = generate(types);
            assertEquals(first.classNames(), r.classNames(), types.toString());
            assertEquals(first.files().keySet(), r.files().keySet(), types.toString());
            for (Map.Entry<String, byte[]> f : first.files().entrySet()) {
                assertTrue(Arrays.equals(f.getValue(), r.files().get(f.getKey())),
                        f.getKey() + " for " + types);
            }
        }
    }

    public static class Leaf {
        public int x = 1;
    }

    // Abstract: databind cannot instantiate it.
    public abstract static class Broken extends ValueDeserializer<String> { }

    // Its writer resolves, its reader fails; Leaf is reached through it.
    public static class Bad {
        private String v;

        public String getV() {
            return v;
        }

        @JsonDeserialize(using = Broken.class)
        public void setV(String v) {
            this.v = v;
        }

        public Leaf getLeaf() {
            return new Leaf();
        }
    }

    // Bad is a serialization-only property type.
    public static class Parent {
        public int p;

        public Bad getBad() {
            return new Bad();
        }
    }

    // A root that fails costs its own codecs only, in either order.
    @Test
    public void failingRootGivesIdenticalFilesInEitherOrder() {
        Map<Type, String> skipped1 = new HashMap<>();
        Map<Type, String> skipped2 = new HashMap<>();
        PrebakedCodecGenerator.Result r1 = Prebake.generate(JsonMapper.builder().build(),
                List.of(Bad.class, Parent.class), skipped1::put);
        PrebakedCodecGenerator.Result r2 = Prebake.generate(JsonMapper.builder().build(),
                List.of(Parent.class, Bad.class), skipped2::put);
        assertEquals(Set.of(Bad.class), skipped1.keySet());
        assertEquals(skipped1, skipped2);
        assertEquals(r1.classNames(), r2.classNames());
        assertTrue(Prebake.beans(r1).contains(Leaf.class.getName()), r1.classNames().toString());
    }

    public static class FailsAsRoot {
        public Leaf getLeaf() {
            return new Leaf();
        }
    }

    // FailsAsRoot is a serialization-only property type.
    public static class FailsAsRootParent {
        public FailsAsRoot getF() {
            return new FailsAsRoot();
        }
    }

    // The serializer of a bean: it lists the bean's properties, but its
    // contextualization as a root throws.
    static final class RootContextFails extends ValueSerializer<Object> {
        private final ValueSerializer<?> _bean;

        RootContextFails(ValueSerializer<?> bean) {
            _bean = bean;
        }

        @Override
        public ValueSerializer<?> createContextual(SerializationContext ctxt, BeanProperty property) {
            if (property == null) {
                throw new IllegalStateException("not as a root");
            }
            return this;
        }

        @Override
        public Iterator<PropertyWriter> properties() {
            return _bean.properties();
        }

        @Override
        public void serialize(Object value, JsonGenerator g, SerializationContext ctxt) {
            throw new UnsupportedOperationException();
        }
    }

    // As above, for a root whose root serializer fails (Leaf is reached through it).
    @Test
    public void rootSerializerFailureGivesIdenticalFilesInEitherOrder() {
        ObjectMapper mapper = JsonMapper.builder().addModule(new SimpleModule()
                .setSerializerModifier(new ValueSerializerModifier() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public ValueSerializer<?> modifySerializer(SerializationConfig config,
                            BeanDescription.Supplier beanDesc, ValueSerializer<?> serializer) {
                        return beanDesc.getBeanClass() == FailsAsRoot.class
                                ? new RootContextFails(serializer) : serializer;
                    }
                })).build();
        Map<Type, String> skipped1 = new HashMap<>();
        Map<Type, String> skipped2 = new HashMap<>();
        PrebakedCodecGenerator.Result r1 = Prebake.generate(mapper,
                List.of(FailsAsRoot.class, FailsAsRootParent.class), skipped1::put);
        PrebakedCodecGenerator.Result r2 = Prebake.generate(mapper,
                List.of(FailsAsRootParent.class, FailsAsRoot.class), skipped2::put);
        assertEquals(Set.of(FailsAsRoot.class), skipped1.keySet());
        assertEquals(skipped1, skipped2);
        assertEquals(r1.classNames(), r2.classNames());
        assertTrue(Prebake.beans(r1).contains(Leaf.class.getName()), r1.classNames().toString());
    }

    private static PrebakedCodecGenerator.Result generate(List<Class<?>> types) {
        return Prebake.generate(JsonMapper.builder().build(), types,
                (t, reason) -> fail(t + ": " + reason));
    }
}
