# Second-pass follow-ups — R1 to R9

The second pass through the revision course (`R-spoken-answers.md`) produced
twenty-two follow-up questions. The answers are here rather than inline, because
each one goes deeper than a spoken answer should.

Every number below was checked against the code at the time of writing, and
**four stale claims in `R-spoken-answers.md` were corrected as a result**. Those
corrections are listed at the end.

```
R4   5 follow-ups    Redis, keys, the limiter
R5   5 follow-ups    HNSW, TTL, shadow mode
R6   5 follow-ups    the DLQ, partitioning, linger, polling, announcements
R7   3 follow-ups    virtual nodes, the Redis state, replication in practice
R8   3 follow-ups    bulkhead permits, retry count, admission control
R9   3 follow-ups    the full fleet, bandwidth, the two meanings of concurrency
```

---

# R5 — why `m = 16`, measured

## What m controls

Every point on the HNSW graph keeps an address book of nearby points. `m` is how
many entries that book holds, and those entries **are** the roads a search can
travel.

```
m too SMALL (4)    few roads. The search dead-ends and returns a point that is
                   nearby-ish but not the nearest. BAD RECALL, SILENTLY.
m too BIG (64)     every stored vector carries a bigger address book, and every
                   INSERT updates the books of everything around it.
                   MORE MEMORY, SLOWER WRITES.
```

## The honest answer: it is pgvector's default

```sql
-- m=16, ef_construction=64 are pgvector's defaults and are a reasonable
-- recall/build-time balance. Raising ef_construction improves recall at the
-- cost of a slower build; ef_search is set per query at runtime.
```

The default is written out explicitly rather than omitted, for one reason:

> An omitted parameter looks like you did not know it existed. A written-out
> default says *"I know this knob is here, I chose not to turn it."*

Do **not** claim it was tuned to 16. The next question is "what did 8 and 32
give you?" and there is no answer, because tuning needs a real corpus and the
measurement here only ever had 500 rows.

## Where the 16 shows up in the numbers

```
HNSW entry, MEASURED   2.24 KiB  =  2,293 bytes
the vector itself                 -1,536 bytes   (384 x 4, FIXED)
                                  ------------
left over                         =   757 bytes  <- address books + tuple overhead
```

That 757 is what `m` controls, and it is why the capacity estimate was nearly
exact: **two of the three parts are fixed by configuration**, so only the
overhead was a guess.

```
guessed 2.30 KiB, measured 2.24 KiB
```

> An estimate is accurate exactly to the degree its inputs are fixed rather than
> observed.

## And the knob that is actually tuned at runtime

```
m, ef_construction   fixed when the index is BUILT. Changing them = REBUILD.
ef_search            set PER QUERY. How wide to search THIS time.
```

> *"Not first. `ef_search` is free to change and takes effect immediately; `m`
> costs a full index rebuild. I would exhaust the free knob and measure recall
> before touching the expensive one."*

---

# R5 — why the Tier-2 TTL is 24 hours

There are two TTLs, and the difference between them is the answer.

```
Tier 1 (Redis)       1 hour
Tier 2 (Postgres)   24 hours
```

## Why Tier 1 is short

```
1. MEMORY IS SCARCE      RAM, and the working set grows forever without expiry
2. ANSWERS GO STALE      "current pricing" must not be served for a month
3. IT DEFINES THE PLAN   the 381 GiB figure means "one day of distinct prompts",
                         not "everything ever asked"
```

The third is the one people miss. **The TTL is what makes the capacity number
finite at all.** Without expiry there is no working set to size.

## Why Tier 2 is 24x longer

Because of what one entry cost to make:

```
Tier 1 entry     a SHA-256 hash                  microseconds, 614 bytes
Tier 2 entry     29.7 ms of CPU
                 + a Postgres INSERT
                 + an HNSW insertion that rewrites neighbours address books
                 = 2.24 KiB of index + 2.19 KiB of row
```

> **The TTL should be proportional to what the entry cost to build.** Expensive
> entries earn a longer life. Cheap ones do not need one.

And the limiting resource points the same way:

```
Redis     bounded by RAM    -> expire aggressively
Postgres  bounded by DISK   -> ~100x cheaper per GB, so hold longer
```

## Why not 7 days

24 hours is a **business** answer, not a technical one:

```
a day old   defensible to a customer. "Yesterday's answer" is a sentence you
            can say out loud.
a week old  prices changed, docs changed, the model was updated. You are now
            serving yesterday's product.
```

It also matches how people work: the same question repeats *within a working
day* - a support team hitting the same twenty questions all Tuesday. By
Wednesday the pattern has moved.

## The honest part

**This is a judgement, not a measurement.** There is no hit-ratio-versus-TTL
curve, because measuring one needs weeks of real traffic.

```
plot hit ratio against entry age
    hits mostly in the first hour   ->  24 h is wasting disk
    hits spread evenly across 24 h  ->  try 48 h
    a long flat tail                ->  TTL is the wrong tool; evict by hit_count
```

And the columns that measurement needs are **already collected**: `hit_count`
and `last_hit_at` on every row. Nothing reads them yet.

> *"24 hours is a reasonable default I can defend from cost asymmetry. I cannot
> defend it from data, and the columns needed to replace it with data are
> already there."*

---

# R5 — shadow mode: who works, and what happens to the request

## First, a correction

`shadow-mode: true` is the shipped default, but that is misleading on its own:

```yaml
tier2-enabled: false      # <- THIS ONE WINS
shadow-mode:   true
```

```
tier2-enabled: false  ->  Tier 2 does NOTHING. No lookup, no embedding, no write.
```

Shadow mode is **the first step you take when switching Tier 2 on** — not
something running today.

## One request, Tier 2 on, shadow mode on

```
1  REQUEST ARRIVES           gateway
2  auth, rate limit          gateway (Redis)
3  Tier 1 exact lookup       gateway (Redis)          MISS
4  eligible for Tier 2?      gateway   (prompt <= 1,000 chars)
5  EMBED THE PROMPT          gateway, IN PROCESS      29.7 ms of CPU
6  vector search             gateway -> Postgres      similarity 0.9987
7  shadow mode is ON         gateway   count it, LOG it, return EMPTY
8  looks like a miss         gateway
9  CALL THE VENDOR           gateway -> OpenAI        300-2000 ms, COSTS MONEY
10 EMBED THE PROMPT AGAIN    gateway                  another 29.7 ms   <- A14
11 publish a cache-write     gateway -> KAFKA
12 INSERT + HNSW insert      INDEXER -> Postgres
13 answer the customer       the VENDOR answer
```

```
the customer gets     the real vendor answer. Correct. Always.
the customer pays     full vendor price. Shadow mode saves NOTHING.
the customer waits    ~60 ms LONGER than with Tier 2 off (two embeddings),
                      for a result that is DISCARDED
```

> **Shadow mode is pure cost.** You pay the CPU, the search and the latency and
> serve nothing from it. You are buying one thing only: the number.

## Which service does which part

```
embedding      the GATEWAY, in its own process  (A37: should be its own service)
the lookup     the GATEWAY -> Postgres
the decision   the GATEWAY, in Java
the WRITE      the INDEXER, after Kafka
```

```java
// Hand the write to the indexer. HNSW insertion is expensive and
// write-amplifying; keeping it off this path is the whole reason
// that service exists. The vector goes with the event so the
// indexer never recomputes it.
events.get().publishCacheWrite(key, request, promptText, vector, ...);
```

The vector **travels in the event**, so 29.7 ms is paid once rather than twice.

## Shadow mode still WRITES, deliberately

```java
if (!cacheConfig.tier2Enabled() || ...) { return writeTier1; }
//     ^^^^^^^^^^^^^^^^^^^^^^^^   checks tier2Enabled, NOT shadowMode
```

> A shadow measurement against an empty table measures nothing. You have to fill
> the cache to find out what it *would* have served.

## The log line, and the bug in it

Until 2026-11-15 it logged only the **stored** prompt:

```
BEFORE   tier-2 SHADOW ... wouldHaveServed="Explain requirement demo-...-7-1"
```

A reviewer reads that and cannot tell whether the caller asked about 7 or 8. A
correct match and a false hit printed **identically**.

> The one number shadow mode exists to produce — the false-hit rate — was
> **uncountable**, and the feature looked like it was working perfectly.

Now both prompts go on one line, `asked=` and `wouldHaveServed=`, so a human can
read fifty lines and count how many are wrong.

---

# R5 — what happens when shadow mode is OFF

One branch is skipped and the method returns a value instead of empty:

```java
if (config.shadowMode()) { ... return Mono.empty(); }   // SKIPPED

hits.increment();
recordHit(tenant, candidate.cacheKey).subscribe();
return Mono.just(candidate.toResponse(elapsed));        // <- AN ANSWER
```

## The same request, both ways

```
                             SHADOW ON              SHADOW OFF
---------------------------------------------------------------------------
3  embed the prompt          29.7 ms                29.7 ms
5  similarity 0.9987         above threshold        above threshold
6  THE DECISION              log it, return EMPTY   SERVE IT
7  call the vendor           YES, 300-2000 ms       NEVER HAPPENS
8  embed AGAIN for write     YES, 29.7 ms           never happens
9  publish cache-write       YES -> indexer         never happens
10 what the customer gets    the VENDOR answer      the STORED answer
---------------------------------------------------------------------------
   latency                   ~400-2000 ms           ~30-50 ms
   vendor cost               FULL PRICE             ZERO
   correctness               ALWAYS CORRECT         0.9987 says WRONG
```

**That table is the entire trade.** Shadow on is slow, expensive and always
right. Shadow off is fast, free, and sometimes confidently wrong.

## Three things that happen only when it is off

**1. The request stops there.** The pipeline is a chain of `switchIfEmpty`, so
returning a value means stages 7 to 9 never run. `shadow-mode: false` does not
just enable an answer — it disables three stages.

**2. The hit is written back.**

```java
recordHit(tenant, candidate.cacheKey).subscribe();
```

```sql
UPDATE prompt_cache SET hit_count = hit_count + 1, last_hit_at = now()
 WHERE tenant_id = :tenantId AND cache_key = :cacheKey
```

`.subscribe()` with nothing chained is **fire and forget**, deliberately: the
customer has their answer, and a failed statistics update does not make it
wrong. This is also where the `WHERE id = :id` bug lived — `id` is a per-shard
`BIGSERIAL`, so the same logical row has a different id on each shard.

**3. The response is labelled and the saving is counted.**

```java
new CompletionResponse(
        response, ModelId.of(modelId),
        TokenUsage.cacheHit(promptTokens),   // prompt tokens kept, completion = 0
        CacheTier.TIER2_SEMANTIC,            // the customer can SEE it was cached
        ProviderId.CACHE,
        createdAt,                           // when the ORIGINAL answer was made
        servedIn);
```

```java
// Prompt tokens are still charged because the caller input was still processed
// and still occupies the cache; completion tokens are zero because no model
// generated anything. Reporting a hit as NONE would make the saving invisible,
// and reporting it at full cost would make the cache look worthless.
```

