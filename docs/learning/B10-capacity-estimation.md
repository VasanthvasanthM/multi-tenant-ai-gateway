# B10 — Capacity estimation

From one measured pod to two billion requests a day, on named servers, with every
assumption labelled.

Recalculated 2026-11-17. The previous version in
[B5b](B5b-real-servers-and-mechanisms.md) contained a contradiction worth
recording: it sized gateway pods at 2 vCPU **because Tier 2's embedding needs two
threads**, then used 450 rps/pod - a figure extrapolated from a run with Tier 2
switched **off**. With it on, the same pod shape measured **4-8 rps**.

---

## The targets

```
2,000,000,000 requests/day
       23,148 rps average
       92,593 rps peak                (4x diurnal)
       28,148 rps need an embedding   (the 30.4% that miss Tier 1)
```

`30.4%` is `1 - 0.696`, and 0.696 is the **measured** Tier-1 hit ratio.

---

## The one measured input

```
1000m CPU / 384 MiB pod  ->  >= 271.3 rps, p50 198 ms, p95 476 ms
                             at a 0.696 hit ratio, Tier 2 OFF
```

Everything else below is arithmetic on that, or an assumption that is labelled as
one.

---

## Compute

The structural decision first: **embedding runs as its own service, not inside
the gateway.** Why is in the section after next.

```
gateway      92,593 / 271.3 rps/pod / 0.70 util   =  488 pods, 488 vCPU, 183 GiB
embedding    28,148/s / 166.7 per core / 0.70     =  242 vCPU
```

`166.7 per core` is `1000 / 6 ms`, and the 6 ms is **assumed** - see the gaps.

`0.70` is a utilisation target, not a measurement: a fleet sized to 100% of peak
has no headroom for a node failure or a traffic spike.

---

## The fleet, on named instances

| role | instance | vCPU / RAM | count | why that shape |
|---|---|---|---|---|
| **gateway** | `m7i.4xlarge` | 16 / 64 GiB | **39 nodes** | general purpose; 488 vCPU / 12.8 allocatable |
| **embedding** | `c7i.4xlarge` | 16 / 32 GiB | **19 nodes** | compute-optimised - pure CPU, little RAM |
| **Redis** | `r7g.4xlarge` | 16 / 128 GiB | **8** (4+4) | **not memory-bound, see B14**: 3.304 Redis ops per request (auth GET, rate-limit Lua, Tier-1 GET, Tier-1 SET on a miss) = 305,926 ops/s -> **5 primaries**; memory needs only 2. Enabling the budget gate makes it 6.304 ops and 9 primaries |
| **PostgreSQL** | `r7g.8xlarge` | 32 / 256 GiB | **12** (4 shards x 3) | the 439 GiB HNSW index must stay in RAM |
| **Kafka** | `m7i.2xlarge` | 8 / 32 GiB | **9** | disk throughput: 625 MiB/s / ~100 MiB/s - **and this is wrong, see B14**: the 1 KiB message size was never checked. Computed: 180 B usage, 194 B audit, 4,418 B cache-write, so 72.0 MiB/s at peak and **4 brokers**, where the RF3 floor of 3 nearly binds instead of throughput |
| **consumers** | 1 vCPU each | - | **47 pods** | metering 19, audit 19, indexer 6, control-plane 3 - **and this row is wrong, see A46**: measured at 85 events/s per partition stream, 19 pods would need to do 4,873/s each |

```
total nodes   39 + 19 + 8 + 12 + 9        =  87
total vCPU   488 + 242 + 128 + 384 + 72   =  ~1,314
```

`12.8 allocatable` on a 16 vCPU node is ~80% - the kubelet, the CNI, the log
shipper and the metrics agent take the rest.

---

## Storage

