# Interview questions the resume invites, and how to answer them

Every bullet on a resume is a promise. An interviewer reads it and forms the
next question before you finish speaking. This document works through the
**Multi-Tenant AI Gateway** entry bullet by bullet: what it claims, what gets
asked, and what to say.

Each answer is checked against the code. Where the honest answer is *"I did not
do that"*, it says so, because getting caught is worse than admitting it.

---

## The resume entry, as written

```
A gateway that sits in front of OpenAI-style providers and answers repeated
questions from cache instead of calling the model again. Built with Java 21,
Spring WebFlux and Kubernetes, in 9 modules, with HLD, LLD and 13 architecture
decision documents.

B1  Two-level cache. Redis exact match 2-5 ms. PostgreSQL pgvector HNSW on
    384-dimension embeddings. 69.6% of requests never reach the provider.
B2  Load tested with k6. 271 rps per 1-vCPU pod at 198 ms p50. Used it to
    size for 2 billion requests a day.
B3  Marked every number measured, derived or assumed. Measured 5 assumptions.
    One was wrong by 5x and nearly doubled my own estimate.
B4  Found that two questions about different records scored 0.9987 similar.
    Raising the threshold makes it worse. Ships off, with shadow mode.
B5  Consistent hash sharding, 150 virtual nodes, zero-downtime migration,
    streaming replication with failover. Tested against real containers.
B6  Resilience4j retry, circuit breaker, timeout, bulkhead. Written fail-open
    or fail-closed rule per dependency.
B7  Kafka with transactional outbox, idempotent consumers, dead letter topic.
    Prometheus, Grafana, Loki, Tempo. Helm, Terraform, 10 CI jobs.
```

---

# The five you will definitely be asked

Learn these first. Everything else is a branch off them.

```
1. "Walk me through one request."                   -> Q6
2. "How do you know 271 rps is real?"               -> Q12
3. "What is the 0.9987 thing?"                      -> Q20
4. "Why microservices for a solo project?"          -> Q3
5. "What would you do differently?"                 -> Q40
```

---

# Section A - the project summary line

## Q1. What does this actually do, in one sentence?

It sits between an application and a model provider, and when the same question
comes in twice it answers from cache instead of paying the provider again.

Then add the reason, because the number is the interesting part:

> *"Most production LLM traffic is the same questions repeated. A support bot
> answering 'how do I reset my password' five thousand times a day pays five
> thousand times for one answer. I measured 69.6% of requests never needing to
> reach a provider."*

## Q2. Why Spring WebFlux and not normal Spring MVC with virtual threads?

**One word: backpressure.**

The workload is almost entirely waiting, so virtual threads would have been
simpler and are the right default for most I/O services. The reason to choose
Reactor is that this is a fan-in to a rate-limited provider.

```
virtual threads are CHEAP
    -> 100,000 requests create 100,000 threads
    -> all of them queue on the provider
    -> the queue is UNBOUNDED, latency grows without limit
    -> the process dies holding requests nobody is waiting for

the cheapness is exactly what REMOVES THE NATURAL BRAKE
```

Reactor carries demand backwards through the chain, so a bounded bulkhead
**refuses** work rather than queueing it, and the refusal becomes a 503 while
the system is still healthy.

And streaming settles it: an abandoned SSE stream on a blocking model keeps
generating and keeps billing. Cancellation propagating upstream is native in
Reactor.

**The cost, stated before they ask:** no blocking call is allowed anywhere, and
I enforce it with an ArchUnit test rather than discipline. It already caught a
real `.block()` on the hot path.

## Q3. Why microservices for a project one person built?

This is a fair challenge and the honest answer is split.

```
DEFENSIBLE   metering and audit are separate because they have different
             retention rules, different consistency needs, and must never
             lose a write
ARGUABLY
WRONG        the indexer is small enough to live inside metering
```

The split is not by nouns, it is by **one question: is the customer waiting?**

```
the gateway        the ONLY service a customer waits for
metering, audit,
indexer, control   all work AFTER the customer has gone
```

And the arithmetic backs it, because each service sees different demand from
the same traffic:

```
metering       every request          92,593 events/s
audit          every request          92,593 events/s
indexer        distinct prompts only   9,259 events/s   10x fewer
control-plane  per tenant LIFETIME     0.1 requests/s
```

> Say the "arguably wrong" part out loud. **Admitting a split you are unsure
> about is more convincing than defending all five.**

