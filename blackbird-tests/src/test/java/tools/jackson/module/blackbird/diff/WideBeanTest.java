package tools.jackson.module.blackbird.diff;

import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.module.blackbird.codegen.ClassFileEmitters;
import tools.jackson.module.blackbird.internal.GeneratedReaderBase;
import tools.jackson.module.blackbird.internal.GeneratedWriterBase;
import tools.jackson.module.blackbird.testutil.StaticCodecsTestMode;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HotSpot does not JIT-compile a method over 8000 bytes, so a bean whose
 * generated method would be larger keeps the stock (de)serializer. The test
 * builds beans of growing width, dumps every generated class, and checks
 * that each generated method stays within
 * {@link ClassFileEmitters#MAX_METHOD_BYTES}, that wide beans do generate up
 * to near that limit, and that wider ones are demoted.
 */
@Tag("lenient-hidden")
public class WideBeanTest extends DifferentialTestBase
{
    @TempDir
    static Path dumpDir;

    private static int beans;

    // A public class with n public String fields f0..f(n-1), defined next to
    // this test (databind reads and writes public fields).
    private static Class<?> wideBean(int n) throws IllegalAccessException {
        return wideBean(n, ConstantDescs.CD_String);
    }

    private static Class<?> wideBean(int n, ClassDesc type) throws IllegalAccessException {
        String name = WideBeanTest.class.getPackageName() + ".Wide" + n + "_" + (beans++);
        byte[] bytes = ClassFile.of().build(ClassDesc.of(name), clb -> {
            clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER);
            for (int i = 0; i < n; i++) {
                clb.withField("f" + i, type, ClassFile.ACC_PUBLIC);
            }
            clb.withMethod(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC,
                    mb -> mb.withCode(cob -> cob.aload(0)
                            .invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME,
                                    ConstantDescs.MTD_void)
                            .return_()));
        });
        return MethodHandles.lookup().defineClass(bytes);
    }

    private static String document(int n) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < n; i++) {
            sb.append(i == 0 ? "" : ",").append("\"f").append(i).append("\":\"v").append(i)
                    .append('"');
        }
        return sb.append('}').toString();
    }

    private static int largestMethod(Path classFile) throws Exception {
        int largest = 0;
        for (MethodModel m : ClassFile.of().parse(Files.readAllBytes(classFile)).methods()) {
            CodeAttribute code = m.findAttribute(Attributes.code()).orElse(null);
            if (code != null) {
                largest = Math.max(largest, code.codeLength());
            }
        }
        return largest;
    }

    @Test
    public void generatedMethodsStayWithinTheLimit() throws Exception {
        // Restored afterwards, so a dump directory given to the whole run
        // keeps working for later tests.
        String oldDumpDir = System.setProperty("blackbird.debug.dumpDir", dumpDir.toString());
        List<String> readers = new ArrayList<>();
        int widestReader = 0;
        int largestReader = 0;
        int largestWriter = 0;
        try {
            for (int n = 20; n <= 260; n += 20) {
                Class<?> type = wideBean(n);
                Mappers m = mappers();
                String json = document(n);
                Object value = assertSameRead(m, json, type).get();
                assertSameWrite(m, value);

                ValueDeserializer<Object> reader = rootReader(m.blackbird(), type);
                Path readerDump = dumpDir.resolve(type.getName() + "-reader.class");
                if (reader instanceof GeneratedReaderBase) {
                    int size = largestMethod(readerDump);
                    assertTrue(size <= ClassFileEmitters.MAX_METHOD_BYTES, n + ": " + size);
                    widestReader = n;
                    largestReader = Math.max(largestReader, size);
                    readers.add(n + "=" + size);
                } else {
                    assertFalse(Files.exists(readerDump), "a demoted reader is not dumped");
                }
                ValueSerializer<Object> writer = rootWriter(m.blackbird(), type);
                if (writer instanceof GeneratedWriterBase) {
                    int size = largestMethod(dumpDir.resolve(type.getName() + "-writer.class"));
                    assertTrue(size <= ClassFileEmitters.MAX_METHOD_BYTES, n + ": " + size);
                    largestWriter = Math.max(largestWriter, size);
                }
            }
        } finally {
            if (oldDumpDir == null) {
                System.clearProperty("blackbird.debug.dumpDir");
            } else {
                System.setProperty("blackbird.debug.dumpDir", oldDumpDir);
            }
        }
        // Wide beans do generate, up to near the limit, and the widest ones
        // keep the stock reader.
        assertTrue(widestReader >= 60, "readers: " + readers);
        assertTrue(widestReader < 260, "readers: " + readers);
        assertTrue(largestReader > ClassFileEmitters.MAX_METHOD_BYTES - 1000,
                "readers: " + readers);
        assertTrue(largestWriter > 0);
    }

    // A prebaked codec has the same size limit as a run-time one in practice.
    @Test
    public void prebakedCodecsAreAsWide() throws Exception {
        ObjectMapper mapper = mappers().blackbird();
        List<String> differences = new ArrayList<>();
        for (ClassDesc type : List.of(ConstantDescs.CD_int, ConstantDescs.CD_String,
                ConstantDescs.CD_Integer, ConstantDescs.CD_List)) {
            for (int n = 50; n <= 450; n += 50) {
                Class<?> bean = wideBean(n, type);
                Set<String> names = PrebakedCodecGenerator.generate(
                        JsonMapper.builder().build(), List.of(bean)).classNames();
                boolean writer = rootWriter(mapper, bean) instanceof GeneratedWriterBase;
                boolean reader = rootReader(mapper, bean) instanceof GeneratedReaderBase;
                if (writer != names.stream().anyMatch(s -> s.contains("BBWriter_"))) {
                    differences.add(n + " " + type.displayName() + " writer: run time " + writer);
                }
                if (reader != names.stream().anyMatch(s -> s.contains("BBReader_"))) {
                    differences.add(n + " " + type.displayName() + " reader: run time " + reader);
                }
            }
        }
        assertEquals(List.of(), differences);
    }

    @Test
    public void wideBeanKeepsStockReader() throws Exception {
        Class<?> type = wideBean(260);
        Mappers m = mappers();
        List<LogRecord> logged = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) { logged.add(record); }

            @Override
            public void flush() { }

            @Override
            public void close() { }
        };
        Logger logger = Logger.getLogger("tools.jackson.module.blackbird");
        logger.addHandler(handler);
        try {
            assertSameRead(m, document(260), type);
        } finally {
            logger.removeHandler(handler);
        }
        // With prebaked codecs, the generator reports it instead.
        assertTrue(StaticCodecsTestMode.enabled() || logged.stream().anyMatch(l -> l.getLevel() == Level.WARNING
                && l.getMessage().contains("DESERIALIZER of " + type.getName())));
        assertStockReader(m.blackbird(), type);
        Class<?> narrow = wideBean(20);
        assertSameRead(m, document(20), narrow);
        assertGeneratedReader(m.blackbird(), narrow);
    }

    @Test
    public void wideBeanFailsInStrictMode() throws Exception {
        Class<?> type = wideBean(260);
        ObjectMapper strict = JsonMapper.builder().addModule(new BlackbirdModule().strict())
                .build();
        for (int i = 0; i < 2; i++) {
            RuntimeException e = assertThrows(IllegalStateException.class,
                    () -> strict.readValue(document(260), type));
            assertTrue(e.getMessage().contains(type.getName()), e.getMessage());
        }
    }
}