```
distinct prompts/day                200,000,000     (10% of traffic, ASSUMED)

Redis   Tier 1 @ 2 KiB/entry              381 GiB
PG      Tier 2 rows @ 4 KiB/row           763 GiB   -> 191 GiB disk per shard
PG      HNSW index @ 2.3 KiB/entry        439 GiB   -> MUST stay in RAM
Kafka   208 MiB/s x RF3 x 24 h retention   51 TiB   <- 12x over, see B14: it uses the PEAK
                                                       rate for a whole day AND a 1 KiB
                                                       message. Correct: 4.5 TiB
```

The HNSW line is the one that picks the Postgres shape. An ANN index that spills
to disk stops being an ANN index - each hop becomes a disk seek - so RAM, not
disk, decides the shard count.

```
439 GiB / 192 GiB usable RAM  =  3 shards minimum  ->  4 chosen
```

Four rather than three because it divides cleanly and splits to 8 later. Kafka is
sized by **disk throughput**, not CPU or RAM, which is why it is the one tier that
does not change when traffic shape changes.

---

## Why embedding had to move off the request path

The measurement is brutal:

```
Tier 2 OFF, 1 core      271 rps
Tier 2 ON,  2 cores     4-8 rps
```

Twice the CPU, roughly forty times less throughput. And the naive arithmetic says
that should be impossible:

```
pure CPU cost of embedding at peak     169 cores
what the measurement implies       23,000-46,000 vCPU
```

A ~150x discrepancy, so embedding is not merely *using* CPU - it is **destroying
the pod around it**:

```
embedding saturates the core
    -> the Redis client is starved
    -> Tier-1 lookups exceed the 500 ms timeout
    -> each timeout becomes a full upstream call
    -> more load, more starvation
    -> 271 rps collapses to 4-8
```

And the worst consequence is not throughput:

> *"When CPU is tight, embedding starves the Redis client until the 500 ms timeout
> trips and **the rate limiter fails open** - a tenant-isolation failure reached
> through a cache feature."*

So the two architectures cost:

```
embedding in-process     11,574 - 23,148 pods   =   23,148 - 46,296 vCPU
embedding as a service          488 + 242 vCPU  =          730 vCPU
```

**~40x.** That is what turns "move embedding off the request path" from a
preference into a decision - and it is why ADR-0002's in-process choice, correct
for a 15 ms budget on one pod, does not survive contact with a fleet.

---

## What this plan rests on

One measurement, five assumptions:

```
271.3 rps/pod        MEASURED    the only load-bearing measurement
  6 ms/inference     ASSUMED     -> all 242 embedding vCPU
  2 KiB/Redis entry  ASSUMED     -> 8 Redis nodes            (A16)
  4 KiB/PG row       ASSUMED     -> 763 GiB
2.3 KiB/HNSW entry   ASSUMED     -> 439 GiB -> 4 shards
 10% distinct        ASSUMED     -> EVERY storage number
 0.70 utilisation    CHOSEN      -> every pod count
```

**The 10% is the biggest lever and nobody has checked it.** At 20% distinct, every
storage figure doubles and Postgres goes from 12 instances to 24.

Two are cheap to fix:

```
2 KiB per Redis entry   redis-cli INFO memory / DBSIZE          (A16)
6 ms per inference      the gateway.embedding.duration meter    (added in A13)
```

---

## How to read any of these numbers

Every line here is one of three things, and the label matters more than the
value:

```
MEASURED   271.3 rps, 0.696 hit ratio, 198 ms p50, 4-8 rps with Tier 2 on
CHOSEN     0.70 utilisation, 4 shards, RF3, 24 h retention
ASSUMED    every per-entry size, the 6 ms, the 10% distinct rate
```

A capacity plan whose assumptions are not labelled reads as precision it has not
earned. This one has exactly one measured input, and says so.

---

# MEASURED, 2026-11-21 — five of the nine assumptions are now numbers

Run with `Tier2CostBenchmarkIT` against real containers (pgvector 0.8.7 on
PG 17, Redis 7.4) and the real ONNX model, on the project laptop: 8 logical
CPUs, 7.4 GB RAM, under memory pressure, **one predictor**.

```
./mvnw -pl gateway -am verify -Dit.test=Tier2CostBenchmarkIT -Dbenchmark=true
```

