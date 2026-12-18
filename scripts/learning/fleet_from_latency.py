import math
U, day = 0.70, 2_000_000_000
avg  = day/86_400
peak = avg*4
hit  = 0.696
miss = peak*(1-hit)
distinct_peak = day*0.10/86_400*4

def block(name, lat_ms, conc, conc_what, demand, demand_what, lat_src, per_node, node, note=""):
    tput = conc/(lat_ms/1000)
    units = demand/tput/U
    nodes = math.ceil(units/per_node) if per_node else None
    print(f"{name}")
    print(f"  latency      {lat_ms:>9,.2f} ms per {conc_what:<22s} {lat_src}")
    print(f"  concurrency  {conc:>9,.0f}    per unit")
    print(f"  THROUGHPUT   {tput:>9,.1f} /s  = {conc:,.0f} / {lat_ms/1000:.5f} s   (Little's Law)")
    print(f"  demand       {demand:>9,.0f} /s  {demand_what}")
    print(f"  COUNT        {math.ceil(units):>9,d}    = {demand:,.0f} / {tput:,.1f} / {U}")
    if nodes: print(f"  NODES        {nodes:>9,d}    = {math.ceil(units):,} / {per_node} per {node}")
    if note:  print(f"  {note}")
    print()
    return math.ceil(units), nodes

print(f"DEMAND   {day:,}/day -> {avg:,.0f} rps avg -> x4 peak = {peak:,.0f} rps")
print(f"         Tier-1 misses {miss:,.0f}/s     distinct prompts {distinct_peak:,.0f}/s\n")
print("="*76); print()

gw,gwn = block("1. GATEWAY", 198, 64, "request (p50)", peak, "every request",
    "MEASURED k6", 12.8, "m7i.4xlarge",
    f"theory says {64/0.198:,.0f} rps; MEASURED 271.3 = {271.3/(64/0.198)*100:.0f}% of it (CPU on the hit path)")
gw = math.ceil(peak/271.3/U); gwn = math.ceil(gw/12.8)
print(f"  -> using the MEASURED 271.3 rps rather than the Little's Law ceiling:")
print(f"     COUNT {gw:,} pods   NODES {gwn}\n")
print("="*76); print()

emb,embn = block("2. EMBEDDING", 29.7, 1, "embedding, per core", miss, "one per Tier-1 miss",
    "MEASURED 5 runs x500", 12.8, "c7i.4xlarge", "CPU-bound: one embedding at a time per core")
print("="*76); print()

met,metn = block("3. METERING", 11.8, 1, "event, per partition", peak, "one usage event per request",
    "MEASURED benchmark", 12.8, "node", "concatMap: one record at a time per partition")
aud,audn = block("4. AUDIT", 11.8, 1, "event, per partition", peak, "one audit event per request",
    "ASSUMED = metering", 12.8, "node", "NOT MEASURED - same shape, one insert, no rollup upsert")
idx,idxn = block("5. INDEXER", 11.8, 1, "event, per partition", distinct_peak, "one per distinct prompt",
    "ASSUMED = metering", 12.8, "node", "NOT MEASURED")
print("="*76); print()

print("6. CONTROL-PLANE")
print("  NOT rate-driven. The outbox relay claims 100 rows per 1 s poll = 100 events/s")
print("  per replica, and tenant lifecycle events are a handful per day.")
print("  COUNT 3 pods  -  CHOSEN for availability (one per AZ), not derived from load\n")
print("="*76); print()

red,_ = block("7. REDIS", 0.010, 1, "command (single-threaded)", peak*3,
    "3 ops/request: rate-limit Lua, Tier-1 GET, budget", "ASSUMED 10 us/command", None, None)
mem = day*0.10*0.60/1024/1024
print(f"  second constraint - MEMORY: {mem:,.0f} GiB / 96 GiB usable = {math.ceil(mem/96)} primaries")
print(f"  BINDING = ops/s -> {red} primaries + {red} replicas = {red*2} r7g.4xlarge\n")
print("="*76); print()

print("8. POSTGRESQL - two independent answers, and they disagree by 30x")
hnsw = day*0.10*2.24/1024/1024
print(f"  by RAM:   {hnsw:,.0f} GiB HNSW / 192 GiB usable = {math.ceil(hnsw/192)} shards min -> 4 chosen")
print(f"  by QUERY RATE, with 32 vCPU of concurrency per shard:")
for lat in (100, 50, 20, 10, 5, 2):
    tput = 32/(lat/1000)
    print(f"    at {lat:>3d} ms/search -> {tput:>7,.0f} searches/s/shard -> "
          f"{math.ceil(miss/tput/U):>4d} shards ({math.ceil(miss/tput/U)*3:>4d} nodes)")
print(f"  writes: {distinct_peak:,.0f}/s at ~2 ms, 32 concurrent = 16,000/s per shard - never binding")
print(f"  -> the shard count is UNKNOWN until Tier-2 latency is measured (A38)\n")
print("="*76); print()

produce = 183.1
print("9. KAFKA - disk-bound, not latency-bound")
print(f"  latency      ~20 ms to ack (linger.ms=20) - irrelevant to sizing")
print(f"  per broker   ~100 MiB/s sustained write          ASSUMED")
print(f"  demand       {produce:,.1f} MiB/s produced x RF3 = {produce*3:,.0f} MiB/s")
print(f"  COUNT        {math.ceil(produce*3/100/U)} brokers -> 9 chosen")
parts = met+aud+idx
print(f"  partitions   {met:,}+{aud:,}+{idx:,} = {parts:,} needed; x RF3 = {parts*3:,} replicas"
      f" = {math.ceil(parts*3/9):,}/broker\n")
print("="*76)
total = gwn+embn+metn+audn+idxn+1+red*2+12+9
print(f"\nTOTAL   {gwn} gateway + {embn} embedding + {metn} metering + {audn} audit + {idxn} indexer")
print(f"        + 1 control-plane + {red*2} Redis + 12 Postgres + 9 Kafka = {total} nodes")
print(f"\n(Postgres at 12 assumes the RAM answer. At 100 ms/search it is 132.)")
