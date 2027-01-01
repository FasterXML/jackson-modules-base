package tools.jackson.module.blackbird.diff;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.*;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.util.JsonParserDelegate;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.deser.DeserializationProblemHandler;
import tools.jackson.databind.exc.IgnoredPropertyException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.exc.ValueInstantiationException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.testutil.StaticCodecsTestMode;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Property-based creators other than the canonical constructor of a record:
 * constructors and static factory methods.
 */
public class CreatorsDiffTest extends DifferentialTestBase
{
    public static class Point {
        final int x;
        final long y;
        final String name;
        final Optional<String> note;
        final List<Point> next;

        @JsonCreator
        public Point(@JsonProperty("x") int x, @JsonProperty("y") Long y,
                @JsonProperty(value = "name", required = true) @JsonAlias("n") String name,
                @JsonProperty("note") Optional<String> note,
                @JsonProperty("next") List<Point> next) {
            if (x < 0) {
                throw new IllegalArgumentException("x: " + x);
            }
            this.x = x;
            this.y = (y == null) ? -1 : y;
            this.name = name;
            this.note = note;
            this.next = next;
        }

        public int getX() { return x; }
        public long getY() { return y; }
        public String getName() { return name; }
        public String getNoteText() { return String.valueOf(note); }
        public List<Point> getNext() { return next; }
    }

    // The same through a factory method.
    public static class Made extends Point {
        Made(int x, Long y, String name, Optional<String> note, List<Point> next) {
            super(x, y, name, note, next);
        }

        @JsonCreator
        static Made of(@JsonProperty("x") int x, @JsonProperty("y") Long y,
                @JsonProperty(value = "name", required = true) @JsonAlias("n") String name,
                @JsonProperty("note") Optional<String> note,
                @JsonProperty("next") List<Point> next) {
            return new Made(x, y, name + "!", note, next);
        }
    }

    public record MadeRec(int x, String name) {
        @JsonCreator
        public static MadeRec of(@JsonProperty("name") String name, @JsonProperty("x") int x) {
            return new MadeRec(x, name + "!");
        }
    }

    private static final List<String> DOCS = List.of(
            "{'x':1,'y':2,'name':'a','note':'b','next':[{'x':3,'name':'c'}]}",
            "{'name':'a','x':1}",
            "{'n':'a','x':'7','y':null,'note':null}",
            "{'X':1,'NAME':'a','N':'b'}",
            "{'name':null,'x':1}",
            "{'x':1}",
            "{'name':'a'}",
            "{'name':'a','x':null}",
            "{'name':'a','x':-1}",
            "{'name':'a','x':-1,'zzz':1}",
            "{'name':'a','x':1,'x':2,'unknown':{'a':[1]}}",
            "{'name':'a','x':[]}",
            "{'name':'a','next':[{'x':'?'}]}",
            "{'name':'a','noteText':'b'}",
            "{}", "[]", "'text'", "3", "null");

    private static void assertSameReads(Mappers m, Class<?> type) {
        for (String doc : DOCS) {
            assertSameRead(m, doc.replace('\'', '"'), type);
        }
        assertGeneratedReader(m.blackbird(), type);
    }

