package tools.jackson.module.blackbird.prebaked;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.RecordAttribute;
import java.lang.classfile.attribute.RecordComponentInfo;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.PropertyName;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.AnnotatedMember;
import tools.jackson.databind.introspect.AnnotatedMethod;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PackageVersion;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.codegen.StaticCodecs;
import tools.jackson.module.blackbird.deser.BBDeserializerModifier;
import tools.jackson.module.blackbird.ser.BBSerializerModifier;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * A codec class name stands for exactly one plan: plans that differ in a
 * member or a record component name never share a name, whatever characters
 * those names (legal in class files, not in Java source) contain.
 */
public class PrebakedKeyTest
{
    private static final ClassDesc OWNER = ClassDesc.of("keytest.Owner");

    @TempDir
    Path dir;

    // Defines the classes it holds the bytes of.
    static final class Bytes extends ClassLoader
    {
        final Map<String, byte[]> classes = new HashMap<>();

        Bytes() {
            super("key-test", PrebakedKeyTest.class.getClassLoader());
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] b = classes.get(name);
            if (b == null) {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, b, 0, b.length);
        }
    }

    // Two int setters whose name and descriptor spell the same text:
    // setN (I)LA(I)LB; stores into x, "setN(I)LA" (I)LB; into y.
    @Test
    @Tag("lenient")
    public void settersWhoseNamesSpellTheSameMember() throws Exception {
        ClassDesc a = ClassDesc.of("A(I)LB");
        ClassDesc b = ClassDesc.of("B");
        Bytes loader = new Bytes();
        loader.classes.put("A(I)LB", emptyClass(a));
        loader.classes.put("B", emptyClass(b));
        loader.classes.put("keytest.Owner", ClassFile.of().build(OWNER, cb -> {
            publicClass(cb);
            cb.withField("x", ConstantDescs.CD_int, ClassFile.ACC_PUBLIC);
            cb.withField("y", ConstantDescs.CD_int, ClassFile.ACC_PUBLIC);
            setter(cb, "setN", a, "x");
            setter(cb, "setN(I)LA", b, "y");
        }));
        Class<?> owner = Class.forName("keytest.Owner", true, loader);
        // first: "n" is setN; second: "n" is the other one
        ObjectMapper first = JsonMapper.builder().annotationIntrospector(ignoring("setN(I)LA"))
                .build();
        ObjectMapper second = JsonMapper.builder().annotationIntrospector(
                new JacksonAnnotationIntrospector() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public boolean hasIgnoreMarker(MapperConfig<?> config, AnnotatedMember m) {
                        return (m instanceof AnnotatedMethod am && am.getName().equals("setN"))
                                || super.hasIgnoreMarker(config, m);
                    }

                    @Override
                    public PropertyName findNameForDeserialization(MapperConfig<?> config,
                            Annotated ann) {
                        return (ann instanceof AnnotatedMethod am
                                && am.getName().equals("setN(I)LA"))
                                ? PropertyName.construct("n")
                                : super.findNameForDeserialization(config, ann);
                    }
                }).build();
        assertEquals("OK x=5 y=0", read(first, owner));
        assertEquals("OK x=0 y=5", read(second, owner));

        // Owner's loader defines Owner's codecs (generated with first) too.
        for (String codec : Prebake.write(dir, first, List.of(owner)).classNames()) {
            loader.classes.put(codec, Files.readAllBytes(dir.resolve(codec.replace('.', '/') + ".class")));
        }
        PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
        ObjectMapper prebaked = second.rebuild().addModule(module).build();
        assertEquals("OK x=0 y=5", read(prebaked, owner));
        assertEquals("[keytest.Owner DESERIALIZER not found]",
                module.prebakedCodecs().lookups().toString());
    }

    // Records of one name, in two loaders, whose component names join to
    // the same text: ("a,b", "c") and ("a", "b,c").
    @Test
    public void recordComponentsWhoseNamesJoinToTheSameText() throws Exception {
        PrebakedCodecGenerator.Result r1 = generate(intRecord("a,b", "c"));
        PrebakedCodecGenerator.Result r2 = generate(intRecord("a", "b,c"));
        assertEquals(2, Prebake.classFiles(r1).size(), Prebake.classFiles(r1).keySet().toString());
        assertEquals(2, Prebake.classFiles(r2).size(), Prebake.classFiles(r2).keySet().toString());
        for (Map.Entry<String, byte[]> f : Prebake.classFiles(r1).entrySet()) {
            byte[] other = Prebake.classFiles(r2).get(f.getKey());
            assertTrue(other == null || Arrays.equals(f.getValue(), other),
                    "one name, two classes: " + f.getKey());
        }
    }

    public record Pair(String a, String b) { }

    abstract static class PairRequiresB {
        @JsonProperty(required = true)
        abstract String b();
    }

    // A record codec fills an absent component only if it is not required:
    // a codec baked where b is optional is not used where b is required.
    @Test
    @Tag("lenient")
    public void recordComponentRequiredOnlyAtRunTime() throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(Pair.class));
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Class<?> pair = Prebake.in(owner, Pair.class);
            ObjectMapper requiresB = JsonMapper.builder().addMixIn(pair, PairRequiresB.class)
                    .build();
            String stock = attempt(() -> requiresB.readValue("{\"a\":\"x\"}", pair));
            assertTrue(stock.startsWith("THROWS tools.jackson.databind.exc.MismatchedInputException"),
                    stock);

            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper prebaked = requiresB.rebuild().addModule(module).build();
            assertEquals(stock, attempt(() -> prebaked.readValue("{\"a\":\"x\"}", pair)));
            assertEquals("[" + Pair.class.getName() + " DESERIALIZER not found]",
                    module.prebakedCodecs().lookups().toString());
        }
    }

    private static PrebakedCodecGenerator.Result generate(Class<?> type) {
        return Prebake.generate(JsonMapper.builder().build(), List.of(type),
                (t, reason) -> fail(t + ": " + reason));
    }

    // A public record keytest.Rec(int first, int second) with the given component names.
    private static Class<?> intRecord(String first, String second) throws Exception {
        ClassDesc rec = ClassDesc.of("keytest.Rec");
        String[] names = { first, second };
        Bytes loader = new Bytes();
        loader.classes.put("keytest.Rec", ClassFile.of().build(rec, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER);
            cb.withSuperclass(ClassDesc.of("java.lang.Record"));
            List<RecordComponentInfo> comps = new ArrayList<>();
            for (String name : names) {
                cb.withField(name, ConstantDescs.CD_int, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
                cb.withMethodBody(name, MethodTypeDesc.of(ConstantDescs.CD_int), ClassFile.ACC_PUBLIC,
                        code -> code.aload(0).getfield(rec, name, ConstantDescs.CD_int).ireturn());
                comps.add(RecordComponentInfo.of(name, ConstantDescs.CD_int));
            }
            cb.with(RecordAttribute.of(comps));
            cb.withMethodBody(ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void,
                    ConstantDescs.CD_int, ConstantDescs.CD_int), ClassFile.ACC_PUBLIC, code -> code
                    .aload(0).invokespecial(ClassDesc.of("java.lang.Record"), ConstantDescs.INIT_NAME,
                            ConstantDescs.MTD_void)
                    .aload(0).iload(1).putfield(rec, names[0], ConstantDescs.CD_int)
                    .aload(0).iload(2).putfield(rec, names[1], ConstantDescs.CD_int)
                    .return_());
        }));
        Class<?> c = Class.forName("keytest.Rec", true, loader);
        assertTrue(c.isRecord());
        return c;
    }

    private static String read(ObjectMapper m, Class<?> owner) {
        return attempt(() -> {
            Object o = m.readValue("{\"n\":5}", owner);
            return "x=" + owner.getField("x").get(o) + " y=" + owner.getField("y").get(o);
        });
    }

    private static JacksonAnnotationIntrospector ignoring(String method) {
        return new JacksonAnnotationIntrospector() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean hasIgnoreMarker(MapperConfig<?> config, AnnotatedMember m) {
                return (m instanceof AnnotatedMethod am && am.getName().equals(method))
                        || super.hasIgnoreMarker(config, m);
            }
        };
    }

    private static void publicClass(ClassBuilder cb) {
        cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER);
        cb.withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC,
                code -> code.aload(0).invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME,
                        ConstantDescs.MTD_void).return_());
    }

    private static byte[] emptyClass(ClassDesc name) {
        return ClassFile.of().build(name, PrebakedKeyTest::publicClass);
    }

    // An int setter that stores into the field and returns null.
    private static void setter(ClassBuilder cb, String name, ClassDesc ret, String field) {
        cb.withMethodBody(name, MethodTypeDesc.of(ret, ConstantDescs.CD_int), ClassFile.ACC_PUBLIC,
                code -> code.aload(0).iload(1).putfield(OWNER, field, ConstantDescs.CD_int)
                        .aconst_null().areturn());
    }

    @Test
    public void keyCarriesTheVersion() throws Exception {
        List<String> keys = new ArrayList<>();
        StaticCodecs recording = plan -> {
            keys.add(plan.key());
            return null;
        };
        ObjectMapper m = JsonMapper.builder().addModule(new SimpleModule() {
            private static final long serialVersionUID = 1L;

            @Override
            public void setupModule(SetupContext context) {
                context.addSerializerModifier(new BBSerializerModifier(recording));
                context.addDeserializerModifier(new BBDeserializerModifier(recording));
            }
        }).build();
        m.writeValueAsString(m.readValue("{\"n\":1}", GenerateModels.Good.class));
        assertEquals(2, keys.size(), keys.toString());
        for (String key : keys) {
            assertTrue(key.startsWith("blackbird=" + PackageVersion.VERSION + "|"), key);
        }
    }
}
