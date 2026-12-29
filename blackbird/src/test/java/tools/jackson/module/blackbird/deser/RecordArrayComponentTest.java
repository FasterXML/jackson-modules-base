package tools.jackson.module.blackbird.deser;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.module.blackbird.BlackbirdTestBase;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A record component of an array type of the application's: its codec links
 * the array class, which StaticCodecsTestMode resolves to its element class.
 */
public class RecordArrayComponentTest extends BlackbirdTestBase
{
    public static class Item {
        public int i;
    }

    public record Items(Item[] items) { }

    @Test
    public void roundTrip() throws Exception {
        ObjectMapper mapper = newObjectMapper();
        String json = "{\"items\":[{\"i\":1}]}";
        Items read = mapper.readValue(json, Items.class);
        assertEquals(1, read.items()[0].i);
        assertEquals(json, mapper.writeValueAsString(read));
        assertGeneratedReader(mapper, Items.class);
    }
}
