package tools.jackson.module.blackbird.prebaked;

import java.lang.classfile.ClassFile;
import java.lang.classfile.MethodModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeTransform;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * A shipped codec class that is missing, does not load, has another base
 * class or fails to initialize is not found for its bean and direction,
 * throws nothing, and changes nothing for the other beans; only the JVM's
 * own errors are rethrown.
 */
@Tag("lenient")
public class PrebakedFailsClosedTest
{
    public static class A {
        public int a;
    }

    public static class B {
        public String b;
    }

    @TempDir
    Path dir;

    @Test
    public void missingClass() throws Exception {
        assertOnlyThatOneNotUsed((file, name) -> Files.delete(file),
                (probe, name) -> assertThrows(ClassNotFoundException.class,
                        () -> Class.forName(name, false, probe)));
    }

    @Test
    public void classThatDoesNotLoad() throws Exception {
        assertOnlyThatOneNotUsed((file, name) -> Files.write(file, new byte[] { 1, 2, 3 }),
                (probe, name) -> assertThrows(ClassFormatError.class,
                        () -> Class.forName(name, false, probe)));
    }

    @Test
    public void classOfAnotherBase() throws Exception {
        assertOnlyThatOneNotUsed((file, name) -> Files.write(file, objectSubclass(name)),
                (probe, name) -> assertSame(Object.class,
                        Class.forName(name, false, probe).getSuperclass()));
    }

    @Test
    public void classThatFailsToInitialize() throws Exception {
        assertOnlyThatOneNotUsed((file, name) -> Files.write(file,
                failingInit(Files.readAllBytes(file), IllegalStateException.class)),
                (probe, name) -> assertThrows(ExceptionInInitializerError.class,
                        () -> Class.forName(name, true, probe)));
    }

    // An Error that is not a LinkageError: the JVM throws it as it is.
    @Test
    public void classWhoseInitializerThrowsAnError() throws Exception {
        assertOnlyThatOneNotUsed((file, name) -> Files.write(file,
                failingInit(Files.readAllBytes(file), AssertionError.class)),
                (probe, name) -> assertThrows(AssertionError.class,
                        () -> Class.forName(name, true, probe)));
    }

    @Test
    public void classWhoseInitializerThrowsAVirtualMachineError() throws Exception {
        assertThrowsWriting(codec -> failingInit(codec, InternalError.class));
    }

    // Also from the constructor, which the lookup calls through reflection.
    @Test
    public void classWhoseConstructorThrowsAVirtualMachineError() throws Exception {
        assertThrowsWriting(codec -> failingConstructor(codec, InternalError.class));
    }

    // Writing an A, with A's writer changed by breaker, throws an InternalError.
    private void assertThrowsWriting(UnaryOperator<byte[]> breaker) throws Exception {
        String writer = writerOfA(Prebake.write(dir, JsonMapper.builder().build(), List.of(A.class)));
        Path file = dir.resolve(writer.replace('.', '/') + ".class");
        Files.write(file, breaker.apply(Files.readAllBytes(file)));
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Object a = Prebake.in(owner, A.class).getConstructor().newInstance();
            ObjectMapper bb = JsonMapper.builder().addModule(BlackbirdModule.withPrebakedCodecs()).build();
            assertThrows(InternalError.class, () -> bb.writeValueAsString(a));
        }
    }

    interface Breaker {
        void apply(Path file, String className) throws Exception;
    }

    interface Check {
        void apply(ClassLoader probe, String className) throws Exception;
    }

    // Breaks the class of A's writer, then uses A and B both ways.
    private void assertOnlyThatOneNotUsed(Breaker breaker, Check failure) throws Exception {
        String broken = writerOfA(Prebake.write(dir, JsonMapper.builder().build(),
                List.of(A.class, B.class)));
        breaker.apply(dir.resolve(broken.replace('.', '/') + ".class"), broken);
        // The class fails as the test means it to (in a loader of its own).
        try (URLClassLoader probe = Prebake.loader(dir)) {
            failure.apply(probe, broken);
        }
        try (URLClassLoader owner = Prebake.owner(dir)) {
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper plain = JsonMapper.builder().build();
            ObjectMapper bb = JsonMapper.builder().addModule(module).build();
            for (Class<?> bean : List.of(A.class, B.class)) {
                String json = (bean == A.class) ? "{\"a\":1}" : "{\"b\":\"x\"}";
                Class<?> type = Prebake.in(owner, bean);
                assertEquals(attempt(() -> plain.writeValueAsString(plain.readValue(json, type))),
                        attempt(() -> bb.writeValueAsString(bb.readValue(json, type))));
            }
            Map<String, Boolean> found = new TreeMap<>();
            for (Lookup l : module.prebakedCodecs().lookups()) {
                found.put(l.beanClassName().replaceAll(".*\\$", "") + " " + l.direction(), l.found());
            }
            assertEquals(Map.of("A SERIALIZER", false, "A DESERIALIZER", true,
                    "B SERIALIZER", true, "B DESERIALIZER", true), found);
        }
    }

    private static String writerOfA(PrebakedCodecGenerator.Result r) {
        return r.classNames().stream().filter(name -> name.contains(
                ".BBWriter_PrebakedFailsClosedTest$A_"))
                .findFirst().orElseThrow(() -> new AssertionError(r.classNames().toString()));
    }

    // A public class of that name, extending Object, with a (CodecArguments) constructor.
    private static byte[] objectSubclass(String name) {
        ClassDesc args = ClassDesc.of("tools.jackson.module.blackbird.internal.CodecArguments");
        return ClassFile.of().build(ClassDesc.of(name), cb -> cb
                .withFlags(AccessFlag.PUBLIC, AccessFlag.SUPER)
                .withSuperclass(ConstantDescs.CD_Object)
                .withMethodBody(ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void, args),
                        ClassFile.ACC_PUBLIC, code -> code.aload(0)
                                .invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME,
                                        ConstantDescs.MTD_void)
                                .return_()));
    }

    // The codec class with a constructor that throws.
    private static byte[] failingConstructor(byte[] codec, Class<? extends Throwable> thrown) {
        ClassFile cf = ClassFile.of();
        ClassDesc t = ClassDesc.of(thrown.getName());
        // Drops each element of the body, then throws.
        CodeTransform dropAll = (code, e) -> { };
        return cf.transformClass(cf.parse(codec), ClassTransform.transformingMethodBodies(
                m -> m.methodName().equalsString(ConstantDescs.INIT_NAME),
                dropAll.andThen(CodeTransform.endHandler(code -> code.new_(t).dup()
                        .invokespecial(t, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                        .athrow()))));
    }

    // The codec class with a static initializer that throws.
    private static byte[] failingInit(byte[] codec, Class<? extends Throwable> thrown) {
        ClassFile cf = ClassFile.of();
        ClassDesc ise = ClassDesc.of(thrown.getName());
        return cf.transformClass(cf.parse(codec), ClassTransform.dropping(
                e -> e instanceof MethodModel m
                        && m.methodName().equalsString(ConstantDescs.CLASS_INIT_NAME))
                .andThen(ClassTransform.endHandler(cb -> cb.withMethodBody(
                ConstantDescs.CLASS_INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_STATIC,
                code -> code.new_(ise).dup()
                        .invokespecial(ise, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                        .athrow()))));
    }
}
