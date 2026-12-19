package poc.shapes;

import poc.Extra;

/** Shadow subclass with no new instance fields; inherits the load-time reserved $mixti_ext. */
public class ReserveTargetShadow extends ReserveTarget implements Extra {
    @Override
    public String hello() {
        return "patched";
    }

    @Override
    public String extra() {
        return "extra";
    }

    @Override
    public int extraValue() {
        return 42;
    }
}
