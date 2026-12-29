package tools.jackson.module.blackbird.prebaked;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonPOJOBuilder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.PrebakedCodecGenerator.Unaccelerated;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.diff.ValueArmsTest;

import static org.junit.jupiter.api.Assertions.*;

/** What {@link PrebakedCodecGenerator} reports as left to stock. */
public class PrebakedReportTest
{
    public static class Mixed {
        public int fast = 1;
        @JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
        public Object typed;
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public String text = "";
        public float small;
    }

    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    public static class AsArray {
        public int n = 1;
    }

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class Private {
        private int n = 1;
    }

    private static List<Unaccelerated> report(Class<?>... types) {
        return PrebakedCodecGenerator.generate(JsonMapper.builder().build(), List.of(types))
                .unaccelerated();
    }

    private static void assertReported(List<Unaccelerated> report, String... expected) {
        assertEquals(Set.of(expected), report.stream().map(u -> u.typeName().replaceAll(".*\\$", "")
                + " " + u.direction() + " " + u.propertyName() + ": " + u.reason())
                .collect(Collectors.toSet()));
    }

    @Test
    public void propertiesLeftToStock() {
        List<Unaccelerated> report = report(Mixed.class);
        assertReported(report,
                "Mixed DESERIALIZER typed: polymorphic value",
                "Mixed SERIALIZER typed: polymorphic value",
                "Mixed SERIALIZER text: inclusion depends on the value",
                "Mixed DESERIALIZER small: float value read by"
                        + " tools.jackson.databind.deser.jdk.NumberDeserializers$FloatDeserializer",
                "Mixed SERIALIZER small: float value written by"
                        + " tools.jackson.databind.ser.jdk.NumberSerializers$FloatSerializer");
        assertTrue(report.stream().noneMatch(Unaccelerated::isFailure));
        assertTrue(report.stream().allMatch(u -> u.root() == Mixed.class));
        assertTrue(report.toString().contains("SERIALIZER property 'typed' of "
                + Mixed.class.getName() + " stays stock: polymorphic value"), report.toString());
    }

    @Test
    public void typesLeftToStock() {
        assertReported(report(AsArray.class),
                "AsArray SERIALIZER null: array shape", "AsArray DESERIALIZER null: array shape");
    }

    // The builder itself is the value.
    @JsonDeserialize(builder = SelfBuilt.Builder.class)
    public static class SelfBuilt {
        public int n;

        @JsonPOJOBuilder(buildMethodName = "", withPrefix = "")
        public static class Builder extends SelfBuilt { }
    }

    @Test
    public void builderWithoutBuildMethod() {
        assertTrue(report(SelfBuilt.class).toString().contains("builder without build method"));
    }

    @Test
    public void privateMembers() {
        assertReported(report(Private.class),
                "Private SERIALIZER n: no accessible getter or field",
                "Private DESERIALIZER n: no accessible setter or field");
    }

    // Reported once, under the first of the types that meets it.
    @Test
    public void noRepeats() {
        List<Unaccelerated> report = report(Private.class, Private.class);
        assertEquals(2, report.size(), report.toString());
    }

    public static class Conflicting {
        @JsonProperty("x")
        public void setX(List<String> x) { }

        @JsonProperty("x")
        public void setX(Set<String> x) { }
    }

    // Also a failure, which is another exception under each root.
    @Test
    public void noRepeatedFailures() {
        List<Unaccelerated> failures = report(Conflicting.class, Conflicting.class).stream()
                .filter(Unaccelerated::isFailure).toList();
        assertEquals(1, failures.size(), failures.toString());
        assertEquals(Conflicting.class.getName(), failures.get(0).typeName());
        assertEquals(Direction.DESERIALIZER, failures.get(0).direction());
    }

    // Properties that lose their arms for the size of the class.
    @Test
    public void propertiesOverTheSizeLimit() {
        List<Unaccelerated> report = report(ValueArmsTest.WideValues.class);
        for (Direction direction : Direction.values()) {
            assertEquals(IntStream.range(0, 150).mapToObj(i -> "l" + i).collect(Collectors.toSet()),
                    report.stream().filter(u -> u.direction() == direction
                            && u.reason().equals("a method would be over the size limit"))
                            .map(Unaccelerated::propertyName).collect(Collectors.toSet()));
        }
    }
}
