import io.vasanth.gateway.common.shard.*;
import java.util.*;

public class VNodeDemo {
    public static void main(String[] args) {
        List<ShardId> shards = List.of(
                ShardId.of("shard-0"), ShardId.of("shard-1"),
                ShardId.of("shard-2"), ShardId.of("shard-3"));
        int tenants = 100_000;

        for (int vnodes : new int[] {1, 5, 20, 50, 100, 150, 300}) {
            ConsistentHashRing ring = ConsistentHashRing.of(shards, vnodes);
            Map<String, Integer> counts = new TreeMap<>();
            for (ShardId s : shards) counts.put(s.value(), 0);
            for (int i = 0; i < tenants; i++) {
                String tenant = "tenant-" + i;
                counts.merge(ring.route(tenant).value(), 1, Integer::sum);
            }
            double ideal = tenants / (double) shards.size();
            int min = Integer.MAX_VALUE, max = 0;
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                min = Math.min(min, e.getValue());
                max = Math.max(max, e.getValue());
                sb.append(String.format("%6.2f%%  ", 100.0 * e.getValue() / tenants));
            }
            double worst = Math.max(max / ideal, ideal / min);
            System.out.printf("vnodes=%4d  ringSize=%5d  %s  worst deviation %+.1f%%%n",
                    vnodes, ring.ringSize(), sb.toString().trim(), (worst - 1) * 100);
        }
    }
}