`createdAt` is the honest field: the customer is told how **old** the answer is,
so a 23-hour-old answer is not passed off as fresh. And that asymmetry is where
the dashboard `tokens_saved` figure comes from — the one `A55` proves undercounts
by 2.43x.

## What is still refused with shadow mode off

Shadow mode is the **last** gate, not the only one:

```
below 0.95 similarity                      never served
the embedding model is the HASH FALLBACK   never served, WHATEVER the score
prompt over 1,000 chars                    never even looked up (truncation)
a database error                           logged, treated as a miss
```

```java
if (!semanticallyMeaningful) {
    // The hashing fallback is lexical. A surface-form match is not an answer to
    // the same question, so it must never be served however high it scores.
    suppressed.increment();
    return Mono.empty();
}
```

> **A high similarity from a non-semantic model is noise with a confident number
> attached.** Two layers of defence, because the scoring layer cannot tell the
> difference.

## And the config refuses to help you make it worse

```java
if (similarityThreshold < 0.90d) {
    throw new IllegalArgumentException(
            "similarityThreshold below 0.90 is unsafe for a semantic cache; got "
            + similarityThreshold
            + ". Enable shadowMode and measure the false-hit rate before lowering it.");
}
```

**The application refuses to boot**, and the message names the correct next step.

## The order it is meant to be done in

```
1. tier2-enabled: false, shadow-mode: true   <- SHIPPED STATE. nothing happens.
2. tier2-enabled: true,  shadow-mode: true   <- measure. slow, expensive, safe.
3. read the SHADOW log lines. Count wrong matches BY HAND.
4. false-hit rate acceptable for YOUR traffic?
       no   ->  stay at step 2, or build the lexical guard
       yes  ->  shadow-mode: false
```

> **Shadow mode is how you earn the right to turn it off.** The shipped config
> sits at step 1 because nobody has done step 3 on real traffic — and for
> template traffic, step 4 already has its answer.

---

# R5 — what "built, measured, and not safe for template traffic" means

Four claims in one sentence.

```
"built"       the code is real and complete: the migration, the HNSW index,
              the model, the lookup, the threshold, the write path, the indexer
              consumer, 19 passing tests. It is not a design document.

"measured"    numbers came out of it: 29.7 ms embedding CPU, 2.24 KiB per HNSW
              entry, 0.9987 false-hit similarity.

"not safe"    tier2-enabled: false. A feature deliberately finished and
              deliberately left off.

"for template
 traffic"     THE KEY PHRASE. See below.
```

## Why there is no threshold that works

```
0.9987   WRONG ANSWER      (requirement 7 vs requirement 8)
0.9101   right answer
0.8308   right answer
0.5093   right answer
```

```
set it to 0.95  ->  serves the wrong answer, blocks two right ones
set it to 0.99  ->  serves the wrong answer, blocks ALL of them
set it to 0.50  ->  serves the wrong answer, and more besides
```

> You cannot fix this by tuning. The number you would tune is the number that is
> broken.

## What template traffic means

Requests built by a program from a fixed sentence with a value dropped in:

```java
"Summarise order " + orderId
"What changed in release " + version + "?"
"Explain requirement " + requirementId
```

```
"Summarise order 88213"
"Summarise order 88214"
            ^^^^^
            21 characters identical, 1 different
```

An embedding measures **the overall shape of the sentence**, so:

```
the ONE token carrying the ENTIRE meaning is INVISIBLE to the similarity score
```

The model is not broken. It correctly reports that the two sentences are nearly
identical. They **are** nearly identical. They just mean completely different
things.

## Which is why the qualifier is there

```
HUMAN TRAFFIC      different words, same meaning   ->  Tier 2 is a WIN
                   "How do I reset my password?" vs
                   "What is the way to reset a password?"  -> 0.83, correct

TEMPLATE TRAFFIC   same words, different meaning   ->  Tier 2 is a HAZARD
```

Semantic caching assumes **word overlap tracks meaning overlap**. For template
traffic that assumption is exactly inverted — and an API gateway is
overwhelmingly template traffic, because it is machines calling machines.

## Why the sentence is phrased so carefully

```
"built"        stops    "so you did not finish it"
"measured"     stops    "so you are guessing"
"not safe"     stops    "so just turn it on"
"for template
 traffic"      stops    "so semantic caching does not work"  <- it does, elsewhere
```

And the worst part, which is the real lesson:

```
switch it on and the hit ratio GOES UP
the dashboard looks BETTER
the customer gets the wrong order summarised
```

> **The failure mode of this bug is a metric improving.** Nothing alerts.
> Nothing throws. The only way to find it is to compare the two prompts by hand,
> which is precisely what the shadow log line exists to let you do.

---

# R6 — the dead-letter topic: who sends, receives, and fixes

## Who sends

**Any of the three consumers.** They share one class in `kafka-support`:

```
metering  -+
audit     -+->  DeadLetterPublisher  ->  gateway.dead-letter.v1
indexer   -+
```

Not the gateway. The gateway only produces — it never discovers a bad message,
because it wrote it. **Only a reader can find out that a message is unreadable.**

Two triggers, and they are different:

```java
if (version > GatewayEvents.SCHEMA_VERSION) {
    // Produced by a newer deployment than this consumer understands.
    // Parsing it anyway would write data that looks right and is not.
    return deadLetters.publish(record, "unsupported schema version " + version);
}
```

```
1. "FROM THE FUTURE"   a v2 event reaching a v1 consumer during a rolling
                       deploy. Refused ON PURPOSE - parsing it would succeed
                       and store something subtly wrong.
2. ANY EXCEPTION       malformed JSON, a database constraint, anything.
```

## Why a dead-letter topic rather than a retry

```
A record that fails to parse will fail to parse identically every time. Retrying
it blocks its partition FOREVER - the classic poison-pill stall, where one
malformed message silently halts every tenant that hashes to that partition
while the service reports itself healthy.
```

```
one bad message
    ->  its partition stops
    ->  EVERY TENANT on that partition stops being billed
    ->  the pod is alive, the health check is green, no alert fires
```

> **A stalled partition is invisible.** Nothing is down. Nothing is erroring.
> The numbers just quietly stop moving for a third of your customers.

## What gets sent

```java
ProducerRecord<>(TOPIC_DEAD_LETTER,
        // Same key, so a tenant failures stay together and the volume of one
        // tenant bad data is immediately visible.
        record.key(),
        record.value());    // <- byte for byte, UNCHANGED
```

```
the PAYLOAD      exactly as produced. Never re-serialised.
the KEY          the same tenant, so one tenant failures cluster
the HEADERS      x-dlq-reason / -original-topic / -partition / -offset
```

> **The payload stays untouched and the diagnosis goes in the headers.** A
> record that could not be parsed is precisely the one whose exact bytes matter.

`x-dlq-original-offset` is what makes a replay possible: after a fix you can
reprocess exactly those records and nothing else.

## Who receives it

```
NOBODY.
```

There is **no dead-letter consumer**. `gateway.dead-letter.v1` is published to by
`DeadLetterPublisher` and read by no service in this repo.

That is the design, and it is defensible:

> **A DLQ is a shelf, not a worker.** If a machine could fix the message, the
> machine would have fixed it in the consumer. Everything that reaches the DLQ
> is, by definition, something no automatic logic knows how to handle.

## Who processes it

A human:

```bash
kafka-run-class.sh kafka.tools.GetOffsetShell --topic gateway.dead-letter.v1

kafka-console-consumer.sh --topic gateway.dead-letter.v1 \
    --from-beginning --property print.headers=true
```

```
read x-dlq-reason        ->  WHY it failed
read x-dlq-original-*    ->  WHERE it came from
fix the consumer, deploy, replay the DLQ into the original topic
```

**What should exist and does not:** an alert on dead-letter message count > 0.
Today a record arriving there is a WARN line in a log file. Nobody is told.

> *"I built the shelf. I did not build the bell that rings when something lands
> on it."*

## And one failure the code admits

```java
.onErrorResume(error -> {
    // If even the dead-letter publish fails, there is nowhere left to put
    // the record. Logging the full payload is the last resort - it is the
    // only remaining copy outside the original topic.
    log.error("dead-letter publish FAILED, record may be lost. ... payload={}", ...);
```

```java
.doFinally(signal -> record.receiverOffset().acknowledge());
```

`doFinally` — **the offset advances either way.** Success, dead-lettered, or
lost-with-a-log-line. Deliberate: the alternative is retrying forever, which is
the poison-pill stall it just avoided.

---

# R6 — how data goes to a specific partition

## There is no routing service. It is arithmetic, in the producer.

```
partition = murmur2(key_bytes) % number_of_partitions
```

```
key "acme"    ->  murmur2 -> 1,284,773,861  ->  % 32  ->  partition 5
key "globex"  ->  murmur2 ->   892,114,023  ->  % 32  ->  partition 7
key "acme"    ->  murmur2 -> 1,284,773,861  ->  % 32  ->  partition 5   SAME
```

```
DETERMINISTIC   the same key always gives the same partition
LOCAL           no lookup, no coordinator, no network call. Pure CPU.
UNIFORM         murmur2 spreads keys evenly
```

> Same idea as the consistent-hash ring in R7 — hash the identity, take a
> modulus, get a home. Different hash, different modulus, identical shape.

## We do not configure a partitioner

`KafkaFactory` has no `PARTITIONER_CLASS_CONFIG`, so Kafka default applies:

```
key NOT null   ->  murmur2(key) % partitions           <- our case, always
key IS null    ->  sticky: fill one batch, then switch
```

We always set a key, so **the key is the whole control surface** — we do not
choose the partition, we choose the key.

## And the trap, which is the interesting half

```
partition = murmur2(key) % NUMBER_OF_PARTITIONS
                              ^^^^^^^^^^^^^^^^^
                              change this and EVERY mapping changes
```

```
32 partitions:   murmur2("acme") % 32  =  5
64 partitions:   murmur2("acme") % 64  =  37
```

Acme new events go to 37. Its **old events are still in partition 5**, and a
different consumer owns each.

```
-> two consumers hold Acme events
-> they process in parallel
-> PER-TENANT ORDERING IS BROKEN for the whole retention window
```

> **Partition count is a decision you make once.** Kafka lets you increase it
> and silently voids the one guarantee you chose the key for. This is exactly
> why the ring in R7 uses *consistent* hashing instead of a plain modulus.

So the number is picked up front, generously:

```
32 partitions, 19 pods  ->  1-2 partitions each. Fine.
32 partitions, 33 pods  ->  the 33rd is assigned NOTHING. It starts, joins the
                            group, reports healthy, and does ZERO WORK.
```

**Partition count is the hard ceiling on consumer parallelism.**

---

# R6 — `linger.ms = 20`: who the producer is, and is it "wait then send"?

## Who the producer is

```
the GATEWAY             3 events per request:
                            gateway.usage.v1       180 bytes
                            gateway.audit.v1       194 bytes
                            gateway.cache-write.v1 4,418 bytes
the CONTROL-PLANE       the outbox relay -> gateway.tenant.v1
a CONSUMER              the DLQ publish
```

**Every gateway pod has its own producer.** 488 pods means 488 independent
producers, each batching only its own records.

## The correction

Not "wait 20 ms then send". It is **"wait UP TO 20 ms, or until the batch is
full, whichever comes first."**