    @Test
    public void sameAsStock() {
        for (Class<?> type : List.of(Point.class, Made.class, MadeRec.class)) {
            assertSameReads(mappers(), type);
            assertSameReads(mappers(b -> b.enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)),
                    type);
            for (DeserializationFeature f : List.of(
                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.WRAP_EXCEPTIONS)) {
                assertSameReads(mappers(b -> b.enable(f)), type);
                assertSameReads(mappers(b -> b.disable(f)), type);
            }
        }
    }

    public record Id(int someId) { }

    public static class IdBean {
        public final String text;

        @JsonCreator
        public IdBean(@JsonProperty("someId") int someId) { text = "id " + someId; }
    }

    // In Turkish, the lower case of I is not i.
    @Test
    public void localeOfTheNames() {
        Locale turkish = Locale.forLanguageTag("tr");
        for (Class<?> type : List.of(Id.class, IdBean.class)) {
            for (Locale names : List.of(Locale.ROOT, turkish)) {
                Mappers m = mappers(b -> b.enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES,
                                MapperFeature.DEFAULT_VIEW_INCLUSION)
                        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                        .propertyNameLocale(names));
                for (String name : List.of("someId", "SOMEID", "SOME\u0130D", "some\u0131d")) {
                    assertSameRead(m, "{\"" + name + "\":1}", type);
                }
                assertGeneratedReader(m.blackbird(), type);
            }
        }
    }

    public record Inner(int x) { }

    public record AliasedRec(@JsonAlias("pt") Inner point, int z) { }

    public static class Aliased {
        @JsonCreator
        public Aliased(@JsonProperty("point") @JsonAlias("pt") @JsonView(Outer.class) Inner point,
                @JsonProperty("z") int z) { }
    }

    // As a parser that does not have the name of the property at the start of its value.
    @Test
    public void failureNamesTheAliasOfTheInput() {
        Mappers m = mappers();
        for (Class<?> type : List.of(AliasedRec.class, Aliased.class)) {
            for (String doc : List.of("{\"pt\":{\"x\":\"?\"}}", "{\"z\":1,\"pt\":{\"x\":\"?\"}}")) {
                List<String> paths = new ArrayList<>();
                for (JsonMapper mapper : List.of(m.stock(), m.blackbird())) {
                    JsonParser p = new JsonParserDelegate(mapper.createParser(doc)) {
                        @Override
                        public String currentName() {
                            return currentToken() == JsonToken.START_OBJECT ? null
                                    : super.currentName();
                        }
                    };
                    paths.add(assertThrows(MismatchedInputException.class,
                            () -> mapper.readerFor(type).readValue(p)).getPathReference());
                }
                assertTrue(paths.get(0).contains("[\"pt\"]"), paths.get(0));
                assertEquals(paths.get(0), paths.get(1));
            }
            // The rest of the document is read after a hidden property.
            for (ObjectMapper mapper : List.of(m.stock(), m.blackbird())) {
                assertNotNull(mapper.readerFor(type).withView(Object.class)
                        .readValue("{\"pt\":{\"x\":1},\"z\":2}"));
            }
            assertGeneratedReader(m.blackbird(), type);
        }
    }

    @JsonIgnoreProperties(value = "secret", ignoreUnknown = true)
    public record IgnoringRec(int id) { }

    @JsonIgnoreProperties(value = "secret", ignoreUnknown = true)
    public static class IgnoringBean {
        public final int id;

        @JsonCreator
        public IgnoringBean(@JsonProperty("id") int id) { this.id = id; }
    }

    @Test
    public void ignoredNameInAnotherCase() {
        for (Class<?> type : List.of(IgnoringRec.class, IgnoringBean.class)) {
            Mappers m = mappers(b -> b.enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
                    .enable(DeserializationFeature.FAIL_ON_IGNORED_PROPERTIES));
            for (String name : List.of("secret", "SECRET")) {
                String doc = "{\"id\":1,\"" + name + "\":2}";
                assertThrows(IgnoredPropertyException.class,
                        () -> m.stock().readValue(doc, type));
                assertSameRead(m, doc, type);
            }
            assertSameRead(m, "{\"id\":1,\"other\":2}", type);
            assertGeneratedReader(m.blackbird(), type);
        }
    }

    static final AtomicInteger ABSENT_CALLS = new AtomicInteger();

    // Another result for a later call.
    abstract static class AbsentOnSecondCall<T> extends ValueDeserializer<T> {
        @Override
        public T deserialize(JsonParser p, DeserializationContext ctxt) { return null; }

        abstract Object first(DeserializationContext ctxt);

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return (ABSENT_CALLS.incrementAndGet() == 1) ? first(ctxt) : (Object) 7;
        }
    }

    public static class Mismatch extends AbsentOnSecondCall<Integer> {
        @Override
        Object first(DeserializationContext ctxt) {
            return ctxt.reportInputMismatch(this, "no value");
        }
    }

    public static class Throws extends AbsentOnSecondCall<Integer> {
        @Override
        Object first(DeserializationContext ctxt) { throw new IllegalStateException("no value"); }
    }

    public static class Null extends AbsentOnSecondCall<Integer> {
        @Override
        Object first(DeserializationContext ctxt) { return null; }

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            super.getAbsentValue(ctxt);
            return null;
        }
    }

    public static class Short extends AbsentOnSecondCall<Integer> {
        @Override
        Object first(DeserializationContext ctxt) { return (short) 3; }
    }

    public record MismatchRec(int a, @JsonDeserialize(using = Mismatch.class) int b, int c) { }
    public record ThrowsRec(int a, @JsonDeserialize(using = Throws.class) Integer b, int c) { }
    public record NullRec(int a, @JsonDeserialize(using = Null.class) int b, int c) { }
    public record ShortRec(int a, @JsonDeserialize(using = Short.class) int b, int c) { }

    public static class MismatchBean {
        public final int b;

        @JsonCreator
        public MismatchBean(@JsonProperty("a") int a,
                @JsonProperty("b") @JsonDeserialize(using = Mismatch.class) int b) {
            this.b = b;
        }
    }

    @Test
    public void absentValueIsAskedForAsOftenAsInStock() {
        for (Class<?> type : List.of(MismatchRec.class, ThrowsRec.class, NullRec.class,
                ShortRec.class, MismatchBean.class)) {
            for (boolean wrap : new boolean[] { true, false }) {
                Mappers m = mappers(b -> b.configure(DeserializationFeature.WRAP_EXCEPTIONS, wrap));
                assertEquals(readAndCount(m.stock(), type), readAndCount(m.blackbird(), type),
                        type.getName());
                assertGeneratedReader(m.blackbird(), type);
            }
        }
    }

    private static String readAndCount(ObjectMapper mapper, Class<?> type) {
        return readAndCount(mapper, type, "{\"a\":1}");
    }

    private static String readAndCount(ObjectMapper mapper, Class<?> type, String doc) {
        ObjectReader reader = mapper.readerFor(type);
        ABSENT_CALLS.set(0);
        String result;
        try {
            result = mapper.writeValueAsString(reader.readValue(doc));
        } catch (RuntimeException e) {
            result = e.toString();
        }
        return result + ", calls: " + ABSENT_CALLS.get();
    }

    public record RejectsRec(int a) {
        public RejectsRec {
            if (a < 0) {
                throw new IllegalArgumentException("a: " + a);
            }
        }
    }

    // The value of the handler for a failed absent value is the result. For a failed
    // creator, stock also reads the unknown properties into it.
    @Test
    public void handlerReplacesTheBean() {
        for (Object bean : List.of(new ThrowsRec(8, 8, 8), new RejectsRec(8))) {
            for (boolean failOnUnknown : new boolean[] { true, false }) {
                Mappers m = mappers(b -> b.addHandler(new DeserializationProblemHandler() {
                            @Override
                            public Object handleInstantiationProblem(DeserializationContext ctxt,
                                    Class<?> type, Object argument, Throwable t) {
                                return bean;
                            }
                        }).configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                                failOnUnknown));
                for (String doc : List.of("{\"a\":-1}", "{\"zz\":{\"y\":1},\"a\":-1}")) {
                    assertEquals(readAndCount(m.stock(), bean.getClass(), doc),
                            readAndCount(m.blackbird(), bean.getClass(), doc), doc);
                }
                assertGeneratedReader(m.blackbird(), bean.getClass());
            }
        }
    }

    @Test
    public void creatorRuns() {
        Mappers m = mappers();
        Made made = assertSameRead(m, "{\"x\":1,\"y\":2,\"name\":\"a\"}", Made.class).get();
        assertEquals("a!", made.name);
        assertEquals(2, made.y);
        assertEquals(Optional.empty(), made.note);
        assertSameRead(m, "{\"x\":-1,\"name\":\"a\"}", Made.class)
                .error(ValueInstantiationException.class);
        assertSameRead(m, "{\"x\":1}", Point.class).error(MismatchedInputException.class);
    }

    // The creator wins, as in stock.
    public static class BesideDefault {
        public final String how;

        public BesideDefault() { how = "default"; }

        @JsonCreator
        public BesideDefault(@JsonProperty("a") int a) { how = "creator " + a; }
    }

    @Test
    public void creatorBesideADefaultConstructor() {
        Mappers m = mappers();
        BesideDefault b = assertSameRead(m, "{\"a\":3}", BesideDefault.class).get();
        assertEquals("creator 3", b.how);
        assertGeneratedReader(m.blackbird(), BesideDefault.class);
    }

    public static class Shape {
        public final String kind;

        protected Shape(String kind) { this.kind = kind; }

        @JsonCreator
        public static Shape of(@JsonProperty("kind") String kind) {
            return "circle".equals(kind) ? new Circle() : "none".equals(kind) ? null
                    : new Shape(kind);
        }
    }

    public static class Circle extends Shape {
        public int radius;

        public Circle() { super("circle"); }
    }

    // The names that Shape does not know go to the deserializer of the subclass.
    @Test
    public void factoryReturnsASubclassOrNull() {
        for (boolean fail : new boolean[] { false, true }) {
            Mappers m = mappers(b -> b.configure(
                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, fail));
            Outcome circle = assertSameRead(m, "{\"kind\":\"circle\",\"radius\":4}", Shape.class);
            if (fail) {
                assertEquals(4, circle.<Circle>get().radius);
            }
            for (String kind : List.of("circle", "none", "other")) {
                assertSameRead(m, "{\"kind\":\"" + kind + "\"}", Shape.class);
                assertSameRead(m, "{\"kind\":\"" + kind + "\",\"what\":[1]}", Shape.class);
            }
            assertGeneratedReader(m.blackbird(), Shape.class);
        }
    }

    @JsonIgnoreProperties({ "b", "z" })
    public static class Ignoring {
        public final String text;

        @JsonCreator
        public Ignoring(@JsonProperty("a") int a, @JsonProperty("b") @JsonAlias("bb") int b) {
            text = a + "," + b;
        }
    }

    @Test
    public void ignoredParameter() {
        for (boolean fail : new boolean[] { false, true }) {
            Mappers m = mappers(b -> b.configure(
                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, fail));
            for (String doc : List.of("{\"a\":1,\"b\":2}", "{\"a\":1,\"bb\":2}", "{\"a\":1,\"z\":2}",
                    "{\"a\":1,\"text\":2}")) {
                assertSameRead(m, doc, Ignoring.class);
            }
        }
    }

    public interface Outer { }

    public static class Viewed {
        public final String text;

        @JsonCreator
        public Viewed(@JsonProperty("a") int a, @JsonProperty("b") @JsonView(Outer.class) String b) {
            text = a + b;
        }
    }

    @Test
    public void views() {
        Mappers m = mappers();
        for (Class<?> view : List.of(Outer.class, Object.class)) {
            assertEquals(((Viewed) m.stock().readerFor(Viewed.class).withView(view)
                            .readValue("{\"a\":1,\"b\":\"x\"}")).text,
                    ((Viewed) m.blackbird().readerFor(Viewed.class).withView(view)
                            .readValue("{\"a\":1,\"b\":\"x\"}")).text);
        }
        assertGeneratedReader(m.blackbird(), Viewed.class);
    }

    public record IgnoredInView(@JsonView(Object.class) int a,
            @JsonIgnore @JsonView(Outer.class) int b) { }

    // Stock keeps the ignored component as a property, and asks the view first.
    @Test
    public void ignoredComponentHiddenByAView() {
        for (boolean failOnView : new boolean[] { false, true }) {
            for (boolean failOnIgnored : new boolean[] { false, true }) {
                Mappers m = mappers(b -> b
                        .configure(DeserializationFeature.FAIL_ON_UNEXPECTED_VIEW_PROPERTIES, failOnView)
                        .configure(DeserializationFeature.FAIL_ON_IGNORED_PROPERTIES, failOnIgnored));
                for (Class<?> view : List.of(Outer.class, Object.class)) {
                    assertEquals(readInView(m.stock(), view), readInView(m.blackbird(), view),
                            view + " " + failOnView + " " + failOnIgnored);
                }
                assertGeneratedReader(m.blackbird(), IgnoredInView.class);
            }
        }
    }

    private static String readInView(ObjectMapper mapper, Class<?> view) {
        try {
            return mapper.readerFor(IgnoredInView.class).withView(view)
                    .readValue("{\"a\":1,\"b\":2}").toString();
        } catch (MismatchedInputException e) {
            return e.getClass() + e.getOriginalMessage() + e.getPathReference();
        }
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator.class, property = "id")
    public static class Node {
        public int id;
        public Holder holder;
    }

    public static class Holder {
        Node node;

        @JsonCreator
        public Holder(@JsonProperty("node") Node node) { this.node = node; }

        public Object getNodeId() { return node == null ? null : node.id; }
    }

    // The node is only known when it is read whole, after the holder.
    @Test
    public void forwardReferenceAsAnArgument() {
        Mappers m = mappers();
        assertSameRead(m, "{\"id\":1,\"holder\":{\"node\":1}}", Node.class);
        assertSameRead(m, "{\"holder\":{\"node\":1},\"id\":1}", Node.class);
        // Stock wraps the parameter in a property of its own.
        assertStockReader(m.blackbird(), Holder.class);
    }

    public static class BesideSetter {
        public final int a;
        private int b;

        @JsonCreator
        public BesideSetter(@JsonProperty("a") int a) { this.a = a; }

        public int getB() { return b; }
        public void setB(int v) { b = v; }
    }

    public static class Injected {
        public final String text;

        @JsonCreator
        public Injected(@JsonProperty("a") int a, @JacksonInject("i") String i) { text = a + i; }
    }

    public static class AnySetter {
        public final int a;
        @JsonAnySetter
        public Map<String, Object> rest;

        @JsonCreator
        public AnySetter(@JsonProperty("a") int a) { this.a = a; }
    }

    @Test
    public void staysStock() {
        Mappers m = mappers(b -> b.injectableValues(
                new tools.jackson.databind.InjectableValues.Std().addValue("i", "injected")));
        BesideSetter b = assertSameRead(m, "{\"b\":2,\"a\":1}", BesideSetter.class).get();
        assertEquals(2, b.b);
        assertSameRead(m, "{\"a\":1}", Injected.class).get();
        assertSameRead(m, "{\"a\":1,\"c\":3}", AnySetter.class).get();
        for (Class<?> type : List.of(BesideSetter.class, Injected.class, AnySetter.class)) {
            assertStockReader(m.blackbird(), type);
        }
    }

    public static class PrivateFactory {
        public final int a;

        private PrivateFactory(int a) { this.a = a; }

        @JsonCreator
        private static PrivateFactory of(@JsonProperty("a") int a) { return new PrivateFactory(a); }
    }

    // Only a codec generated at run time can call it.
    @Test
    public void privateCreator() {
        Mappers m = mappers();
        assertEquals(1, assertSameRead(m, "{\"a\":1}", PrivateFactory.class)
                .<PrivateFactory>get().a);
        if (Boolean.getBoolean(StaticCodecsTestMode.PROPERTY)) {
            assertStockReader(m.blackbird(), PrivateFactory.class);
        } else {
            assertGeneratedReader(m.blackbird(), PrivateFactory.class);
        }
    }

    @Test
    public void unknownNameNamesTheBean() {
        Mappers m = mappers(b -> b.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES));
        UnrecognizedPropertyException e = assertSameRead(m, "{\"name\":\"a\",\"q\":1}", Made.class)
                .error(UnrecognizedPropertyException.class);
        assertEquals("q", e.getPropertyName());
    }

    @Test
    public void updateOfAnExistingValue() {
        Mappers m = mappers();
        for (var mapper : List.of(m.stock(), m.blackbird())) {
            Circle c = new Circle();
            assertSame(c, mapper.readerForUpdating(c).readValue("{\"radius\":5}"));
            Point p = new Point(1, 2L, "a", null, null);
            assertSame(p, mapper.readerForUpdating(p).readValue("{}"));
            assertEquals(1, p.x);
        }
    }
}
