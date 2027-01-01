package tools.jackson.module.blackbird.deser;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIdentityInfo;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonView;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.ObjectIdGenerators;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.deser.DeserializationProblemHandler;
import tools.jackson.databind.deser.bean.BeanDeserializer;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.module.blackbird.BlackbirdTestBase;
import tools.jackson.module.blackbird.internal.GeneratedBuilderBase;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the stock deserializers make on rare paths, which the generated
 * loops must make too: null handling of a null child value, finishBuild's
 * checks on what a builder loop produced, widening of a primitive record
 * component's stock value, and forward Object Id references in record
 * components. Every case compares against a vanilla mapper.
 */
public class BBCodecStockChecksTest extends BlackbirdTestBase
{
    // A builder-built child whose build method returns null.
    @JsonDeserialize(builder = NullChild.Builder.class)
    public static class NullChild {
        public static class Builder {
            public int v;
            public Builder withV(int v) { this.v = v; return this; }
            public NullChild build() { return null; }
        }
    }

    public static class FailParent {
        @JsonSetter(nulls = Nulls.FAIL)
        public NullChild child;
        public int x;
    }

    public static class SkipParent {
        @JsonSetter(nulls = Nulls.SKIP)
        public NullChild child = new NullChild();
        public int x;
    }

    public record FailRecord(@JsonSetter(nulls = Nulls.FAIL) NullChild child, int x) { }

    // A builder whose with-method may return the built value.
    @JsonDeserialize(builder = Wt.Builder.class)
    public static class Wt {
        final int v;

        Wt(int v) { this.v = v; }

        public static class Builder {
            public Object withV(int v) { return new Wt(v * 10); }
            public Wt build() { return new Wt(-1); }
        }
    }

    // A builder property with an alias; a negative value fails in the
    // with-method.
    @JsonDeserialize(builder = Aliased.Builder.class)
    public static class Aliased {
        final int v;

        Aliased(int v) { this.v = v; }

        public static class Builder {
            int v;

            @JsonAlias("alt")
            public Builder withV(int v) {
                if (v < 0) {
                    throw new IllegalArgumentException("negative");
                }
                this.v = v;
                return this;
            }

            public Aliased build() { return new Aliased(v); }
        }
    }

