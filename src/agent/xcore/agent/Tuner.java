package xcore.agent;

import java.util.*;

/**
 * Picks the thread count by timing. Consecutive passes do nearly the same work, so each candidate gets every n-th pass
 * and the medians are compared. More threads must earn their place: the smallest count within 7% of the best one wins.
 * Later rounds only change it for a clear gain, so that it does not go back and forth between two equal counts.
 * While the times jump around, because something else keeps the computer busy, the decision is put off a few times.
 */
final class Tuner {
    static final int WARMUP = 300, ROUNDS = 24, AGAIN = 900, RETUNE = 3000, PATIENCE = 4;
    static final double MARGIN = 1.07, CLEAR = 1.15, STEADY = 2;

    final int[] steps;
    int chosen, wait = WARMUP, turn;
    int[] trial;
    long[][] times;
    int decisions, uneven;
    double serialMs, chosenMs;

    Tuner(int processors) {
        // Leave room for rendering, sound and the system. On most CPUs half the logical processors is the number of cores.
        int max = processors <= 4 ? processors : Math.min(8, Math.max(4, processors / 2));
        steps = java.util.stream.IntStream.of(1, 2, 3, 4, 6, 8).filter(n -> n <= max).toArray();
        chosen = Math.min(4, steps[steps.length - 1]);
    }

    /** Threads to use for the next pass. */
    int threads() { return trial == null ? chosen : trial[(turn + turn / trial.length) % trial.length]; }

    /** Reports a pass that had enough ships to be worth measuring. Returns true when a decision was made. */
    boolean record(long nanos) {
        if (trial == null) {
            if (--wait > 0) return false;
            trial = candidates();
            times = new long[trial.length][ROUNDS];
            turn = 0;
            return false;
        }
        times[(turn + turn / trial.length) % trial.length][turn / trial.length] = nanos;
        if (++turn < trial.length * ROUNDS) return false;
        double[] ms = new double[trial.length];
        double best = Double.MAX_VALUE;
        double[] spread = new double[trial.length];
        for (int i = 0; i < trial.length; i++) { Arrays.sort(times[i]); ms[i] = times[i][ROUNDS / 2] / 1e6; best = Math.min(best, ms[i]);
            spread[i] = (double) times[i][ROUNDS * 3 / 4] / Math.max(1, times[i][ROUNDS / 4]);
        }
        Arrays.sort(spread);
        double jumps = spread[spread.length / 2];
        if (jumps > STEADY && ++uneven <= PATIENCE) {
            System.out.printf(Locale.ROOT, "XCORE timing: too uneven (%.1f), staying at %d%n", jumps, chosen);
            trial = null; wait = AGAIN;
            return false;
        }
        uneven = 0;
        int before = chosen;
        int at = Arrays.binarySearch(trial, chosen);
        if (decisions == 0 || at < 0 || ms[at] > best * CLEAR) for (at = 0; ms[at] > best * MARGIN; ) at++;
        chosen = trial[at]; chosenMs = ms[at];
        serialMs = trial[0] == 1 ? ms[0] : 0;
        StringBuilder s = new StringBuilder("XCORE timing:");
        for (int i = 0; i < trial.length; i++) s.append(String.format(Locale.ROOT, " %d=%.2fms", trial[i], ms[i]));
        System.out.println(s.append(String.format(Locale.ROOT, " (uneven %.1f) -> ", jumps)).append(chosen));
        // The first battle starts slowly, with Java still compiling and the fleets far apart. Look again soon.
        trial = null; wait = ++decisions < 3 ? AGAIN : RETUNE;
        return decisions == 1 || chosen != before;
    }

    /** All of them, but later on without the slow single thread unless it could win. */
    int[] candidates() { return decisions == 0 || chosen <= 2 ? steps.clone() : Arrays.copyOfRange(steps, 1, steps.length); }
}
