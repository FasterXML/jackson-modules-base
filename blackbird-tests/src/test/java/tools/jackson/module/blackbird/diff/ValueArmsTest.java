package tools.jackson.module.blackbird.diff;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.Nulls;

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VALUE and DOUBLE arms: properties that are neither a scalar with an arm of
 * its own nor a bean with a codec, accessed directly and given to their own
 * (de)serializer.
 */
public class ValueArmsTest extends LinkageTestBase
{
    public enum Color { RED, GREEN }

    public static class Values {
        public Integer boxed;
        public Long boxedLong;
        public Boolean flag;
        public Double boxedDouble;
        public double ratio;
        public BigDecimal amount;
        public Color color;
        public List<String> tags;
        public Map<Color, Integer> counts;
        public Optional<String> maybe;
        public int[] numbers;
        public Object any;
    }

    public record ValuesRecord(Integer boxed, double ratio, Color color, List<String> tags,
            Optional<String> maybe) {}

    private static Values values() {
        Values v = new Values();
        v.boxed = -7;
        v.boxedLong = Long.MAX_VALUE;
        v.flag = true;
        v.boxedDouble = 2.5;
        v.ratio = -0.0;
        v.amount = new BigDecimal("12.3400");
        v.color = Color.GREEN;
        v.tags = Arrays.asList("a", null);
        v.counts = new EnumMap<>(Map.of(Color.RED, 3));
        v.maybe = Optional.of("x");
        v.numbers = new int[] { 1, 2 };
        v.any = List.of(1, "b");
        return v;
    }

    @Test
    public void everyKindOfValue() {
        Mappers m = mappers();
        roundTrip(m, values());
        // All null, and the null of an Optional is its empty value
        roundTrip(m, new Values());
        String[] arms = { "boxed=VALUE", "boxedLong=VALUE", "flag=VALUE", "boxedDouble=VALUE",
                "ratio=DOUBLE", "amount=VALUE", "color=VALUE", "tags=VALUE", "counts=VALUE",
                "maybe=VALUE", "numbers=VALUE", "any=VALUE" };
        assertArms(readerLayout(m, Values.class), arms);
        assertArms(writerLayout(m, Values.class), arms);
    }

    @Test
    public void recordValues() {
        Mappers m = mappers();
        roundTrip(m, new ValuesRecord(1, 0.5, Color.RED, List.of("t"), Optional.empty()));
        assertSameReads(m, ValuesRecord.class, "{}", "{\"boxed\":null,\"maybe\":null,\"tags\":null}",
                "{\"tags\":{}}", "{\"color\":\"BLUE\"}");
        assertArms(readerLayout(m, ValuesRecord.class), "boxed=VALUE", "ratio=DOUBLE",
                "color=VALUE", "tags=VALUE", "maybe=VALUE");
    }

    // Tokens that the stock deserializers coerce or reject, with the same
    // message and reference path.
    @Test
    public void unusualTokens() {
        Mappers m = mappers();
        for (String value : new String[] { "null", "1", "1.5", "\"1\"", "\"\"", "\"NaN\"", "true",
                "[]", "{}", "[1]", "1e400", "\"x\"" }) {
            for (String name : new String[] { "boxed", "flag", "boxedDouble", "ratio", "amount",
                    "color", "tags", "counts", "maybe", "numbers", "any" }) {
                assertSameRead(m, "{\"" + name + "\":" + value + "}", Values.class);
            }
        }
        for (double d : new double[] { Double.NaN, Double.NEGATIVE_INFINITY, Double.MIN_VALUE }) {
            Values v = new Values();
            v.ratio = d;
            assertSameWrite(m, v);
        }
    }

    /*
    /**********************************************************************
    /* The serializer found by the value's class
    /**********************************************************************
     */

    public static class Shape { public int id = 1; }

    public static class Circle extends Shape { public double radius = 2.5; }

    public static class Square extends Shape { public int side = 4; }

    public static class Drawing {
        public Shape shape;
        public Shape other;
        public Number number;
        public Drawing inner;
    }