    // A polymorphic builder subtype with an alias: a type id after the
    // first property makes the codec run on the buffered property, then on
    // the live stream.
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY,
            property = "type")
    @JsonSubTypes(@JsonSubTypes.Type(value = AliasedSub.class, name = "sub"))
    public interface AliasedBase { }

    @JsonDeserialize(builder = AliasedSub.Builder.class)
    public static class AliasedSub implements AliasedBase {
        final String a;
        final int z;

        AliasedSub(String a, int z) { this.a = a; this.z = z; }

        public static class Builder {
            String a;
            int z;

            @JsonAlias("aa")
            public Builder withA(String a) { this.a = a; return this; }

            public Builder withZ(int z) {
                if (z < 0) {
                    throw new IllegalArgumentException("negative");
                }
                this.z = z;
                return this;
            }

            public AliasedSub build() { return new AliasedSub(a, z); }
        }
    }

    // A builder whose construction a problem handler replaces with null.
    @JsonDeserialize(builder = Boom.Builder.class)
    public static class Boom {
        public static class Builder {
            public Builder() { throw new IllegalStateException("boom"); }
            public Builder withV(int v) { return this; }
            public Boom build() { return new Boom(); }
        }
    }

    // Returns an Integer whatever the target type.
    public static class IntDeser extends ValueDeserializer<Object> {
        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) {
            return p.getIntValue();
        }
    }

    public record LongRecord(@JsonDeserialize(using = IntDeser.class) long v, String s) { }

    public record DoubleRecord(@JsonDeserialize(using = IntDeser.class) double v, String s) { }

    public record BoolRecord(@JsonDeserialize(using = IntDeser.class) boolean v, String s) { }

    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator.class, property = "id")
    public static class Item {
        public int id;
        public String name;
    }

    public record RefHolder(AtomicReference<Item> ref, String tag) { }

    // The reference resolves inside the record (items comes after ref),
    // before construction; a negative tag makes the constructor throw.
    public record RefPair(AtomicReference<Item> ref, List<Item> items, int tag) {
        public RefPair {
            if (tag < 0) {
                throw new IllegalArgumentException("negative tag");
            }
        }
    }

    public static class RefDoc {
        public RefHolder holder;
        public List<Item> items;
    }

    // A bean whose (bean) deserializer delegates to an Item, so a scalar
    // Object Id raises the forward reference from inside that deserializer.
    public static final class ItemLink {
        public final Item item;

        private ItemLink(Item item) {
            this.item = item;
        }

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static ItemLink of(Item item) {
            return new ItemLink(item);
        }

        @Override
        public String toString() {
            return "ItemLink(" + (item == null ? null : item.id) + ")";
        }
    }

    public record LinkHolder(ItemLink ref, String tag) { }

    // A POJO property with an alias; a negative value fails in the setter.
    public static class AliasedPojo {
        int v;

        @JsonAlias("alt")
        public void setV(int v) {
            if (v < 0) {
                throw new IllegalArgumentException("negative");
            }
            this.v = v;
        }
    }

    public record AliasedRecord(@JsonAlias("alt") int v) { }

    public static class AliasedChild {
        public int n;
    }

    // Aliased properties with structured values: the input name gets read at
    // START_OBJECT or START_ARRAY. Fields and setters, child codecs and stock.
    public static class AliasedStructured {
        @JsonAlias("c1") public AliasedChild child;
        @JsonAlias("l1") public List<Integer> list;
        @JsonAlias("f1") public int count;

        @JsonAlias("t1")
        public void setThrowing(AliasedChild c) {
            throw new IllegalArgumentException("setter failure");
        }
    }

    public record AliasedStructuredRecord(@JsonAlias("c1") AliasedChild child,
            @JsonAlias("l1") List<Integer> list) { }

    public static class ViewA { }
    public static class ViewB { }

    // Under an active view, with properties that the view hides
    public static class AliasedViews {
        @JsonView(ViewA.class) @JsonAlias("a1") public int a;
        @JsonView(ViewB.class) @JsonAlias("b1") public int b;
        @JsonView(ViewA.class) @JsonAlias("c1") public AliasedChild c;
    }

    public record AliasedViewsRecord(@JsonView(ViewA.class) @JsonAlias("a1") int a,
            @JsonView(ViewB.class) @JsonAlias("b1") int b,
            @JsonView(ViewA.class) @JsonAlias("c1") AliasedChild c) { }

    private static final ObjectMapper VANILLA = newVanillaJSONMapper();
    private static final ObjectMapper MODULE = newObjectMapper();

    private static <T> void assertSameOutcome(ObjectMapper vanilla, ObjectMapper module,
            String doc, Class<T> type, Function<T, Object> view) throws Exception {
        Object expected;
        try {
            expected = view.apply(vanilla.readValue(doc, type));
        } catch (Exception e) {
            Exception actual = assertThrows(Exception.class, () -> module.readValue(doc, type),
                    "stock threw " + e);
            assertEquals(e.getClass(), actual.getClass(), actual.toString());
            return;
        }
        assertEquals(expected, view.apply(module.readValue(doc, type)));
    }

    @Test
    public void testNullChildValueGetsNullHandling() throws Exception {
        String doc = "{\"child\":{\"v\":1},\"x\":2}";
        assertSameOutcome(VANILLA, MODULE, doc, FailParent.class, b -> b.child + "/" + b.x);
        assertSameOutcome(VANILLA, MODULE, doc, SkipParent.class,
                b -> (b.child != null) + "/" + b.x);
        assertSameOutcome(VANILLA, MODULE, doc, FailRecord.class, r -> r.toString());
        assertGeneratedReader(MODULE, FailParent.class);
        assertGeneratedReader(MODULE, SkipParent.class);
        assertGeneratedReader(MODULE, FailRecord.class);
        // Sanity: stock does fail, and does skip.
        assertThrows(Exception.class, () -> VANILLA.readValue(doc, FailParent.class));
        assertNotNull(VANILLA.readValue(doc, SkipParent.class).child);
    }

    @Test
    public void testBuilderWithMethodReturningTarget() throws Exception {
        assertSameOutcome(VANILLA, MODULE, "{\"v\":3}", Wt.class, w -> w.v);
        assertEquals(30, MODULE.readValue("{\"v\":3}", Wt.class).v);
        assertGeneratedReader(MODULE, Wt.class);
    }

    @Test
    public void testBuilderReplacedByNullIsReported() throws Exception {
        DeserializationProblemHandler toNull = new DeserializationProblemHandler() {
            @Override
            public Object handleInstantiationProblem(DeserializationContext ctxt,
                    Class<?> instClass, Object argument, Throwable t) {
                return null;
            }
        };
        ObjectMapper vanilla = JsonMapper.builder().addHandler(toNull).build();
        ObjectMapper module = mapperBuilder().addHandler(toNull).build();
        assertSameOutcome(vanilla, module, "{}", Boom.class, b -> b);
        assertThrows(Exception.class, () -> vanilla.readValue("{}", Boom.class));
        assertGeneratedReader(module, Boom.class);
    }

    @Test
    public void testPrimitiveComponentStockValueWidens() throws Exception {
        assertSameOutcome(VANILLA, MODULE, "{\"v\":5,\"s\":\"x\"}", LongRecord.class,
                r -> r.toString());
        assertEquals(new LongRecord(5L, "x"),
                MODULE.readValue("{\"v\":5,\"s\":\"x\"}", LongRecord.class));
        assertSameOutcome(VANILLA, MODULE, "{\"v\":5,\"s\":\"x\"}", DoubleRecord.class,
                r -> r.toString());
        // Integer cannot become boolean: both fail in the creator call.
        assertSameOutcome(VANILLA, MODULE, "{\"v\":5,\"s\":\"x\"}", BoolRecord.class,
                r -> r.toString());
        assertGeneratedReader(MODULE, LongRecord.class);
        assertGeneratedReader(MODULE, BoolRecord.class);
    }

    @Test
    public void testForwardReferenceInRecordComponent() throws Exception {
        ObjectMapper vanilla = JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNRESOLVED_OBJECT_IDS).build();
        ObjectMapper module = mapperBuilder()
                .disable(DeserializationFeature.FAIL_ON_UNRESOLVED_OBJECT_IDS).build();
        // Dangling: the component stays null.
        assertSameOutcome(vanilla, module, "{\"ref\":7,\"tag\":\"t\"}", RefHolder.class,
                h -> h.ref() + "/" + h.tag());
        assertGeneratedReader(module, RefHolder.class);
        // Resolved later: stock reports that a record has no fallback setter.
        String doc = "{\"holder\":{\"ref\":1,\"tag\":\"t\"},\"items\":[{\"id\":1,\"name\":\"a\"}]}";
        assertSameOutcome(VANILLA, MODULE, doc, RefDoc.class, d -> d.holder + "/" + d.items);
        assertThrows(Exception.class, () -> VANILLA.readValue(doc, RefDoc.class));
    }

    // The same with a component whose type has a bean deserializer of its own.
    @Test
    public void testForwardReferenceInBeanTypedRecordComponent() throws Exception {
        ObjectMapper vanilla = JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNRESOLVED_OBJECT_IDS).build();
        ObjectMapper module = mapperBuilder()
                .disable(DeserializationFeature.FAIL_ON_UNRESOLVED_OBJECT_IDS).build();
        for (String doc : List.of("{\"ref\":7,\"tag\":\"t\"}", "{\"tag\":\"t\",\"ref\":7}",
                "{\"ref\":{\"id\":7,\"name\":\"x\"},\"tag\":\"t\"}")) {
            assertSameOutcome(vanilla, module, doc, LinkHolder.class, h -> h.toString());
        }
        assertEquals("LinkHolder[ref=null, tag=t]",
                module.readValue("{\"ref\":7,\"tag\":\"t\"}", LinkHolder.class).toString());
        assertGeneratedReader(module, LinkHolder.class);
    }

    public static class IntBox {
        public int v;
    }

    public static class IntField {
        public int n;
        public String s;
    }

    public static class IntSetter {
        int n;
        String s;
        public void setN(int n) { this.n = n; }
        public void setS(String s) { this.s = s; }
    }

    public record IntRecord(int n, String s) { }

    // A bean deserializer configured for int: it reads {"v":5} and returns
    // the Integer 5, which stock stores in an int property or component.
    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public void testBeanDeserializerForPrimitiveProperty() throws Exception {
        BeanDeserializer box = (BeanDeserializer) VANILLA._deserializationContext()
                .findRootValueDeserializer(VANILLA.constructType(IntBox.class));
        BeanDeserializer unboxer = new BeanDeserializer(box) {
            @Override
            public Object deserialize(JsonParser p, DeserializationContext ctxt) {
                return ((IntBox) super.deserialize(p, ctxt)).v;
            }
        };
        SimpleModule intFromObject = new SimpleModule("int-from-object")
                .addDeserializer((Class) int.class, (ValueDeserializer) unboxer);
        ObjectMapper vanilla = JsonMapper.builder().addModule(intFromObject).build();
        ObjectMapper module = mapperBuilder().addModule(intFromObject).build();
        String doc = "{\"n\":{\"v\":5},\"s\":\"x\"}";
        assertSameOutcome(vanilla, module, doc, IntField.class, b -> b.n + "/" + b.s);
        assertSameOutcome(vanilla, module, doc, IntSetter.class, b -> b.n + "/" + b.s);
        assertSameOutcome(vanilla, module, doc, IntRecord.class, r -> r.toString());
        assertEquals(5, module.readValue(doc, IntField.class).n);
        assertGeneratedReader(module, IntField.class);
        assertGeneratedReader(module, IntSetter.class);
        assertGeneratedReader(module, IntRecord.class);
    }

    // A problem handler replaces the failed construction with null after the
    // forward reference has resolved: with no record to apply it to, stock
    // drops the resolved value ([databind#6325]).
    @Test
    public void testForwardReferenceResolvedBeforeNullRecord() throws Exception {
        DeserializationProblemHandler toNull = new DeserializationProblemHandler() {
            @Override
            public Object handleInstantiationProblem(DeserializationContext ctxt,
                    Class<?> instClass, Object argument, Throwable t) {
                return null;
            }
        };
        ObjectMapper vanilla = JsonMapper.builder().addHandler(toNull).build();
        ObjectMapper module = mapperBuilder().addHandler(toNull).build();
        String doc = "{\"ref\":1,\"items\":[{\"id\":1,\"name\":\"a\"}],\"tag\":-1}";
        assertGeneratedReader(module, RefPair.class);
        assertSameOutcome(vanilla, module, doc, RefPair.class, r -> r);
        // With an unknown property too, stock reports that first.
        String unknown = doc.replace("{\"ref\"", "{\"extra\":true,\"ref\"");
        ObjectMapper strictVanilla = vanilla.rebuild()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        ObjectMapper strictModule = module.rebuild()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        assertThrows(UnrecognizedPropertyException.class,
                () -> strictVanilla.readValue(unknown, RefPair.class));
        assertSameOutcome(strictVanilla, strictModule, unknown, RefPair.class, r -> r);
        // Without the failure both build the record with the reference set.
        String ok = doc.replace("-1", "2");
        assertSameOutcome(vanilla, module, ok, RefPair.class,
                r -> r.ref().get().name + "/" + r.items().get(0).name + "/" + r.tag());
    }

    // As builder properties below: POJO properties and record components are
    // reported under the name in the input, with default settings and with
    // those for stock's vanilla loop.
    @Test
    public void testPojoAndRecordFailureReportsInputName() throws Exception {
        _assertFailureNames(VANILLA, MODULE);
        _assertFailureNames(
                JsonMapper.builder().enable(MapperFeature.DEFAULT_VIEW_INCLUSION).build(),
                blackbirdMapperBuilder().enable(MapperFeature.DEFAULT_VIEW_INCLUSION).build());
    }

    @Test
    public void testFailureUnderCaseInsensitiveMapper() throws Exception {
        ObjectMapper vanilla = JsonMapper.builder()
                .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES).build();
        ObjectMapper module = blackbirdMapperBuilder()
                .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES).build();
        _assertSameFailure(vanilla, module, "{\"V\":-1}", AliasedPojo.class, "V");
        _assertSameFailure(vanilla, module, "{\"V\":\"x\"}", AliasedRecord.class, "V");
    }

    private void _assertFailureNames(ObjectMapper vanilla, ObjectMapper module) throws Exception {
        assertGeneratedReader(module, AliasedPojo.class);
        assertGeneratedReader(module, AliasedRecord.class);
        // Scalar read, then setter (the store handler)
        _assertSameFailure(vanilla, module, "{\"alt\":\"x\"}", AliasedPojo.class, "alt");
        _assertSameFailure(vanilla, module, "{\"alt\":-1}", AliasedPojo.class, "alt");
        _assertSameFailure(vanilla, module, "{\"v\":-1}", AliasedPojo.class, "v");
        _assertSameFailure(vanilla, module, "{\"alt\":\"x\"}", AliasedRecord.class, "alt");
        _assertSameFailure(vanilla, module, "{\"v\":\"x\"}", AliasedRecord.class, "v");
    }

    @Test
    public void testFailureNameWithStructuredValue() throws Exception {
        for (Class<?> type : List.of(AliasedStructured.class, AliasedStructuredRecord.class)) {
            assertGeneratedReader(MODULE, type);
            _assertSameFailure(VANILLA, MODULE, a2q("{'c1':[]}"), type, "c1");
            _assertSameFailure(VANILLA, MODULE, a2q("{'l1':{}}"), type, "l1");
            // Failures within: names within do not replace this name
            _assertSameFailure(VANILLA, MODULE, a2q("{'c1':{'n':'x'}}"), type, "c1");
            _assertSameFailure(VANILLA, MODULE, a2q("{'l1':['x']}"), type, "l1");
            _assertSameFailure(VANILLA, MODULE, a2q("{'c1':{'n':1},'l1':{}}"), type, "l1");
            _assertSameFailure(VANILLA, MODULE, a2q("{'child':[]}"), type, "child");
        }
        _assertSameFailure(VANILLA, MODULE, a2q("{'f1':'x'}"), AliasedStructured.class, "f1");
        // Setter fails after child has been read
        _assertSameFailure(VANILLA, MODULE, a2q("{'t1':{'n':1}}"), AliasedStructured.class, "t1");
    }

    @Test
    public void testFailureNameUnderActiveView() throws Exception {
        for (Class<?> type : List.of(AliasedViews.class, AliasedViewsRecord.class)) {
            assertGeneratedReader(MODULE, type);
            final ObjectReader vanilla = VANILLA.readerFor(type).withView(ViewA.class);
            final ObjectReader module = MODULE.readerFor(type).withView(ViewA.class);
            _assertSameFailure(vanilla, module, a2q("{'a1':'x'}"), "a1");
            _assertSameFailure(vanilla, module, a2q("{'c1':[]}"), "c1");
            // Past a property hidden by the view, with invalid value that gets skipped
            _assertSameFailure(vanilla, module, a2q("{'b1':'x','a1':'y'}"), "a1");
            _assertSameFailure(vanilla, module, a2q("{'b1':{'z':1},'c1':[]}"), "c1");
        }
    }

    private void _assertSameFailure(ObjectMapper vanilla, ObjectMapper module,
            String doc, Class<?> type, String expName) {
        _assertSameFailure(vanilla.readerFor(type), module.readerFor(type), doc, expName);
    }

    private void _assertSameFailure(ObjectReader vanilla, ObjectReader module,
            String doc, String expName) {
        Exception expected = assertThrows(Exception.class, () -> vanilla.readValue(doc));
        Exception actual = assertThrows(Exception.class, () -> module.readValue(doc));
        assertEquals(expected.getClass(), actual.getClass(), doc);
        assertEquals(expected.getMessage(), actual.getMessage(), doc);
        assertTrue(actual.getMessage().contains("[\"" + expName + "\"]"), actual.getMessage());
    }

    // A failing builder property is reported under the name in the input,
    // as stock does: here the alias.
    @Test
    public void testBuilderFailureReportsInputName() throws Exception {
        assertGeneratedReader(MODULE, Aliased.class);
        _assertSameFailure(VANILLA, MODULE, "{\"alt\":\"x\"}", Aliased.class, "alt");
        _assertSameFailure(VANILLA, MODULE, "{\"alt\":-1}", Aliased.class, "alt");
        _assertSameFailure(VANILLA, MODULE, "{\"v\":-1}", Aliased.class, "v");
    }

    // The same after a type id that follows a buffered property: the
    // failing property is read from the live stream, past the buffer.
    @Test
    public void testBuilderFailureNameAfterBufferedTypeId() throws Exception {
        String doc = "{\"aa\":\"x\",\"type\":\"sub\",\"z\":-1}";
        Exception expected = assertThrows(Exception.class,
                () -> VANILLA.readValue(doc, AliasedBase.class));
        Exception actual = assertThrows(Exception.class,
                () -> MODULE.readValue(doc, AliasedBase.class));
        // The subtype reader sits behind the type deserializer: the
        // generated codec's failure helper shows that it reported this.
        assertTrue(Arrays.stream(actual.getStackTrace()).anyMatch(
                f -> f.getClassName().equals(GeneratedBuilderBase.class.getName())),
                "failure should come from the generated builder codec");
        assertEquals(expected.getClass(), actual.getClass());
        assertEquals(expected.getMessage(), actual.getMessage());
        assertTrue(actual.getMessage().contains("[\"z\"]"), actual.getMessage());
        assertSameOutcome(VANILLA, MODULE, doc.replace("-1", "2"), AliasedBase.class,
                b -> ((AliasedSub) b).a + "/" + ((AliasedSub) b).z);
    }
}
