MiB = 1024*1024
peak = 92_593          # rps at peak (2e9/day x4 peak factor)
hit  = 0.696           # MEASURED Tier-1 hit ratio
miss = 1 - hit
upstream = peak * miss
distinct = 200_000_000 / 86_400      # 10% distinct prompts/day -> per second

req_kib  = 1.0         # a prompt + JSON + headers
resp_kib = 0.5         # a short answer, from the measured 190-char response
redis_val = 614/1024   # MEASURED bytes per Tier-1 entry
pg_row   = 2.19        # MEASURED KiB per prompt_cache row
kafka_msg = 1.0        # ASSUMED KiB per event

def mibs(rps, kib):  return rps * kib * 1024 / MiB
def gbps(m):         return m * MiB * 8 / 1e9

print(f"peak {peak:,} rps   upstream {upstream:,.0f} rps   distinct {distinct:,.0f}/s\n")

rows = []
rows.append(("clients -> gateway (in)",  mibs(peak, req_kib)))
rows.append(("gateway -> clients (out)", mibs(peak, resp_kib)))
rows.append(("gateway -> vendors (out)", mibs(upstream, req_kib)))
rows.append(("vendors -> gateway (in)",  mibs(upstream, resp_kib)))
# Redis: 1 GET per request, 1 SET per miss, plus the rate-limit script
rows.append(("Redis reads  (1 GET/req)", mibs(peak, redis_val)))
rows.append(("Redis writes (1 SET/miss)", mibs(upstream, redis_val)))
rows.append(("Redis rate-limit script", mibs(peak, 0.1)))
# Postgres Tier 2: a vector search per Tier-1 miss, returning one row
rows.append(("PG reads  (1 row/miss)",  mibs(upstream, pg_row)))
rows.append(("PG writes (distinct only)", mibs(distinct, pg_row)))
# Kafka: usage + audit per request, cache-write per distinct prompt
k_prod = mibs(peak, kafka_msg)*2 + mibs(distinct, kafka_msg)
rows.append(("Kafka produce (2/req + 1/distinct)", k_prod))
rows.append(("Kafka replication (RF3 => x2 more)", k_prod*2))
rows.append(("Kafka consume (3 consumer groups)", k_prod*3))

for name, m in rows:
    print(f"  {name:38s} {m:8.1f} MiB/s   {gbps(m):6.2f} Gbps")

print()
print("PER NODE, against each instance's network limit")
per = [
    ("gateway   m7i.4xlarge", 39, mibs(peak, req_kib+resp_kib) + mibs(upstream, req_kib+resp_kib), 12.5),
    ("Redis     r7g.4xlarge",  4, mibs(peak, redis_val) + mibs(upstream, redis_val) + mibs(peak,0.1), 15.0),
    ("PostgreSQL r7g.8xlarge",12, mibs(upstream, pg_row) + mibs(distinct, pg_row), 15.0),
    ("Kafka     m7i.2xlarge",  9, k_prod*3 + k_prod*2, 12.5),
]
for name, nodes, total, limit in per:
    g = gbps(total/nodes)
    print(f"  {name:24s} {nodes:3d} nodes  {total/nodes:7.1f} MiB/s/node  "
          f"{g:5.2f} of {limit} Gbps  = {100*g/limit:4.1f}%")

print()
print("DAILY EGRESS (the part that costs money)")
day = mibs(peak, resp_kib) * 86_400 / 1024 / 4     # /4: peak is 4x average
print(f"  to clients  ~{day:,.0f} GiB/day")
print(f"  at $0.09/GB ~${day*1.074*0.09:,.0f}/day")