## Q4. What is an Architecture Decision Record and why 13?

A one-page document per significant decision: the context, the options, what
was chosen, and **what was rejected and why**.

The rejected half is the valuable half. ADR-0005 is only interesting because it
records that a leaky bucket was considered and refused, since real API clients
are bursty.

Name two or three so it is clearly real:

```
0001  WebFlux over virtual threads       backpressure
0007  which queries may read a replica   cited by the code itself
0008  outbox only off the hot path       why the gateway does NOT use it
```

## Q5. You built this alone. How do I know it is not just AI-generated code?

Point at the things AI does not produce:

```
a measurement that made my own plan WORSE (87 nodes -> 158)
62 logged findings, including defects in MY OWN code
a feature deliberately SHIPPED DISABLED because measuring it said so
four stale claims found in my own documentation and corrected
```

> *"The clearest evidence is that I keep finding my own mistakes and writing
> them down. There are 62 findings in the repo and most of them are about code
> I wrote."*

## Q6. Walk me through one request.

Eight stages. Stages 1 to 4 can only ever say no.

```
1  the request arrives on Netty
2  AUTHENTICATION      hash the API key, look it up in Redis
3  RATE LIMIT          Lua token bucket in Redis
4  ADMISSION CONTROL   is this pod already at 64 in flight?
5  TIER 1              exact SHA-256 match in Redis           HIT -> done, 2-5 ms
6  TIER 2              nearest-meaning search in pgvector     HIT -> done
7  THE PROVIDER        call OpenAI, 300-2000 ms, costs money
8  AFTER RESPONDING    publish 3 events to Kafka, fire and forget
```

**The detail worth volunteering:** rate limiting runs *before* the cache. A
tenant hammering one cached prompt costs no vendor money but still eats Redis
connections, event-loop time and a pod's attention. Cheap bill, real denial of
service.

---

# Section B1 - the two-level cache

## Q7. Why two levels? Why not just one?

They catch different things and cost different amounts.

```
TIER 1   exact match, SHA-256 key, Redis
         2-5 ms, microseconds of CPU to build an entry
         catches the SAME question asked again

TIER 2   meaning match, 384-number vector, PostgreSQL + pgvector
         ~30 ms of CPU to build an entry
         catches a REWORDED question
```

```
"How do I reset my password?"           -> Tier 1 catches a repeat
"What is the way to reset a password?"  -> only Tier 2 can catch this
```

Tier 1 is cheap and narrow. Tier 2 is expensive and broad. Running the cheap
one first means the expensive one only sees what the cheap one missed.

## Q8. How is the cache key built?

SHA-256 over everything that can change the answer:

```
tenant + model + temperature + topP + maxTokens + tools
       + message count + every message
```

Two things left out deliberately:

```
stream           a streamed request SHOULD hit an entry a buffered one stored.
                 Same answer, different delivery.
idempotencyKey   it identifies ONE RETRY of one call. Include it and every
                 retry gets its own key, which destroys the cache.
```

## Q9. (Follow-up) Was there a bug in the key?

Yes, and it is the best story in this area. The first version concatenated the
fields:

```
tenant "acme"  + model "gpt-4"   ->  "acmegpt-4"
tenant "acmeg" + model "pt-4"    ->  "acmegpt-4"      THE SAME KEY
```

Two tenants, one key. A tenant who picks their own identifier could
**deliberately** craft one that collides and read another tenant's answers.
That is a security bug wearing a formatting bug's clothes.

The fix is one line - hash each field's **length** before the field:

```java
putInt(digest, bytes.length);   // <- this line is the fix
digest.update(bytes);
```

```
4 acme 5 gpt-4     can no longer be confused with
5 acmeg 4 pt-4
```

## Q10. Why is the Redis key shaped like that?

```
{tenant:acme}:c1:3f9a1c...0000
 ^^^^^^^^^^^^  ^^  ^^^^^^^^^^^
 hash tag      ns  the fingerprint
 13 bytes    + 4  + 64            = 81 bytes, always
```

The braces are a **Redis Cluster hash tag**. Redis hashes only what is inside
them, so every key for one tenant lands on the same node. Without it, a
multi-key operation for one tenant would be refused outright.

`c1` keeps cache entries apart from that tenant's rate-limit bucket and quota
counter, which share the same hash tag.

## Q11. What is HNSW and why that index?

