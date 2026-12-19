package poc.shapes;

import poc.Extra;

public class MultiLevelShapeNoFieldShadow extends MultiLevelShape implements Extra {
    @Override
    public String hello() { return "patched"; }

    @Override
    public String extra() { return "extra"; }

    @Override
    public int extraValue() { return 42; }
}
