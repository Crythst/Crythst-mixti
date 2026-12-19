package poc.shapes;

import poc.Extra;

public class McLikeANoFieldShadow extends McLikeA2 implements Extra {
    @Override
    public String hello() { return "patched"; }

    @Override
    public String extra() { return "extra"; }

    @Override
    public int extraValue() { return 42; }
}
