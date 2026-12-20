package ru.moonlightproject.dev;

public final class NestedTickTimeTest {
    public static void main(String[] args) {
        NestedTickTime time = new NestedTickTime();
        time.begin();
        time.begin();
        time.begin();
        check(time.end(10), 10);
        check(time.end(30), 20);
        time.begin();
        check(time.end(40), 40);
        check(time.end(100), 30);
        time.begin();
        check(time.end(50), 50);
        time.begin();
        time.begin();
        check(time.end(60), 60);
        check(time.end(55), 0);
        System.out.println("Observable exclusive timing tests passed.");
    }

    private static void check(long actual, long expected) {
        if (actual != expected) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
