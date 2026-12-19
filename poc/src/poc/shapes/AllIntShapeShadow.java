package poc.shapes;

import poc.Extra;

public class AllIntShapeShadow extends AllIntShape implements Extra {
    public Object $ext;

    @Override
    public String hello() { return "patched"; }

    @Override
    public String extra() { return "extra"; }

    @Override
    public int extraValue() { return 42; }
}
