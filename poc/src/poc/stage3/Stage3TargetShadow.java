package poc.stage3;

import poc.Extra;

/** No-field Shadow: loaded-class schema mode only swaps klass, adds no instance fields. */
public class Stage3TargetShadow extends Stage3Target implements Extra {
    @Override
    public String hello() {
        return "new";
    }

    @Override
    public String inFlightBehavior() {
        return "new";
    }

    @Override
    public synchronized String syncHello() {
        return "new-sync";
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
