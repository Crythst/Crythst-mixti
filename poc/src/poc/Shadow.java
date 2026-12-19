package poc;

public class Shadow extends Target implements Extra {
    public Shadow(int x) {
        super(x);
    }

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