```
linger.ms = 20        the maximum time to wait for company
batch.size = 16384    the default, 16 KiB - the maximum SIZE of a batch
```

```
A BUSY PARTITION    16 KiB fills in 3 ms  ->  SENT AT 3 ms. linger did nothing.
A QUIET PARTITION   one record, nothing follows  ->  the timer expires
                                                 ->  SENT ALONE, 20 ms later
```

> `linger.ms` is **not a delay you always pay**. It is a **deadline on hope** —
> how long the producer will wait for a travelling companion before going alone.

With `linger.ms = 0` (Kafka default), every record is its own network round trip.

## Does the customer wait 20 ms? No.

```
...assemble the response
...send it to the customer          <- the request is OVER here
...THEN publish 3 events            <- fire and forget
```

```
the 20 ms is paid by NOBODY on the request path
```

That is R3 *"only the waiter makes you wait"* showing up as a config value. If
the publish were **before** the response, `linger.ms = 20` would add 20 ms to
every p99 and the right value would be 0.

> **The same number is a free optimisation or a 20 ms regression, depending
> entirely on where in the pipeline it sits.**

## One honest observation, arithmetic done here rather than measured

Batching is **per producer, per partition**:

```
one gateway pod, measured                   271 requests/s
                                       ->   271 usage events/s
spread across 32 partitions            ->   8.5 events/s per partition
one event every                        ->   118 ms
```

```
linger window                                20 ms
time until the next event on that partition  118 ms
```

**The timer expires long before a second record arrives.** At this per-pod rate
`linger.ms = 20` batches almost nothing — one record per batch, sent 20 ms late.

```
batching works when     ONE producer sends MANY records to ONE partition
our shape is            488 producers x 32 partitions, thinly spread
```

Not harmful - nothing waits on it, and `snappy` compression still applies. But
it is not buying the throughput the setting is famous for.

> *"linger.ms=20 is free here and does less than it looks like it does, because
> 488 producers spread thinly across 32 partitions rarely fill a batch. Fewer,
> fatter producers would make it earn its keep."*

---

# R6 — `max.poll.records = 100`: a batch of 100, processed together?

**Yes to the fetch. No to the processing.**

## What it controls

```
ONE POLL  ->  the broker hands back AT MOST 100 records
```

A ceiling on one fetch, not a target. And the reason it is 100:

```java
// The default of 500 lets a rebalance hand one consumer 500 records to
// finish inside max.poll.interval.ms; exceeding it triggers another
// rebalance, and the loop presents as an unstable broker.
Map.entry(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 100),
```

```
poll 500 records
    ->  must finish all 500 within max.poll.interval.ms (5 minutes)
    ->  do not finish  ->  the group thinks you are dead  ->  REBALANCE
    ->  the rebalance hands you 500 again  ->  REBALANCE
    ->  a loop that looks like "Kafka is unstable"
```

> **A batch size is a promise about how long you will be busy.** Break it and
> the group evicts you, which hands you the same work again. It is a throughput
> knob that becomes a *stability* knob the moment processing is slower than
> assumed.

## But they are NOT processed as a batch

```java
subscription = receiver.receive()
        .groupBy(record -> record.receiverOffset().topicPartition())
        .flatMap(partition -> partition.concatMap(this::handleRecord))
```

```
receive()        a stream of records, up to 100 per poll
groupBy(...)     SPLIT into one sub-stream per partition
flatMap(...)     run the partition sub-streams IN PARALLEL
concatMap(...)   inside ONE partition: ONE RECORD AT A TIME, in order,
                 each FINISHING before the next starts
```

```
100 records from 4 partitions
    ->  4 sub-streams in parallel
    ->  within each, 25 records ONE BY ONE
    ->  each record gets its OWN insert and its OWN acknowledge
```

```
PARALLEL     across partitions     (different tenants, order irrelevant)
SEQUENTIAL   within a partition    (one tenant, order is everything)
```

> **That one line is the entire ordering guarantee.** `groupBy` buys
> parallelism, `concatMap` buys order, and the partition is the boundary.

## Why not flatMap all the way

```
receive().flatMap(handler)     concurrent across the WHOLE stream
                               -> FAST, and ORDER IS DESTROYED
receive().concatMap(handler)   one at a time, globally
                               -> ORDERED, and NO PARALLELISM AT ALL
groupBy + concatMap            ordered within a partition,
                               parallel across partitions   <- this
```

## Where the offset is committed

```java
.doFinally(signal -> record.receiverOffset().acknowledge());
```

**Per record, not per batch of 100.**

```
acknowledge per BATCH      a crash at record 99 replays all 100
acknowledge per RECORD     a crash at record 99 replays 1
```

And `acknowledge()` is not a network call — Reactor-Kafka batches the commits
itself. **You get the recovery granularity of per-record and the network cost of
per-batch.**

---

# R6 — why the control-plane must announce the change

Because the service that **owns** the data is not the service that **needs** it.

```
the CONTROL-PLANE owns:    tenants, API keys, quotas, plans  (Postgres)
the GATEWAY needs:         "is this key valid? whose is it? what is their limit?"
                           on EVERY SINGLE REQUEST
```

And the gateway cannot go and ask:

```
92,593 requests/s x "SELECT ... FROM api_keys WHERE key_hash = ?"
    ->  92,593 queries/s against the control-plane database
    ->  the 2-pod control-plane becomes the bottleneck for the whole system
    ->  control-plane down = NO REQUESTS SERVED AT ALL
```

> **The thing that changes once a month cannot be consulted 92,593 times a
> second.**

## So the data travels to where it is needed

```
CONTROL-PLANE          GATEWAY
Postgres (the truth)   Redis (a fast local copy)
writes once      --->  reads 92,593 times/s
```

Without the announcement, the copy is frozen at whatever it was when the gateway
started.

```
a missed CREATE     ->  a new customer cannot use what they bought (401)
a missed REVOKE     ->  a former customer keeps using what they do not pay for,
                        and a leaked key stays live
```

> **Announcement latency on a revoke is a security property**, not a
> convenience. "How long after I revoke a key does it stop working?" is a
> question an auditor asks.

## And the announcement is why the outbox exists

```
write the tenant WITHOUT announcing    ->  the customer cannot log in
announce WITHOUT writing the tenant    ->  the gateway caches a tenant that
                                           DOES NOT EXIST
```

```java
return transactions.transactional(
        insertTenant(tenant)
                .then(insertKey(tenant))
                .then(insertOutbox(tenant))   // <- the announcement, SAME transaction
                .then());
```

> *"The announcement is the reason the outbox exists. Without something to tell,
> there is nothing to be atomic with — which is exactly why the gateway does not
> use an outbox."*

## The honest gap — NEW FINDING

**Nothing consumes `gateway.tenant.v1`.**

```
gateway.tenant.v1     published to by the outbox relay
                      consumed by  ...  NO SERVICE in this repo
```

The announcement is written, made atomic, relayed to Kafka — and falls on the
floor.

What actually keeps the gateway Redis index current is a **different mechanism**,
bypassing Kafka entirely:

```
ApiKeyIndexPublisher     control-plane writes keys STRAIGHT into Redis
                             KEY_TTL = 24 hours
                             RECONCILE_INTERVAL = 1 minute
TenantQuotaPublisher     the same, for quotas
```

```
the Kafka path     correct, atomic, built, tested, CONSUMED BY NOBODY
the Redis path     works, and is a DIRECT WRITE into another service store
```

What the direct-write path gets right is worth noting:

```
KEY_TTL            24 h    every key EXPIRES, so a stale entry cannot live forever
RECONCILE_INTERVAL  1 min  re-publish everything, continuously
```

> **Belt and braces: a push for speed, and a periodic full reconcile for
> correctness.** A lost push self-heals within a minute; a lost revoke
> self-heals too, because the TTL expires the key regardless. Any push-based
> system without a reconcile loop drifts, and drift in a key index is a security
> bug.

And `revoke()` is logged at **ERROR** — not because an error occurred, but
because a revocation failing to propagate is the one outcome that must never be
buried in a debug log.

```
WHAT IS RIGHT     the outbox, the transaction, the rollback test, the TTL,
                  the reconcile loop
WHAT IS WRONG     the atomic announcement has no subscriber, and the mechanism
                  that works writes directly into another service datastore
```

> *"The control-plane announces tenant changes through a transactional outbox —
> correct, atomic, tested. But nothing subscribes to that topic yet; what
> actually keeps the gateway current is the control-plane writing into the
> gateway Redis directly, with a 24-hour TTL and a one-minute reconcile. That
> works and self-heals, but it is a service reaching into another service store,
> and the event-driven path I built is the one that should replace it."*

Same class of defect as `A14`: **built, correct, and connected to nothing.**

---

# R7 — why 150 virtual nodes, MEASURED

## The problem

Four shards, one point each on the circle. The points land wherever the hash
puts them, and **the arcs between them are randomly sized**.

```
shard-2 might own 40% of the circle
shard-1 might own 12%
```

Nothing is wrong. The hash is perfect. With four points you get four random
gaps — and a shard owning 40% of the circle gets 40% of the traffic, on a
machine identical to the one owning 12%.

## The fix

Hash each shard 150 times with a counter:

```
"shard-2#0" ... "shard-2#149"   ->  150 separate points
4 shards x 150                  =  600 points on the circle
```

Now each shard owns 150 small arcs scattered all the way round, and they
**average out**.

> It is rolling dice. One die gives anything from 1 to 6. **A hundred and fifty
> dice land very close to the average every time.** Variance falls as you add
> samples, and a virtual node is just another sample.

## The measurement

Compiled against the project **real** `ConsistentHashRing` — real `MurmurHash3`,
real seed `0x9747b28c`, real `TreeMap`. 20,000 tenants across 4 shards, repeated
with 40 independent shard-name sets.

```
4 shards, 20,000 tenants, averaged over 40 independent shard-name sets

vnodes   ringSize   mean worst dev   max worst dev
1        4          +1697.1%         +19130.8%
2        8           +288.1%          +1236.9%
5        20           +77.7%           +330.3%
10       40           +55.7%           +115.5%
20       80           +30.5%            +73.9%
50       200          +17.8%            +32.9%
100      400          +12.8%            +33.5%
150      600          +10.2%            +24.5%
200      800           +9.1%            +20.7%
300      1200          +7.8%            +19.3%
500      2000          +5.0%            +10.9%
```

**Read the first row again.** With one point per shard the worst shard was on
average **17 times** its fair share, and in the worst of the 40 arrangements
**191 times**.

```
1 vnode     the scheme DOES NOT WORK. It is random, not balanced.
20 vnodes   +30%. One shard carries a third more than another.
150 vnodes  +10%. Acceptable.
```

## How the 10.2% was calculated

```
STEP 1   route 20,000 tenants, count where they landed
             shard-0  5109      shard-1  4726
             shard-2  4843      shard-3  5322

STEP 2   ideal = 20,000 / 4 = 5,000 each

STEP 3   the worst shard, two ways:
             TOO BUSY   5322 / 5000 = 1.0644  ->  6.4% over fair
             TOO IDLE   5000 / 4726 = 1.0580  ->  5.8% under fair
         take the worse:  6.4%

STEP 4   repeat 40 times with different shard names, and average
```

