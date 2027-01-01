package tools.jackson.module.blackbird.diff;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonView;

import tools.jackson.databind.MapperFeature;

/** Linked arms under an active view (visible and hidden properties). */
public class LinkageFeaturesTest extends LinkageTestBase
{
    public static class PublicView { }

    public static class InternalView extends PublicView { }

    public static class OtherView { }

    public static class Viewed {
        @JsonView(PublicView.class)
        public int a = 1;
        @JsonView(InternalView.class)
        public String secret = "s";
        public long always = 3L;
        private boolean _flag = true;

        @JsonView({PublicView.class, OtherView.class})
        public boolean isFlag() { return _flag; }
        public void setFlag(boolean f) { _flag = f; }
    }

    @Test
    public void activeViews() {
        for (boolean inclusion : new boolean[] {false, true}) {
            Mappers m = mappers(b -> b.configure(MapperFeature.DEFAULT_VIEW_INCLUSION, inclusion));
            Viewed v = new Viewed();
            v.a = -2;
            v.secret = "é";
            v.always = Long.MIN_VALUE;
            v.setFlag(false);
            String doc = "{\"a\":7,\"secret\":\"x\",\"always\":8,\"flag\":false}";
            for (Class<?> view : Arrays.asList(null, PublicView.class, InternalView.class,
                    OtherView.class, Object.class)) {
                String what = "inclusion " + inclusion + " view " + view;
                assertSame(m, "write " + what, mapper -> mapper.writerWithView(view)
                        .writeValueAsString(v));
                assertSame(m, "read " + what, mapper -> mapper.readerWithView(view)
                        .forType(Viewed.class).readValue(doc));
                assertSame(m, "read bad " + what, mapper -> mapper.readerWithView(view)
                        .forType(Viewed.class).readValue("{\"a\":\"q\",\"secret\":1}"));
            }
            String[] arms = {"a=INT", "always=LONG", "flag=BOOLEAN", "secret=STRING"};
            assertArms(writerLayout(m, Viewed.class), arms);
            assertArms(readerLayout(m, Viewed.class), arms);
        }
    }
}
