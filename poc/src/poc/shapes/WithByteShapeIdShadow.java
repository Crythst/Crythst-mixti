package poc.shapes;

import poc.Extra;

public class WithByteShapeIdShadow extends WithByteShape implements Extra {
    public int $id;

    @Override
    public String hello() { return "patched"; }

    @Override
    public String extra() { return "extra"; }

    @Override
    public int extraValue() { return 42; }
}