```
all 40 deviations (%):
  6.4  11.4  22.8   9.6   5.6   5.4   5.2   5.3   6.0   8.5
  5.1   3.3  10.5  11.3   4.0   9.0  15.5  19.8   8.2   8.5
 10.3  19.9   6.8   8.1   2.3   5.0   6.5   5.8  16.0  11.9
  9.7  13.4   9.6   7.0   5.9  13.8  18.9  24.5  16.8  15.7

sum  = 409.7
mean = 409.7 / 40 = 10.2%
```

```
            worst shard count            ideal
deviation = -----------------  OR  ------------------   whichever is BIGGER
                 ideal              idlest shard count

then subtract 1, times 100.
```

In words: **"how far off fair is the unluckiest shard?"**, averaged over 40
different arrangements of the circle.

## The honest part — my own code comment is overstated

```java
// 150 is the usual choice (Ketama uses 160). Below about 100 the load spread
// becomes visibly uneven; above a few hundred the ring costs memory and build
// time for no measurable improvement in balance.
```

**That last clause is wrong, and my own measurement is what shows it.**

```
150 vnodes  ->  +10.2%
500 vnodes  ->   +5.0%     TWICE AS BALANCED. That is measurable.
```

What it costs, also measured (16 shards):

```
vnodes   ringSize   build time   lookup
1        16         0.04 ms      188 ns
150      2400       0.64 ms      281 ns
500      8000       2.93 ms      287 ns
2000     32000      16.92 ms     319 ns
```

```
LOOKUP     barely moves. 281 -> 287 ns from 150 to 500.
           It is a TreeMap - O(log n) - so 3.3x the entries costs 2% more time.
BUILD      grows LINEARLY. 0.64 ms -> 2.93 ms, 4.6x.
```

(The lookup figure includes building the tenant string, so the absolute number
is inflated; the comparison between rows is the valid part.)

```
the thing 500 costs you    ~2 ms extra at STARTUP and on each config reload
the thing 500 buys you     HALF the load imbalance, forever
```

> On these numbers, **500 is defensible and 150 is convention.**

## The answer to give

> *"150 is the conventional value — Ketama uses 160 — and it holds imbalance to
> about 10% on four shards. I measured the curve: one vnode per shard gives a
> 17x imbalance and the scheme simply does not work; 500 would halve the
> imbalance for about 2 ms of extra startup time. I would call 150 a reasonable
> default rather than a tuned one, and the comment in my own code claiming no
> improvement above a few hundred is wrong."*

The measurement programs are in `scripts/learning/vnode-balance/`.

---

# R7 — exactly how the migration state looks in Redis

## One hash, not many keys

```
key     gateway:migrating       type: HASH
field   the tenant id
value   "pause"  or  "dual:<from>:<to>"
```

```java
/**
 * A hash rather than one key per tenant, so a refresh is one HGETALL of a tiny
 * structure instead of a SCAN across a keyspace holding millions of cache
 * entries. The TTL then applies to the whole hash, which is the behaviour
 * wanted: one expiry ends every migration left behind by an abandoned run.
 */
public static final String STATE_KEY = "gateway:migrating";
```

## A real session, mid-migration

```
redis> TYPE gateway:migrating
hash

redis> HGETALL gateway:migrating
1) "acme"            2) "dual:shard-1:shard-4"
3) "globex"          4) "pause"
5) "initech"         6) "dual:shard-0:shard-2"

redis> HLEN gateway:migrating
(integer) 3

redis> HGET gateway:migrating acme
"dual:shard-1:shard-4"

redis> HGET gateway:migrating northwind
(nil)                      <- not migrating. The ring decides. The NORMAL case.

redis> TTL gateway:migrating
(integer) 847              <- 847 seconds left on the WHOLE hash
```

```
acme      mid-move from shard-1 to shard-4. Writes to BOTH, reads from shard-1.
globex    PAUSED. Every write gets 503 tenant_migrating + Retry-After.
initech   another move, unrelated, at the same time.
northwind absent - which is 99.999% of tenants, 99.999% of the time.
```

## The exact commands the script runs

```bash
STATE_KEY="gateway:migrating"
PAUSE_TTL=900                                  # 15 minutes

# start a dual-write
redis-cli -u "$REDIS" HSET   "$STATE_KEY" "$TENANT" "dual:${FROM_SHARD}:${TO_SHARD}"
redis-cli -u "$REDIS" EXPIRE "$STATE_KEY" "$PAUSE_TTL"

# pause a tenant writes
redis-cli -u "$REDIS" HSET   "$STATE_KEY" "$TENANT" "pause"
redis-cli -u "$REDIS" EXPIRE "$STATE_KEY" "$PAUSE_TTL"

# see what is going on
redis-cli -u "$REDIS" HGETALL "$STATE_KEY"

# finish: the tenant goes back to being routed by the ring
redis-cli -u "$REDIS" HDEL "$STATE_KEY" "$TENANT"
```

**Note the `EXPIRE` after every `HSET`** — safety valve one:

```
an operator terminal dies mid-migration
    ->  nobody runs HDEL
    ->  without a TTL: that tenant is paused FOREVER
    ->  with a TTL:    15 minutes later the whole hash vanishes
```

The TTL is on the **whole hash**, so one expiry ends every migration left behind
by an abandoned run. And re-issuing `EXPIRE` on each `HSET` slides the window
forward, so an active migration refreshes its own deadline.

## How a pod reads it

```java
static final Duration REFRESH_INTERVAL = Duration.ofSeconds(2);
static final Duration MAX_STALENESS    = Duration.ofSeconds(60);

/** Immutable, swapped wholesale. Readers never synchronise. */
private volatile Map<String, MigrationState> states = Map.of();
```

```
every 2 seconds   ->  one HGETALL  ->  build a new immutable Map
                                    ->  assign it to a volatile field
a request         ->  ONE MAP LOOKUP. No Redis call. No lock.
```

> **A Redis round trip on the request path to check "is this tenant migrating?"
> would cost 2 ms on every request to answer "no" 99.999% of the time.**

So `REFRESH_INTERVAL = 2s` is also **the worst-case delay before a flip takes
hold**, which is why the runbook waits a few seconds after the `HSET` before
starting the copy.

## The parser is strict on purpose

```java
String[] parts = value.split(":", 3);
if (parts.length == 3 && "dual".equalsIgnoreCase(parts[0])
        && !parts[1].isBlank() && !parts[2].isBlank()
        && !parts[1].equals(parts[2])) {
    return dualWrite(ShardId.of(parts[1]), ShardId.of(parts[2]));
}
return null;        // anything else: not understood
```

```
"pause"                    -> paused
"dual:shard-1:shard-4"     -> dual write
"dual:shard-1:shard-1"     -> REFUSED. from == to is always a typo, and it
                              would double-write every row to one database.
"dual:shard-1"             -> refused, 2 parts
"duel:shard-1:shard-4"     -> refused, typo
```

Every rejection increments `gateway.migration.malformed_entries`:

```java
// An entry nobody can parse is an operator typo, and it silently does nothing.
```

> **A typo in a hand-typed HSET would otherwise be invisible** — the migration
> simply would not happen, and the operator would watch a copy run with no
> dual-write protecting it.

## The three gauges

```
gateway.migration.active_tenants      how many tenants are mid-move right now
gateway.migration.refresh_failures    could not read Redis
gateway.migration.stale_expiries      state ABANDONED because the view aged out
```

```java
// A real correctness event: a tenant that should have been paused is writing,
// or a dual-write stopped.
```

Safety valve two: if refreshes stop working for 60 seconds the pod **abandons**
its last known state and falls back to the ring. A stale `pause` would turn a
Redis outage into a tenant outage — the same fail-open reasoning as the rate
limiter. The counter and the WARN are what stop it being silent.

---

# R7 — replication: the mechanism, the process, the commands

## The one idea: the WAL

Before Postgres changes a data file, it writes **what it is about to do** into a
log — the Write-Ahead Log.

```
INSERT INTO probe VALUES ('abc', 'x')

step 1   append to the WAL:  "insert row into file 16384, page 7"
step 2   COMMIT returns to the client     <- the client is done HERE
step 3   later, lazily, write page 7 to the actual data file
```

The WAL exists for **crash recovery**. And here is the trick:

```
A LOG OF EVERY CHANGE, IN ORDER, ALREADY EXISTS.
Replication is just: SEND THAT LOG TO ANOTHER MACHINE AND LET IT REPLAY.
```

> Replication is not a separate feature bolted on — **it reuses the
> crash-recovery log.** The standby is permanently in "recovering from a crash"
> mode, and the crash never ends. That is literally what
> `pg_is_in_recovery()` reports.

## The two processes

```
     PRIMARY                                      STANDBY
┌──────────────────┐                        ┌──────────────────┐
│  your INSERT     │                        │                  │
│       |          │                        │                  │
│  WAL on disk     │                        │                  │
│       |          │                        │                  │
│  walsender  ─────┼──── TCP 5432 ─────────>│  walreceiver     │
│                  │   (a replication       │       |          │
│                  │    connection)         │  WAL on disk     │
│                  │                        │       |          │
│                  │                        │  startup process │
│                  │                        │  REPLAYS it      │
│                  │                        │       |          │
│                  │                        │  data files      │
└──────────────────┘                        └──────────────────┘
```

```
walsender         a process ON THE PRIMARY, one per connected standby
walreceiver       a process ON THE STANDBY. Receives WAL, writes it to disk.
startup process   ON THE STANDBY. Applies that WAL to the data files.
                  THIS is the one you can PAUSE.
```

**We wrote no code for these and deploy no service for them.** They appear
because of configuration:

```
PRIMARY   wal_level=replica + max_wal_senders=4
              ->  Postgres is WILLING to start a walsender, and does so
                  when a standby connects
STANDBY   standby.signal exists + primary_conninfo is set
              ->  Postgres starts a walreceiver on boot
```

```
there is NO walsender deployment, NO walreceiver container,
NO Java code and NO script that starts them.
```

> *"There is no replication process to deploy. The primary spawns a walsender
> when a standby connects, and the standby spawns a walreceiver because
> standby.signal is present. My job is the config and the base backup."*

## Receiving and replaying are SEPARATE

```
a standby can be happily RECEIVING while NOT APPLYING
    ->  connected. healthy. answering queries.
    ->  serving data that gets older every second.
```

**That is the dangerous failure**, not a dead replica — and it is what the
failover test exploits with `pg_wal_replay_pause()`.

## Asynchronous by default

```
primary: COMMIT  ->  returns to the client IMMEDIATELY, does NOT wait
```

```
ASYNC (ours)   fast. The standby is ~96 ms behind. A primary crash can lose
               the last few transactions.
SYNC           COMMIT waits for the standby. Zero data loss. Every write pays
               the network round trip, and if the standby goes away,
               WRITES STOP.
```

> Async means **the lag is real and permanent**, which is the entire reason for
> the read-routing rule. Sync would trade a money problem for an availability
> problem.

## The commands, in order

### 1. Configure the primary

