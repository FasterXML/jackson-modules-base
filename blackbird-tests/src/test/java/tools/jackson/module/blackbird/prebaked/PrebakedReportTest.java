package tools.jackson.module.blackbird.prebaked;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;

import tools.jackson.databind.MapperFeature;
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

    public static class Derived {
        private int n = 1;
        public int getN() { return n; }
        public void setN(int n) { this.n = n; }
        public int getTwice() { return 2 * n; }
        public int getThrice() { return 3 * n; }
    }

    @JsonPropertyOrder({ "thrice", "twice" })
    public static class DerivedOrdered extends Derived { }

    @JsonPropertyOrder(alphabetic = true)
    public static class DerivedSorted extends Derived { }

    public static class DerivedIndexed {
        @JsonProperty(index = 1)
        public int getOne() { return 1; }
        @JsonProperty(index = 2)
        public int getTwo() { return 2; }
    }

    public static class OneDerived {
        public int n = 1;
        public int getTwice() { return 2 * n; }
    }

    public static class SettersOnly {
        int sum;
        public void setA(int a) { sum += a; }
        public void setB(int b) { sum += b; }
    }

    public record Derives(int a, int b) { }

    @JsonDeserialize(builder = Built.Builder.class)
    public static class Built {
        @JsonPOJOBuilder(withPrefix = "")
        public static class Builder {
            private final List<String> a = new ArrayList<>();
            private final List<String> b = new ArrayList<>();
            public Builder a(List<String> v) { a.addAll(v); return this; }
            public Builder b(List<String> v) { b.addAll(v); return this; }
            public Built build() { return new Built(); }
        }
    }

    public static class NamedTransients {
        @JsonProperty transient int a;
        @JsonProperty transient int b;
        public int getA() { return a; }
        public void setA(int a) { this.a = a; }
        public int getB() { return b; }
        public void setB(int b) { this.b = b; }
    }

    private static PrebakedCodecGenerator.Result generateUnsorted(Class<?> type) {
        return PrebakedCodecGenerator.generate(JsonMapper.builder()
                .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).build(), List.of(type));
    }

    // Properties with methods alone, whose order can change from one JVM to the next.
    @Test
    public void propertiesWithoutAFixedOrder() {
        PrebakedCodecGenerator.Result r = generateUnsorted(Derived.class);
        assertEquals(1, r.classNames().size(), r.classNames().toString()); // the reader
        assertEquals(1, r.unaccelerated().size(), r.unaccelerated().toString());
        Unaccelerated u = r.unaccelerated().get(0);
        assertEquals(Direction.SERIALIZER, u.direction());
        assertTrue(u.isFailure());
        assertTrue(u.reason().contains("twice") && u.reason().contains("thrice")
                && u.reason().contains("@JsonPropertyOrder"), u.reason());

        // Databind does not use the final fields of a builder.
        for (Class<?> type : List.of(SettersOnly.class, Built.class)) {
            assertTrue(generateUnsorted(type).unaccelerated().stream().anyMatch(
                    f -> f.isFailure() && f.direction() == Direction.DESERIALIZER), type.getName());
        }
        assertEquals(List.of(), report(Derived.class));
    }

    @Test
    public void propertiesWithAFixedOrder() {
        for (Class<?> type : List.of(DerivedOrdered.class, DerivedSorted.class,
                DerivedIndexed.class, OneDerived.class, Derives.class, Mixed.class,
                NamedTransients.class)) {
            assertTrue(generateUnsorted(type).unaccelerated().stream()
                    .noneMatch(Unaccelerated::isFailure), type.getName());
        }
    }

    public static class Inner {
        public int n = 1;
    }

    public static class Values {
        @JsonValue
        public List<Inner> all() { return List.of(new Inner()); }
    }

    public static class HasValues {
        public Values values = new Values();
    }

    @Test
    public void typeBehindJsonValueGetsAWriter() {
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                JsonMapper.builder().build(), List.of(HasValues.class));
        assertTrue(r.classNames().stream().anyMatch(n -> n.contains("BBWriter_")
                && r.codecOwners().get(n).equals(Inner.class.getName())), r.classNames().toString());
    }

    public static class InIterable { public int n; }
    public static class InIterator { public int n; }
    public static class InStream { public int n; }
    public static class InEntry { public int n; }

    public static class Holders {
        public Iterable<InIterable> iterable;
        public Iterator<InIterator> iterator;
        public Stream<InStream> stream;
        public Map.Entry<String, InEntry> entry;
    }

    @Test
    public void typesInHoldersGetAWriter() {
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                JsonMapper.builder().build(), List.of(Holders.class));
        for (Class<?> type : List.of(InIterable.class, InIterator.class, InStream.class,
                InEntry.class)) {
            assertTrue(r.classNames().stream().anyMatch(n -> n.contains("BBWriter_")
                    && r.codecOwners().get(n).equals(type.getName())), type.getName());
        }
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
