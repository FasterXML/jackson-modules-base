package tools.jackson.module.blackbird.codegen;

import java.lang.System.Logger.Level;

import tools.jackson.module.blackbird.PrebakedCodecs.Direction;

/**
 * Logs codec-generation fallbacks. Each leaves the stock (de)serializer in
 * place. A bean too large for a codec logs at WARNING: only its author can
 * make it smaller. The failures log at DEBUG ({@code FINE} through
 * java.util.logging) and stay silent by default. Gate failures are expected
 * world diversity: exotic classes make reflective gate checks throw.
 * Generation failures are Blackbird bugs: the type passed every gate and the
 * generator still failed. A generation that runs out of stack is not logged,
 * since nothing more can safely run on that stack.
 */
public final class CodegenFallbacks
{
    private static final System.Logger LOGGER =
            System.getLogger("tools.jackson.module.blackbird");

    public static final String FAIL_ON_ERROR_PROPERTY =
            "tools.jackson.module.blackbird.failOnCodegenError";

    /**
     * Strict mode for every Blackbird module of the JVM (see
     * {@link StaticCodecs#strict()}): {@link #FAIL_ON_ERROR_PROPERTY}, read once,
     * so every check in the JVM agrees.
     */
    public static final boolean FAIL_ON_ERROR = Boolean.getBoolean(FAIL_ON_ERROR_PROPERTY);

    private CodegenFallbacks() {}

    public static void overSizeLimit(Class<?> beanClass, Direction direction) {
        LOGGER.log(Level.WARNING, "Blackbird cannot accelerate the " + direction + " of "
                + beanClass.getName() + ": its codec is over the size limit, because the class"
                + " has too many properties. The stock one stays in place.");
    }

    public static void gateFailure(Class<?> beanClass, Throwable cause) {
        if (LOGGER.isLoggable(Level.DEBUG)) {
            LOGGER.log(Level.DEBUG, "Blackbird gate check failed for " + beanClass.getName()
                    + "; the stock (de)serializer stays in place", cause);
        }
    }

    public static void generationFailure(Class<?> beanClass, Throwable cause) {
        if (LOGGER.isLoggable(Level.DEBUG)) {
            LOGGER.log(Level.DEBUG, "Blackbird codec generation failed for "
                    + beanClass.getName() + "; the stock (de)serializer stays in place."
                    + " This is likely a jackson-module-blackbird bug; please report it.", cause);
        }
    }
}