    @Test
    public void valuesOfSeveralClasses() {
        Mappers m = mappers();
        List<Shape> shapes = List.of(new Circle(), new Shape(), new Square());
        List<Number> numbers = List.of(1, 2.5, 3L, new BigDecimal("4.0"));
        for (int i = 0; i < 24; i++) {
            Drawing d = new Drawing();
            d.shape = shapes.get(i % 3);
            d.other = (i % 5 == 0) ? null : shapes.get((i + 1) % 3);
            d.number = numbers.get(i % 4);
            d.inner = new Drawing();
            d.inner.shape = shapes.get((i + 2) % 3);
            assertSameWrite(m, d);
        }
        assertArms(writerLayout(m, Drawing.class), "shape=VALUE", "other=VALUE", "number=VALUE",
                "inner=VALUE");
    }

    // A value that is the bean itself, of a class known only at write time
    @Test
    public void selfReferences() {
        for (boolean fail : new boolean[] { true, false }) {
            for (boolean asNull : new boolean[] { true, false }) {
                Mappers m = mappers(b -> b
                        .configure(SerializationFeature.FAIL_ON_SELF_REFERENCES, fail)
                        .configure(SerializationFeature.WRITE_SELF_REFERENCES_AS_NULL, asNull));
                Drawing d = new Drawing();
                d.inner = d;
                if (fail || asNull) {
                    assertSameWrite(m, d);
                }
            }
        }
    }

    /*
    /**********************************************************************
    /* Nulls
    /**********************************************************************
     */

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class NonNull {
        public String text;
        public Integer boxed;
        public List<String> tags;
        public Shape shape;
        public int count = 1;
        public String last = "z";
    }

    @Test
    public void nullsLeftOut() {
        Mappers m = mappers();
        assertEquals("{\"count\":1,\"last\":\"z\"}", assertSameWrite(m, new NonNull()).get());
        NonNull v = new NonNull();
        v.text = "t";
        v.boxed = 0;
        v.tags = List.of();
        v.shape = new Circle();
        assertSameWrite(m, v);
        assertArms(writerLayout(m, NonNull.class), "text=VALUE", "boxed=VALUE", "tags=VALUE",
                "shape=VALUE", "count=INT", "last=VALUE");
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public static class NonEmpty {
        public String text = "";
        public List<String> tags = List.of();
        public int count;
    }

    public static class NullAsDash extends ValueSerializer<Object> {
        @Override
        public void serialize(Object value, JsonGenerator g, SerializationContext ctxt) {
            g.writeString("-");
        }
    }

    public static class CustomNull {
        @JsonSerialize(nullsUsing = NullAsDash.class)
        public Integer boxed;
        @JsonSerialize(nullsUsing = NullAsDash.class)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        public Integer suppressed;
    }

    @Test
    public void otherInclusionsStayStock() {
        Mappers m = mappers();
        assertSameWrite(m, new NonEmpty());
        assertArms(writerLayout(m, NonEmpty.class), "text=STOCK", "tags=STOCK", "count=STOCK");
        assertSameWrite(m, new CustomNull());
        assertArms(writerLayout(m, CustomNull.class), "boxed=STOCK", "suppressed=STOCK");
    }

    public static class NullDeser extends ValueDeserializer<Object> {
        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) {
            p.skipChildren();
            return null;
        }
    }

    public static class NullHandling {
        @JsonSetter(nulls = Nulls.SKIP)
        public List<String> skipped = List.of("kept");
        @JsonSetter(nulls = Nulls.AS_EMPTY)
        public List<String> empty;
        @JsonSetter(nulls = Nulls.FAIL)
        public Integer failing = 1;
        @JsonDeserialize(using = NullDeser.class)
        @JsonSetter(nulls = Nulls.SKIP)
        public Shape madeNull = new Shape();
        @JsonDeserialize(using = NullDeser.class)
        public Shape setNull = new Shape();
    }

    @Test
    public void nullProviders() {
        Mappers m = mappers();
        assertSameReads(m, NullHandling.class, "{\"skipped\":null}", "{\"empty\":null}",
                "{\"failing\":null}", "{\"madeNull\":{}}", "{\"setNull\":1}", "{\"setNull\":null}");
        assertArms(readerLayout(m, NullHandling.class), "skipped=VALUE", "empty=VALUE",
                "failing=VALUE", "madeNull=VALUE", "setNull=VALUE");
    }