A road network in layers.

```
top layer     motorways between distant points
middle        main roads
bottom        every small street
```

Land on the top layer, travel toward the target in large jumps, drop a layer,
repeat. A few hundred points visited instead of twelve million.

```
m = 16              how many neighbours each point remembers
ef_construction=64  how hard it searches while BUILDING the index
```

Both are pgvector's defaults, written out explicitly rather than omitted so it
is clear the knob was seen and not turned.

> Do **not** claim they were tuned. If asked "what did 8 and 32 give you?",
> the honest answer is that tuning needs a real corpus and the measurement here
> only had 500 rows.

**If they push on `m`,** there is a measured answer: I ran the project's own
ring and index parameters and found 150 virtual nodes gives +10.2% load
imbalance against 500's +5.0%, for about 2 ms more startup time. Different
parameter, same lesson: the default was reasonable and not measured until I
measured it.

---

# Section B2 - the k6 measurement

## Q12. How do you know 271 requests per second is real?

Three independent numbers agree, which is why this one is trustworthy:

```
Little's Law predicts     323 rps     (64 in flight / 198 ms)
k6 measured             271.3 rps     = 84% of theory; the gap is CPU on
                                        the hit path
the hit ratio predicts  0.696 x 4 ms + 0.304 x 650 ms  ~= 200 ms
                                        vs 198 ms MEASURED
```

> **The hit ratio and the latency were measured separately and each predicts
> the other.** That agreement is the strongest evidence in the whole project.

And the hit ratio held at 0.696 / 0.694 / 0.699 across 1, 2 and 3 pods. That
matters more than the rps, because if it had drifted the three measurements
would be of three different systems - a pod serving cheap cache hits does far
more rps than one serving expensive provider calls.

## Q13. How did you get from one pod to 2 billion a day?

Division, and that is the point.

```
2,000,000,000 / 86,400      =  23,148 rps average
x 4 peak-to-average         =  92,593 rps at peak
/ 271.3 rps per pod         =     342 pods
/ 0.70 utilisation          =     488 pods
/ 12.8 pods per node        =      39 nodes
```

> **Nothing clever happens there. Which is exactly why the quality of the
> inputs is everything.**

The 0.70 is a chosen policy, not a measurement: a fleet sized to 100% of peak
has no headroom for a node failure or a spike.

## Q14. What did the load test NOT include?

Volunteer this. It is the question that separates a careful answer from a
confident one.

```
KAFKA WAS OFF        publishing is two serialisations and two sends per
                     request, and its CPU cost has never been measured
TIER 2 WAS OFF       which is why embedding is costed separately
```

```
so 271.3 rps is the gateway doing LESS than production would.
The real number is LOWER, by an unmeasured amount.
```

## Q15. What happens if you push past 271?

It does not plateau. **It collapses.**

```
concurrency 64   ->  271.3 rps at 198 ms    HEALTHY
concurrency 90   ->  347 rps -> 55 rps      COLLAPSE
```

And the mechanism is the interesting part:

```
a deeper queue than the 500 ms Redis timeout
    -> the Tier-1 lookup TIMES OUT
    -> a timeout looks EXACTLY LIKE A CACHE MISS (it fails open)
    -> EVERY request becomes a paid provider call
    -> 800 ms instead of 30 ms
    -> WHICH MAKES THE QUEUE DEEPER
```

```
the 69.6% hit ratio drops toward zero exactly when it is needed most,
and NOT ONE ERROR IS LOGGED, because fail-open is working as designed
```

So `max-in-flight: 64` is not a throughput setting. It is **"past here the
system enters a state it cannot climb out of."**

---

# Section B3 - measured, derived, assumed

## Q16. What does labelling numbers achieve?

```
MEASURED   a run produced this number, and I can name the run
DERIVED    arithmetic on measured numbers
ASSUMED    somebody picked it. Including me. Especially me.
CHOSEN     a policy, not a guess (0.70 utilisation)
```

> **The failure is never a wrong number. It is a mislabelled one.** A wrong
> measurement gets re-measured. A guess wearing a measurement's label never
> gets checked.

When the plan was written, 2 of 10 inputs were measured. I then measured 5
more.

## Q17. Which assumption was wrong by 5 times?

The embedding cost. I had written ~6 ms. Five runs of 500 prompts each:

```
33.57, 30.54, 26.37, 24.16, 33.67 ms      mean 29.7
```

