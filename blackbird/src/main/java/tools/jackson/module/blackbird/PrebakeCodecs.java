package tools.jackson.module.blackbird;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Asks for prebaked codecs of the given types. Put it on a class that
 * implements {@code Supplier<ObjectMapper>}, has a no-argument constructor,
 * and returns the mapper of the application. It has an effect only where the
 * Java compiler has the {@code processor} jar of Blackbird as an annotation
 * processor, or where the build
 * runs {@link PrebakedCodecGenerator#main}.
 *<p>
 * The class runs inside the build: it must not need the running application.
 *<p>
 * Experimental: can change in a minor release.
 *
 * @since 3.4
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface PrebakeCodecs
{
    /** The types to give to {@link PrebakedCodecGenerator#generate}. */
    Class<?>[] value();

    /**
     * Whether the build fails, and not only warns, when a codec that Blackbird
     * supports cannot be generated.
     */
    boolean strict() default false;
}
