package tools.jackson.module.blackbird.codegen;

import tools.jackson.module.blackbird.PrebakedCodecs.Direction;

/**
 * Strict mode: keeps why a placeholder failed to resolve. Databind drops the
 * placeholder then, but a type in a cycle with it can keep it, and each later
 * use must fail too.
 */
public final class ResolveGuard
{
    private final StaticCodecs _codecs;
    private final Direction _direction;

    private volatile Throwable _failure;

    public ResolveGuard(StaticCodecs codecs, Direction direction) {
        _codecs = codecs;
        _direction = direction;
    }

    public void resolve(Runnable resolution) {
        try {
            resolution.run();
        } catch (Throwable e) {
            if (_codecs.strict()) {
                _failure = e;
            }
            throw e;
        }
    }

    /** Before each use of the stock state of the placeholder. */
    public void check(Class<?> beanClass) {
        Throwable failure = _failure;
        if (failure != null) {
            throw StaticCodecs.StrictModeException.of(beanClass, _direction, failure);
        }
    }
}