**Not one of five runs was within 4x of the assumption.** And it drives the
entire embedding fleet:

```
                   at 6 ms (assumed)    at 30 ms (measured)
embeddings/core/s                167                     34
embedding vCPU                   242                  1,193      4.9x
embedding nodes                   19                     94
TOTAL FLEET                       87                    158
```

## Q18. (Follow-up) Does that mean your design was wrong?

No. It **sharpened** the argument.

```
embedding is the dominant cost of this system,
FIVE TIMES more dominant than I assumed,
and keeping it on the request path was never going to work
```

```
BEFORE   "embedding should probably be its own service"   an OPINION
AFTER    "embedding is 1,193 of 1,580 vCPU, and on the
          request path a pod does 4-8 rps"                a FACT
```

> Reporting a result that nearly doubles your own estimate is the only kind
> that proves you were measuring rather than confirming.

## Q19. Is there a measurement you refused to use?

Yes, and it is worth telling.

```
vector search:  115 ms, 164 ms, 296 ms
                over 313-500 rows, on a machine that was swapping
```

Three runs nearly 3x apart, on a table far too small for HNSW to behave as it
will at 12 million rows. **That is not evidence of anything.**

So ~100 ms stays labelled an assumption, now explicitly untested. And the whole
PostgreSQL tier turns on it:

```
at 100 ms per query  ->  126 shards and 378 nodes
at   5 ms per query  ->    3 shards and   9 nodes
```

> **The shard count is unknown - a 42x range.** I could have averaged those
> three runs to 192 ms and called it measured. Three runs 3x apart on the wrong
> sized table average to a confident-looking lie.

---

# Section B4 - the 0.9987 finding

## Q20. Explain the 0.9987 thing.

My load corpus generated prompts from a template:

```
"Explain requirement demo-...-7-1"
"Explain requirement demo-...-8-1"
```

```
DIFFERENT QUESTIONS.
Scored 0.9987 similar.
```

Measured against real paraphrases from the same corpus:

```
0.9987   WRONG ANSWER      (requirement 7 vs requirement 8)
0.9101   right answer      genuine paraphrase, payment methods
0.8308   right answer      genuine paraphrase, resetting a password
0.5093   right answer      genuine paraphrase, business hours
```

**The wrong answer scores higher than every right one.**

## Q21. So just raise the threshold?

That makes it worse, and this is the part that inverts everyone's intuition.

```
set it to 0.95  ->  serves the wrong answer, blocks two right ones
set it to 0.99  ->  serves the wrong answer, blocks ALL of them
set it to 0.50  ->  serves the wrong answer, and more besides
```

```
there is NO threshold that admits a real paraphrase and rejects that pair
```

> You cannot fix it by tuning. **The number you would tune is the number that
> is broken.**

## Q22. Why does it happen?

Cosine similarity measures **the overall shape of the sentence**. Two prompts
from one template differing in a single identifier are 98% identical text.

```
"Summarise order 88213"
"Summarise order 88214"
            ^^^^^
            21 characters identical, 1 different
```

```
the ONE TOKEN carrying the ENTIRE MEANING is INVISIBLE to the score
```

The model is not broken. It correctly reports that the sentences are nearly
identical. They **are** nearly identical. They just mean different things.

And this is the shape of real API traffic, because it is machines calling
machines.

## Q23. What did you do about it?

```yaml
tier2-enabled: false     # shipped default
shadow-mode:   true
```

Shadow mode runs the lookup, logs **both prompts** and what it would have
served, and serves nothing. You measure your own false-hit rate on your own
traffic, then decide.

**And there was a bug in the logging**, which is the detail worth adding.
Until 2026-11-15 it logged only the stored prompt:

```
BEFORE   tier-2 SHADOW ... wouldHaveServed="Explain requirement ...-7-1"
```

A reviewer reads that and cannot tell whether the caller asked about 7 or 8. A
correct match and a false hit printed **identically**.

> The one number shadow mode exists to produce was **uncountable**, and the
> feature looked like it was working perfectly.

## Q24. Why is this worse than a normal bug?

```
switch it on and the hit ratio GOES UP
the dashboard looks BETTER
the customer gets the wrong order summarised
```

> **The failure mode of this bug is a metric improving.** Nothing alerts.
> Nothing throws. The only way to find it is to compare the two prompts by
> hand - which is exactly what the shadow log line exists to let you do.

