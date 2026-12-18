import io.vasanth.gateway.common.shard.*;
import java.util.*;

public class VNodeTrend {
    public static void main(String[] args) {
        int tenants = 20_000, trials = 40, shardCount = 4;
        System.out.printf("%d shards, %d tenants, averaged over %d independent shard-name sets%n%n",
                shardCount, tenants, trials);
        System.out.printf("%-8s %-10s %-14s %-14s%n",
                "vnodes", "ringSize", "mean worst dev", "max worst dev");
        for (int vnodes : new int[] {1, 2, 5, 10, 20, 50, 100, 150, 200, 300, 500}) {
            double sum = 0, worstEver = 0;
            for (int t = 0; t < trials; t++) {
                List<ShardId> shards = new ArrayList<>();
                for (int s = 0; s < shardCount; s++) shards.add(ShardId.of("set" + t + "-shard-" + s));
                ConsistentHashRing ring = ConsistentHashRing.of(shards, vnodes);
                Map<String, Integer> counts = new HashMap<>();
                for (ShardId s : shards) counts.put(s.value(), 0);
                for (int i = 0; i < tenants; i++) counts.merge(ring.route("tenant-" + i).value(), 1, Integer::sum);
                double ideal = tenants / (double) shardCount;
                int min = Integer.MAX_VALUE, max = 0;
                for (int c : counts.values()) { min = Math.min(min, c); max = Math.max(max, c); }
                double dev = (Math.max(max / ideal, ideal / Math.max(min, 1)) - 1) * 100;
                sum += dev;
                worstEver = Math.max(worstEver, dev);
            }
            System.out.printf("%-8d %-10d %-14s %-14s%n", vnodes, vnodes * shardCount,
                    String.format("%+.1f%%", sum / trials), String.format("%+.1f%%", worstEver));
        }
    }
}
