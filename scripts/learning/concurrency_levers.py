import math
U=0.70; peak=2_000_000_000/86_400*4; miss=peak*0.304; distinct=2_000_000_000*0.10/86_400*4
lat=0.0118   # MEASURED seconds per event

print("METERING / AUDIT - raising concurrency, three independent levers\n")
print(f"{'design':44s} {'/stream':>9s} {'streams':>9s} {'nodes':>7s}")
print("-"*74)
for name, conc, batch in [
        ("as built: concatMap, 1 record at a time", 1, 1),
        ("flatMap concurrency 4 inside a partition", 4, 1),
        ("flatMap concurrency 16", 16, 1),
        ("flatMap concurrency 64", 64, 1),
        ("batch x100, still sequential", 1, 100),
        ("batch x100 + concurrency 4", 4, 100),
        ("batch x100 + concurrency 16", 16, 100)]:
    tput = conc*batch/lat
    streams = math.ceil(peak/tput/U)
    print(f"{name:44s} {tput:>9,.0f} {streams:>9,d} {math.ceil(streams/12.8):>7,d}")

print("\n\nINDEXER - its per-event work is NOT metering's\n")
print("one event = INSERT a prompt_cache row (2.19 KiB incl. a 1,536-byte vector)")
print("            + an HNSW index insertion, which is a graph traversal plus link updates")
print()
for lat_ms, label in [(11.8,"if identical to metering (optimistic)"),
                      (20,"plausible: insert + HNSW link update"),
                      (50,"HNSW insert at ef_construction=64"),
                      (100,"pessimistic")]:
    t = 1/(lat_ms/1000)
    s = math.ceil(distinct/t/U)
    print(f"  {lat_ms:>5.1f} ms/event -> {t:>6,.1f}/s per stream -> {s:>5,d} streams "
          f"-> {math.ceil(s/12.8):>4,d} nodes   ({label})")
print()
print(f"  with batch x100 at 50 ms/batch: {100/0.05:,.0f}/s -> "
      f"{math.ceil(distinct/(100/0.05)/U)} streams -> 1 node")
print(f"\n  storage growth: {distinct:,.0f}/s x 2.19 KiB = "
      f"{distinct*2.19/1024:,.1f} MiB/s = {distinct*2.19/1024/1024*86_400/4:,.0f} GiB/day")

print("\n\nCONTROL-PLANE - the load nobody derived is the RECONCILE\n")
for tenants in (1_000, 100_000, 1_000_000, 10_000_000):
    ops_needed = tenants*2/60          # quota + api key, every 60 s
    seq_max = 60/0.0002                # sequential concatMap at 0.2 ms per Redis round trip
    cycles = tenants*2/seq_max
    print(f"  {tenants:>12,} tenants -> {ops_needed:>9,.0f} Redis ops/s needed; "
          f"one replica can do {seq_max/60:>7,.0f}/s sequentially -> "
          f"{'OK' if cycles<=1 else f'{cycles:.1f}x OVER its 60 s window'}")
print(f"\n  the ceiling: 60 s / 0.2 ms = {60/0.0002:,.0f} sequential ops per cycle")
print(f"               / 2 ops per tenant = {60/0.0002/2:,.0f} tenants per replica")

print("\n\nREDIS - concurrency 1 is per EXECUTION THREAD, and there are three ways past it\n")
ops = peak*3
for name, tput in [("as modelled: 1 command at a time, 10 us", 100_000),
                   ("io-threads 4 (network off the main thread)", 200_000),
                   ("pipelined x8 (one round trip, 8 commands)", 500_000),
                   ("pipelined + io-threads", 800_000)]:
    print(f"  {name:44s} {tput:>9,}/s -> {math.ceil(ops/tput/U):>2d} primaries "
          f"-> {math.ceil(ops/tput/U)*2:>2d} nodes")
print(f"\n  and the demand itself is reducible: {ops:,.0f}/s is 3 round trips per request.")
print(f"  Fold the budget read into the rate-limit Lua script -> 2 ops -> {peak*2:,.0f}/s"
      f" -> {math.ceil(peak*2/100_000/U)} primaries")

print("\n\nPOSTGRES 100 ms -> 320/s -> 126 shards, step by step\n")
vcpu, lat_s = 32, 0.100
print(f"  step 1  one HNSW search is CPU-bound in RAM, so it occupies ONE core")
print(f"          for its whole duration -> concurrency = cores = {vcpu}")
print(f"  step 2  throughput per shard = {vcpu} cores / {lat_s} s = {vcpu/lat_s:,.0f} searches/s")
print(f"  step 3  demand = every Tier-1 miss tries Tier 2 = {miss:,.0f} searches/s")
print(f"  step 4  shards = {miss:,.0f} / {vcpu/lat_s:,.0f} = {miss/(vcpu/lat_s):,.1f}")
print(f"  step 5  / {U} utilisation = {math.ceil(miss/(vcpu/lat_s)/U):,d} shards")
print(f"  step 6  x3 (primary + 2 replicas) = {math.ceil(miss/(vcpu/lat_s)/U)*3:,d} nodes")
print()
print(f"  SANITY: {math.ceil(miss/(vcpu/lat_s)/U)*3:,d} Postgres nodes for a CACHE is absurd.")
print(f"  So one of these is false: 100 ms is wrong, or every miss should try Tier 2.")
for frac in (1.0, 0.5, 0.25, 0.1):
    d = miss*frac
    print(f"    if only {frac*100:>5.1f}% of misses try Tier 2: {d:>7,.0f}/s -> "
          f"{math.ceil(d/(vcpu/lat_s)/U):>4,d} shards ({math.ceil(d/(vcpu/lat_s)/U)*3:>4,d} nodes)")
