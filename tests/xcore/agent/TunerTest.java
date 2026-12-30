package xcore.agent;

/** The tuner must find the fastest count, prefer fewer threads when it hardly matters, and respect small CPUs. */
public class TunerTest {
    static int choose(int processors, java.util.function.IntToDoubleFunction ms) {
        Tuner t = new Tuner(processors);
        for (int i = 0; i < 100000; i++) if (t.record((long) (ms.applyAsDouble(t.threads()) * 1e6))) return t.chosen;
        throw new AssertionError("never decided");
    }
    static void expect(int want, int got, String what) { if (want != got) throw new AssertionError(what + ": expected " + want + ", got " + got); }

    public static void main(String[] a) {
        expect(6, choose(12, n -> 12.0 / n), "scales well");
        expect(3, choose(12, n -> n <= 3 ? 12.0 / n : 4.0), "more threads do not help");
        expect(4, choose(12, n -> n == 6 ? 2.95 : 12.0 / n), "small gain is not worth it");
        expect(1, choose(12, n -> 5.0 + n), "threads only cost time");
        expect(2, choose(2, n -> 12.0 / n), "two processors");
        expect(8, choose(32, n -> 12.0 / n), "large CPU");
        Tuner t = new Tuner(12);
        java.util.Random r = new java.util.Random(1);
        boolean done = false;
        for (int i = 0; i < 100000 && !done; i++) done = t.record((long) (12e6 / t.threads() * (1 + r.nextDouble() * 0.2) * (r.nextInt(20) == 0 ? 5 : 1)));
        expect(6, t.chosen, "noisy timings");

        // Two counts that are nearly equal: stay with the first choice.
        Tuner equal = new Tuner(32);
        int changes = 0;
        for (int i = 0; i < 20000; i++) if (equal.record((long) ((equal.threads() == 8 ? 1.9e6 + (i / 1000 % 2) * 0.2e6 : 12e6 / equal.threads()) * (1 + r.nextDouble() * 0.02)))) changes++;
        if (changes != 1) throw new AssertionError("changed " + changes + " times between equal counts");

        // Another program takes the CPU every other moment. Do not settle on a bad count then, and find the best one afterwards.
        Tuner busy = new Tuner(32);
        for (int i = 0; i < 4000; i++) if (busy.record((long) (12e6 / busy.threads() * (r.nextInt(2) == 0 ? 8 : 1) * (1 + r.nextDouble()))))
            throw new AssertionError("decided on uneven timings");
        for (int i = 0; i < 5000; i++) busy.record((long) (12e6 / busy.threads()));
        expect(8, busy.chosen, "after a busy start");

        // But if it never gets better, decide with what there is.
        Tuner always = new Tuner(32);
        for (int i = 0; i < 9000; i++) always.record((long) (12e6 / always.threads() * (r.nextInt(2) == 0 ? 8 : 1)));
        if (always.decisions == 0) throw new AssertionError("never decides on a busy computer");

        // A bad first choice is corrected in the next round, not one step at a time.
        Tuner slow = new Tuner(32);
        for (int i = 0; i < 500; i++) slow.record((long) (5e6 + slow.threads() * 1e6));
        expect(1, slow.chosen, "slow start");
        for (int i = 0; i < 1200; i++) slow.record((long) (12e6 / slow.threads()));
        expect(8, slow.chosen, "after a slow start");
        System.out.println("TunerTest passed");
    }
}