    public static class Typed {
        @JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
        public Shape shape = new Shape();
    }

    @Test
    public void typedValuesStayStock() {
        Mappers m = mappers();
        roundTrip(m, new Typed());
        assertArms(readerLayout(m, Typed.class), "shape=STOCK");
        assertArms(writerLayout(m, Typed.class), "shape=STOCK");
    }

    /*
    /**********************************************************************
    /* Size limit
    /**********************************************************************
     */

    public static class WideValues {
        public int first = 1;
        public List<String> l0 = List.of("0"); public List<String> l1 = List.of("1"); public List<String> l2 = List.of("2"); public List<String> l3 = List.of("3"); public List<String> l4 = List.of("4"); public List<String> l5 = List.of("5"); public List<String> l6 = List.of("6"); public List<String> l7 = List.of("7"); public List<String> l8 = List.of("8"); public List<String> l9 = List.of("9"); public List<String> l10 = List.of("10"); public List<String> l11 = List.of("11"); public List<String> l12 = List.of("12"); public List<String> l13 = List.of("13"); public List<String> l14 = List.of("14"); public List<String> l15 = List.of("15"); public List<String> l16 = List.of("16"); public List<String> l17 = List.of("17"); public List<String> l18 = List.of("18"); public List<String> l19 = List.of("19"); public List<String> l20 = List.of("20"); public List<String> l21 = List.of("21"); public List<String> l22 = List.of("22"); public List<String> l23 = List.of("23"); public List<String> l24 = List.of("24"); public List<String> l25 = List.of("25"); public List<String> l26 = List.of("26"); public List<String> l27 = List.of("27"); public List<String> l28 = List.of("28"); public List<String> l29 = List.of("29"); public List<String> l30 = List.of("30"); public List<String> l31 = List.of("31"); public List<String> l32 = List.of("32"); public List<String> l33 = List.of("33"); public List<String> l34 = List.of("34"); public List<String> l35 = List.of("35"); public List<String> l36 = List.of("36"); public List<String> l37 = List.of("37"); public List<String> l38 = List.of("38"); public List<String> l39 = List.of("39"); public List<String> l40 = List.of("40"); public List<String> l41 = List.of("41"); public List<String> l42 = List.of("42"); public List<String> l43 = List.of("43"); public List<String> l44 = List.of("44"); public List<String> l45 = List.of("45"); public List<String> l46 = List.of("46"); public List<String> l47 = List.of("47"); public List<String> l48 = List.of("48"); public List<String> l49 = List.of("49"); public List<String> l50 = List.of("50"); public List<String> l51 = List.of("51"); public List<String> l52 = List.of("52"); public List<String> l53 = List.of("53"); public List<String> l54 = List.of("54"); public List<String> l55 = List.of("55"); public List<String> l56 = List.of("56"); public List<String> l57 = List.of("57"); public List<String> l58 = List.of("58"); public List<String> l59 = List.of("59"); public List<String> l60 = List.of("60"); public List<String> l61 = List.of("61"); public List<String> l62 = List.of("62"); public List<String> l63 = List.of("63"); public List<String> l64 = List.of("64"); public List<String> l65 = List.of("65"); public List<String> l66 = List.of("66"); public List<String> l67 = List.of("67"); public List<String> l68 = List.of("68"); public List<String> l69 = List.of("69"); public List<String> l70 = List.of("70"); public List<String> l71 = List.of("71"); public List<String> l72 = List.of("72"); public List<String> l73 = List.of("73"); public List<String> l74 = List.of("74"); public List<String> l75 = List.of("75"); public List<String> l76 = List.of("76"); public List<String> l77 = List.of("77"); public List<String> l78 = List.of("78"); public List<String> l79 = List.of("79"); public List<String> l80 = List.of("80"); public List<String> l81 = List.of("81"); public List<String> l82 = List.of("82"); public List<String> l83 = List.of("83"); public List<String> l84 = List.of("84"); public List<String> l85 = List.of("85"); public List<String> l86 = List.of("86"); public List<String> l87 = List.of("87"); public List<String> l88 = List.of("88"); public List<String> l89 = List.of("89"); public List<String> l90 = List.of("90"); public List<String> l91 = List.of("91"); public List<String> l92 = List.of("92"); public List<String> l93 = List.of("93"); public List<String> l94 = List.of("94"); public List<String> l95 = List.of("95"); public List<String> l96 = List.of("96"); public List<String> l97 = List.of("97"); public List<String> l98 = List.of("98"); public List<String> l99 = List.of("99"); public List<String> l100 = List.of("100"); public List<String> l101 = List.of("101"); public List<String> l102 = List.of("102"); public List<String> l103 = List.of("103"); public List<String> l104 = List.of("104"); public List<String> l105 = List.of("105"); public List<String> l106 = List.of("106"); public List<String> l107 = List.of("107"); public List<String> l108 = List.of("108"); public List<String> l109 = List.of("109"); public List<String> l110 = List.of("110"); public List<String> l111 = List.of("111"); public List<String> l112 = List.of("112"); public List<String> l113 = List.of("113"); public List<String> l114 = List.of("114"); public List<String> l115 = List.of("115"); public List<String> l116 = List.of("116"); public List<String> l117 = List.of("117"); public List<String> l118 = List.of("118"); public List<String> l119 = List.of("119"); public List<String> l120 = List.of("120"); public List<String> l121 = List.of("121"); public List<String> l122 = List.of("122"); public List<String> l123 = List.of("123"); public List<String> l124 = List.of("124"); public List<String> l125 = List.of("125"); public List<String> l126 = List.of("126"); public List<String> l127 = List.of("127"); public List<String> l128 = List.of("128"); public List<String> l129 = List.of("129"); public List<String> l130 = List.of("130"); public List<String> l131 = List.of("131"); public List<String> l132 = List.of("132"); public List<String> l133 = List.of("133"); public List<String> l134 = List.of("134"); public List<String> l135 = List.of("135"); public List<String> l136 = List.of("136"); public List<String> l137 = List.of("137"); public List<String> l138 = List.of("138"); public List<String> l139 = List.of("139"); public List<String> l140 = List.of("140"); public List<String> l141 = List.of("141"); public List<String> l142 = List.of("142"); public List<String> l143 = List.of("143"); public List<String> l144 = List.of("144"); public List<String> l145 = List.of("145"); public List<String> l146 = List.of("146"); public List<String> l147 = List.of("147"); public List<String> l148 = List.of("148"); public List<String> l149 = List.of("149");
    }

