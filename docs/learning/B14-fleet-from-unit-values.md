# B14 — Every tier derived from a unit value

`B10` sizes the gateway from a measurement and then states the other eight tiers
as answers. This document derives **all nine** the same way: one unit value, one
demand figure, one division.

Doing that disagreed with `B10` in **six** places, and with things said in
conversation in three more. Every disagreement is recorded here with its cause,
because the pattern in them is more useful than any individual number.

---

## The one formula

```
throughput = concurrency / latency                 (Little's Law)
count      = demand / throughput / utilisation
```

`utilisation` is **0.70** everywhere. It is a **CHOSEN** policy, not a
measurement: a fleet sized to 100% of peak has no headroom for a node failure
or a traffic spike.

## The demand, once

```
2,000,000,000 requests/day
/ 86,400 s                       =  23,148 rps average
x 4 peak-to-average   ASSUMED    =  92,593 rps PEAK
x (1 - 0.696) MEASURED hit ratio =  28,148 rps of Tier-1 misses
x 10%  distinct prompts ASSUMED  =   9,259 /s distinct, at peak
```

The 10% is the largest remaining assumption in the project and **cannot be
measured without real customer traffic** - how often people repeat themselves is
a property of their workload, not of this code.

---

## 1. Gateway

```
latency        198.00 ms per request (p50)     MEASURED  k6
concurrency        64 in flight per pod        MEASURED  the 64/90 cliff
THROUGHPUT      323.2 /s  = 64 / 0.198
```

Three numbers agree, which is why this one is trustworthy:

```
Little's Law predicts     323 rps
k6 measured               271.3 rps      = 84% of theory; the gap is CPU on the hit path
the hit ratio predicts    0.696 x 4 ms + 0.304 x 650 ms  ~=  200 ms   vs 198 measured
```

```
COUNT   92,593 / 271.3 / 0.70  =  488 pods
NODES   488 / 12.8             =   39  m7i.4xlarge
```

Using the measured 271.3 rather than the Little's Law ceiling, deliberately: the
ceiling ignores CPU, and the measurement does not.

## 2. Embedding

```
latency         29.70 ms per embedding, per core   MEASURED  5 runs x 500
concurrency          1 - an ONNX inference on one core IS one core
THROUGHPUT        33.7 /s
demand        28,148 /s  one embedding per Tier-1 miss
COUNT          1,195 vCPU      NODES  94  c7i.4xlarge
```

Concurrency is 1, not 16, which is why this is the only tier whose node count
tracks its vCPU count exactly.

## 3. Metering

```
latency         11.80 ms per event, per partition  MEASURED  benchmark
concurrency          1 - concatMap: one record at a time per partition
THROUGHPUT        84.7 /s
demand        92,593 /s  one usage event per request
COUNT          1,557 partition streams     NODES  122
```

## 4. Audit - same arithmetic, **not measured**

```
latency         11.80 ms  ASSUMED = metering
demand        92,593 /s  one audit event per request
COUNT          1,557 streams            NODES  122
```

Audit does one insert and no rollup upsert, so it is probably **faster** than
metering, which would make 1,557 pessimistic. Unmeasured either way.

## 5. Indexer - and its work is NOT metering's

One event = parse, insert a 2.19 KiB row, **and an HNSW index insertion**: a
graph search from the top layer down, 16 neighbours chosen, then ~32 link
updates on those neighbours with pruning. `B9` chose that cost deliberately
("more memory and slower inserts") and put it in this service so nobody waits
for it.

```
demand         9,259 /s  one per distinct prompt, AT PEAK

 11.8 ms/event ->  84.7/s ->   157 streams ->  13 nodes   (if = metering, optimistic)
 20.0 ms       ->  50.0/s ->   265 streams ->  21 nodes
 50.0 ms       ->  20.0/s ->   662 streams ->  52 nodes   (HNSW at ef_construction=64)
100.0 ms       ->  10.0/s -> 1,323 streams -> 104 nodes
```

**13 to 104 nodes is the honest range**, and it is wide because the input is
missing. Cheapest fix available: run `ConsumerThroughputBenchmarkIT`'s method
against the indexer.

