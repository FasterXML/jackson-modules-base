package tools.jackson.module.blackbird.internal;

import tools.jackson.databind.deser.bean.BeanDeserializer;
import tools.jackson.databind.deser.bean.BeanPropertyMap;
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer;
import tools.jackson.databind.ser.bean.BeanSerializerBase;

/**
 * The constructor argument of a STATIC codec: the stock (de)serializer it
 * copies, and by position the data a HIDDEN codec reads from its class data.
 * The generated constructors call the typed accessors below, beanProperties(),
 * layout() or layoutWithStockValues(), and data(int). Not API.
 */
public record CodecArguments(Object source, BeanPropertyMap beanProperties, String layout,
        Object[] data)
{
    public BeanSerializerBase writerSource() {
        return (BeanSerializerBase) source;
    }

    public BeanDeserializer readerSource() {
        return (BeanDeserializer) source;
    }

    public BuilderBasedDeserializer builderSource() {
        return (BuilderBasedDeserializer) source;
    }

    /** The layout of a codec that leaves its VALUE arms to stock, for its size. */
    public String layoutWithStockValues() {
        return layout.replaceAll("=VALUE(?=,|$)", "=STOCK");
    }

    public Object data(int index) {
        return data[index];
    }

    // A copy: nothing outside reads the array, and nothing may change it.
    @Override
    public Object[] data() {
        return data.clone();
    }
}