    public record WideValuesRecord(List<String> l0, List<String> l1, List<String> l2, List<String> l3, List<String> l4, List<String> l5, List<String> l6, List<String> l7, List<String> l8, List<String> l9, List<String> l10, List<String> l11, List<String> l12, List<String> l13, List<String> l14, List<String> l15, List<String> l16, List<String> l17, List<String> l18, List<String> l19, List<String> l20, List<String> l21, List<String> l22, List<String> l23, List<String> l24, List<String> l25, List<String> l26, List<String> l27, List<String> l28, List<String> l29, List<String> l30, List<String> l31, List<String> l32, List<String> l33, List<String> l34, List<String> l35, List<String> l36, List<String> l37, List<String> l38, List<String> l39, List<String> l40, List<String> l41, List<String> l42, List<String> l43, List<String> l44, List<String> l45, List<String> l46, List<String> l47, List<String> l48, List<String> l49, List<String> l50, List<String> l51, List<String> l52, List<String> l53, List<String> l54, List<String> l55, List<String> l56, List<String> l57, List<String> l58, List<String> l59) {}

    // Too many VALUE arms for one method: the class keeps its codec, with the
    // values left to their stock properties.
    @Test
    public void wideBeansKeepACodec() {
        Mappers m = mappers();
        String json = roundTrip(m, new WideValues());
        assertSameRead(m, json, WideValues.class);
        assertSameReads(m, WideValuesRecord.class, "{}", "{\"l0\":[\"a\"],\"l59\":[]}");
        String writer = writerLayout(m, WideValues.class);
        String reader = readerLayout(m, WideValues.class);
        readerLayout(m, WideValuesRecord.class);
        // A STATIC codec reports its plan, which does not depend on the size.
        if (!STATIC) {
            assertArm(writer, "l0=STOCK");
            assertArm(reader, "l0=STOCK");
        }
        assertArm(writer, "first=INT");
        assertArm(reader, "first=INT");
    }
}
