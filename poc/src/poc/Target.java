package poc;

public class Target {
    public int x;
    public volatile int touch;

    public Target(int x) {
        this.x = x;
    }

    public String hello() {
        return "original";
    }

    public int x() {
        return x;
    }
}