## Q25. What would actually fix it?

None of this is built, and say so:

```
compare the LEXICAL DIFF and refuse when two prompts differ only in a
    numeral or an unknown token - that difference IS the question
or scope the cache per template, hashing the prompt with identifiers masked
or default off and opt in PER ROUTE
```

The last one is the real gap: eligibility is currently a global flag plus a
1,000-character guard, and it should be per route - because nearly every real
app sends policy questions and record lookups through the same endpoint.

## Q26. Is there another Tier-2 trap?

Yes, a different one with the same shape.

```java
private static final int TIER2_MAX_PROMPT_CHARS = 1_000;
```

The model accepts 256 tokens and **silently truncates** past that.

```
two 4,000-word documents, identical for their first 256 tokens
    ->  THE SAME VECTOR
    ->  similarity 1.0 for unrelated prompts
```

**No threshold can catch this**, because the distinguishing text was thrown
away before the comparison happened. That is why the length check is a hard
guard, not a tuning knob.

---

# Section B5 - sharding and replication

## Q27. Why consistent hashing and not a simple modulus?

```
4 shards:   hash('acme') % 4  =  2    ->  shard 2
5 shards:   hash('acme') % 5  =  1    ->  shard 1    MOVED
```

Change the divisor and **~80% of tenants** map somewhere new. That is not a
migration, it is an outage.

Consistent hashing puts shards and tenants on a circle. A tenant belongs to the
first shard clockwise. Adding a shard takes over only the arc behind it.

```
4 -> 5 shards      modulo:           ~80% of tenants move
                   consistent hash:  ~20%
```

```
adding the n-th shard moves about 1/n of the data
```

## Q28. How is the ring implemented? A library?

No, about eight lines, because the data structure does the work.

```java
TreeMap.ceilingEntry(hash)   // the first shard CLOCKWISE
   ... or firstEntry()       // WRAP past 2^64 - the line people forget
```

```
a TreeMap IS the circle.  ceilingEntry IS clockwise.
```

**`firstEntry()` is the bug everyone ships.** If a tenant's hash is past the
last shard's point, `ceilingEntry` returns null. On a circle you keep going and
come back to the start. Forget it and a slice of your tenants get a
NullPointerException instead of a shard.

Hash is MurmurHash3, seed `0x9747b28c`. Not cryptographic, because nothing here
is adversarial and Murmur is far faster with excellent distribution. **The seed
is fixed forever** - change it and every tenant moves, which is the exact
catastrophe consistent hashing exists to prevent.

## Q29. Why 150 virtual nodes?

With one point per shard the arcs are randomly sized - one shard could own 40%
of the circle by luck. 150 small arcs average out.

And I measured it against the real ring:

```
vnodes   mean worst imbalance
1        +1697%          <- the scheme simply DOES NOT WORK
20         +30%
150        +10%
500         +5%
```

```
150 is Ketama CONVENTION, not a tuned value.
500 would halve the imbalance for about 2 ms more startup time.
```

> My own code comment says "no measurable improvement above a few hundred" and
> **that is wrong** - my measurement is what shows it. Saying so is better than
> defending it.

## Q30. How do you move a tenant with no downtime?

Three states in a Redis hash, so every pod sees the same thing:

```
(nothing)            normal - the ring decides
pause                reject this tenant's writes, 503 tenant_migrating
dual:<from>:<to>     write BOTH shards, read only <from>
```

```
1. flip to dual:shard-1:shard-4    writes go to BOTH; reads still shard-1
2. copy the backlog 1 -> 4         nothing moves under you: every NEW write
                                   already lands in both
3. verify the two agree            CHECKSUM, not row count
4. clear the state                 the ring routes to shard-4
```

Step 2 is the clever part: **the copy is chasing a stationary target**, because
step 1 already redirected new writes to both sides.

## Q31. Why does a read ignore the ring during a migration?

Because the ring is **per-pod configuration**, and a config reload is a rolling
restart.

```
for a minute or two:
    pod A has reloaded    ->  4 shards  ->  route(acme) = shard-4
    pod B has not yet     ->  3 shards  ->  route(acme) = shard-1
```

```
two pods. two different answers. THE SAME INSTANT.
```

The note in Redis is **shared**. Both pods read it and both return the source.

> **The ring config is per-pod. The note is shared.** That is the whole reason
> the override exists.

