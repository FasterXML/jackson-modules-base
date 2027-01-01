package tools.jackson.module.blackbird;

import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import tools.jackson.databind.AnnotationIntrospector;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.PropertyName;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.introspect.AnnotatedClass;
import tools.jackson.databind.introspect.AnnotatedField;
import tools.jackson.databind.introspect.BeanPropertyDefinition;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;

/**
 * Whether databind gives the properties of a bean the same order in each JVM.
 * The plan of a codec contains that order. Without sorting, a property that
 * has only methods takes its place from Class.getDeclaredMethods(), whose
 * order can change from one JVM to the next. Fields come before methods, and
 * the JVM keeps their order, so one such property alone has a fixed place.
 */
final class PropertyOrder
{
    private PropertyOrder() { }

    /** The properties without a fixed order, or none. */
    static List<String> unfixed(MapperConfig<?> config, BeanDescription bean,
            Direction direction) {
        AnnotationIntrospector intr = config.getAnnotationIntrospector();
        AnnotatedClass cls = bean.getClassInfo();
        Boolean sorted = intr.findSerializationSortAlphabetically(config, cls);
        if ((sorted != null) ? sorted : config.shouldSortPropertiesAlphabetically()) {
            return List.of();
        }
        Set<String> fixed = new HashSet<>();
        String[] declared = intr.findSerializationPropertyOrder(config, cls);
        if (declared != null) {
            fixed.addAll(List.of(declared));
        }
        // Databind leaves these fields out unless an annotation names them.
        boolean dropsFinal = (direction == Direction.DESERIALIZER)
                && !config.isEnabled(MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS);
        for (AnnotatedField field : cls.fields()) {
            boolean dropped = field.isTransient()
                    || (dropsFinal && Modifier.isFinal(field.getModifiers()));
            PropertyName explicit = (direction == Direction.SERIALIZER)
                    ? intr.findNameForSerialization(config, field)
                    : intr.findNameForDeserialization(config, field);
            if (!dropped || explicit != null) {
                String implicit = intr.findImplicitPropertyName(config, field);
                fixed.add((implicit != null) ? implicit : field.getName());
            }
        }
        boolean byIndex = config.isEnabled(MapperFeature.SORT_PROPERTIES_BY_INDEX);
        boolean creatorsFirst = config.isEnabled(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST);
        List<String> unfixed = bean.findProperties().stream()
                .filter(p -> (direction == Direction.SERIALIZER) ? p.couldSerialize()
                        : p.couldDeserialize())
                .filter(p -> !fixed.contains(p.getName()) && !fixed.contains(p.getInternalName())
                        && !(byIndex && p.getMetadata().getIndex() != null)
                        && !(creatorsFirst && p.hasConstructorParameter()))
                .map(BeanPropertyDefinition::getName).toList();
        return (unfixed.size() > 1) ? unfixed : List.of();
    }
}