```java
.withCommand("postgres",
        "-c", "wal_level=replica",
        "-c", "max_wal_senders=4",
        "-c", "max_replication_slots=4",
        "-c", "hot_standby=on",
        "-c", "listen_addresses=*")
```

```
wal_level=replica        write ENOUGH DETAIL for a standby to replay. The
                         default (minimal) logs only what crash recovery on
                         THIS machine needs.
max_wal_senders=4        allow up to 4 standbys. At 0, replication is refused.
max_replication_slots=4  slots let the primary KEEP WAL a standby has not
                         consumed, so a standby can go offline and catch up.
hot_standby=on           the standby may serve READ QUERIES while recovering.
                         Off, it replays silently and refuses connections.
listen_addresses=*       accept connections from other containers at all.
```

> **`wal_level=replica` cannot be changed without a restart.** A default
> Postgres cannot be replicated from, and finding that out means restarting
> your production primary.

### 2. A permission line that trust does not cover

```java
PRIMARY.execInContainer("sh", "-c",
        "echo 'host replication all all trust' >> "
                + "/var/lib/postgresql/data/pg_hba.conf");

PRIMARY.execInContainer("psql", "-U", "test", "-d", "shard",
        "-c", "SELECT pg_reload_conf()");
```

```
// A replication connection matches a "host replication" line only; the image
// "host all all all trust" does not cover it. Without this the basebackup fails
// with "no pg_hba.conf entry for replication connection".
```

```
host  all          all  all  trust      <- connect to ANY DATABASE
host  replication  all  all  trust      <- START REPLICATION
```

> **`replication` is a pseudo-database that `all` does not include.** Full trust
> on every real database and you are still refused a replication connection.

`pg_reload_conf()` applies `pg_hba.conf` without a restart.

### 3. Clone the primary

```bash
rm -rf /var/lib/postgresql/data/*

pg_basebackup -h primary -p 5432 -U test \
              -D /var/lib/postgresql/data \
              -Fp -Xs -R -w -P

chown -R postgres:postgres /var/lib/postgresql/data
chmod 0700 /var/lib/postgresql/data

exec docker-entrypoint.sh postgres
```

```
-h primary      the primary hostname
-D <dir>        where to put the copy
-Fp             PLAIN format - a real data directory, not a tarball
-Xs             STREAM the WAL while the copy runs
-R              write standby.signal + primary_conninfo
-w              never prompt for a password
-P              show progress
```

**Why `-Xs`:**

```
copying 50 GB takes 10 minutes, and the primary KEEPS CHANGING
-> files copied at minute 1 are from minute 1
-> files copied at minute 9 are from minute 9
-> the copy is INTERNALLY INCONSISTENT
```

`-Xs` streams the WAL generated *during* the copy, and replaying it on startup
catches every file up to the same point in time.

> A base backup without its WAL is a pile of files from different moments. The
> WAL is what turns it into a consistent snapshot.

**Why `-R` is the whole difference:**

```
standby.signal      an EMPTY FILE. Its existence tells Postgres
                    "boot into recovery mode, do not become a primary"
primary_conninfo    host=primary port=5432 user=test
                    -> WHERE to stream from
```

```
without -R   a perfect copy of the data that starts up as an INDEPENDENT
             PRIMARY. It accepts writes. It diverges immediately.
             Same bytes. Completely different server.
with -R      finds standby.signal, enters recovery, connects, streams.
```

```java
// -R writes standby.signal and primary_conninfo, which is what
// makes this start as a standby rather than as a second primary.
```

**Why the chown and chmod:** `pg_basebackup` ran as root, so the files are
root-owned. **Postgres refuses to start on a data directory it does not own, or
one with loose permissions.** `0700` is checked, not advisory. Same reason the
Kubernetes manifest carries `fsGroup: 999` / `runAsUser: 999`.

**What `docker-entrypoint.sh` is:** the Postgres image own startup script,
written by the image maintainers. Normally it runs `initdb` if the data directory
is empty, creates the user and database, then starts the server. We replaced the
container command, so we run our clone FIRST and then hand over.

```
exec docker-entrypoint.sh postgres
      ^^^^
WITHOUT exec   sh stays as PID 1 and ignores SIGTERM
               -> postgres never gets a shutdown signal
               -> Docker SIGKILLs after 10 s -> UNCLEAN SHUTDOWN every stop
WITH exec      postgres BECOMES PID 1 and shuts down cleanly
```

### 4. Wait for the standby own words

```java
.waitingFor(Wait.forLogMessage(".*ready to accept read.only connections.*\\s", 1))
```

```
a PRIMARY logs:  "database system is ready to accept connections"
a STANDBY logs:  "database system is ready to accept READ-ONLY connections"
```

> **The log line is different, and that difference is proof.**

## How it is verified

```sql
SELECT pg_is_in_recovery();        -- false on primary, TRUE on standby
INSERT INTO probe ...;             -- on the standby: "read-only transaction"
```

```java
// pg_is_in_recovery is the server own answer, not something the test arranged.
// If this were two independent primaries - the easy way to fake this test - the
// replica would report false.
```

```sql
SELECT GREATEST(
         COALESCE(
           EXTRACT(EPOCH FROM (now() - pg_last_xact_replay_timestamp())),
           0),
         0) AS lag_seconds
```

```
COALESCE(..., 0)   null on a primary, and on a standby that has replayed
                   NOTHING YET. A null would make the gauge DISAPPEAR from
                   Prometheus - and a MISSING SERIES CANNOT FIRE AN ALERT.
GREATEST(..., 0)   a standby clock AHEAD of the primary makes the subtraction
                   NEGATIVE - and a negative lag reads as HEALTHY to every
                   `lag > threshold` alert.
```

> Both guards protect against **a broken metric that looks healthy**.

## What was measured

```
MEASURED   row visible on the standby after      96.5 ms
MEASURED   lag on a healthy standby               0.263 s
MEASURED   lag with replay paused                 1.073 s  -> reads FAILED OVER
MEASURED   lag after resume                       0.868 s  -> reads RETURNED
```

```java
// Printed rather than asserted tightly: this is a property of the machine, and a
// threshold here would fail the build on a slow runner for no defect. What is
// asserted is that it happens at all, and inside a bound a human would accept.
assertThat(millis).isLessThan(10_000.0d);
```

```
ASSERT   "it happens, within 10 seconds"     <- a property of the SYSTEM
PRINT    "it took 96.5 ms"                    <- a property of the MACHINE
```

And one setup detail worth copying:

```java
// Make sure at least one transaction has replayed, or
// pg_last_xact_replay_timestamp is null and the lag reads as a healthy zero.
insertOnPrimary("before-pause-" + System.nanoTime());
```

> **A brand-new standby reports zero lag because it has replayed nothing**,
> which is indistinguishable from a perfectly caught-up standby.

## Did we write replication code? No.

```
the WAL / walsender / walreceiver / replay / reconnect    POSTGRES
5 config flags + 1 pg_hba line + 1 pg_basebackup command  OURS
```

What we **did** write is all about *using* a replica safely:

```
1. ReplicaLagMonitor.java    measures lag, decides if a replica is usable
2. ShardedDatabase.java      forRead / forWrite - the routing decision
3. ShardProperties.java      the thresholds, validated at boot
4. ReplicaReadIT.java        the proof, 6 tests
```

```
REPLICATION           Postgres job.     0 lines of ours.
FAILING OVER READS    OUR job.          ~250 lines of Java.
PROVING IT WORKS      OUR job.          ~300 lines of test.
```

> *"I wrote no replication code — that is Postgres. What I wrote is the part
> applications usually get wrong: measuring replica lag, and deciding per query
> whether a stale read is acceptable."*

## The routing logic

```java
/** The client to write this tenant cache entries to. Always the primary. */
public DatabaseClient forWrite(TenantId tenantId) {
    return clients.get(router.route(tenantId)).primary();
}
```

No condition, no fallback — because a write to a standby **fails loudly**.

```java
public DatabaseClient forRead(TenantId tenantId) {
    ShardId shard = shardForRead(tenantId);                    // 1. WHICH SHARD
    ShardClients shardClients = clients.get(shard);
    return replicaUnhealthy.test(shard)                        // 2. IS IT OK
            ? shardClients.primary() : shardClients.read();    // 3. WHICH REPLICA
}
```

**Decision 1 — which shard:**

```java
private ShardId shardForRead(TenantId tenantId) {
    MigrationState state = migrationState.apply(tenantId);
    if (state != null && state.isDual()) {
        return state.from();            // the SOURCE, always
    }
    return router.route(tenantId);       // the ring
}
```

**Decision 2 — is the replica healthy:**

```java
database.useReplicaHealth(this::replicaTooFarBehind);
```

```java
// ADR-0007 argument is that lag costs cache HITS rather than correctness, so
// past some lag the replica is paying a round trip to be told nothing - and
// every miss it causes is a billed upstream call. Falling back trades replica
// offload for hit rate, which is the right trade at that point.
```

> **A badly lagging replica is worse than no replica**: you pay a network round
> trip to be told "not found", then pay the vendor. The threshold is the point
> where offloading the primary costs more in vendor calls than it saves in
> database load. **It is a money decision, not a correctness one.**

A **function**, not a back-reference:

```java
// A function rather than a back-reference, so the two do not form a
// construction cycle.
```

**Decision 3 — which replica:**

```java
public DatabaseClient read() {
    if (replicas.isEmpty()) { return primary; }
    if (replicas.size() == 1) { return replicas.get(0); }
    return replicas.get(Math.floorMod(next.getAndIncrement(), replicas.size()));
}
```

```java
// Math.floorMod, not %. getAndIncrement overflows to Integer.MIN_VALUE
// eventually, and a plain % then yields a NEGATIVE index and an
// ArrayIndexOutOfBoundsException - after roughly two billion reads, which is
// a fortnight at a few thousand requests per second and is exactly the kind
// of bug that only ever appears in production.
```

```
Java:   -5 % 3  =  -2        <- a negative array index
        Math.floorMod(-5, 3) = 1
```

> **A fortnight of uptime is exactly long enough to have convinced everyone the
> code is fine.** Tests never reach two billion iterations; only production does.

## Which queries use which

```
Tier2SemanticCache      readClientsFor()   ->  REPLICA ok
SqlUsageQueryService    forRead()          ->  REPLICA ok
every write             forWrite()         ->  PRIMARY always
```

```java
// A READ, so a replica is fine: replica lag here produces a cache MISS, never
// a wrong answer - the search does not find a new entry, the request falls
// through to the provider, and the response is re-cached (ADR-0007).
```

```
stale read on a cache lookup   ->  a MISS  ->  costs MONEY
stale read on a quota check    ->  OVERSPEND  ->  costs CORRECTNESS
```

> The question is never *"can this go to a replica?"* but **"what does this
> query do if it reads data five seconds old?"**

## The bug this class is famous for

```java
// @PostConstruct was missing until 2026-11-16, and nothing else called start().
// The gauge read 0.0 forever, and replicaTooFarBehind - already wired into
// forRead - always returned false.
```

```
the gauge              a healthy 0.0 seconds of lag, FOREVER
forRead                ALWAYS chose the replica, however far behind
the failover logic     fully written, fully correct, NEVER ONCE EXECUTED
```