## Q32. Why a checksum and not a row count?

A row count passes when **the right number of wrong rows** arrived.

```
50 of them are the WRONG rows
a TEXT column was truncated in transit
a numeric came back 0.30000000000000004
```

So fingerprint the content of every row and compare one value per side. Three
columns are excluded deliberately:

```
id            a PER-SHARD BIGSERIAL - the same logical row has a DIFFERENT id
              on each shard, so including it guarantees a mismatch on
              CORRECTLY COPIED DATA
hit_count     moves on its own while traffic is served
last_hit_at   the same
```

## Q33. How did you prove the sharding actually works?

Until 2 December I was saying it was **not** proven, because all 67 ring tests
ran against a `TreeMap` with one database deployed. Two integration tests
closed it.

```
TwoShardRoutingIT   8 tests, TWO real Postgres containers
                    each container announces its own identity in a whoami
                    table, so a routed client can be ASKED which server
                    replied and compared with the ring's prediction

ReplicaReadIT       6 tests, a real pg_basebackup STANDBY
                    MEASURED  96.5 ms replication delay
                    MEASURED  1.073 s lag tripped failover to the primary
                    MEASURED  0.868 s and reads returned, no human involved
```

> `whoami` and `pg_is_in_recovery()` are **the server's own answers.** The test
> cannot fake which server replied, which is what makes it a proof rather than
> a restatement of the routing code.

## Q34. How does replication actually work?

It reuses the crash-recovery log.

```
Before Postgres changes a data file, it writes what it is about to do into
the Write-Ahead Log. That log already records every change, in order.
Replication is: SEND THAT LOG TO ANOTHER MACHINE AND LET IT REPLAY.
```

The standby is permanently in "recovering from a crash" mode, and the crash
never ends. That is literally what `pg_is_in_recovery()` reports.

```
walsender       on the PRIMARY. Reads the WAL and streams it.
walreceiver     on the STANDBY. Receives it and writes it to disk.
startup process on the STANDBY. APPLIES it. This is the one you can PAUSE.
```

**I wrote no replication code.** It is five config flags, one `pg_hba.conf`
line, and `pg_basebackup -R`. What I wrote is the part applications get wrong:
measuring the lag and deciding per query whether a stale read is acceptable.

## Q35. Which queries can read a replica?

```
writes                  ->  primary, ALWAYS
read-after-write        ->  primary (you just wrote it; you must see it)
ordinary cache lookups  ->  replica (a stale miss costs money, not correctness)
```

> The question is never *"can this go to a replica?"* but **"what does this
> query do if it reads data five seconds old?"** Wrong result goes to the
> primary. Slightly more money goes to the replica.

Which is why the budget check may not use a replica: a stale quota read lets a
tenant overspend.

---

# Section B6 - resilience

## Q36. What happens when the provider goes down?

Six mechanisms, each for a different failure, composed in a deliberate order:

```java
Retry ( CircuitBreaker ( TimeLimiter ( Bulkhead ( call ) ) ) )
```

Two orderings carry weight:

```
TIMELIMITER INSIDE THE BREAKER
    otherwise a timeout is never RECORDED as a failure, so a provider that
    stops answering entirely - the worst case - never opens the circuit and
    every request waits the full 30 s forever

RETRY OUTERMOST
    so each attempt re-enters the whole stack: a fresh breaker check, a fresh
    timeout, a fresh permit
```

## Q37. Why only two retry attempts?

Three reasons, strongest first:

```
1. there is a FALLBACK PROVIDER. A third attempt at a broken provider is
   strictly worse than a first attempt at a healthy one.
2. 5 attempts = 2.5x the load on a failing service for the SAME useful work.
   That is how a brownout becomes an outage.
3. 30 s per attempt x 5 = 150 s, and no client is still listening.
```

And the predicate does the real work:

```
timeout, connection reset, 503   RETRY - probably transient
400 bad request                  NEVER - it fails identically forever
429 rate limited                 NEVER - the provider just said "too much"
```

> **A retry is only correct when the next attempt might differ from the last.**

## Q38. What does fail-open versus fail-closed mean here?

```
Redis cache          FAIL OPEN     the cache saves money, so losing it costs
                                   money not uptime
Redis rate limiter   FAIL OPEN     a limiter outage must not take the product
                                   down
Redis API keys       FAIL CLOSED   "Redis is down so let everyone in" has no
                                   acceptable reading
```