> **DISAGREEMENT 1.** `B10` sizes the indexer on **2,315/s - the average** - while
> every other tier is sized at peak. Its 6 pods is therefore wrong twice: the
> wrong rate, and a per-pod figure that was never measured. On the average alone
> the honest figure is 40 streams, not 6.

### The constraint that may actually bind

24-hour TTL means steady state: whatever goes in comes out.

```
table  2,315/s x 2.19 KiB x 86,400  =  418 GiB written per day
index  2,315/s x 2.24 KiB x 86,400  =  427 GiB written per day
                                       845 GiB/day of churn, in AND out
```

Deleting a row does not remove its node from an HNSW graph - the entry is marked
and reclaimed by `VACUUM`. So this tier **continuously vacuums a 427 GiB index**,
and that work is in no plan. If vacuum falls behind, the index grows past RAM,
spills to disk, and every search hop becomes a disk seek.

## 6. Control-plane - three workloads, and the third is the sizing input

```
A. provisioning API     scales with NEW TENANTS PER DAY
B. the outbox relay     scales with TENANT CHANGE EVENTS
C. the reconcile loops  scales with TOTAL TENANTS        <- the one that matters
```

**A** - at 10,000 signups/day: `10,000 / 86,400 = 0.116 requests/s`. Never binds.

**B** - `BATCH_SIZE = 100` every `fixedDelay = 1s` = **100 events/s per replica**,
against a demand of ~0.35/s. 285x headroom, and it scales horizontally for free
because `FOR UPDATE SKIP LOCKED` gives each replica a disjoint batch.

**C** - two loops, each every 60 s, each touching **every tenant**, each
`concatMap` so one Redis round trip at a time:

```
one sequential Redis round trip   ~0.2 ms   ASSUMED
ops one loop fits in 60 s         60 / 0.0002  =  300,000

quota loop  1 op per active tenant  -> ceiling  300,000 tenants
key loop    1 op per live key       -> ceiling  300,000 keys
at ~1.5 keys/tenant                 -> ceiling  200,000 tenants
```

```
      1,000 tenants: quota   0.3% of the window, keys   0.5%  ->  fine
     50,000 tenants: quota  16.7%,               keys  25.0%  ->  fine
    200,000 tenants: quota  66.7%,               keys 100.0%  ->  at the edge
  1,000,000 tenants: quota 333.3%,               keys 500.0%  ->  5x OVER
```

> **DISAGREEMENT 2, and it is not a pod count.** There is a **tenant ceiling of
> ~200,000** that nobody had written down, and the obvious lever makes it worse:
> every replica reconciles every tenant, so three pods do the same work three
> times and produce 3x the Redis load for zero extra capacity. At 300,000
> tenants: 37,500 ops/s of which 25,000 are duplicate.

The failure is silent until it matters. The key index has a 24-hour TTL, so a
slow reconcile is invisible - right up to the moment Redis restarts, when the
reconcile is also the recovery path, and 1.5 million keys at 5,000/s is **five
minutes of authentication outage**.

The fix is to shard the reconcile by tenant hash, exactly as the relay already
shards its work - not to add pods. Cheaper alternatives: pipeline the Redis
writes (ceiling x100), or raise the interval (ceiling x5, slower recovery).

```
COUNT   3 pods   CHOSEN for availability, one per AZ - valid to ~200,000 tenants
```

## 7. Redis - and the binding constraint is not memory

Operations per request, **counted from the code** rather than remembered:

```
budget OFF (the shipped default)
  auth        GET apikey:<hash>              1.000   every request, NO local cache
  rate limit  EVALSHA token_bucket.lua       1.000   every request
  Tier 1      GET {tenant:x}:c1:<hash>       1.000   every request
  Tier 1      SET on a miss                  0.304   only on a miss
                                             -----
                                             3.304 ops per request
```

```
92,593 x 3.304                  =  305,926 ops/s at peak
one instance, 10 us/command     =  100,000 ops/s        ASSUMED, never measured
305,926 / 100,000 / 0.70        =  5 primaries
memory: 200M entries x 0.60 KiB =  114 GiB / 96 usable  =  2 primaries
                                   -------------------------------------
                                   ops/s BINDS -> 5 primaries + 5 replicas = 10 nodes
```

