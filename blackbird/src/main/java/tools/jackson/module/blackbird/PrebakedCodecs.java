package tools.jackson.module.blackbird;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import tools.jackson.databind.util.NativeImageUtil;
import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.StaticCodecs;

/**
 * The record of the codecs that a {@link PrebakedBlackbirdModule} looked up.
 * A bean's codec is the class its plan names, in the bean's package and class
 * loader. One that is missing, fails to load or initialize, does not extend
 * its codec base class, or links a class its loader resolves to another one
 * (not checked in a native image) is not found. A {@link VirtualMachineError},
 * also one from the codec's constructor, is handled as for a codec generated at
 * run time: a {@link StackOverflowError} leaves the bean stock, another is
 * rethrown.
 *
 * @since 3.4
 */
public final class PrebakedCodecs
{
    /** The side of a bean a codec handles. */
    public enum Direction { SERIALIZER, DESERIALIZER }

    /**
     * One lookup, made when databind creates the (de)serializer of a bean (or
     * builder) class, not per value.
     */
    public static final class Lookup
    {
        private final String _beanClassName;
        private final Direction _direction;
        private final boolean _found;

        private Lookup(String beanClassName, Direction direction, boolean found) {
            _beanClassName = beanClassName;
            _direction = direction;
            _found = found;
        }

        public String beanClassName() {
            return _beanClassName;
        }

        public Direction direction() {
            return _direction;
        }

        /**
         * Whether a shipped codec class for the bean loaded and its instance
         * took the place of the stock (de)serializer. Databind may still adapt
         * or replace it for a property (for example
         * {@code @JsonFormat(shape = ARRAY)}).
         */
        public boolean found() {
            return _found;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Lookup l && _found == l._found && _direction == l._direction
                    && _beanClassName.equals(l._beanClassName);
        }

        @Override
        public int hashCode() {
            return 31 * _beanClassName.hashCode() + 2 * _direction.ordinal() + (_found ? 1 : 0);
        }

        @Override
        public String toString() {
            return _beanClassName + " " + _direction + (_found ? " found" : " not found");
        }
    }

    private final Set<Lookup> _lookups = ConcurrentHashMap.newKeySet();

    PrebakedCodecs() { }

    // The shipped codecs. Every lookup is recorded here, by name: the report
    // keeps no class or loader.
    StaticCodecs shipped(boolean strict) {
        return new StaticCodecs() {
            @Override
            public boolean strict() {
                return strict || StaticCodecs.super.strict();
            }

            @Override
            public Object codec(Plan plan) {
                return find(plan, strict(), PrebakedCodecs.this);
            }
        };
    }

    // The shipped codec of the plan, through the bean's class loader. Any
    // failure but the JVM's own is a miss, or, in strict mode, an exception; the
    // JVM's own go to the factories' tryGenerate, as from a codec generated at
    // run time.
    static Object find(StaticCodecs.Plan plan, boolean strict, PrebakedCodecs record) {
        Object codec = null;
        Throwable failure = null;
        try {
            codec = lookUp(plan);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) {
            failure = e;
            CodegenDebug.log(() -> plan.direction() + " no prebaked codec "
                    + plan.className() + ": " + e);
        }
        if (record != null) {
            record._lookups.add(new Lookup(plan.beanClass().getName(), plan.direction(),
                    codec != null));
        }
        if (codec == null && strict) {
            throw new StaticCodecs.StrictModeException("No usable prebaked "
                    + plan.direction() + " codec " + plan.className() + " for "
                    + plan.beanClass().getName() + ". Give the type to @PrebakeCodecs or"
                    + " PrebakedCodecGenerator, with a mapper of the same configuration, and"
                    + " ship the codec with the bean.", failure);
        }
        return codec;
    }

    private static Object lookUp(StaticCodecs.Plan plan) throws ReflectiveOperationException {
        Class<?> bean = plan.beanClass();
        exportInternal(bean.getModule());
        Class<?> codec = Class.forName(plan.className(), false, bean.getClassLoader());
        // Package-private access needs the bean's own loader.
        if (codec.getClassLoader() != bean.getClassLoader() && !NativeImageUtil.isInNativeImage()) {
            CodegenDebug.log(() -> plan.direction() + " prebaked codec " + plan.className()
                    + " is of another class loader than the bean");
            return null;
        }
        return plan.instantiate(codec);
    }

    // On the module path, a codec class, in the bean's module, extends a class
    // of the internal package, which Blackbird does not export: exported to
    // that module, before the class loads.
    static void exportInternal(Module module) {
        Module blackbird = PrebakedCodecs.class.getModule();
        if (blackbird.isNamed()) {
            blackbird.addExports("tools.jackson.module.blackbird.internal", module);
        }
    }

    /** The distinct lookups so far, sorted by bean class name, direction, then not found first. */
    public List<Lookup> lookups() {
        List<Lookup> list = new ArrayList<>(_lookups);
        list.sort(PrebakedCodecs::order);
        return list;
    }

    // Not Comparator.comparing: on JDK 25 its serializable lambdas loaded
    // ClassFile API classes that nothing else of a prebaked module loads
    // (PrebakedReachabilityTest fails with it).
    private static int order(Lookup a, Lookup b) {
        int c = a.beanClassName().compareTo(b.beanClassName());
        if (c == 0) {
            c = a.direction().compareTo(b.direction());
        }
        return (c != 0) ? c : Boolean.compare(a.found(), b.found());
    }

    /** One line for a log: how many of the distinct lookups found a prebaked codec. */
    public String summary() {
        List<Lookup> all = List.copyOf(_lookups);
        long found = all.stream().filter(Lookup::found).count();
        return "Blackbird prebaked codecs: " + found + " found, " + (all.size() - found)
                + " not found (distinct bean class and direction lookups)";
    }
}