And the identical bug existed a second time in the control-plane quota
reconciler.

> One instance is a mistake. **Two is a pattern: a lifecycle that depends on
> somebody remembering to call a method is not a lifecycle.**

That is why `ReplicaReadIT` test 6 exists. It does not test the lag formula; it
tests that **the failover actually happens** — the only thing a unit test calling
`start()` by hand could never catch.

## Seeing walsender and walreceiver yourself

`ReplicaReadIT` sets only a **network alias**, not a container name:

```java
.withNetworkAliases("primary")      // INTERNAL DNS, not a docker name
```

```
"primary" works for pg_basebackup -h primary   (container-to-container DNS)
"primary" does NOT work for docker exec        (Docker needs the real name)
```

And Testcontainers invents a random name, then destroys the containers in
`@AfterAll`. **There is no window in which to run `docker exec`.**

So `scripts/learning/replication_demo.sh` stands up the same topology with
FIXED names that stay up:

```bash
./scripts/learning/replication_demo.sh up
./scripts/learning/replication_demo.sh show
./scripts/learning/replication_demo.sh pause
./scripts/learning/replication_demo.sh down

docker exec pg-primary ps ax | grep wal
docker exec pg-standby ps ax | grep wal
```

`show` prints the two processes, `pg_is_in_recovery()` on each side, both ends of
the connection, a write-then-read across the pair, the refused write, and the lag
query.

Two system views worth knowing by name — the two ends of one TCP connection:

```
pg_stat_replication     ON THE PRIMARY.   "who is streaming FROM me?"
pg_stat_wal_receiver    ON THE STANDBY.   "who am I streaming FROM?"
```

```
empty pg_stat_replication  ->  no standby is connected. Replication is DOWN,
                               and the primary will not tell you otherwise.
```

> **An async primary is perfectly happy with zero standbys attached.** Nothing
> errors, nothing slows. That is precisely why the lag gauge exists.

**Status:** the script is syntax-checked and has not been run — Docker Desktop
was down at the time of writing. And stop k3d before running it: two Postgres
containers plus k3d on this laptop took free memory to 650 MB of 7,413 and Docker
Desktop exited on its own.

```
PROVEN in Testcontainers   two shards, a real standby, failover and recovery
NOT PROVEN in Kubernetes   deploy/k8s/dev-infra-sharded.yaml is written, and
                           the laptop runs out of memory
```

---

# R8 — why 32 bulkhead permits per vendor

## It is not chosen. It is half of 64.

```java
int perProvider = Math.max(1, properties.limits().maxInFlight() / 2);
                                                                 ^^^
```

So the real question is **why half**, and the code answers it:

```java
// Half, so one slow provider can hold at most half the pod admitted capacity.
// The other half stays available for cache hits - which need no provider at all -
// and for the fallback provider the chain switches to.
```

## Work through the full 64

```
OpenAI goes slow. 25 seconds per call. bulkhead = 64 = max-in-flight.

64 requests arrive, all needing OpenAI
    ->  all 64 permits taken
    ->  the pod is COMPLETELY FULL
```

```
a CACHE HIT arrives               needs NO vendor. 30 ms of work.  -> SHED
a request for ANTHROPIC arrives   a perfectly healthy vendor.      -> SHED
```

> **One sick vendor just blocked ~70% of traffic that did not need any vendor at
> all.**

## Now with 32

```
OpenAI goes slow
    ->  32 permits taken, then OpenAI calls refused INSTANTLY
    ->  32 slots STILL FREE
```

```
cache hits            ->  SERVED  (~70% of traffic)
Anthropic requests    ->  SERVED
more OpenAI requests  ->  refused fast, which is the correct answer
```

## So the bulkhead job is the opposite of what the name suggests

```java
// That is the bulkhead actual job: not to protect the vendor, but to stop
// one vendor bad day from consuming a pod that could still serve ~70% of
// its traffic from cache.
```

> **The bulkhead does not protect the vendor. It protects the work that does not
> need the vendor.**

## The honest caveat, also in the code

```java
// The ideal source is the vendor own published concurrency limit, which is a
// fact to look up per provider rather than derive. Until a real vendor is wired
// in, deriving from our own capacity is the honest version.
```

```
THE RIGHT ANSWER     "OpenAI tier allows N concurrent requests" - a LOOKED-UP FACT
WHAT WE HAVE         half of our own capacity - a DERIVED GUESS
```

> *"32 is half of my measured admission limit, so no single vendor can consume
> more than half a pod. The better source would be each vendor published
> concurrency limit, which is a fact to look up rather than derive — I do not
> have a real vendor contract, so I derived from my own capacity instead."*

## And the bug that makes deriving necessary

```java
// This was a fixed 64 while max-in-flight was 256, which was defensible. When
// max-in-flight came down to the measured 64, the bulkhead became DEAD CODE: the
// pipeline admits at most 64 requests, so 64 concurrent calls to a single provider
// can never be exceeded and the bulkhead could not fire.
// A limit that cannot trigger still passes every test it has.
```

```
the SAME CONSTANT was first the only limit that mattered,
then the only limit that did not.
```

> **Two limits that must agree, configured independently, will disagree.**

---

# R8 — why two retry attempts and not five

## What "already at its concurrency ceiling" means

Every pod admits at most **64 requests at a time**. During a vendor outage
requests take 30 seconds instead of 200 ms, so they pile up inside those 64 slots
and the pod sits permanently full.

```
NORMAL         200 ms per request  ->  slots free up constantly  ->  rarely full
AN INCIDENT    30 s per request    ->  slots barely free up      ->  ALWAYS FULL
```

## The arithmetic

```
                                  2 attempts    5 attempts
---------------------------------------------------------------
a slot is held for                  ~60 s        ~150 s
requests the pod finishes per min    64           64
customer requests handled/min        64           64
VENDOR CALLS the pod makes/min      128          320
```

```
SAME useful work. 2.5x THE LOAD on a vendor that is already failing.
```

> **You are hitting a dying service two and a half times harder, to serve
> exactly the same number of customers.**

## And the part that turns a brownout into an outage

```
2 attempts:  128 calls/min. The vendor catches its breath. It RECOVERS.
5 attempts:  320 calls/min. The vendor stays overloaded. It NEVER RECOVERS,
             BECAUSE OF YOUR RETRIES.
```

```
a BROWNOUT  = degraded, recoverable
an OUTAGE   = down, and your retries are HOLDING IT DOWN
```

> **A retry policy is a load multiplier you have aimed at a service that is
> already in trouble.**

## The reason the code gives FIRST

```java
// Two attempts total: one retry. LLM calls are expensive and slow, so a
// deep retry policy multiplies cost and latency for little gain - and with
// a fallback chain already in place, the second provider is usually the
// better answer than a third attempt at the first.
```

```
attempt 3 at OpenAI       vs      attempt 1 at Anthropic
the SAME broken thing             a DIFFERENT thing that might work
```

> **If you have a fallback vendor, a third retry is strictly worse than
> switching.** You already have two attempts worth of evidence this vendor is
> failing.

## And the timeout budget caps it anyway

```java
// Per attempt, not per request. With retry wrapped outside, the worst case
// is attempts x this value, which must stay inside the caller own
// deadline - hence 30 s here against the pipeline 30 s overall budget and
// a single retry.
```

```
30 s x 2 attempts  =   60 s worst case
30 s x 5 attempts  =  150 s worst case
```

```
no client waits 150 seconds. They disconnected long ago.
-> attempts 3, 4 and 5 run for NOBODY
```

> **A retry that outlives the client patience is load with no possible
> benefit.** The deadline sets the attempt count, not an opinion about
> resilience.

## The three reasons, ranked

```
1. a fallback vendor is better than a third attempt at a broken one
2. 5 attempts = 2.5x the load on a failing service, for the SAME useful work
3. 5 x 30 s = 150 s, and no client is still listening
```

## And the predicate does the real work

```
timeout, connection reset, 503   RETRY  - probably transient
400 bad request                  NEVER  - it will fail identically forever
401 unauthorized                 NEVER  - the key is wrong, and still will be
429 rate limited                 NEVER  - the vendor just said "too much"
```

> **A retry is only correct when the next attempt might differ from the last.**
> If nothing has changed, a retry is just load.

---

# R8 — what `max-in-flight: 64` is, and why 64

## What the setting does — 7 lines

```java
private Mono<CompletionResponse> withAdmissionControl(Mono<CompletionResponse> work) {
    return Mono.defer(() -> {
        if (inFlight.incrementAndGet() > limits.maxInFlight()) {
            inFlight.decrementAndGet();
            shed.increment();
            return Mono.error(new GatewayException(
                    new GatewayError.Overloaded(limits.maxInFlight())));
        }
        return work.doFinally(signal -> inFlight.decrementAndGet());
    });
}
```

```
a request arrives
    add 1 to a counter
    is the counter over 64?
        YES  ->  take the 1 back off, REFUSE the request (503)
        NO   ->  serve it, subtract 1 when it finishes
```

The nightclub doorman: **the room holds 64. Number 65 waits outside.**

## And the queue is zero on purpose

```yaml
max-in-flight: 64
queue-capacity: 0
```

```
QUEUE   "wait here, we will get to you"   -> the client times out having never
                                             reached a vendor
SHED    "no, come back later"              -> instant, honest, actionable
```

> A queue is **invisible latency**. The client cannot tell "waiting in your
> queue" from "the vendor is slow", so it waits out its own deadline and fails
> anyway.

## Why 64

```
concurrency 64   ->  271.3 requests/s,  198 ms mean    HEALTHY
concurrency 90   ->  347 rps  ->  55 rps               COLLAPSE
```

More concurrency produced **less** throughput — 6x less.

```
a PLATEAU    more load, same throughput         -> annoying, survivable
a COLLAPSE   more load, DRASTICALLY LESS        -> and it does not recover
```

## Why it collapses

```
more concurrent requests
    ->  a deeper internal queue
    ->  the queue gets deeper than the 500 ms REDIS TIMEOUT
    ->  the Tier-1 cache lookup TIMES OUT
    ->  a timeout LOOKS EXACTLY LIKE A CACHE MISS  (it fails open!)
    ->  so EVERY request becomes a paid upstream call
    ->  upstream calls take 800 ms instead of 30 ms
    ->  WHICH MAKES THE QUEUE DEEPER
    ->  go to line 2
```

```
the 69.6% hit ratio drops toward ZERO exactly when the system needs it most
and NOT ONE ERROR IS LOGGED, because fail-open is working as designed
```

> **Admission control exists to keep the system out of an unrecoverable state**,
> not to maximise throughput.

```
NOT   "64 gives the best throughput"
BUT   "past 64 the system enters a state it cannot climb out of"
```

## MEASURED, not chosen

```
CHOSEN     "64 sounds about right"      -> no follow-up has an answer
MEASURED   "64 served 271 rps at 198 ms; 90 collapsed to 55 rps"
                                        -> every follow-up has a number
```

And it matters because the number **moved** — 256 assumed, 64 measured — which is
what turned the bulkhead into dead code.

## The gauge, and the streams bug