> **DISAGREEMENT 3.** The measured 0.60 KiB/entry was reported as "halving the
> Redis fleet from 8 to 4". It halved **memory**, which was never the binding
> constraint. The measurement improved a number that was not deciding anything.

> **DISAGREEMENT 4.** A later answer said 4 primaries / 8 nodes using "3 ops per
> request" - it had **missed the authentication GET**, which happens on every
> request with no local cache in front of it. Counted properly: 3.304 ops,
> 5 primaries, 10 nodes.

### The flag that nearly doubles the tier

```
budget ON adds 2 reads + 1 write     =  6.304 ops/request
92,593 x 6.304                       =  583,704 ops/s
                                     =  9 primaries -> 18 nodes
```

**One feature flag takes Redis from 10 nodes to 18**, and that cost appears
nowhere in the plan.

### Why concurrency 1 is right, and the three ways past it

Redis executes commands on **one thread** - which is exactly what makes every
command atomic and the rate-limit Lua script safe without locks.

```
as modelled, 1 command at a time        100,000/s  ->  5 primaries
io-threads 4 (network off the main thread)  200,000/s  ->  3 primaries
pipelined x8 (one round trip, 8 commands)   500,000/s  ->  1 primary
```

And the cheapest lever is removing operations rather than tuning the server:

```
3.304 ops/request  ->  305,926/s  ->  5 primaries
2.304              ->  213,333/s  ->  4 primaries   fold the budget read into the
                                                     rate-limit script (same slot)
1.304              ->  120,741/s  ->  2 primaries   ...and cache auth in-process
                                                     for 30 s - at the cost of a
                                                     revoked key working that long
```

Pipelining is capped by slots: `apikey:<hash>` is global while
`{tenant:x}:rl` and `{tenant:x}:c1:...` share a hash tag, so 3 round trips
become 2, not 1.

### Why replicas at all

Not for throughput - nothing reads from them. Redis is a **cache** for three
things and a **system of record** for one: lose a primary and every tenant on
that shard cannot authenticate, because authentication fails closed. The
replicas exist for that fourth thing.

## 8. PostgreSQL - two answers, 30x apart

```
by RAM         427 GiB HNSW / 192 GiB usable  =  3 shards min -> 4 chosen
```

```
by QUERY RATE, 32 vCPU of concurrency per shard, 28,148 searches/s:
  100 ms/search  ->    320 /s per shard  ->  126 shards  (378 nodes)
   50 ms         ->    640 /s            ->   63 shards  (189 nodes)
   20 ms         ->  1,600 /s            ->   26 shards  ( 78 nodes)
   10 ms         ->  3,200 /s            ->   13 shards  ( 39 nodes)
    5 ms         ->  6,400 /s            ->    7 shards  ( 21 nodes)
    2 ms         -> 16,000 /s            ->    3 shards  (  9 nodes)
```

Step by step, because the shape of this calculation matters:

```
STEP 1  an HNSW search walks a graph in RAM - CPU-bound, no I/O wait
        so one search occupies ONE core for its duration -> concurrency = 32
STEP 2  throughput per shard = 32 / 0.100 s = 320 searches/s
STEP 3  demand = every Tier-1 miss attempts Tier 2 = 28,148/s
STEP 4  28,148 / 320 = 88.0 shards
STEP 5  / 0.70 = 126 shards
STEP 6  x3 (primary + 2 replicas) = 378 nodes
```

Writes never bind: `9,259/s at ~2 ms x 32 concurrent = 16,000/s per shard`.

> **DISAGREEMENT 5.** The shard count is RAM-derived and the **query rate was
> never checked**. 378 Postgres nodes to run a cache is absurd, and when
> arithmetic produces an absurd answer one of the inputs is false. Two
> candidates: the ~100 ms is wrong (it came from 115-295 ms over **500 rows** on
> a swapping laptop, and was explicitly discarded as untrustworthy), or not every
> miss should attempt Tier 2 - which is already half-true, since Tier 2 is skipped
> for non-deterministic sampling, for tool definitions and for prompts over 1,000
> code points, and **nobody has measured what fraction of misses actually reach
> the vector search.**

