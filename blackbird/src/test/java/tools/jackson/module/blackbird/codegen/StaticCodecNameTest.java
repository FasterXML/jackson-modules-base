package tools.jackson.module.blackbird.codegen;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.reflect.RecordComponent;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The class name of a STATIC codec: a function of the bean class and of every
 * code unit of the key, which covers every input of the emitters.
 */
public class StaticCodecNameTest
{
    public static class My_Bean { }

    @Test
    public void nameCarriesBeanAndDigest() {
        String name = StaticLinkage.className("BBWriter", My_Bean.class, "key");
        assertTrue(name.matches("tools\\.jackson\\.module\\.blackbird\\.generated\\.BBWriter_"
                + "tools_jackson_module_blackbird_codegen_StaticCodecNameTest\\$My__Bean_[0-9a-f]{32}"),
                name);
        assertEquals(name, StaticLinkage.className("BBWriter", My_Bean.class, "key"));
        assertNotEquals(name, StaticLinkage.className("BBWriter", My_Bean.class, "kez"));
    }

    // Keys that differ only in unpaired surrogates (property names may hold
    // any char): an encoder that replaces malformed input would equate them.
    @Test
    public void unpairedSurrogatesGiveDistinctNames() {
        String hi = StaticLinkage.className("BBWriter", My_Bean.class, "v\uD800");
        String lo = StaticLinkage.className("BBWriter", My_Bean.class, "v\uDC00");
        String repl = StaticLinkage.className("BBWriter", My_Bean.class, "v�");
        assertNotEquals(hi, lo);
        assertNotEquals(hi, repl);
        assertNotEquals(lo, repl);
    }

    // Descs.of describes a class of the JDK or of StaticCodecs.NAMED, and no
    // other: generated code names no class the identity check leaves out.
    @Test
    public void descsOnlyOfClassesTheIdentityCheckCovers() {
        assertEquals("Ltools/jackson/core/JsonToken;",
                Descs.of(tools.jackson.core.JsonToken.class).descriptorString());
        assertThrows(IllegalStateException.class, () -> Descs.of(StaticCodecNameTest.class));
    }

    // The inputs of the emitters, by record component: a new component fails
    // here, to be put in the plan key (ReaderCodegen.provide,
    // WriterCodegen.provide) unless it is data rather than bytes, then listed
    // here. Whether the key holds each listed input is not checked here.
    @Test
    public void newEmitterInputFailsHere() {
        assertComponents(ReaderCodegen.Plan.class, "className", "props", "stockName", "childName",
                "handleName", "mode", "injectables", "views", "matchArms", "localNames",
                "inputNames", "staticForm", "fillAbsent");
        assertComponents(ReaderCodegen.GenProp.class, "name", "kind", "stock", "type", "child",
                "handle", "link", "required");
        assertComponents(WriterCodegen.Plan.class, "className", "props", "stockName", "nameName",
                "childName", "selfName", "handleName", "views", "includeByDefault",
                "nativePolyWrites", "staticForm");
        assertComponents(WriterCodegen.GenWProp.class, "kind", "stock", "name", "child", "handle",
                "link", "skipNull");
        assertComponents(StaticLinkage.Form.class, "fieldNames", "fieldTypes", "links", "viewed");
        assertComponents(StaticLinkage.Link.class, "op", "owner", "ownerInterface", "name",
                "methodType", "fieldType", "member");
    }

    // What the test above cannot see: an emitter input read through
    // GenProp.stock or GenWProp.stock, which are data (class-data entries,
    // static fields); such an input is a component (GenProp.required). Fails
    // on any reference to either accessor in the constant pools of the
    // emitter classes and their nest members (a call, a method reference, a
    // record pattern). Does not see reads in code they call elsewhere
    // (WriterCodegen.hasDeclaredViews reads stock for HIDDEN writers; STATIC
    // ones take staticForm.viewed), reflection, or reads of the objects that
    // other components hold.
    @Test
    public void emitterClassesNameNoStockAccessor() throws IOException {
        Set<String> props = Set.of(ReaderCodegen.GenProp.class.getName().replace('.', '/'),
                WriterCodegen.GenWProp.class.getName().replace('.', '/'));
        Set<String> refs = new TreeSet<>();
        Deque<String> classes = new ArrayDeque<>(List.of("BeanReaderGenerator",
                "BeanWriterGenerator"));
        while (!classes.isEmpty()) {
            ClassModel cm;
            try (InputStream in = getClass().getResourceAsStream(classes.pop() + ".class")) {
                cm = ClassFile.of().parse(in.readAllBytes());
            }
            for (PoolEntry e : cm.constantPool()) {
                if (e instanceof MemberRefEntry m && props.contains(m.owner().asInternalName())) {
                    refs.add(simpleName(m.owner()) + "." + m.name().stringValue());
                }
            }
            cm.findAttribute(Attributes.nestMembers()).ifPresent(a -> a.nestMembers()
                    .forEach(c -> classes.add(simpleName(c))));
        }
        // The scan sees the accessors the emitters do call.
        assertTrue(refs.containsAll(Set.of("ReaderCodegen$GenProp.type",
                "WriterCodegen$GenWProp.kind")), refs.toString());
        assertFalse(refs.contains("ReaderCodegen$GenProp.stock")
                || refs.contains("WriterCodegen$GenWProp.stock"), refs.toString());
    }

    private static String simpleName(ClassEntry c) {
        String name = c.asInternalName();
        return name.substring(name.lastIndexOf('/') + 1);
    }

    private static void assertComponents(Class<?> record, String... names) {
        assertEquals(List.of(names), Arrays.stream(record.getRecordComponents())
                .map(RecordComponent::getName).toList(), record.getName());
    }
}
