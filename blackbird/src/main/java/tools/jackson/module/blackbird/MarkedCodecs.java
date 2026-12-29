package tools.jackson.module.blackbird;

import java.io.Serializable;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.StaticCodecs;

/**
 * The shipped codecs that a module tries before it generates one: only of a
 * bean whose class loader sees the marker that ships with them, so that an
 * application without any does not plan each bean twice.
 */
final class MarkedCodecs implements StaticCodecs, Serializable
{
    private static final long serialVersionUID = 1L;

    private final transient Map<ClassLoader, Boolean> _marked =
            Collections.synchronizedMap(new WeakHashMap<>());

    @Override
    public StaticCodecs shippedFirst(Class<?> beanClass) {
        ClassLoader loader = beanClass.getClassLoader();
        return (loader != null && marked(loader)) ? new Shipped() : null;
    }

    // The loader, which can be the application's own code, runs outside the lock.
    private boolean marked(ClassLoader loader) {
        Boolean marked = _marked.get(loader);
        if (marked == null) {
            marked = PrebakedFiles.shippedWith(loader);
            _marked.put(loader, marked);
        }
        return marked;
    }

    @Override
    public Object codec(Plan plan) {
        throw new UnsupportedOperationException();
    }

    // For one plan. A shipped codec that leaves a property stock because it
    // cannot reach the member is a miss: a generated one can usually reach it.
    private static final class Shipped implements StaticCodecs
    {
        private boolean _lacksAccess;

        @Override
        public void stockProperty(Class<?> beanClass, Direction direction, String property,
                String reason) {
            _lacksAccess |= reason.equals(NO_SETTER) || reason.equals(NO_GETTER)
                    || reason.equals(OTHER_LOADER);
        }

        @Override
        public Object codec(Plan plan) {
            return _lacksAccess ? null : PrebakedCodecs.find(plan, false, null);
        }
    }

    private Object readResolve() {
        return new MarkedCodecs();
    }
}