```
if 100% of misses try Tier 2  ->  126 shards (378 nodes)
if  50%                       ->   63 shards (189 nodes)
if  25%                       ->   32 shards ( 96 nodes)
if  10%                       ->   13 shards ( 39 nodes)
```

The shard count is **unknown** until Tier-2 latency is measured. That is `A38`,
and it is now the highest-value measurement left in the project.

## 9. Kafka - disk-bound, and the message sizes were wrong

`B10` assumed **1 KiB per Kafka message**. Computed from the actual records:

```
UsageEvent   {"v":1,"rid":"7f3b2c81-...","tid":"acme","model":"gpt-4o-mini",
              "tier":"upstream","prov":"openai","pt":120,"ct":180,"ms":842,
              "at":"2026-12-04T09:14:22.137Z"}
             180 bytes = 0.176 KiB      assumed 1.000  ->  5.7x overstated

AuditEvent   194 bytes = 0.189 KiB      assumed 1.000  ->  5.3x overstated

CacheWriteEvent  4,418 bytes = 4.31 KiB assumed 1.000  ->  4.3x UNDERSTATED
```

The usage and audit events are small because the wire names are abbreviated -
`"pt"` not `"promptTokens"` - and they contain no text at all. The cache-write
event is large because it carries the 384-number vector **as decimal text**:

```
the raw floats                    384 x 4  =  1,536 bytes
Float.toString each, comma-joined          =  3,841 bytes     2.5x inflation
```

```
topic                      msgs/s     KiB      MiB/s
gateway.usage.v1           92,593   0.176      15.9
gateway.audit.v1           92,593   0.189      17.1
gateway.cache-write.v1      9,259   4.314      39.0
                                              -----
TOTAL at peak                                  72.0 MiB/s
```

**The topic with 10x fewer messages is the largest by bytes.**

```
72.0 MiB/s x RF3        =  216.1 MiB/s of disk writes
216.1 / 100 / 0.70      =  3.09  ->  4 brokers
```

> **DISAGREEMENT 6.** `B10` says 9 brokers from 208 MiB/s. Counted properly it is
> **4**, and at 4 the RF3 durability floor of 3 is within touching distance -
> **Kafka stops being sized by load and becomes sized by how many copies of each
> message you want.**

### Storage, which must use the average rate

```
average produce  18.0 MiB/s      (peak was 72.0 - traffic is not at peak all day)
x RF3            54.0 MiB/s
x 86,400 s    4,668,045 MiB  =  4,559 GiB  =  4.5 TiB
```

Those three figures are one quantity in three units, not a sum.

```
B10 says 51.4 TiB, from 208 MiB/s x RF3 x 86,400
  4x too high - it used the PEAK rate for a whole day
  3x too high - it used 1 KiB messages
  ------------------------------------------------
  12x overstated
```

> **Throughput is sized at the peak. Storage is sized at the average.** A disk
> fills at the average rate; a disk's write bandwidth must survive the peak.
> Using one rate for both is a category error.

### The constraint nobody had derived - partitions

```
one record at a time  1,557 + 1,557 + 156  =  3,270 partitions
                      x RF3                =  9,810 replicas  ->  2,453/broker
batched x100             16 +    16 +   2  =     34 partitions
                      x RF3                =    102 replicas  ->     26/broker
```

2,453 partition replicas per broker is genuinely uncomfortable - slow leader
elections, minutes-long rebalances, large metadata. 26 is nothing.

And **partitions must be chosen before the first message is published**: the
partition is `hash(tenant_id) % partition_count`, so changing the count rehashes
every tenant, breaks per-tenant ordering across the boundary and splits each
tenant's history. It is the modulo problem from `R7` in a system that cannot
swap in consistent hashing.

### Reads are usually free, and that is why lag is the alert

```
a CAUGHT-UP consumer reads messages written seconds ago -> still in the page
    cache -> the read never touches disk
a LAGGING consumer reads from an hour ago -> a real disk read -> the disk now
    serves writes AND reads -> throughput drops -> it falls further behind
```

