package poc.shapes;

import poc.Extra;

/** No-new-field shadow used by the Stage 3 tailSlack=0 control. */
public class AllIntShapeNoFieldShadow extends AllIntShape implements Extra {
    @Override
    public String hello() { return "patched"; }

    @Override
    public String extra() { return "extra"; }

    @Override
    public int extraValue() { return 42; }
}
