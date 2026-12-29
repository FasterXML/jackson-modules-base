// Blackbird Main artifact Module descriptor
module tools.jackson.module.blackbird
{
    requires tools.jackson.core;
    requires transitive tools.jackson.databind;

    // Only for the annotation processor
    requires static java.compiler;
    requires static jdk.compiler;

    exports tools.jackson.module.blackbird;

    provides tools.jackson.databind.JacksonModule with
        tools.jackson.module.blackbird.internal.DiscoveredBlackbirdModule;
}
