package poc.stage3;

public class Stage3Target {
    public int x;
    public long y;
    public Object token;
    public byte b;
    public short s;
    public float f;
    public double d;
    public boolean flag;
    public int tag;

    public Stage3Target() {
    }

    public String hello() {
        return "old";
    }

    public String inFlightBehavior() {
        Stage3Gate.awaitRelease();
        return "old";
    }

    public synchronized String syncHello() {
        return "old-sync";
    }
}
