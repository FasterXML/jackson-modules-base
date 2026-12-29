package blackbird.jpms.test.closed;

// Public, in a package this module opens to databind and does not export:
// no class of another module can name it (see JpmsPrebakedTest).
public class Closed {
    public int n = 1;
}
