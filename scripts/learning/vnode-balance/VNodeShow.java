import io.vasanth.gateway.common.shard.*;
import java.util.*;

public class VNodeShow {
    public static void main(String[] args) {
        int tenants = 20_000, trials = 40, shardCount = 4, vnodes = 150;
        double ideal = tenants / (double) shardCount;
        double[] devs = new double[trials];

        for (int t = 0; t < trials; t++) {
            List<ShardId> shards = new ArrayList<>();
            for (int s = 0; s < shardCount; s++) shards.add(ShardId.of("set" + t + "-shard-" + s));
            ConsistentHashRing ring = ConsistentHashRing.of(shards, vnodes);
            Map<String, Integer> counts = new TreeMap<>();
            for (ShardId s : shards) counts.put(s.value(), 0);
            for (int i = 0; i < tenants; i++) counts.merge(ring.route("tenant-" + i).value(), 1, Integer::sum);

            int min = Integer.MAX_VALUE, max = 0;
            for (int c : counts.values()) { min = Math.min(min, c); max = Math.max(max, c); }
            double overload  = max / ideal;
            double underload = ideal / min;
            devs[t] = (Math.max(overload, underload) - 1) * 100;

            if (t < 3) {
                System.out.printf("--- TRIAL %d ---%n", t + 1);
                for (Map.Entry<String, Integer> e : counts.entrySet())
                    System.out.printf("  %-18s %6d tenants%n", e.getKey(), e.getValue());
                System.out.printf("  ideal = %d / %d = %.0f%n", tenants, shardCount, ideal);
                System.out.printf("  max = %d   min = %d%n", max, min);
                System.out.printf("  max/ideal  = %d / %.0f = %.4f%n", max, ideal, overload);
                System.out.printf("  ideal/min  = %.0f / %d = %.4f%n", ideal, min, underload);
                System.out.printf("  bigger of the two = %.4f  ->  (%.4f - 1) x 100 = %+.1f%%%n%n",
                        Math.max(overload, underload), Math.max(overload, underload), devs[t]);
            }
        }

        System.out.println("--- ALL 40 TRIAL DEVIATIONS (%) ---");
        double sum = 0;
        for (int t = 0; t < trials; t++) {
            System.out.printf("%6.1f", devs[t]);
            sum += devs[t];
            if ((t + 1) % 10 == 0) System.out.println();
        }
        System.out.printf("%nsum  = %.1f%n", sum);
        System.out.printf("mean = %.1f / %d = %.1f%%%n", sum, trials, sum / trials);
    }
}
