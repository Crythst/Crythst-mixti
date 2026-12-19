package poc.shapes;

import poc.Extra;

public class AllIntShapeIntShadow extends AllIntShape implements Extra {
    public int $id;

    @Override
    public String hello() { return "patched"; }

    @Override
    public String extra() { return "extra"; }

    @Override
    public int extraValue() { return 42; }
}
