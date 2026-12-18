import io.vasanth.gateway.common.shard.*;
import java.util.*;

public class VNodeCost {
    public static void main(String[] args) {
        int shardCount = 16;
        List<ShardId> shards = new ArrayList<>();
        for (int s = 0; s < shardCount; s++) shards.add(ShardId.of("shard-" + s));
        System.out.printf("%d shards%n%n%-8s %-10s %-16s %-16s%n",
                shardCount, "vnodes", "ringSize", "build (us)", "route (ns)");
        for (int vnodes : new int[] {1, 150, 500, 2000}) {
            // warm up
            for (int i = 0; i < 200; i++) ConsistentHashRing.of(shards, vnodes).route("x");
            long t0 = System.nanoTime();
            ConsistentHashRing ring = null;
            int builds = 500;
            for (int i = 0; i < builds; i++) ring = ConsistentHashRing.of(shards, vnodes);
            long buildNs = (System.nanoTime() - t0) / builds;

            int lookups = 1_000_000;
            long t1 = System.nanoTime();
            int sink = 0;
            for (int i = 0; i < lookups; i++) sink += ring.route("tenant-" + i).value().length();
            long routeNs = (System.nanoTime() - t1) / lookups;

            System.out.printf("%-8d %-10d %-16s %-16s  (sink %d)%n", vnodes, ring.ringSize(),
                    String.format("%.1f", buildNs / 1000.0), String.valueOf(routeNs), sink);
        }
    }
}
