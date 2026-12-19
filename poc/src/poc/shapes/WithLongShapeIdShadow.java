package poc.shapes;

import poc.Extra;

public class WithLongShapeIdShadow extends WithLongShape implements Extra {
    public int $id;

    @Override
    public String hello() { return "patched"; }

    @Override
    public String extra() { return "extra"; }

    @Override
    public int extraValue() { return 42; }
}