> **Fail open for a cost optimisation. Fail closed for a security control.**

And the honest consequence, volunteered rather than extracted:

```
a TOTAL Redis outage is 401 on EVERY request. The gateway is DOWN.
```

That is logged as A57. The fix would be a short-lived in-process copy of the
key index. It is not written.

---

# Section B7 - Kafka, outbox, operations

## Q39. Why does the customer not wait for Kafka?

Two reasons.

```
LATENCY     waiting for a broker acknowledgement is ~3 ms, and a Tier-1 hit
            is budgeted UNDER 2 ms. The telemetry write would be the single
            most expensive part of the fastest path, on 70% of traffic.

STREAMING   the usage record needs a final token count that does not exist
            until the stream ends. "Publish then respond" forces you to
            BUFFER THE WHOLE STREAM, which destroys the point of streaming.
```

And the sentence that settles it:

> **A dropped usage event costs a fraction of a cent. 3 ms on every request
> costs the latency budget the product is sold on.**

The loss is bounded, too: metering is idempotent, so the failure mode is
**under**-billing a few requests, never double-billing.

## Q40. (The one everyone asks) What would you do differently?

Have four ready. Lead with the biggest.

```
1. THE CONSUMER TIER IS SIZED WRONG, AND THE FIX IS TWO LINES
   metering + audit + indexer = 257 of 417 nodes, because each writes ONE
   ROW PER DATABASE ROUND TRIP. The 11.8 ms is almost entirely network and
   disk wait - you pay it once whether you carry 1 row or 100.
       batched x100  ->  5 nodes.  A 252-NODE SAVING.
   Bigger than every other optimisation combined. It is a bufferTimeout and
   a multi-row insert.

2. EMBEDDING SHOULD BE ITS OWN SERVICE
   It is a library on the request path. 29.7 ms of CPU per call drops a
   Tier-2 pod to 4-8 rps. It needs its own autoscaler, scaling on
   embeddings per second.

3. A FULL MISS EMBEDS THE SAME PROMPT TWICE
   Once for the lookup, once for the write-back. The vector is already in
   hand. Carrying it forward halves the single most expensive thing the
   gateway does.

4. METERING AND AUDIT DO NOT ROUTE BY SHARD
   The gateway does. Those two write to one database and would be the first
   thing to break when a second shard goes live.
```

## Q41. What is still not proven?

Say this unprompted at the end. It lands better than being asked.

```
NOT MEASURED   the circuit breaker opening against a REAL failing provider.
               Its thresholds are reasoned and stub-tested, never driven by
               an outage.
NOT MEASURED   bulkhead isolation with two providers, one slow.
NOT MEASURED   vector search at 12 million rows - which is why the shard
               count is a 42x range.
NOT VALIDATED  no money figure has ever been checked against an invoice.
               Every measurement used a mock provider that ESTIMATES token
               counts from character counts.
NOT RUN        the Kubernetes two-shard-plus-standby manifest is written and
               has never run: 650 MB free of 7,413 on this laptop.
```

> *"Defensible is not measured."* Being the person who draws that line is the
> point.

---

# How to use this

```
FIRST     learn Q6 (one request), Q12 (is 271 real), Q20 (0.9987),
          Q3 (why microservices), Q40 (what would you change)
          Those five cover most of a 45-minute conversation.

SECOND    for each number you say out loud, know whether it is
          MEASURED, DERIVED or ASSUMED. If you cannot say which,
          do not say the number.

THIRD     volunteer one limitation per topic BEFORE being asked.
          Q14, Q19, Q29, Q38 and Q41 are all designed for this.
```

## The three sentences that do the most work

> **"69.6% of requests never reach a vendor - that is measured, on one pod, at
> 271 requests a second."**

> **"I measured five of my own assumptions. One was wrong by five times and it
> nearly doubled my own fleet estimate, from 87 nodes to 158."**

> **"Two prompts about different records scored 0.9987 similar, higher than
> every genuine paraphrase - so raising the threshold makes it less safe, and
> the feature ships disabled."**

## And one rule

> **Never quote 81.8%.** It was 69.6% measured plus an assumed 40% Tier-2 rate,
> it appears nowhere in the repo, and it describes a configuration that ships
> disabled. `69.6%` is a figure you can defend for twenty minutes. `81.8%`
> collapses on the first follow-up.
