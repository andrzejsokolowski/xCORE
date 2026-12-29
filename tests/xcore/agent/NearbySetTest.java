package xcore.agent;

import java.util.*;

/** Must hold the same objects in the same order as the LinkedHashSet it replaces. */
public class NearbySetTest {
    public static void main(String[] a) {
        Random r = new Random(1);
        Object[] pool = new Object[3000];
        for (int i = 0; i < pool.length; i++) pool[i] = new Object();
        for (int round = 0; round < 3000; round++) {
            NearbySet[] mine = {new NearbySet(), new NearbySet()};
            List<Set<Object>> theirs = List.of(new LinkedHashSet<>(), new LinkedHashSet<>());
            int limit = round % 100 == 0 ? pool.length : 1 + r.nextInt(200);
            for (int cell = r.nextInt(8); cell >= 0; cell--) {
                List<Object> l = new ArrayList<>();
                for (int i = r.nextInt(limit); i > 0; i--) l.add(pool[r.nextInt(limit)]);
                int which = r.nextInt(2); // two sets filled in turn on one thread
                if (mine[which].addAll(l) != theirs.get(which).addAll(l)) throw new AssertionError("addAll result");
            }
            for (int i = 0; i < 2; i++) if (!new ArrayList<>(mine[i]).equals(new ArrayList<>(theirs.get(i)))) throw new AssertionError("round " + round);
        }
        System.out.println("NearbySetTest passed");
    }
}