Consumer lag is self-reinforcing, which is why it matters far more than broker
CPU - and the measured consumer rate (85/s against a demand of 92,593/s) means
metering **would** lag, loading Kafka's disks in a way the sizing excludes.

### Latency is irrelevant here

`linger.ms = 20` plus `acks=all` is perhaps 25-40 ms per publish. On the
gateway's 2 ms budget that would be fatal, except publishing happens **after**
the response is assembled, fire and forget. Nobody waits, so the 20 ms of
batching is free throughput.

---

## The fleet

```
tier            count          unit value                  label
-----------------------------------------------------------------------------
gateway          39 nodes      271.3 rps/pod               MEASURED
embedding        94 nodes      29.7 ms/embedding           MEASURED
metering        122 nodes      85 events/s/stream          MEASURED
audit           122 nodes      85 events/s/stream          assumed = metering
indexer          13 nodes      85 events/s/stream          assumed = metering
control-plane     1 node       availability                CHOSEN
Redis            10 nodes      100,000 ops/s               ASSUMED
PostgreSQL       12 nodes      192 GiB usable RAM          RAM-derived; query
                                                           rate says 126 shards
Kafka             4 nodes      100 MiB/s/broker            ASSUMED
                ---------
                417 nodes as built
                165 nodes with batched consumer writes
```

## The single largest lever in the plan

```
one record at a time   metering 122 + audit 122 + indexer 13  =  257 nodes
batched x100           metering   2 + audit   2 + indexer  1  =    5 nodes
                                                                 ---------
                                                                 252 nodes
```

Bigger than the embedding measurement that doubled the fleet, and bigger than
every other optimisation combined. **It is a `bufferTimeout` and a multi-row
insert**, and ordering survives because the buffer is ordered.

### How batching reduces nodes, both ways

```
ONE BY ONE                                BATCHED x100
1 round trip per event    11.8 ms         1 round trip per 100 events   11.8 ms
1 / 0.0118   =     85 /s                  100 / 0.0118   =  8,475 /s
92,593 / 85  =  1,089 workers             92,593 / 8,475 =     10.9 workers
/ 0.70       =  1,557                     / 0.70         =     15.6  -> 16
/ 12.8       =    122 nodes               / 12.8         =      1.25 -> 2 nodes
```

The 11.8 ms is almost entirely network and disk wait. **You pay it once whether
you carry 1 row or 100** - the batch eliminates the walking, not the writing.

What it costs: up to 50 ms of latency per event (irrelevant for billing), and a
crash loses an in-flight batch rather than one event (safe - Kafka redelivers and
the writes are idempotent).

---

## Four words that all mean "how many"

```
PARTITIONS         how the topic is cut into independent lanes      3,270
PARTITION REPLICAS copies of each, for durability (x RF3)           9,810
CONSUMER STREAMS   one worker reading one partition                 <= 3,270
PODS               processes; one pod can hold several partitions   <= 3,270
```

```
partitions are the CEILING.  pods only fill it.
replicas are a separate idea - surviving a broker death - and they do no work.
```

```
32 partitions, 19 pods  ->  1-2 partitions each. Fine.
32 partitions, 33 pods  ->  the 33rd is assigned NOTHING. It starts, joins the
                            group, idles, and looks perfectly healthy.
```

---

## The pattern in all six disagreements

```
indexer       sized on the average while everything else used the peak
control-plane sized by availability, hiding a tenant ceiling nobody derived
Redis         sized by memory when ops/s was binding; then an op was miscounted
Postgres      sized by RAM with the query rate never checked
Kafka         sized with an assumed message size that was wrong in BOTH directions
```

**Not one of these is an arithmetic error.** Every one is a modelling error: the
wrong unit, the wrong workload, the wrong rate, or a number borrowed from
somewhere it did not belong. Which is exactly what `R10` is about, six more
times.

---

**Previous:** [B13 — Challenges](B13-challenges.md).
**See also:** [B10 — Capacity estimation](B10-capacity-estimation.md),
[B16 — Measuring things](B16-measuring-things.md).
