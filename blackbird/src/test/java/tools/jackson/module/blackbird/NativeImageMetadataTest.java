package tools.jackson.module.blackbird;

import java.io.InputStream;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * An image built with {@code --exact-reachability-metadata} throws on the
 * lookup of a resource that no metadata names, also when the resource does not
 * exist. Blackbird looks for the marker in each image, with or without codecs.
 */
public class NativeImageMetadataTest
{
    @Test
    public void namesTheMarker() throws Exception {
        try (InputStream in = BlackbirdModule.class.getResourceAsStream("/META-INF/native-image/"
                + "tools.jackson.module/jackson-module-blackbird/reachability-metadata.json")) {
            assertNotNull(in);
            JsonNode metadata = new JsonMapper().readTree(in);
            assertEquals(PrebakedFiles.MARKER,
                    metadata.get("resources").get(0).get("glob").stringValue());
        }
    }
}