```java
Gauge.builder("gateway.requests.in_flight", inFlight, AtomicInteger::get)
```

```
in_flight sitting at 64       the pod is SATURATED, shedding
gateway_requests_shed_total   rising -> you need more pods, now
```

```java
// Streams were exempt from admission control until 2026-11-16, which had it
// exactly backwards: a stream is the LONGEST-LIVED request shape there is - the
// time limiter is deliberately omitted from it because its duration is
// unbounded - so the requests occupying a pod resources longest were the only
// ones that could not be shed. A burst of streams could fill a pod without the
// in-flight count ever moving.
```

```
the pod is full.  in_flight says 0.  the doorman is counting the wrong people.
```

And the fix shares **one** counter rather than giving streams their own:

```java
// They share one counter with non-streaming requests rather than getting their
// own, because the resource being protected is THIS POD, and a slot costs the
// same whoever holds it. The consequence is deliberate and worth stating: a pod
// serving many long streams admits fewer ordinary requests, which is the TRUE
// PICTURE of its capacity rather than a flattering one.
```

> **Two separate counters would let a pod admit 128 requests while believing it
> had limited itself to 64.** One counter per protected resource — and the
> resource is the pod, not the request type.

## And `doFinally`, not `doOnTerminate`

```
doOnTerminate   fires on success and error
doFinally       fires on success, error, AND CANCELLATION
```

```
a client disconnecting = CANCELLATION, and it happens constantly
-> with doOnTerminate, the pod LEAKS A PERMIT per dropped connection
-> and slowly strangles itself
```

A pod that gets slower the longer it runs, with no error anywhere.

---

# R9 — every tier, not just the gateway

## The one formula, used nine times

```
throughput = concurrency / latency                 (Little's Law)
count      = demand / throughput / utilisation
```

`utilisation` is **0.70** everywhere — a CHOSEN policy, not a measurement.

## The demand, derived once

```
2,000,000,000 requests/day
/ 86,400 s                        =  23,148 rps average
x 4 peak-to-average   ASSUMED     =  92,593 rps AT PEAK
x (1 - 0.696) MEASURED hit ratio  =  28,148 rps of Tier-1 MISSES
x 10% distinct prompts ASSUMED    =   9,259 /s DISTINCT prompts
```

**Four demand figures from one traffic stream**, and which one a tier sees is
most of the answer:

```
92,593 /s    gateway, metering, audit     every request
28,148 /s    embedding                    every Tier-1 miss
 9,259 /s    indexer                      only distinct prompts
   0.1 /s    control-plane                per tenant LIFETIME
```

## 1. Gateway — 488 pods, 39 nodes

```
latency        198.00 ms per request (p50)     MEASURED  k6
concurrency        64 in flight per pod        MEASURED  the 64/90 cliff
THROUGHPUT      323.2 /s  = 64 / 0.198
```

Three independent numbers agree:

```
Little's Law predicts     323 rps
k6 measured             271.3 rps    = 84% of theory; the gap is CPU on the hit path
the hit ratio predicts  0.696 x 4 ms + 0.304 x 650 ms  ~= 200 ms  vs 198 MEASURED
```

```
COUNT   92,593 / 271.3 / 0.70  =  488 pods
NODES   488 / 12.8             =   39 nodes   m7i.4xlarge
```

Using the measured 271.3 rather than Little Law 323, deliberately: the ceiling
ignores CPU, the measurement does not.

## 2. Embedding — 1,195 vCPU, 94 nodes

```
latency        29.70 ms per embedding, per core   MEASURED  5 runs x 500
concurrency         1  - an ONNX inference on one core IS one core
THROUGHPUT       33.7 /s
demand       28,148 /s
COUNT         1,195 vCPU      NODES  94 nodes   c7i.4xlarge
```

## 3. Metering — 1,557 streams, 122 nodes

```
latency        11.80 ms per event, per partition  MEASURED  benchmark
concurrency         1  - concatMap: one record at a time per partition
THROUGHPUT       84.7 /s
demand       92,593 /s
COUNT         1,557 partition streams     NODES  122
```

## 4. Audit — 1,557 streams, 122 nodes, NOT measured

```
latency        11.80 ms   ASSUMED = metering
```

Audit does one insert and no rollup upsert, so it is probably **faster** than
metering, which would make 1,557 pessimistic. Unmeasured either way.

## 5. Indexer — 13 to 104 nodes

One event = parse, insert a 2.19 KiB row, **and an HNSW index insertion**.

```
demand         9,259 /s   one per distinct prompt, AT PEAK

 11.8 ms/event ->  84.7/s ->   157 streams ->  13 nodes   (if = metering, OPTIMISTIC)
 20.0 ms       ->  50.0/s ->   265 streams ->  21 nodes
 50.0 ms       ->  20.0/s ->   662 streams ->  52 nodes   (HNSW at ef_construction=64)
100.0 ms       ->  10.0/s -> 1,323 streams -> 104 nodes
```

**13 to 104 nodes is the honest range.** Cheapest fix: run
`ConsumerThroughputBenchmarkIT` method against the indexer.

## 6. Control-plane — 3 pods, 1 node

```
COUNT   3 pods   CHOSEN for availability, one per AZ
```

Not derived from throughput — a tenant signs up once in their lifetime. The
ceiling is not CPU:

```
valid to ~200,000 tenants
the reconcile loop re-publishes EVERY key EVERY minute
1.5 million keys at 5,000 writes/s  =  FIVE MINUTES of authentication outage
                                       on recovery
```

> **Adding pods makes it worse**, because each pod runs its own full reconcile.
> That is `A52`. The fix is to shard the reconcile by tenant hash, exactly as
> the outbox relay already shards its work.

## 7. Redis — 10 nodes, and memory is not the constraint

```
auth        GET apikey:<hash>          1.000   every request, NO local cache
rate limit  EVALSHA token_bucket.lua   1.000   every request
Tier 1      GET {tenant:x}:c1:<hash>   1.000   every request
Tier 1      SET on a miss              0.304   only on a miss
                                       -----
                                       3.304 ops per request
```

```
92,593 x 3.304                    =  305,926 ops/s at peak
one instance, 10 us/command       =  100,000 ops/s     ASSUMED, never measured
305,926 / 100,000 / 0.70          =  5 primaries

memory: 200M entries x 0.60 KiB   =  114 GiB / 96 usable  =  2 primaries
                                     ------------------------------------
                                     OPS/S BINDS -> 5 primaries + 5 replicas
                                                 =  10 NODES
```

Two mistakes of mine, both worth telling:

```
1. the measured 0.60 KiB/entry was reported as "halving Redis from 8 to 4 nodes".
   It halved MEMORY, which was never binding. The measurement improved a number
   that was not deciding anything.
2. a later answer said 4 primaries using "3 ops per request" - having MISSED THE
   AUTH GET, which happens on every request with no local cache. Twice.
```

```
budget ON adds 2 reads + 1 write  =  6.304 ops/request
                                  =  583,704 ops/s  =  18 NODES
```

> **One feature flag takes Redis from 10 nodes to 18**, and that cost appears
> nowhere in the plan.

Why replicas, when nothing reads from them:

```
lose a primary  ->  every tenant on that shard CANNOT AUTHENTICATE,
                    because authentication fails closed
```

## 8. PostgreSQL — 12 nodes by RAM, 126 shards by query rate

```
by RAM         427 GiB HNSW / 192 GiB usable  =  3 shards min -> 4 chosen -> 12 nodes
by QUERY RATE  at the assumed 100 ms/search   =  126 shards -> 378 nodes
```

```
30x APART.
at 100 ms  ->  126 shards, 378 nodes
at   5 ms  ->    3 shards,   9 nodes
```

**The shard count is unknown — a 42x range**, because the only vector-search
measurement available (115 / 164 / 296 ms over 313-500 rows, on a swapping
machine) is not usable evidence.

## 9. Kafka — 4 brokers

```
topic                      msgs/s     KiB      MiB/s
usage.v1                   92,593   0.176       15.9
audit.v1                   92,593   0.189       17.1
cache-write.v1              9,259   4.314       39.0
                                              -------
TOTAL at peak                                   72.0 MiB/s

72.0 MiB/s x RF3   =  216.1 MiB/s of disk writes
/ 100 MiB/s/broker =  3 brokers -> 4 chosen
```

> The RF3 floor of 3 **nearly binds instead of throughput.**

`B10` had said 9 brokers from 208 MiB/s, because it assumed 1 KiB per message:

```
UsageEvent         180 bytes    assumed 1,024  ->  5.7x OVERSTATED
AuditEvent         194 bytes    assumed 1,024  ->  5.3x overstated
CacheWriteEvent  4,418 bytes    assumed 1,024  ->  4.3x UNDERSTATED
```

**One assumption, wrong in both directions at once** — which is why an average
would have hidden it.

## The whole fleet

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
                417 nodes AS BUILT
                165 nodes WITH BATCHED CONSUMER WRITES
```

## The single largest lever in the plan

**The three consumers are 257 of 417 nodes** — more than the gateway and the
embedding tier combined.

```
one record at a time    metering 122 + audit 122 + indexer 13  =  257 nodes
batched x100            metering   2 + audit   2 + indexer  1  =    5 nodes
                                                                  ---------
                                                                  252 NODES SAVED
```

```
Bigger than the embedding measurement that doubled the fleet.
Bigger than every other optimisation COMBINED.
```

```
ONE BY ONE                              BATCHED x100
1 round trip per event    11.8 ms       1 round trip per 100 events  11.8 ms
1 / 0.0118    =     85 /s               100 / 0.0118   =  8,475 /s
92,593 / 85   =  1,089 workers          92,593 / 8,475 =     10.9 workers
/ 0.70        =  1,557                  / 0.70         =     15.6  -> 16
/ 12.8        =    122 nodes            / 12.8         =    1.25  -> 2 nodes
```

> **The 11.8 ms is almost entirely network and disk wait. You pay it once
> whether you carry 1 row or 100.** Batching eliminates the walking, not the
> writing.

```
COST   up to 50 ms of latency per event    irrelevant for billing
       a crash loses an in-flight BATCH    safe: Kafka redelivers and the
         rather than one event             writes are idempotent
       ordering                            SURVIVES - the buffer is ordered
```

It is a `bufferTimeout` and a multi-row insert.

---

# R9 — bandwidth, and it is a negative result

Derived from the **measured** entry sizes, at peak:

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

**One Kafka produce becomes six times the traffic** — replicated twice more, then
read by three consumer groups.

## Against each instance actual limit

```
gateway     m7i.4xlarge   39 nodes     4.5 MiB/s/node   0.04 of 12.5 Gbps   0.3%
Redis       r7g.4xlarge    4 nodes    19.9 MiB/s/node   0.17 of 15.0 Gbps   1.1%
PostgreSQL  r7g.8xlarge   12 nodes     5.4 MiB/s/node   0.05 of 15.0 Gbps   0.3%
Kafka       m7i.2xlarge    9 nodes   101.7 MiB/s/node   0.85 of 12.5 Gbps   6.8%
```

> **Network is not the constraint anywhere, and it is not close.** Kafka is the
> busiest tier on the wire at 6.8% of one node link — and it is sized by disk
> throughput long before that matters.

```
the binding constraints stay what they were:
    CPU for embedding        1,195 vCPU, 94 nodes
    RAM for the HNSW index   must not spill to disk, so it decides the shard count
