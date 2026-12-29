package tools.jackson.module.blackbird.testutil;

import java.util.concurrent.Callable;

/** An outcome to compare across mappers: the value, or the exception chain. */
public final class Outcomes
{
    private Outcomes() { }

    /** "OK value", or "THROWS class: message" for the exception and each cause. */
    public static String attempt(Callable<?> call) {
        try {
            return "OK " + call.call();
        } catch (Throwable t) {
            StringBuilder sb = new StringBuilder("THROWS");
            for (Throwable c = t; c != null; c = c.getCause()) {
                sb.append(' ').append(c.getClass().getName()).append(": ").append(c.getMessage());
            }
            return sb.toString();
        }
    }
}