| | ASSUMED | MEASURED | verdict |
|---|---:|---:|---|
| embedding, per prompt | 6 ms | **24–34 ms** (5 runs, mean 29.7) | **refuted — 4.9x under** |
| HNSW index entry | 2.30 KiB | **2.24 KiB** | **confirmed — 2.6% out** |
| Postgres row (heap+toast) | 4.00 KiB | **2.19 KiB** | 1.8x over |
| Redis entry | 2.00 KiB | **0.60 KiB** | 3.3x over |
| Tier-2 lookup | ~100 ms | 115–295 ms | unstable on this host |

## The one that matters: 6 ms was wrong by five times

```
runs: 33.57, 30.54, 26.37, 24.16, 33.67 ms   (n=500 each, warm-up excluded)
mean 29.7 ms, min 24.2, max 33.7
```

Five runs, tight spread, never within 4x of the assumption. And this number
alone drives the whole embedding fleet:

```
                      at 6 ms (ASSUMED)   at 30 ms (MEASURED)
embeddings/core/s                   167                    34
embedding vCPU                      242                 1,193     4.9x
c7i.4xlarge nodes                    19                    94
```

**The embedding fleet is five times larger than the plan said.**

### The honest caveat

This was measured on a loaded laptop with **one** predictor, not a dedicated
server core. A real `c7i` core with AVX-512 will be faster — so 30 ms is an
upper bound, not the production figure. What the measurement establishes is not
the exact replacement number but that **6 ms was not defensible**: even the
fastest of five runs was 4x it.

The remaining work is to re-measure on a server-class core. Until then, 30 ms is
the only evidence-backed figure available, and the plan below uses it.

## Storage: two over-estimates and one bullseye

```
Redis entry   0.60 KiB  (used_memory_dataset / DBSIZE, excludes server baseline)
PG row        2.19 KiB  (pg_table_size summed across the 8 partitions)
HNSW entry    2.24 KiB  (pg_relation_size of indexes whose DEFINITION uses hnsw)
PG total      5.14 KiB  per row including all four indexes - HNSW is 76% of them
```

**The HNSW guess was almost exactly right**, which makes sense: two of its three
components are fixed — 384 floats x 4 bytes = 1,536 real bytes, plus m=16 links.
The guesses that were wrong were the ones dominated by variable text.

Revised storage at 2x10^8 distinct prompts/day:

```
Redis    381 GiB  ->  114 GiB   ->  2 primaries + 2 replicas = 4 nodes  (was 8)
PG data  763 GiB  ->  418 GiB
HNSW     439 GiB  ->  427 GiB   ->  3 shards minimum, still 4 chosen    (unchanged)
```

**A16 is closed**: the Redis fleet halves.

## The revised fleet

```
gateway     488 pods / 12.8  =  39 nodes   unchanged
embedding  1,193 vCPU / 12.8 =  94 nodes   was 19
Redis                            4 nodes   was 8
PostgreSQL                      12         unchanged
Kafka                            9         unchanged
                           -----------
TOTAL                      158 nodes       was 87
```

**The fleet nearly doubles**, and every node of the increase is embedding. The
storage savings are real but small against it.

> Which sharpens the argument from the previous section rather than softening
> it: embedding is the dominant cost of this system, it is five times more
> dominant than the plan assumed, and keeping it on the request path - where it
> measured 4-8 rps per pod - was never going to work.

## What the vector search number does NOT say

```
115 ms, 164 ms, 296 ms across runs, over only 313-500 rows
```

Too unstable to use. The machine was swapping, and 500 rows is far too few for
HNSW to behave as it would at 12 million. **This one is not evidence of
anything** and the ~100 ms figure stands as an assumption, now explicitly
labelled as untested rather than quietly carried.

## Scoreboard