```

One independent check that makes both numbers more believable:

```
the bandwidth derivation says    183.1 MiB/s of produce
the storage section said         208   MiB/s
    -> within 12%, derived two completely different ways
```

## Egress — the part that costs money

```
~954 GiB/day to clients   at $0.09/GB  ~=  $92/day,  ~$2,800/month
```

Small next to 158 nodes of compute, but worth stating — cross-AZ and egress
charges are the classic surprise in a plan that only counted instances.

## And the honest caveat

**DERIVED, not measured.** It multiplies measured *entry sizes* by assumed
*request and response sizes* (1 KiB in, 0.5 KiB out), and the response figure
comes from the ~190-character answers in the benchmark corpus.

```
real answers are LONGER, and every line scales linearly
answers averaging 1,500 characters  ->  client egress ~8x larger
                                    ->  still under 3 Gbps across 39 nodes
```

> **The conclusion survives being wrong about the input by an order of
> magnitude**, and that is the only reason it can be stated at all.

---

# R9 — the embedding service, and why its concurrency is 1

## What it is for

```
"How do I reset my password?"
        |
        v   all-MiniLM-L6-v2, running LOCALLY
        |
[0.0231, -0.0917, 0.0442, ... ]    384 numbers, 1,536 bytes
```

```
Tier 1   exact SHA-256 hash          needs NO embedding
Tier 2   nearest-meaning search      needs an embedding TWICE:
             once to SEARCH with, once to STORE with
```

> **The embedding service exists for Tier 2 only.** Turn Tier 2 off — the
> shipped default — and this entire 94-node tier does nothing at all.

## And it is not actually a service

```
A37:  embedding is a LIBRARY, running INSIDE the gateway process
```

```
WHAT IT SHOULD BE    its own deployment, its own HPA, scaling on
                     embeddings/second
WHAT IT IS           a Maven module the gateway calls in-process, inheriting
                     the gateway pod count
```

## The one thing it gets right

```java
// Embedding is CPU-bound work on the request path of a WebFlux application.
// Running it on a Netty event loop thread would stall every other request
// sharing that loop - with four cores and four event loops, a handful of
// concurrent embeddings would freeze the entire gateway, including the cache
// hits that need no embedding at all. It is the single most damaging mistake
// available in a reactive application, and it is invisible until the service
// is under load.
```

```
Netty has ~1 event loop PER CORE, each serving THOUSANDS of connections
30 ms of CPU on a loop = every connection on that loop frozen for 30 ms
```

```java
// Nothing in the gateway may call EmbeddingModel directly.
```

## Clear up what the 1 refers to — there are two numbers

```java
int threads = Math.min(model.maxConcurrency(), Runtime.getRuntime().availableProcessors());
```

```
on a 4-core pod   ->  4 embedding threads  ->  4 CONCURRENT embeddings
```

So the **service** is not single-threaded. The capacity plan 1 means something
narrower:

```
concurrency = 1   PER CORE.   One core does one embedding at a time. Full stop.
```

## Why a core cannot do two

```
A NETWORK CALL                      AN ONNX INFERENCE
send the request                    multiply
WAIT 300 ms doing NOTHING  <-----   multiply
                                    multiply
your core is IDLE                   ... for 29.7 ms solid
-> run 63 more on the same core     your core is 100% BUSY
                                    -> run NOTHING else on it
```

> **Concurrency is only free when the work is waiting.** Interleaving 64
> requests on one core works because 63 are blocked on a socket. There is
> nothing to interleave in a matrix multiply.

Two inferences on one core take **59.4 ms each**, not 29.7 — they time-slice the
same arithmetic unit.

```java
// Threads are capped at the model concurrency - normally the core count -
// because the work is already CPU-SATURATED and extra threads only add
// context switching.
```

## What that does to the arithmetic

```
throughput per core = 1 / 0.0297 = 33.7 embeddings/s per core

demand       28,148 /s
/ 33.7                 =    835 cores
/ 0.70 utilisation     =  1,195 vCPU
/ 16 vCPU per c7i.4xlarge  =  94 NODES
```

> **This is the only tier whose node count tracks its vCPU count exactly**,
> because concurrency 1 means one core = one unit of throughput.

```
GATEWAY     concurrency 64 per pod     63 are WAITING    ->  271 rps from ~1 core
EMBEDDING   concurrency 1 per core     nothing waits      ->   34 /s from 1 core
```

```
8x WORSE per core, and that is not inefficiency - it is the difference
between WAITING work and WORKING work.
```

## A stale number found in the code — NEW FINDING

The queue-depth constant is justified by the **refuted** 6 ms:

```java
/**
 * Two, so the deepest waiter is one inference behind the worker that will serve it:
 * at roughly 6 ms per inference that is about 12 ms of waiting, inside the 15 ms
 * Tier-2 budget.
 */
private static final int QUEUE_SLOTS_PER_WORKER = 2;
```

```
at  6 ms (assumed)   2 slots  ->  ~12 ms of waiting   inside the 15 ms budget  OK
at 30 ms (MEASURED)  2 slots  ->  ~59 ms of waiting   4x OVER the stated budget
```

```
the CONSTANT is still correct.  the REASONING for it is now WRONG.
```

The constant survives for a different reason, which the same comment gives:

```java
// Shallow is safe HERE SPECIFICALLY ... a rejected embedding is NOT A FAILED
// REQUEST. CompletionPipeline.tryTier2 catches it and returns empty, so the
// request falls through to the provider exactly as if Tier 2 had missed. The
// cost of shedding is ONE LOST CACHE HIT, not an error.
```

> **A refuted assumption survived inside a comment that justifies a live
> constant.** The same 6 ms that was corrected in the capacity plan was never
> chased into the code comments that depend on it.

And it makes the shallow queue *more* right, not less: at 30 ms a deep queue
would be even more punishing, and shedding even cheaper by comparison.

---

# R9 — why metering concurrency is 1 — a different reason entirely

## It is not CPU. It is ORDERING.

```java
subscription = receiver.receive()
        .groupBy(record -> record.receiverOffset().topicPartition())
        .flatMap(partition -> partition.concatMap(this::handleRecord))
                                        ^^^^^^^^^
                                        THIS is the 1
```

```
concatMap   one record at a time. Each FINISHES before the next STARTS.
flatMap     all at once, in whatever order they complete.
```

## Why ordering is required

Kafka guarantees order **within a partition**, and the key is the tenant.

```
consumer A reads requests = 40
consumer B reads requests = 40
A writes 41
B writes 41
    -> ONE INCREMENT VANISHED
```

> **Kafka hands you ordered records. `flatMap` immediately unorders them.**
> `concatMap` is what keeps the promise. The ordering guarantee you paid for
> with your partition key is only real if the CONSUMER preserves it.

## But the parallelism is still there

```
SEQUENTIAL   within one partition     (one tenant - order matters)
PARALLEL     across partitions         (different tenants - order irrelevant)
```

```
32 partitions  ->  32 records being processed AT THE SAME TIME
```

> **Concurrency is 1 *per partition*, not 1 overall.** I over-simplified this
> the first time I explained it.

## Where the 85 events/s comes from

```
throughput per partition = 1 / 0.0118 = 84.7 events/s

demand           92,593 /s
/ 84.7                     =  1,093 partition streams
/ 0.70                     =  1,557
/ 12.8 per node            =    122 NODES
```

## Why 11.8 ms for one INSERT

```
parse the JSON              ~0.1 ms
network to Postgres          round trip
the INSERT                   write + fsync to WAL
the rollup UPSERT            another statement
network back                 round trip
acknowledge the offset
                            -------
                             11.8 ms, almost ALL of it WAITING
```

## The two 1s, side by side

```
                        EMBEDDING                  METERING
------------------------------------------------------------------------
the 1 means             per CORE                   per PARTITION
why                     the core is SATURATED      ORDERING must be kept
what kind of work       CPU-bound, 100% busy       I/O-bound, 99% waiting
latency                 29.7 ms                    11.8 ms
throughput per unit     33.7 /s                    84.7 /s
can it be raised?       NO - physics               YES - batch the writes
the win if you try      nothing + context          122 nodes -> 2
                        switching
------------------------------------------------------------------------
```

> *"Both tiers model concurrency as 1, for opposite reasons. Embedding 1 is a
> physical fact — an ONNX inference saturates a core, so there is nothing to
> interleave and raising it buys nothing. Metering 1 is a design choice to
> preserve per-tenant ordering, and because its 11.8 ms is almost entirely
> network wait, batching 100 rows per round trip takes that tier from 122 nodes
> to 2. Recognising which kind of 1 you have is the difference between a
> 252-node saving and wasted effort."*

```
"so why not batch embedding too?"   ->  ONNX CAN batch - that is the real answer.
                                        32 prompts in one inference is faster
                                        than 32 separate ones. NOT measured
                                        here, and it needs the requests to
                                        arrive together.
```

---

# Corrections made to `R-spoken-answers.md` during this pass

Four stale claims, found by checking the code rather than the document.

```
1. R4  the rate limiter was documented as capacity 200 / refill 50.
       The committed config is capacity 100 / refill 20. Both the numbers and
       the worked arithmetic that followed them were corrected.

2. R4  a section headed "If Redis dies, nothing breaks" was true only of the
       CACHE. Authentication fails CLOSED, so a total Redis outage is 401 on
       every request - finding A57. The heading and the section were rewritten
       with the fail-open/fail-closed table.

3. R6  "Nothing writes outbox rows" was true until the provisioning flow was
       written. TenantProvisioningRepository now inserts the control_outbox row
       in the SAME transaction as the tenant and its first API key, and
       TenantProvisioningIT asserts the rollback property directly. Marked
       CLOSED.

4. R7  the closing line still said "sharding beyond one database is not
       [tested]". TwoShardRoutingIT (8 tests) and ReplicaReadIT (6 tests)
       closed that on 2026-12-02. Replaced with what is actually still
       undone: metering and audit do not route by shard.
```

> The pattern in all four: **a document that was accurate when written, and a
> code change that nobody chased back into it.** Same shape as the 6 ms
> surviving in the `QUEUE_SLOTS_PER_WORKER` javadoc.

# New findings from this pass

```
the vnode comment    "no measurable improvement above a few hundred" is wrong:
                     150 -> +10.2%, 500 -> +5.0%, for ~2 ms of extra startup
the 6 ms in a
javadoc              QUEUE_SLOTS_PER_WORKER is justified by the refuted 6 ms;
                     at the measured 30 ms the stated 15 ms budget is blown 4x.
                     The constant is still right, for a different reason.
gateway.tenant.v1    published atomically through the outbox and CONSUMED BY
                     NOBODY. What actually keeps the gateway Redis current is
                     the control-plane writing into it directly, with a 24 h TTL
                     and a 1-minute reconcile.
linger.ms = 20       at 271 rps per pod across 32 partitions, one event arrives
                     per partition every 118 ms - so the 20 ms window almost
                     never batches anything. Free, but not earning its name.
```
