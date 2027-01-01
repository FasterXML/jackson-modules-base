package tools.jackson.module.blackbird.deser;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.deser.BeanDeserializerBuilder;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.module.blackbird.BlackbirdTestBase;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Blackbird asks a property whether it is required only for a record
 * component (whose absent value the record codec fills or rejects): a POJO's
 * properties are asked exactly as often as without Blackbird.
 */
public class RequiredReadTest extends BlackbirdTestBase
{
    public static class Pojo {
        public int a;
        public String b;
    }

    static final AtomicInteger CALLS = new AtomicInteger();

    // Counts isRequired() calls, and stays one through databind's copies.
    static final class Counting extends SettableBeanProperty.Delegating {
        private static final long serialVersionUID = 1L;

        Counting(SettableBeanProperty delegate) {
            super(delegate);
        }

        @Override
        protected SettableBeanProperty withDelegate(SettableBeanProperty d) {
            return new Counting(d);
        }

        @Override
        public boolean isRequired() {
            CALLS.incrementAndGet();
            return super.isRequired();
        }
    }

    private static final ValueDeserializerModifier COUNTING = new ValueDeserializerModifier() {
        private static final long serialVersionUID = 1L;

        @Override
        public BeanDeserializerBuilder updateBuilder(DeserializationConfig config,
                BeanDescription.Supplier beanDesc, BeanDeserializerBuilder builder) {
            if (beanDesc.getBeanClass() == Pojo.class) {
                List<SettableBeanProperty> props = new ArrayList<>();
                builder.getProperties().forEachRemaining(props::add);
                for (SettableBeanProperty p : props) {
                    builder.addOrReplaceProperty(new Counting(p), true);
                }
            }
            return builder;
        }
    };

    @Test
    public void pojoPropertiesAskedAsWithoutBlackbird() {
        ObjectMapper blackbird = counting(mapperBuilder());
        int withBlackbird = callsReading(blackbird);
        assertGeneratedReader(blackbird, Pojo.class);
        assertEquals(callsReading(counting(JsonMapper.builder())), withBlackbird);
    }

    private static ObjectMapper counting(JsonMapper.Builder builder) {
        return builder.addModule(new SimpleModule().setDeserializerModifier(COUNTING)).build();
    }

    private static int callsReading(ObjectMapper mapper) {
        CALLS.set(0);
        Pojo p = mapper.readValue("{\"a\":1,\"b\":\"x\"}", Pojo.class);
        assertEquals(1, p.a);
        assertEquals("x", p.b);
        return CALLS.get();
    }
}