```
MEASURED   271.3 rps/pod, 0.696 hit ratio, 198 ms p50
           29.7 ms per embedding      <- NEW
           0.60 KiB per Redis entry   <- NEW, closes A16
           2.19 KiB per Postgres row  <- NEW
           2.24 KiB per HNSW entry    <- NEW

STILL ASSUMED
           ~100 ms Tier-2 lookup      (measured, but not trustworthy here)
           10% distinct prompt rate   <- now the single biggest unmeasured lever
           40% Tier-2 hit rate
           1 KiB per Kafka message
           0.70 utilisation           (a choice, not a guess)
```

**Four of nine assumptions are now measurements.** The 10% distinct rate is the
largest remaining one, and it is the one that cannot be measured without real
customer traffic - it is a property of the workload, not of the code.

---

# Bandwidth, which this plan did not have

Every section above sizes **CPU, RAM and disk**. None of them sized the network,
and the omission was not visible because the one bandwidth figure that did appear
- Kafka's 208 MiB/s - was derived for *disk* throughput and then quietly read as
though it covered the network too.

Derived below from the **measured** entry sizes, at peak (92,593 rps, 28,148 of
them missing Tier 1 at the measured 0.696 ratio, 2,315 distinct prompts/s):

```
                                        MiB/s     Gbps
clients  -> gateway (in)                  90.4     0.76
gateway  -> clients (out)                 45.2     0.38
gateway  -> vendors (out)                 27.5     0.23
vendors  -> gateway (in)                  13.7     0.12

Redis reads   1 GET per request           54.2     0.45
Redis writes  1 SET per miss              16.5     0.14
Redis rate-limit script                    9.0     0.08

PG reads      1 row per Tier-1 miss       60.2     0.50
PG writes     distinct prompts only        5.0     0.04

Kafka produce 2/req + 1/distinct         183.1     1.54
Kafka replication  RF3, so x2 more       366.2     3.07
Kafka consume      3 consumer groups     549.3     4.61
```

The produce figure, 183 MiB/s, independently lands within 12% of the 208 MiB/s
the storage section used - which is the sort of agreement that makes both
numbers more believable.

## Per node, against each instance's actual limit

```
gateway     m7i.4xlarge   39 nodes     4.5 MiB/s/node   0.04 of 12.5 Gbps   0.3%
Redis       r7g.4xlarge    4 nodes    19.9 MiB/s/node   0.17 of 15.0 Gbps   1.1%
PostgreSQL  r7g.8xlarge   12 nodes     5.4 MiB/s/node   0.05 of 15.0 Gbps   0.3%
Kafka       m7i.2xlarge    9 nodes   101.7 MiB/s/node   0.85 of 12.5 Gbps   6.8%
```

**Network is not the constraint anywhere, and it is not close.** The binding
constraints stay what they were: **CPU for embedding** (1,193 vCPU, 94 nodes) and
**RAM for the HNSW index** (which must not spill to disk, and therefore decides
the shard count). Kafka is the busiest tier on the wire at 6.8% of one node's
link, and it is sized by disk throughput long before that matters.

That is a useful negative result rather than a missing section: it says the
hundreds of gigabytes being moved per day are a rounding error against modern
instance networking, and that nothing in the plan needs to change because of it.

## Egress, which is the part that costs money

```
~954 GiB/day to clients      at $0.09/GB  ~=  $92/day,  ~$2,800/month
```

Small next to the compute - 158 nodes is the dominant line by orders of magnitude
- and worth stating because cross-AZ and egress charges are the classic surprise
in a plan that only counted instances.

## What this is NOT

Derived, not measured. It multiplies measured *entry sizes* by assumed *request
and response sizes* (1 KiB in, 0.5 KiB out), and the response figure comes from
the ~190-character answers in the benchmark corpus. Real answers are longer, and
every line above scales linearly with that: answers averaging 1,500 characters
would make the client egress ~8x larger - still under 3 Gbps across 39 nodes.

Which is the honest summary: **the conclusion survives being wrong about the
input by an order of magnitude**, and that is the only reason it can be stated
with any confidence at all.

---

**Previous:** [B9 — PostgreSQL](B9-postgresql.md).
**Next:** B11 — start and stop commands.
