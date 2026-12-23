# Spoken answers — the second pass

One page per question, in the order the questions arrive. See
[REVISION-PLAN.md](REVISION-PLAN.md) for the full list and where the depth lives.

These are written to be **said out loud**, not read. Each one has an opening
line, one number, and a deliberate hook that chooses the follow-up question.

---

## R1 — The 60-second pitch

> *"Tell me about this project."*

I built a multi-tenant AI gateway with a two-tier semantic cache.

The problem is that most production LLM traffic is the same questions asked over
and over, and every one of them is billed. A support bot answering *"how do I
reset my password"* five thousand times pays five thousand times for one answer.

So the gateway sits in front of any OpenAI-compatible provider and answers
repeats from cache. Tier 1 is an exact hash match in Redis — 2 to 5 ms. Tier 2
is a semantic match in pgvector, so a *reworded* question still hits.

**69.6% of requests never reach a vendor** - measured, on one pod, at 271
requests a second, and I scaled that to a fleet for two billion a day.

The part I would want to talk about is what measuring it honestly turned up —
including a cache failure mode where raising the similarity threshold makes it
*less* safe, not more.

### Why it is shaped that way

- **What it is, not how it is built.** No framework names in the first sentence.
- **The problem is concrete.** Five thousand times for one answer, not "costs are high".
- **One number.** `69.6%` is the whole value proposition. Four numbers and they remember none.
- **And it is the MEASURED one.** An earlier draft of this pitch led with 81.8%,
  which is 69.6% plus an *assumed* 40% Tier-2 hit rate on the remainder. That
  number appears nowhere in the repo, cannot be traced to a run, and describes a
  configuration that ships disabled. See R9: a figure that sounds precise and has
  no run behind it is the most dangerous kind, and leading with one invites the
  one question you cannot answer.
- **It hands over the next question.** The threshold line is counter-intuitive, so they ask —
  and it is the strongest story. The pitch is a menu.

### The careful bit

Never say *"designed for billions"* without immediately saying what was
measured. *"I measured one pod and calculated the fleet from it"* is stronger,
because it shows you know the difference between a measurement and an
extrapolation.

### Follow-ups it invites

| they ask | go to |
|---|---|
| "what's the second tier for?" | R5 |
| "how do you know 271 is real?" | R9 |
| "what's this threshold thing?" | R11 |

---

## R2 — One request, end to end

> *"Walk me through what happens to a request."*

Eight stages, and the order is the whole design: **each stage sits where it
rejects the most work for the least cost.**

```
1  validate          pure CPU, no I/O
2  rate limit        1 Redis round trip
3  budget            2 Redis reads (off by default)
4  admission control in-memory counter
5  Tier 1            Redis exact hash          ~2 ms
6  Tier 2            embed + pgvector ANN      ~30 ms embed + search
7  upstream          the vendor                 300-2000 ms, billed
8  store             both tiers, fire and forget
```

Stages 1 to 4 are all **rejection** — they only ever say no. Nothing expensive
happens until stage 5. Validation is first because rejecting an oversized prompt
costs nothing at all; upstream is last because it is the only genuinely
expensive step.

### The one detail that shows you thought about it

**Rate limiting comes *before* the cache, not after.**

The naive order is cache first — why rate-limit a request that is free to serve?
Because it is not free. A tenant hammering one cached prompt would consume
unlimited capacity: Redis connections, event-loop time, a pod's attention. Cheap
for the vendor bill, still denial of service for everyone else.

The budget gate has a sharper version of the same reason: **a cache hit spends
the tenant's quota.** If the budget were checked after the cache, an exhausted
tenant would be served every cached answer for free forever.

### Where it is in the code

[CompletionPipeline.java:155-200](gateway/src/main/java/io/vasanth/gateway/pipeline/CompletionPipeline.java#L155-L200)
is the whole chain, and it reads like the list above:

```java
return validate(request)
        .then(Mono.defer(() -> rateLimitGate.check(request.tenantId())))
        .then(Mono.defer(() -> budgetGate.check(request.tenantId())))
        .then(Mono.defer(() -> withAdmissionControl(serve(request))))
```

and `serve` is three lines, the fall-through from cheap to expensive:

```java
return tier1.get(key)
        .switchIfEmpty(Mono.defer(() -> tryTier2(request, key, promptText)))
        .switchIfEmpty(Mono.defer(() -> callUpstream(request, key, promptText)));
```

### Two things to say if they dig

**`Mono.defer`, not a bare call.** `then(x)` evaluates `x` when the chain is
*assembled*, so `rateLimitGate.check(...)` would run even when validation had
already failed. Deferring makes the laziness explicit instead of relying on
every collaborator returning a cold publisher — which nothing enforces.

**Stage 8 never delays the response.** The usage event and the budget drawdown
both happen after the response is assembled, fire-and-forget. What that risks is
enforcement accuracy, not billing accuracy: the authoritative figure is written
to `usage_ledger` by the metering service, from the Kafka event, idempotently.

### Follow-ups it invites

| they ask | go to |
|---|---|
| "what is admission control?" | R8 |
| "what happens on a streaming request?" | below |
| "how does the event reach metering?" | R6 |

**Streaming, in one sentence:** it consults neither tier and populates neither,
because reassembling a response from deltas in order to cache it means buffering
every streamed response in memory, and at high concurrency that costs more than
the hit rate buys. It *is* admission-controlled though — and it was not until
2026-11-16, which had it backwards: a stream is the longest-lived request shape
there is, so the requests holding a pod's resources longest were the only ones
that could not be shed.

---

## R3 — Five services, and why they are separate

> *"Why microservices? Why not one application?"*

Five services, and **only one of them is in the request path.**

```
gateway         the front counter   - serves every request, the only sync service
control-plane   reception desk      - signs tenants up, hands out keys
metering        the meter reader    - records what was used, for billing
audit           the logbook         - writes down who asked what, permanently
indexer         the filing clerk    - files answers so Tier 2 can reuse them
```

The gateway answers and then drops three events into Kafka. The other three
services consume them. **Nobody waits for any of that.**

### Why they are split — the real answer

Not "scalability". The honest answer is that these four things differ on axes
that force separate deploys:

| | scales with | can it be down for an hour? | writes |
|---|---|---|---|
| gateway | request rate — 488 pods | **no** — that is the outage | never blocks on one |
| control-plane | tenant count — 2 pods | yes, nobody notices | transactional + outbox |
| metering | request rate | yes, Kafka holds the backlog | **must not lose one** |
| audit | request rate | yes, same | append only, never updated |
| indexer | distinct prompts | yes — **and cache quality just drops** | bulk |

Three things fall out of that table:

1. **Different scaling axes.** The gateway scales with traffic; the control-plane
   is touched once per tenant *lifetime*. Putting them together means scaling a
   signup form to 488 replicas.
2. **Different failure tolerance.** The indexer can be down all afternoon and
   nothing breaks — Tier 2 just stops improving. Metering down means you cannot
   bill. Those two must not share a deployment, because then they share a blast
   radius and the weakest guarantee wins.
3. **Different consistency needs.** The control-plane needs a transactional write
   plus an outbox, so a tenant's config and the event announcing it cannot
   diverge. The gateway must never block on a write at all. Opposite
   requirements, same codebase, is how you end up with one of them wrong.

### The line to land it

> **"The split is along the synchronous boundary, not along the nouns."**

The usual bad microservice split is one service per database table — `UserService`,
`OrderService` — which just turns method calls into network calls. Here the cut
is: *is the customer waiting?* One service is, four are not, and that boundary is
Kafka.

### Be honest about the cost

It is nine Maven modules for a system one person runs. The split is defensible
for metering and audit — regulated data, different retention, must not lose
writes — and it is **arguably over-split for the indexer**, which is small
enough to live inside metering. What it bought is independent deploys: pushing a
new similarity threshold does not restart the thing that bills people.

### One service that should exist and does not

**Embedding is a library, not a service** — it runs in the gateway's own process,
on the request path. The measurement in R9 says that is wrong: at 30 ms per
embedding it is the dominant cost of the whole system, and a pod serving Tier 2
managed 4-8 rps. The fix is to make it the sixth service, behind its own
autoscaler, so it scales on *embeddings per second* instead of inheriting the
gateway's pod count. That is logged as `A37` and not yet done.

Saying that out loud is better than hiding it: it shows the measurement changed
the design.

### Follow-ups it invites

| they ask | go to |
|---|---|
| "what exactly is in those three events?" | R6 |
| "what's an outbox?" | R6 |
| "why is embedding so expensive?" | R9 |

---

## R3 again, in plain words — the restaurant

The table version above is for revision. This is the version to explain from.

A restaurant has five people:

- **the waiter** — takes your order, brings your food. **You sit and wait for him.**
- **the office person** — gave you a membership card months ago. Not involved tonight.
- **the bill writer** — notes what you ate, *after* the food is on the table.
- **the diary keeper** — writes "table 4, 8 PM, chicken" in case an inspector asks next year.
- **the fridge person** — packs tonight's curry away so tomorrow's order takes one minute, not thirty.

```
waiter        = gateway          the only service you wait for
office        = control-plane    signs tenants up, issues keys
bill writer   = metering         usage for billing
diary keeper  = audit            who asked what
fridge person = indexer          stores answers for Tier 2
```

> **Only the waiter makes you wait. The other four work after you have gone.**

The waiter does not walk over and brief each of them — that would make him slow.
He drops **three notes into a post box** and goes back to serving. The post box
is Kafka. He never checks whether anyone collected them. If the fridge person
went home early, the notes wait.

### Why not one person doing all five jobs

**1. You need different numbers of them.** Forty tables means forty waiters. It
still means *one* office person, because people sign up once, not every evening.
Gateway runs 488 pods; control-plane runs 2. One program means 488 copies of a
signup form.

**2. Some jobs can stop for an hour, and one cannot.** Fridge person absent:
dinner still works, just slower and costlier. Bill writer absent: food goes out,
billing catches up later from the post box. Waiter absent: the restaurant is
shut. If all five are one program, a crash while storing something in the fridge
**kills the waiter too** — a harmless problem just closed the restaurant. That is
blast radius.

**3. You want to change one job without stopping the others.** Tuning what the
fridge person keeps should not restart the thing serving customers.

### The line

Most splits are by **nouns** — UserService, OrderService — which just turns
function calls into network calls. This one is by a different question:
**is the customer waiting?** One service is, four are not, and the line between
them is Kafka.

> *"I split along the synchronous boundary, not along the nouns."*

### The honest parts

The indexer is **probably over-split** — small enough to live inside metering.
And embedding **should** be a service and is not: it runs inside the gateway, on
the request path, 30 ms of CPU per call, which drops a Tier-2 pod to 4-8 rps.
Like asking the waiter to grind the spices at your table. Logged as `A37`.

---

## R4 — Tier 1: Redis, keys, and rate limiting

> *"How does the cache actually work?"*

### The shop with a notebook

A customer asks a question. Before paying the expert, you check a notebook: *has
anyone asked this exact question before?* If yes, read out the old answer. If
no, pay the expert and **write the answer in the notebook** for next time.

That notebook is Redis. Looking in it takes **2 ms**. Asking the expert takes
**300 to 2000 ms** and costs money.

### Why the question text is not the key

Three problems with using the question itself:

1. **It is long.** Prompts run to thousands of characters; keys should be short.
2. **The same question can need different answers.** Same words, different model,
   or a different `temperature`, is a different answer.
3. **Tenants must never see each other's answers.** Acme's answer must not be
   served to Globex.

So the key is a **fingerprint** — SHA-256 over every input that can change the
answer. Same inputs, same 64-character fingerprint, every time, forever.

```
tenant + model + temperature + topP + maxTokens + tools
       + message count + every message (role + normalised text)
       -> 3f9a1c... (64 hex characters)
```

**Deliberately left out:** `stream` and `idempotencyKey`.
A streamed request should be allowed to hit an entry a buffered one stored — the
answer is the same, only the delivery differs. And the idempotency key identifies
*one retry of one call*, so including it would give every retry its own key and
destroy the point of the cache.

### The bug worth telling: two fields that ran together

The first version just concatenated the fields:

```
tenant "acme"  + model "gpt-4"   ->  "acmegpt-4"
tenant "acmeg" + model "pt-4"    ->  "acmegpt-4"      SAME KEY
```

Two different tenants, one key. A tenant who picks their own identifier could
**deliberately** craft one that collides with another tenant and read their
answers.

The fix is to hash the **length** of each field before the field itself:

```java
private static void putString(MessageDigest digest, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    putInt(digest, bytes.length);   // <- this line is the fix
    digest.update(bytes);
}
```

`4 acme 5 gpt-4` can no longer be confused with `5 acmeg 4 pt-4`. The message
**count** is hashed before the messages for the same reason, so one conversation
cannot be confused with a differently-split one carrying the same text.

### The Redis key shape

```
{tenant:acme}:c1:3f9a1c...
 ^^^^^^^^^^^^  ^^
 hash tag      Tier-1 namespace
```

The braces are a **Redis Cluster hash tag**: Redis hashes only what is inside
them, so every key for one tenant lands on the same node. That makes a
multi-key operation for one tenant possible at all — across nodes it would be
refused. The `c1` keeps cache entries distinct from that tenant's rate-limit
bucket and quota counter, which share the same hash tag.

### Two settings that matter

```
tier1-ttl: 1h                   every entry deletes itself after an hour
maxmemory-policy: allkeys-lru   when full, evict the least recently used
```

TTL is about **staleness** — an answer from last week may be wrong.
LRU is about **memory** — the cache must never refuse a write because it is full.
Together: entries leave either because they are old or because they are unpopular.

### If Redis dies, the *cache* keeps working - but the gateway does not

Every Redis call here resolves its own failure to "empty" and logs a warning:

```java
.onErrorResume(error -> {
    errors.increment();
    log.warn("tier-1 lookup failed for {}: {}", key.shortForm(), error.toString());
    return Mono.empty();            // looks exactly like a cache miss
})
```

A miss just means calling upstream. **Redis down = expensive, not broken.** This
is called **failing open**, and it is the right choice for a cache: the cache
exists to save money, so losing it should cost money, not availability.

**But do not stop there, because the next question is coming.** Authentication
also lives in Redis, and it fails the other way:

```java
// Authentication fails closed, unconditionally. Unlike the rate limiter,
// which trades enforcement for availability, there is no acceptable
// reading of "Redis is down so let everyone in".
log.error("api key lookup failed, denying request: {}", error.toString());
return Mono.empty();
```

```
Redis down  ->  cache      miss, call upstream        degraded
Redis down  ->  limiter    fail-open, allow           degraded
Redis down  ->  AUTH       deny                       401 ON EVERY REQUEST
```

A total Redis outage is a **total outage of the gateway**, and that is logged as
finding `A57`. The three components disagree on purpose - a cache that fails
closed is useless, and an authenticator that fails open is a breach - but the
honest sentence is *"the cache fails open, auth fails closed, so Redis is a hard
dependency."* The fix would be a short-lived in-process copy of the key index;
it is not written.

A write failure is treated the same way — the customer already has a valid answer, and
losing the chance to cache it is strictly better than discarding work they paid
for.

### Rate limiting: the bucket of coins

Each tenant has a bucket of coins. One request spends one coin. Coins drip back
in at a fixed rate, and the bucket has a maximum size.

```
capacity         100 coins     the biggest burst allowed
refillPerSecond   20 coins     the sustained rate
```

These are the **committed dev defaults** (`gateway.rate-limit` in
`application.yml`). Production limits would be per tenant, read from the
`tenants` table.

Idle for a while, the bucket fills to 100 and a burst of 100 is allowed. Keep
pushing and you settle at 20 per second. Empty bucket means `429`, with
`retryAfterMillis` saying **exactly** how long to wait — so a well-behaved client
backs off by the right amount instead of guessing and making the overload worse.

**Token bucket, not leaky bucket**, deliberately: a leaky bucket enforces a
perfectly uniform rate, and real clients are bursty — a batch job fires fifty
requests then idles a minute. That is well inside its average and a leaky bucket
would still reject it.

### Why the rate limiter is a Lua script

The obvious implementation is three steps: read the coin count, work out the new
one, write it back.

With **two gateway pods** serving the same tenant at the same moment:

```
pod A reads: 1 coin left        pod B reads: 1 coin left
pod A says:  allowed            pod B says:  allowed
```

One coin, two requests allowed. Under load this is not a rare race — it is the
**normal case**, and the real limit silently becomes *configured limit x number
of pods*.

Redis runs a script **atomically**: read, compute and write cannot interleave
with another pod's. That is the entire reason the logic lives in Lua rather than
Java.

Two more details inside it:

- **The clock comes from Redis** (the `TIME` command), not from the pod. Pods run
  on different machines with drifting clocks; a pod running a few seconds fast
  would store a future timestamp, and every other pod would then compute a
  negative elapsed time and refill nothing. Redis is the one clock they already
  share.
- **A new bucket starts full, not empty.** Starting empty makes a tenant's very
  first request fail, which looks exactly like an outage to them.

### The order detail from R2, restated

The rate limiter runs **before** the cache. A tenant hammering one cached prompt
is free in vendor money but still eats Redis connections, event-loop time and a
pod's attention. Cheap bill, real denial of service.

### Follow-ups it invites

| they ask | go to |
|---|---|
| "what if the prompt is only reworded?" | R5 |
| "how big is one entry?" | R9 — measured at 0.60 KiB, assumed 2.00 |
| "what happens when Redis is slow rather than down?" | R8 |

### R4 follow-ups — four questions worth their own section

#### Why exactly 64 characters?

It is not a choice. It is arithmetic.

```
SHA-256 produces 256 BITS
one hex character carries 4 bits (16 values)
256 / 4 = 64 characters
```

The same digest in other encodings: 32 raw bytes, or 44 base64 characters. Hex
is chosen because it is safe everywhere — no `/`, `+` or `=` to escape in a Redis
key, a URL or a log line — and it is case-insensitive, so a lowercasing log
pipeline cannot corrupt it.

**Why 256 bits and not 128?** Because a collision here does not mean a slow
lookup, it means **serving the wrong customer's answer**. Two different prompts
with one key is a correctness and privacy failure. The birthday bound says a 50%
chance of any collision needs about `2^128` keys. At 2x10^8 distinct prompts a
day — 7.3x10^10 a year — the probability is roughly:

```
N^2 / 2^257  =  (7.3x10^10)^2 / 2^257  =  about 1 in 10^56
```

**Why not MD5 (128 bits) or SHA-1 (160)?** Both are broken: an attacker can
deliberately construct two inputs with the same digest. That is not academic
here, because the tenant controls the prompt text — a chosen collision is a way
to read someone else's cached answer. **SHA-512** would work and buys nothing: it
doubles the key length, and key bytes are multiplied by hundreds of millions.

#### One real entry, end to end

Produced by running the project's own derivation (schema byte, then each field
length-prefixed) over a concrete request:

```
tenant       acme
model        gpt-4o-mini
temperature  0.0      topP 1.0      maxTokens 500
tools        (none)
messages     1 x user: "How do I reset my password?"
```

```
key    {tenant:acme}:c1:6c93c827c3013d4fe01e8bb9299941661452f632d74caac2a46a67e10840d5bf
value  {"v":1,"c":"Click \"Forgot password\" on the sign-in page and request a new
        link. Reset links expire after 30 minutes for security.","m":"gpt-4o-mini",
        "pt":14,"ct":62,"p":"openai","ts":1764201600000}
TTL    3600 s
```

```
key    81 bytes
value 199 bytes
             = 280 bytes of payload
```

That 280 is this hand-made sample, and it is NOT what the 0.60 KiB measurement
was divided over - that used longer text and a 356-byte payload. See "Where the
600 bytes came from" below for the real arithmetic.

Field names are one or two letters on purpose — at 10^8 entries a day, `"ct"`
instead of `"completionTokens"` saves tens of gigabytes of field names. `v` is
the schema version: an entry whose `v` is unrecognised is treated as a **miss**,
which is what makes the format safe to change during a rolling deploy.

Sensitivity of the key, same algorithm:

```
"...password?"        6c93c827c3013d4f...
"...password!"        ecb261a17c535ace...   one character, unrecognisable
tenant globex         b5798eade150cf28...   same prompt, different tenant
```

And the collision, demonstrated rather than asserted:

```
NAIVE   sha256("acme"  + "gpt-4")  f8aa6f9de8b2dc04...
NAIVE   sha256("acmeg" + "pt-4")   f8aa6f9de8b2dc04...   IDENTICAL
FIXED   4"acme" 5"gpt-4"           0f7323e18a8d29e2...
FIXED   5"acmeg" 4"pt-4"           c607a94ed99d497c...   different
```

The rate-limit bucket for the same tenant, which is why the hash tag exists:

```
{tenant:acme}:rl    hash: tokens -> 199.26, ts -> 1764201600123   TTL 60 s
```

#### The retry-after formula

Two formulas run on every call. **Refill first:**

```
tokens = min(capacity, tokens + elapsedMillis * refillPerSecond / 1000)
```

At capacity 100 and 20 coins/second - one coin every 50 ms:

```
idle     50 ms  ->    1.0 coins
idle    100 ms  ->    2.0
idle  1,000 ms  ->   20.0
idle  5,000 ms  ->  100.0   (full)
idle 10,000 ms  ->  100.0   (capped - idling longer earns nothing)
```

**Then, only if there are not enough coins:**

```
deficit          = requested - tokens
retryAfterMillis = ceil(deficit / refillPerSecond * 1000)
```

```
tokens=0.00  requested=1   deficit=1.00  ->  20 ms
tokens=0.26  requested=1   deficit=0.74  ->  15 ms
tokens=0.00  requested=5   deficit=5.00  -> 100 ms
tokens=3.00  requested=10  deficit=7.00  -> 140 ms
```

`ceil`, not `round`: rounding down tells the client to come back a moment before
the coin exists, so it fails again, retries again, and the limiter becomes a
retry generator. Rounding up is wrong by at most one millisecond in the safe
direction.

The reply also floors the remaining count — reporting 4 when 4.9 are available is
the safe direction for the same reason.

#### Leaky bucket, and why this is a token bucket

**The picture.** A bucket with a hole in the bottom. Requests are water poured
in. The hole drips at a **fixed** rate — that is the allowed rate. Pour faster
than it drips and the bucket fills; once it is full, extra water spills and those
requests are rejected.

The defining property: **the output rate is perfectly constant.** A leaky bucket
smooths traffic. Fifty requests arriving together leave one every 20 ms, in a
queue, whatever the sender does.

**Token bucket is the mirror image.** Instead of water leaving at a fixed rate,
*allowance arrives* at a fixed rate and is **saved up** while idle. Output can
burst up to whatever has been saved.

Same client, idle one minute, then 50 requests at once, at 50/second:

```
LEAKY  (queue of 10)     10 queued and served one per 20 ms, 40 rejected
TOKEN  (capacity 200)    all 50 pass immediately; the bucket drops to 150
```

Both enforce 50/second on average. They disagree completely about bursts.

**Leaky bucket is right** when the thing downstream cannot survive a burst — a
legacy system, a disk, a vendor with a hard instantaneous cap. It protects by
making the shape of the traffic uniform.

**Token bucket is right here** for two reasons. Real clients are bursty: a batch
job fires fifty requests and then idles a minute, which is far inside its average
and a leaky bucket would reject most of it. And a burst is genuinely cheap for
this system — 81.8% of it is answered from Redis in 2 ms, so there is no fragile
downstream to protect.

There is a third reason, which is about this codebase specifically: a leaky
bucket implies a **queue** — requests wait for their drip. This gateway
deliberately does not queue under pressure, it **sheds** (`max-in-flight: 64`,
measured, not chosen). Adding a queue in the limiter would reintroduce exactly
the latency the admission control exists to prevent.

#### Where the 600 bytes came from

It was not calculated from Redis internals. **It was divided.**

```
                 used_memory_dataset
bytes per entry = -------------------
                        DBSIZE
```

Both sides come from Redis itself: `INFO memory` reports how much memory the data
occupies, `DBSIZE` reports how many keys there are. Write a known number of
real-shaped entries, ask Redis how much memory it is using, divide.

**The exact entries that produced it.** `Tier2CostBenchmarkIT` wrote 500 keys in
the shape `Tier1Cache` writes:

```
key    {tenant:acme}:c1:0000...0000                              81 bytes, always
value  {"v":1,"c":"Click 'Forgot password' on the sign-in page
       and request a new link. Reset links expire after 30
       minutes for security. If link 0 also fails, clear your
       browser cache and try an incognito window.","m":"gpt-4o-
       mini","pt":22,"ct":48,"p":"openai","ts":1763049600000}   273-275 bytes
```

```
payload per entry   81 + 275 = 356 bytes
payload for 500             = 177,890 bytes

MEASURED  0.60 KiB/entry  = 614 bytes  ->  307,200 bytes for 500 keys
overhead                  = 614 - 356  =  258 bytes per entry, 42% of the total
```

The recorded figure is rounded to two decimals, so the true overhead is somewhere
in **253-263 bytes**. Nothing finer than that can be claimed from it.

**What that 258 bytes is made of**, as far as the published structure sizes go —
64-bit Redis 7.4 on jemalloc:

```
key string      3-byte sds header + 81 + null = 85 needed -> 96 allocated
value string    3-byte sds header + 275 + null = 279      -> 320 allocated
robj header on the value                                      16
main hash-table entry, three pointers                         24 -> 32
hash-table bucket slot, amortised                             ~8
a SECOND entry in the expiry table, because the key has a TTL  ~32
                                                             -----
                                                              ~504 allocated
                                                              -356 payload
                                                             = ~148 named
```

So roughly 148 of the 258 bytes have names; the remaining ~110 is allocator slack
and per-database bookkeeping that **this measurement does not break down**.
`MEMORY USAGE <key>` on a live instance would settle it exactly, and that needs
Docker running. Until then: 614 is measured, the breakdown above is partly
estimated, and the two should not be quoted with the same confidence.

**Two honest caveats about the 614 itself:**

1. **It is for an answer of this length.** The response text here is ~190
   characters. If real answers average 1,000 characters, the entry is ~1.3 KiB,
   not 0.6. The measurement replaced an assumption about *Redis overhead* with a
   fact; the assumption about *how long an answer is* is still an assumption, and
   it is a property of the workload rather than of the code.
2. **So 2 KiB was not a crazy guess** — it assumed a much longer answer. What was
   wrong with it was not the arithmetic but that nobody had checked it.

**The lesson that generalises:** at this entry size, Redis bookkeeping is 42% of
the memory. Any capacity plan that counts only the bytes it writes will undercount
by nearly half, and the smaller the entries the worse it gets.

#### Leaky bucket, on its own terms

Forget tokens and coins. This one is literally a bucket of water.

```
        requests arrive, 1 litre each
                 |  |  |
                 v  v  v
            +-------------+
            |             |   <- capacity 5 litres
            |~~~~~~~~~~~~~|      full? extra water SPILLS and is rejected
            |~~~~~~~~~~~~~|
            +------+------+
                   |
                   v   a hole, draining at a FIXED rate
             1 litre per 100 ms  =  10 requests per second
```

Three numbers describe it, and only three:

```
inflow      whatever the clients happen to send - uncontrolled
hole rate   1 per 100 ms       the rate you are enforcing
capacity    5 litres           how many may WAIT
```

**Worked example.** Capacity 5, hole 1 per 100 ms:

```
time    event                  level   what happened
0 ms    3 requests arrive      0 -> 3  all 3 accepted, and they WAIT in the bucket
100     hole drains            3 -> 2  request 1 is served
200     hole drains            2 -> 1  request 2 is served
250     4 requests arrive      1 -> 5  all 4 accepted; bucket now exactly full
300     hole drains            5 -> 4  request 3 is served
350     3 requests arrive      4 -> 5  1 accepted, 2 REJECTED - the bucket overflowed
400     hole drains            5 -> 4
500     hole drains            4 -> 3
600     hole drains            3 -> 2
700     hole drains            2 -> 1
800     hole drains            1 -> 0  empty again
```

Now read one request's life out of that table. A request that arrived at
**250 ms** was fifth in the bucket, so the hole reached it at **600 ms**. It
waited **350 ms** — and it did nothing wrong; it simply arrived behind four
others.

That is the whole character of a leaky bucket:

- **The output is a perfectly steady drip.** Exactly 10 per second leave, however
  they arrived. Sixty arriving in one millisecond still leave one per 100 ms.
- **Burstiness is absorbed by delay, not by permission.** The bucket does not say
  "yes, you saved up allowance". It says "yes, wait your turn".
- **Rejection happens only on overflow**, and it is the *newest* request that is
  refused.

**Where it is genuinely the right tool:** a printer queue; an ISP shaping a link
to exactly 100 Mbps; a fragile legacy system that falls over above a fixed
instantaneous rate; a vendor API with a hard "never more than N at once" cap.
Anything where a burst is **physically** unacceptable and waiting is better than
failing.

**Why this gateway does not use it**, in one line: a leaky bucket's defining
feature is a **queue**, and this gateway deliberately refuses to queue under
pressure — it sheds at `max-in-flight: 64`, because a queue deeper than the
500 ms Redis timeout turns every Tier-1 lookup into a paid upstream call and the
extra load deepens the queue further. A leaky bucket would build the exact
structure the admission control exists to prevent.

> Footnote for completeness: there is a second form, the **leaky bucket as a
> meter** (the GCRA), which keeps no queue and only tracks a theoretical arrival
> time. That form is mathematically equivalent to a token bucket, which is why
> the two names sometimes get used interchangeably. The queue form above is what
> people normally mean, and it is the one that actually differs.

#### Why the key is exactly 81 bytes

Count it:

```
{          1
tenant:    7
acme       4      <- the tenant id
}          1
:          1
c1         2      <- the Tier-1 namespace
:          1
<digest>  64      <- the SHA-256, in hex
--------  --
          81
```

Two separate reasons it does not vary, and they are worth keeping apart.

**1. The digest half is 64 characters whatever the prompt was.** That is the
defining property of a hash function: any input length produces a fixed output
length. A three-character prompt and a thirty-thousand-character prompt both come
out as exactly 64 hex characters. Contrast the *value*, which does vary - it
contains the answer text.

**2. The prefix half is fixed for a given tenant.** `{tenant:acme}:c1:` is 17
characters and never changes for `acme`.

So "always 81" is true **for this tenant**, not in general:

```
key length = 13 + len(tenant) + 64 = 77 + len(tenant)
             ^^
             "{tenant:" (8) + "}" (1) + ":c1:" (4)
```

Tenant ids are constrained by `^[a-z0-9][a-z0-9_-]{2,63}$`, so 3 to 64
characters, and real keys therefore range **80 to 141 bytes**. The benchmark used
one tenant, `acme`, so every one of its 500 keys was 81.

**And characters equal bytes here** because every part is ASCII - hex digits, and
a tenant id restricted to `[a-z0-9_-]`. That is why the count can be exact at
all. Allow Unicode tenant ids and `length()` stops predicting byte count, which
is the same trap as the Tier-2 code-point bug.

**One substitution to know about.** The benchmark did not compute real digests; it
wrote `String.format("%064x", i)` - the loop counter padded to 64 hex characters.
Legitimate for a size measurement, because the length is identical to a real
digest and Redis stores strings raw with no compression, so a low-entropy string
costs exactly what a high-entropy one does. But it is a stand-in, not a real key.

#### Fill rate and leak rate, in this codebase

First the mapping, because the two models name things differently:

| leaky bucket | this token bucket | where | value |
|---|---|---|---|
| **leak rate** - the drain, the rate you enforce | `refill-per-second` - the rate allowance arrives | `application.yml` | **20 / second** |
| **capacity** - how many may *wait* | `capacity` - how big a *burst* may pass | `application.yml` | **100** |
| water poured in - uncontrolled | one token spent per request | `tryAcquire(tenant)` | **1** |
| overflow spills | empty bucket -> `429` | `token_bucket.lua` | - |

The real configuration, `gateway/src/main/resources/application.yml`:

```yaml
  rate-limit:
    enabled: true
    capacity: 100                 # burst size
    refill-per-second: 20         # sustained rate
    fail-open: true
```

Earlier examples in this document used 200 and 50 to keep the arithmetic round.
The committed defaults are **100 and 20**, and they are development defaults -
per-tenant production limits would be set far higher.

Everything the script needs, and where it comes from:

```
ARGV[1] capacity          100     application.yml
ARGV[2] refillPerSecond    20     application.yml
ARGV[3] requested           1     TokenBucketRateLimiter.tryAcquire(tenant)
ARGV[4] ttlSeconds      3,600     TokenBucketRateLimiter.BUCKET_TTL_SECONDS
KEYS[1] bucket key              {tenant:acme}:rl
```

The refill line itself, which is the nearest thing in this system to a leak rate:

```lua
tokens = math.min(capacity, tokens + (elapsedMillis * refillPerSecond / 1000.0))
```

At 20 per second that is **one token every 50 ms**, and 100 / 20 = **5 seconds of
idling to refill from empty to full**.

```
idle     50 ms  ->    1.0 tokens
idle    100 ms  ->    2.0
idle  1,000 ms  ->   20.0
idle  5,000 ms  ->  100.0   full
idle 10,000 ms  ->  100.0   capped
```

And the retry-after, recomputed on the committed numbers:

```
tokens=0.00  requested=1   short 1.00  ->  ceil(1.00/20*1000)  =  50 ms
tokens=0.26  requested=1   short 0.74  ->  ceil(0.74/20*1000)  =  37 ms
tokens=0.00  requested=5   short 5.00  ->  ceil(5.00/20*1000)  = 250 ms
tokens=3.00  requested=10  short 7.00  ->  ceil(7.00/20*1000)  = 350 ms
```

**The bucket TTL is 3,600 s** and is not a rate at all - it is how long an idle
bucket survives before Redis deletes it. Deleting is safe precisely because a
missing bucket is recreated **full**, which is the same state an hour of
refilling would have produced anyway. Without it, a million one-off tenants would
occupy Redis memory permanently.

**Two honest notes.**

`tryAcquire(tenant, tokens)` takes a variable cost so an expensive call can draw
down more than one token - and nothing calls it with anything but 1. A
30,000-character prompt costs a 10-character one exactly the same allowance
today, which is wrong in an obvious way and is a small change to fix.

And there is **no leak rate in this system**, strictly speaking, because there is
no queue to drain. `refill-per-second` is the *mirror* of a leak rate: the same
sustained ceiling, arrived at by handing out permission over time instead of by
draining a backlog over time.

---

## R5 — Tier 2: how a reworded question still hits

> *"How do you match questions that are not identical?"*

### The problem Tier 1 cannot solve

Tier 1 matches exactly, so one changed character is a miss:

```
"How do I reset my password?"           -> 6c93c827...
"how do i reset my password"            -> a different key
"What's the way to reset a password?"   -> another one
```

Three people asked the same question; the vendor is paid three times.

### Three steps

**1. Meaning becomes numbers.** An embedding model turns a sentence into 384
numbers, trained so that similar meanings produce similar numbers.
`all-MiniLM-L6-v2`, run locally, 384 floats x 4 bytes = **1,536 bytes** a vector.
Think of a pin on a map with 384 directions instead of two.

**2. Closeness becomes one number.** Cosine similarity: 1.00 identical meaning,
0.00 unrelated. The vectors are **normalised to length 1**, which turns cosine
into a plain dot product - no division, no square roots, and it allows the
faster index.

In SQL this reads oddly:

```sql
-(embedding <#> CAST(:query AS vector)) AS similarity
```

`<#>` returns the **negative** inner product so that smaller means closer and it
behaves like a distance. Get the sign backwards and nothing throws - you simply
return the **least** similar row every time and the cache looks like it works.

**3. The nearest row is found by an index, not a scan.** Twelve million dot
products per request is hopeless, so:

```sql
CREATE INDEX prompt_cache_embedding_hnsw
    ON prompt_cache USING hnsw (embedding vector_ip_ops)
    WITH (m = 16, ef_construction = 64);
```

HNSW is a road network in layers: motorways between distant pins on top, every
little street at the bottom. Land on the top layer, drive toward the closest
thing in huge jumps, drop a layer, repeat. A few hundred pins visited instead of
twelve million. `m = 16` is how many neighbours each pin remembers;
`ef_construction = 64` is how hard it searches while **building**.

**HNSW is approximate** - it can miss the true nearest neighbour. That is the
right trade here, because a missed hit costs one vendor call and never returns a
wrong answer. Measured at **2.24 KiB per entry**, 76% of all index memory on the
table; the capacity plan guessed 2.30 and was nearly exact, because two of the
three parts are fixed (1,536 bytes of vector plus m=16 links).

### The four WHERE clauses, each for its own reason

```sql
WHERE tenant_id       = :tenantId        Acme must never get Globex's answer
  AND model_id        = :modelId         same question, different model, different answer
  AND embedding_model = :embeddingModel  scores from two models are not comparable AT ALL
  AND expires_at      > now()            24 h TTL; stale answers must not win
ORDER BY embedding <#> CAST(:query AS vector)
LIMIT 1
```

The third is the subtle one. Upgrade the embedding model and old rows keep their
old vectors; comparing a new vector to an old one yields a number that *looks*
like a similarity and means nothing. Matching on `embedding_model` makes the
upgrade safe - old rows simply stop being candidates and age out.

### Why the threshold is checked in Java, not SQL

```yaml
similarity-threshold: 0.95     # the app refuses to boot below 0.90
```

The query returns the nearest row whatever its score; Java decides. **Near
misses are data** - a rejected 0.91 tells you what a lower threshold would have
served, and a SQL filter throws that away before anything can count it. It is
also what makes **shadow mode** possible: log what the cache would have answered
without answering it.

### The finding that inverts the intuition

Everyone assumes low threshold = risky, high threshold = safe. Measured pairs
from the project's own corpus:

```
0.9987   "Explain requirement demo-...-8-1" vs "...-7-1"   <- WRONG ANSWER
0.9101   genuine paraphrase, payment methods
0.8308   genuine paraphrase, resetting a password
0.7561   the "semantically adjacent" pair the guard was designed to block
0.5093   genuine paraphrase, business hours
```

**The wrong answer scores higher than every genuine paraphrase.** There is no
threshold that admits a real paraphrase and rejects that pair. Raise it to 0.99
and you reject every paraphrase while keeping the false hit.

Why: cosine similarity on a sentence embedding measures the overall shape of the
text. Two prompts from one template differing in a single identifier are 98%
identical text, so **the one token carrying the entire meaning is invisible**.

This is the shape of real API traffic, not a corpus artefact:

```
"Summarise order 88213"           vs  "Summarise order 88214"
"What changed in release 4.2.1?"  vs  "... 4.2.2?"
"Translate this clause for Acme"  vs  "... for Globex"
```

For all of these a global cosine threshold serves confidently wrong answers, and
the only visible symptom is a **better hit ratio**. The dashboard improves while
the product breaks.

**What would fix it, none of it built:** compare the lexical diff and refuse when
prompts differ only in a numeral or unknown token; or scope the cache per
template by hashing the prompt with identifiers masked; or default off and opt in
per route. And note `tier2-enabled: false` is the shipped default - the honest
position is that Tier 2 is built, measured, and not safe to switch on for
template traffic.

### The other guard, for a different failure

```java
private static final int TIER2_MAX_PROMPT_CHARS = 1_000;
```

The model accepts 256 tokens and **silently truncates** beyond that. Two
4,000-word documents identical for their first 256 tokens produce the **same**
vector - similarity 1.0 for unrelated prompts. No threshold can catch it, because
the distinguishing text was discarded before the comparison.

### Measured costs

```
embedding a prompt   24-34 ms CPU   (mean 29.7, five runs of 500)   ASSUMED 6 ms
one vector            1,536 bytes
HNSW entry            2.24 KiB
Postgres row          2.19 KiB
vector search         115-295 ms over 500 rows - unusable, not evidence
```

The first line turned the embedding fleet from 19 nodes into 94.

### The line

> *"Tier 2 turns a prompt into 384 numbers and finds the nearest stored prompt
> with an HNSW index. The interesting part is what measuring it showed: for
> template traffic a HIGHER similarity threshold makes it less safe - false hits
> score 0.9987, real paraphrases 0.51 to 0.91 - so it ships off by default."*

---

## R6 — Kafka: the three notes and the post box

> *"How do the services talk to each other?"*

### Why not just call them

The gateway could HTTP-call metering, audit and the indexer after each response.
Then one request depends on four services being up, and the slowest of them sets
the customer's latency. Four things that **do not need to happen now** would be
able to fail something that already succeeded.

So the gateway writes notes and walks away.

### What Kafka is, in one picture

A **topic** is an append-only list of messages. Writers append; readers remember
their own position in it (an **offset**). Messages stay for a retention period
whether or not anyone has read them.

```
gateway.usage.v1    [ m1 ][ m2 ][ m3 ][ m4 ][ m5 ...
                                   ^              ^
                              metering       the end
                              is here
```

That single property - the reader keeps its own place, and the log does not care
- is what makes a consumer being **down** a non-event. It resumes where it left
off.

### The five topics

```
gateway.usage.v1         metering reads  -> usage_ledger, billing
gateway.audit.v1         audit reads     -> audit_log, retention
gateway.cache-write.v1   indexer reads   -> fills Tier 2
gateway.tenant.v1        control-plane publishes tenant changes
gateway.dead-letter.v1   anything that could not be processed
```

`.v1` is in the name on purpose: a breaking change to a payload becomes
`gateway.usage.v2` running alongside, rather than a flag day.

### The partition key is the tenant

A topic is split into partitions for parallelism. **Kafka only guarantees order
within one partition**, so the key decides what is ordered:

```
key = tenant id   ->  all of Acme's events land on one partition, in order
                  ->  different tenants spread across partitions, in parallel
```

Per-tenant ordering is what billing needs. Global ordering is not needed and
would cost all the parallelism.

### Producer settings, and what each buys

```
acks = all                      every replica must have it before it counts as sent
enable.idempotence = true       a retried send cannot become a duplicate
retries = MAX_VALUE             with a 120 s delivery timeout as the real bound
max.in.flight = 5               the highest value idempotence still orders correctly
linger.ms = 20                  wait 20 ms to batch - throughput for 20 ms of latency
```

`acks=all` plus idempotence is the pair that matters: without `acks=all` a
broker can lose an accepted message; without idempotence a retry after a network
timeout can write it twice.

### Consumer settings, and what each buys

```
auto.offset.reset = earliest    a new consumer reads the backlog, not just new events
enable.auto.commit = false      the offset is committed AFTER the work, by hand
max.poll.records = 100          a bounded batch, so one poll cannot blow the interval
max.poll.interval.ms = 300000   five minutes of work allowed before the group evicts us
session.timeout.ms = 45000      how long a silent consumer keeps its partitions
CooperativeStickyAssignor       rebalance moves only the partitions that must move
```

`enable.auto.commit = false` is the important one. Auto-commit acknowledges
events on a timer whether or not they were processed, so a crash loses them
silently. Committing by hand after the write turns a crash into a **redelivery**,
which is recoverable.

The assignor matters at scale: the old eager strategy makes every consumer drop
every partition on each rebalance - a stop-the-world pause whenever one pod
restarts. Cooperative sticky moves only what must move.

### At-least-once, and the idempotent consumer

Manual commits mean a crash between processing and committing **replays** the
event. That is normal operation, not an edge case. So every write is built to be
repeatable:

```sql
INSERT INTO usage_ledger (...) VALUES (...)
ON CONFLICT (tenant_id, request_id) DO NOTHING
```

Second delivery of the same `request_id` writes nothing. Billing stays correct.

**The subtle half, which is the part worth telling:** the hourly rollup is
incremented **only when the ledger insert actually inserted a row**.

```
insert -> 1 row   =  first time  -> increment the rollup
insert -> 0 rows  =  a replay    -> do NOT increment
```

Incrementing unconditionally would leave the ledger exactly right and the
aggregate drifting upward on every redelivery - a bug that shows up as a
customer being over-billed while the detailed rows all look fine.

And the rollup is written with arithmetic in SQL, not read-modify-write:

```sql
ON CONFLICT (tenant_id, period_hour) DO UPDATE
   SET requests = usage_rollup.requests + 1, ...
```

Two consumers handling different events for the same tenant in the same hour
would otherwise read the same value and one increment would vanish. **The same
race, and the same fix, as the Lua rate limiter** - let the store do the
arithmetic under its own lock.

### The dead-letter topic

A message that cannot be processed - malformed JSON, a field that will never
parse - must not be retried forever, because it will never succeed, and it must
not be dropped, because it is evidence. It is republished to
`gateway.dead-letter.v1` with headers recording where it came from:

```
x-dlq-original-topic / -partition / -offset / -reason
```

If that publish itself fails, the payload is logged at ERROR, because the log is
then the only copy outside the original topic.

### The outbox, and the problem it solves

The control-plane has a harder job than the gateway: it must **change the
database and announce the change**, and those are two different systems.

```
write tenant to Postgres   OK
publish to Kafka           crash
   -> the tenant exists and nobody was told

publish to Kafka           OK
write tenant to Postgres   crash
   -> everyone was told about a tenant that does not exist
```

There is no ordering of two writes to two systems that is safe. The **transactional
outbox** makes it one write:

```
BEGIN
  INSERT INTO tenants ...
  INSERT INTO control_outbox (topic, partition_key, payload) ...
COMMIT                      <- one transaction, both or neither
```

A separate **relay** then reads unpublished rows and sends them. The state can
be "written but not yet announced", which is recoverable; it can never be
"announced but not written".

### FOR UPDATE SKIP LOCKED is the whole trick

Several control-plane replicas run the relay at once. A plain
`SELECT ... WHERE published_at IS NULL` hands every replica the same rows and
turns one event into N duplicates.

```sql
SELECT ... WHERE published_at IS NULL AND attempts < :maxAttempts
 ORDER BY created_at LIMIT :batchSize
 FOR UPDATE SKIP LOCKED
```

`FOR UPDATE` locks the rows this replica took. `SKIP LOCKED` makes the others
**step over** locked rows instead of queueing behind them. Each replica gets a
disjoint batch, and the relay scales horizontally with **no leader election and
no distributed lock**. Without `SKIP LOCKED` the replicas serialise and total
throughput is that of one relay however many run.

It is still at-least-once: a crash between publishing and marking the row
published republishes it. Accepted deliberately - removing it needs a distributed
transaction across Postgres and Kafka, and idempotent consumers are cheaper and
more robust. Every consumer here is built for it.

### Why the gateway does NOT use the outbox

This is the contrast to make, because it looks like an inconsistency and is a
decision.

The gateway's usage event has **nothing to be consistent with**. There is no
database write to pair it with - the answer went to the customer over HTTP. An
outbox would add a Postgres write to the request path to protect a consistency
property that does not exist. So the gateway publishes fire-and-forget, after the
response is assembled, and accepts that a pod killed at the wrong microsecond
loses one usage event.

```
control-plane    DB write + event must agree   -> outbox
gateway          nothing to agree with         -> fire and forget
```

### Two honest gaps

**~~Nothing writes outbox rows.~~ CLOSED.** This was true until the
provisioning flow was written. `TenantProvisioningRepository` now inserts the
`control_outbox` row in the **same transaction** as the tenant and its first API
key, and `TenantProvisioningIT` asserts the rollback property directly: a
duplicate tenant id leaves **nothing** written, because an outbox row surviving a
rolled-back tenant would announce a tenant that does not exist.

```java
return transactions.transactional(
        insertTenant(tenant)
                .then(insertKey(tenant))
                .then(insertOutbox(tenant))
                .then());
```

**The relay polls; Debezium would be the production answer** - reading the
Postgres WAL has no polling latency and no `attempts` column to tune. The poller
was chosen because it is 200 lines and no extra deployment.

### What changed recently

Until this month **no test used a real Kafka broker** - the consumers were tested
against mocks, so the wire format was never verified end to end.
`UsageConsumerKafkaIT` now runs five tests against a real
`confluentinc/cp-kafka:7.6.1`, which immediately caught two things a mock could
never have: an invented field that does not exist on `UsageEvent`, and Java field
names used where the wire names are `v, rid, tid, model, tier, prov, pt, ct, ms,
at`.

### The line

> *"Three events go to Kafka after the response is already sent, keyed by tenant
> so each tenant's events stay ordered. Delivery is at-least-once, so every
> consumer is idempotent - and the detail I would point at is that the hourly
> rollup is only incremented when the ledger insert actually inserted, because
> otherwise a redelivery over-bills a customer while every detailed row still
> looks correct."*

---

## R7 — PostgreSQL: sharding, partitioning, replicas

> *"How does this scale past one database?"*

These three get confused constantly, so separate them first:

```
PARTITIONING   one database, one table split into many tables   -> faster queries,
                                                                   cheap retention drops
SHARDING       many databases, each holding some tenants        -> more capacity
REPLICAS       copies of one database                           -> survive failure,
                                                                   spread reads
```

Different problems, different mechanisms, each usable without the others.

### Partitioning: one table becomes many

```sql
CREATE TABLE prompt_cache (...) PARTITION BY HASH (tenant_id);
```

Eight physical tables, one name to query. `WHERE tenant_id = 'acme'` touches
exactly one of them and never opens the other seven - **partition pruning**, which
is the whole benefit.

```
prompt_cache    PARTITION BY HASH  (tenant_id)   -> 8
usage_ledger    PARTITION BY HASH  (tenant_id)   -> 4
audit_log       PARTITION BY RANGE (occurred_at) -> one per quarter + DEFAULT
```

**Hash when you want even spread. Range when you want to drop old data by the
calendar.** The audit log is range-partitioned because retention is the
requirement, not speed:

```sql
DROP TABLE audit_log_2025_q1;    -- instant: one file unlinked
DELETE FROM audit_log WHERE occurred_at < '2026-01-01';   -- hours, then VACUUM FULL
```

**The thing that bit me.** Those quarterly partitions are pre-created and run out
on **2027-04-01**. After that every row lands in `DEFAULT`, which keeps working
and quietly becomes one giant unpartitioned table nothing can drop cheaply. No
error, no alert - a slow slide back into the problem partitioning solved. Logged;
the fix is a job that creates next quarter's partition.

**And one that surprised me while measuring.** On a partitioned parent,
`pg_total_relation_size('prompt_cache')` reports the parent's own size, and the
parent holds no rows - my first storage benchmark reported a **negative**
bytes-per-row. The correct form sums the children:

```sql
SELECT SUM(pg_table_size(c.oid)) FROM pg_class c JOIN pg_namespace n ...
 WHERE c.relkind = 'r' AND c.relname LIKE 'prompt_cache%'
```

Worth telling, because partitioning changes how you *observe* a system, not only
how it stores data.

### Sharding: one database becomes many

The naive scheme works until you add a shard:

```
4 shards:  hash('acme') % 4 = 2    -> shard 2
5 shards:  hash('acme') % 5 = 1    -> shard 1    moved
```

Change the divisor and **~80% of tenants** map somewhere new. That is not a
migration, it is an outage.

**Consistent hashing** puts shards and tenants on a circle of 0..2^64; a tenant
belongs to the first shard clockwise from its own position. Add a shard and it
takes over only the arc immediately behind it:

```
4 -> 5 shards     modulo:          ~80% of tenants move
                  consistent hash: ~20%   (the 1/5 the new shard now owns)
```

Adding the n-th shard moves about **1/n** of the data. That is the entire reason
the structure exists.

**150 virtual nodes per shard**, because one point per shard gives wildly uneven
arcs - one shard could own 40% of the circle by luck. 150 small arcs average out
to within a few percent of even.

```java
TreeMap.ceilingEntry(hash)   // the first shard clockwise
   ... or firstEntry()       // wrap past 2^64 - the line people forget
```

A `TreeMap` *is* the circle and `ceilingEntry` *is* clockwise. The hash is
**MurmurHash3, seed 0x9747b28c** - not cryptographic, because nothing here is
adversarial and Murmur is much faster with excellent distribution. The seed is
fixed forever: change it and every tenant moves, which is the exact catastrophe
consistent hashing exists to prevent.

### Moving a tenant with no downtime

Three states in a Redis hash, so every pod sees the same thing:

```
(nothing)            normal - the ring decides
pause                reject this tenant's writes, 503 tenant_migrating
dual:<from>:<to>     write BOTH shards, read only <from>
```

```
1. flip to dual:shard-1:shard-4    writes go to both; reads still shard-1
2. copy the backlog 1 -> 4          nothing moves under you: every new write
                                    already lands in both
3. verify the two agree
4. clear the state                  the ring routes to shard-4; reads follow
```

Two rails that matter:

```java
MAX_STALENESS = 60s   // state older than a minute -> FAIL OPEN to the ring, so a
                      // stuck flag cannot freeze a tenant's writes forever
if (from.equals(to))  // refused at construction: always a typo, and it would
                      // double-write every row
```

Failing open is the interesting choice: a stale *pause* is worse than an
unpaused migration, because one blocks a tenant indefinitely and the other risks
an inconsistency the verification step catches.

### Replicas: copies of the same data

```
writes -> PRIMARY --streaming WAL--> REPLICA, REPLICA <- reads
```

Buys survival (promote a replica) and read capacity (reads stop competing with
writes). The hard part is **lag**: a replica is always slightly behind.

```
1. write a new cache entry to the PRIMARY
2. look it up on a REPLICA immediately
3. not there yet
4. call the vendor again, and pay again
```

So the rule is per query, not per service:

```
writes                 -> primary, always
read-after-write       -> primary (you just wrote it; you must see it)
ordinary cache lookups -> replica (a stale miss costs money, not correctness)
```

> The question is never "can this go to a replica?" but **"what does this query
> do if it reads data five seconds old?"** Wrong result -> primary. Slightly more
> money -> replica.

Which is why Tier-1 and Tier-2 lookups may use replicas and the budget check may
not: a stale quota read lets a tenant overspend.

**The bug worth telling.** `ReplicaLagMonitor` measured lag and published a
gauge, and nothing ever called its `start()`. The gauge read a healthy **0.0
seconds of lag, forever** - which is strictly worse than no metric, because a
missing metric gets noticed and a reassuring one does not. Fixed with
`@PostConstruct`. And the identical bug existed a second time, in the control
plane's quota reconciler: written, unit-tested, wired as a bean, never started,
so every tenant silently kept the gateway's default budget.

> One instance is a mistake. Two is a pattern: **a lifecycle that depends on
> somebody remembering to call a method is not a lifecycle.**

### How the three fit together

```
                 the consistent-hash ring
                ┌──────────┴──────────┐
         shard-0                    shard-1       SHARDING: capacity
            │                          │
     ┌──────┴──────┐            ┌──────┴──────┐
  primary      replica       primary      replica  REPLICAS: survival + reads
     │                          │
 8 hash partitions        8 hash partitions        PARTITIONING: speed + drops
```

### What is proven, and what is not

```
PROVEN      the ring - 67 known-answer hash tests, rebalancing tests showing
            ~1/n movement, the migration CLI, dual-write, the lateral-move guard
PROVEN      partitioning - running, measured, and it broke the first storage
            benchmark, which is how I know it is real

PROVEN      sharding across two real databases - TwoShardRoutingIT, 8 tests
PROVEN      replicas - ReplicaReadIT, 6 tests against a real streaming standby
```

Both of those were "NOT PROVEN" until 2026-12-02, and the wording was exact: the
ring had 67 hash tests and a dual-write implementation, and every one of them ran
against a `TreeMap` with one Postgres deployed. Two integration tests closed it.

**Two databases** (`TwoShardRoutingIT`). Each container announces its own identity
in a `whoami` table, so a routed client can be asked *which physical server am I
talking to* and the answer compared with the ring's prediction. What it
establishes:

```
the two containers are genuinely distinct      a row written to one is absent from the other
a routed write lands where the ring said       and in NO other database
both shards actually receive tenants           20 tenants, both non-empty, totalling 20
the routed client IS the predicted server      whoami matches shardOf()
shards are isolated                            a read for a tenant owned elsewhere finds nothing
dual-write reaches BOTH real databases          and reads still come from the SOURCE
clearing the migration state restores the ring
an unbacked shard is refused at construction
```

**A real standby** (`ReplicaReadIT`). A primary with `wal_level=replica`, then
`pg_basebackup -R` against it to build an actual streaming standby - not a second
primary, which is the easy way to fake this test. `pg_is_in_recovery()` is the
server's own answer and is what distinguishes the two.

```
MEASURED   row visible on the standby after      96.5 ms
MEASURED   lag on a healthy standby               0.263 s
MEASURED   lag with replay paused                 1.073 s  -> reads failed over to the primary
MEASURED   lag after resume                       0.868 s  -> reads returned to the standby
```

The failover half is the one worth describing: `pg_wal_replay_pause()` on the
standby while writes keep arriving on the primary is exactly what a struggling
replica looks like, and it drove `ReplicaLagMonitor` past its threshold, which
sent `forRead` to the primary, which then came back on its own once replay
resumed. No human, no restart.

And a write to the standby fails with a read-only error, which is why `forWrite`
never returns a replica: the failure mode is not subtle corruption, it is every
write failing loudly.

And a gap worth volunteering: **metering and audit do not route by shard.** The
gateway does. Those two write to a single database and would be the first thing
to break the moment a second shard went live.

### The line

> *"Partitioning is one database, one table split for query speed and cheap
> retention drops. Sharding is many databases with a consistent-hash ring, so
> adding the n-th shard moves 1/n of the data instead of 80% of it. Replicas are
> copies, and the rule there is per query: a stale read that costs money can go
> to a replica, a stale read that returns a wrong answer cannot. All three are
> tested against real servers - two Postgres containers for the ring, and a
> `pg_basebackup` standby for the replica, where the failover and the return were
> measured rather than described. What is NOT done is that metering and audit
> still write to a single database and do not route by shard at all."*

---

## R8 — Resilience: six mechanisms, six different failures

> *"What happens when the model vendor is down?"*

The weak answer is "we retry". Retrying is one mechanism of six, and alone it
makes several failures worse. The strong answer: **each mechanism answers a
different failure, and the order they are composed in is the design.**

### The shop that phones an expert

You run a shop. For hard questions you phone an outside expert who charges per
call. The six mechanisms are six separate rules about those calls.

```
1. Bulkhead           don't tie up every phone line calling ONE expert
2. TimeLimiter        hang up after 30 s - silence is worse than a refusal
3. CircuitBreaker     stop dialling a line that is already failing
4. Retry              redial once if a call drops. Not five times.
5. Admission control  only 64 customers inside; turn the 65th away politely
6. Fail open / closed  per tool: carry on without it, or stop?
```

### The order

```java
Retry ( CircuitBreaker ( TimeLimiter ( Bulkhead ( call ) ) ) )
```

**TimeLimiter inside the CircuitBreaker**, or a timeout is never *recorded* as a
failure - so a vendor that has stopped answering entirely, the worst case, never
opens the circuit and every request waits the full 30 s forever.

**Retry outermost**, so a retry re-enters the whole stack: a fresh breaker check,
a fresh timeout, a fresh permit. Innermost, three attempts would share one
30-second window and the breaker would count one failure where three happened.

A Reactor detail: *the last `transformDeferred` applied is the outermost*, so the
code reads in the reverse order of the nesting.

### 1. Bulkhead - 32 permits per vendor

```java
int perProvider = Math.max(1, properties.limits().maxInFlight() / 2);
maxConcurrentCalls(perProvider)     // 32, derived from max-in-flight 64
maxWaitDuration(Duration.ZERO)      // reject now; never queue
```

Without it, one vendor taking 25 s per call fills all 64 in-flight slots and
**healthy requests to the other vendor cannot get in**. `ZERO` wait matters: a
wait for a permit is a queue with a nicer name, and this gateway sheds.

**The bug:** the bulkhead was a hard-coded 64 while `max-in-flight` was 256, so
the bulkhead fired first and the 256 was decoration. When the measurement brought
`max-in-flight` down to 64, the bulkhead became **dead code** - 64 requests can
never need more than 64 permits. Deriving it from `maxInFlight` is what stops the
two decoupling again. *Two limits that must agree, configured independently, will
disagree.*

### 2. TimeLimiter - 30 s, and cancel

```java
timeoutDuration(Duration.ofSeconds(30))
cancelRunningFuture(true)
```

TCP without a timeout waits forever, and a vendor that accepts the connection
then says nothing is worse than one that refuses: a refusal is instant and
actionable, silence holds a slot indefinitely.

`cancelRunningFuture` is the half people forget - without it you stop *waiting*
while the call keeps running, so the connection, the memory and the bulkhead
permit stay held. 30 s rather than 5 because a real completion legitimately takes
10-20 s. **Streaming has no time limiter at all**, its duration being unbounded
by definition, which is exactly why streams must be admission-controlled.

### 3. CircuitBreaker - three states

```java
slidingWindowSize(50)                            minimumNumberOfCalls(10)
failureRateThreshold(50.0f)                      waitDurationInOpenState(30s)
slowCallRateThreshold(80.0f)                     permittedNumberOfCallsInHalfOpen(5)
slowCallDurationThreshold(Duration.ofSeconds(20))
```

```
CLOSED      calls pass, failures counted
OPEN        calls fail INSTANTLY for 30 s - no attempt made
HALF-OPEN   5 trial calls decide: back to closed, or open again
```

`minimumNumberOfCalls(10)`: without it the first failure is a 100% failure rate
and one unlucky request opens the circuit.

`slowCallRateThreshold(80%)` at 20 s is the subtle one. A vendor returning
`200 OK` after 25 s is **not failing** by any error-rate measure and is still
unusable - it fills every slot and blows every SLO. Without a slow-call
threshold, **the most damaging vendor failure is invisible to the breaker.**

### 4. Retry - two attempts, and the predicate does the work

```java
maxAttempts(2)                        waitDuration(Duration.ofMillis(250))
retryExceptions(GatewayException.class)
retryOnException(ResilienceConfig::isRetryable)
```

Two, not five, because the gateway is already at its concurrency ceiling during
an incident: five attempts is **5x the load on a system that is already
failing**, which is how a brownout becomes an outage.

```
timeout, connection reset, 503   retry - probably transient
400 bad request                  never - it will fail identically forever
401 unauthorized                 never - the key is wrong
429 rate limited                 never - the vendor just said "too much"
```

Retrying a 429 is the worst item in that list: the vendor says stop, and you
send more. **A retry is only correct when the next attempt might differ from the
last.**

### 5. Admission control - 64, measured

```yaml
max-in-flight: 64      # measured, not chosen
queue-capacity: 0      # derive from worker count
```

64 was the highest concurrency measured serving healthily: 271.3 rps at 198 ms
mean. At 90 the gateway did not plateau, it **collapsed - 347 rps to 55 rps** -
and the mechanism is the interesting part: a queue deeper than the 500 ms Redis
timeout turns **every Tier-1 lookup into a paid upstream call**, so the cheap
path disappears exactly when it is needed and the extra load deepens the queue.

`doFinally`, not `doOnTerminate`: the permit must be released on cancellation
too, which happens every time a client disconnects. Miss it and the pod leaks a
permit per dropped connection and slowly strangles itself.

**The bug:** streams were exempt until 2026-11-16, which was backwards. A stream
is the longest-lived request shape there is - it deliberately has no time limiter
- so the requests holding a pod's resources longest were the only ones that could
not be shed, and a burst of them could fill a pod **without the in-flight count
ever moving.**

### 6. Fail open or fail closed - the judgement call

| dependency | down means | why |
|---|---|---|
| Redis cache | **fail open**, treat as a miss | the cache saves money, so losing it costs money not uptime |
| Redis rate limiter | **fail open** (configurable) | a limiter outage must not take the product down |
| Redis API keys | **fail CLOSED** | "Redis is down, so let everyone in" has no acceptable reading |
| Postgres Tier 2 | fail open, a miss | same as Tier 1 |
| Kafka | fail open, fire and forget | the answer already went to the customer |
| replica lagging | fail over to the primary | measured: 1.073 s tripped it |
| migration state stale > 60 s | fail open to the ring | a stuck pause blocks a paying customer forever |

> **Fail open for a cost optimisation. Fail closed for a security control.**
> Knowing which one you have is the actual skill.

The same Redis outage makes the cache return a miss and makes authentication
reject everything, and both choices are written down next to their reasoning.

### The seventh thing, which is not a failure mechanism

**Shadow mode.** Tier 2 computes the match, logs what it *would* have served, and
serves the upstream answer anyway - safety evidence for a risky feature at zero
risk to customers. It is how the inverted-threshold finding in R5 was discovered:
the dangerous matches appeared in the shadow log before they could reach a user.

### Measured, and not

```
MEASURED      64 is the ceiling; 90 collapses 347 rps -> 55 rps
MEASURED      replica failover fires at 1.073 s of real lag and recovers unaided
MEASURED      a write to a standby fails read-only

NOT MEASURED  the circuit breaker opening against a real failing vendor - its
              thresholds are reasoned and stub-tested, never driven by an outage
NOT MEASURED  bulkhead isolation with two vendors, one slow
```

### The line

> *"Six mechanisms, each for a different failure, composed as Retry outside
> CircuitBreaker outside TimeLimiter outside Bulkhead - the limiter has to be
> inside the breaker or a vendor that stops answering never opens the circuit.
> The part I would actually talk about is fail-open versus fail-closed: the same
> Redis outage makes the cache return a miss and makes authentication reject
> everything, because one is a cost optimisation and the other is a security
> control."*

---

## R9 — One measurement, and everything built on it

> *"How do you know it scales?"*

```
271.3 requests per second, on one pod
```

One figure, one load campaign, a 1000m-CPU pod on a laptop. Alongside it: a
**0.696** hit ratio that held at 0.696 / 0.694 / 0.699 across 1, 2 and 3 pods,
p50 198 ms, p95 476 ms.

From that one number comes a fleet for two billion requests a day:

```
2e9 / 86,400              =  23,148 rps average
x 4 peak-to-average       =  92,593 rps at peak
/ 271.3 rps per pod       =     342 pods
/ 0.70 utilisation        =     488 pods
/ 12.8 pods per node      =      39 nodes
```

**Nothing clever happens there.** It is division, which is exactly why the
quality of the inputs is everything.

### Why the hit ratio holding steady matters more than the rps

If the ratio had drifted between the steps, the three measurements would be of
**different systems** - a pod serving cheap cache hits does far more rps than one
serving expensive upstream calls. Holding it steady is what makes "271 rps per
pod" mean the same thing at 1 pod and at 488.

### The uncomfortable part

The fleet rests on **ten** inputs. When the plan was written, **two** were
measured:

```
271.3 rps per pod              MEASURED
0.696 hit ratio                MEASURED
4x peak-to-average             ASSUMED
0.70 utilisation               CHOSEN
6 ms per embedding             ASSUMED
10% distinct prompt rate       ASSUMED
40% Tier-2 hit rate            ASSUMED
2 KiB per Redis entry          ASSUMED
4 KiB per Postgres row         ASSUMED
2.3 KiB per HNSW entry         ASSUMED
```

So five were measured. Results:

```
                        assumed    measured      verdict
embedding per prompt      6 ms     24-34 ms      REFUTED - 4.9x out
HNSW index entry       2.30 KiB     2.24 KiB     confirmed, 2.6% out
Postgres row           4.00 KiB     2.19 KiB     1.8x over
Redis entry            2.00 KiB     0.60 KiB     3.3x over
Tier-2 lookup           ~100 ms   115-295 ms     UNUSABLE
```

### The one that mattered

```
runs: 33.57, 30.54, 26.37, 24.16, 33.67 ms   (n=500 each, warm-up excluded)
mean 29.7     min 24.2     max 33.7
```

Five runs, tight spread, **not one within 4x of the assumption**. And it drives
the entire embedding fleet:

```
                  at 6 ms (assumed)   at 30 ms (measured)
embeddings/core/s               167                    34
embedding vCPU                  242                 1,193     4.9x
nodes                            19                    94
TOTAL FLEET                      87                   158
```

> Which **sharpens** the design argument rather than weakening it: embedding is
> the dominant cost of this system, it is five times more dominant than the plan
> assumed, and keeping it on the request path - where it measured 4-8 rps per pod
> - was never going to work.

### The measurement I refuse to use

```
vector search: 115 ms, 164 ms, 296 ms - over 313-500 rows, machine swapping
```

Three runs nearly 3x apart, on a table far too small for HNSW to behave as it
will at 12 million rows. **That is not evidence of anything**, so ~100 ms stays
labelled an assumption - now explicitly *untested* rather than quietly carried.

And the whole Postgres tier turns on it: at 100 ms the query rate demands 126
shards and 378 nodes; at 5 ms it demands 3 shards and 9. **The shard count is
unknown.**

### The honest caveat on the one that worked

29.7 ms was measured on a loaded laptop with **one** predictor, not a dedicated
server core. A real `c7i` core with AVX-512 will be faster, so **30 ms is an
upper bound**. What the measurement establishes is not the replacement number but
that **6 ms was not defensible** - even the fastest of five runs was 4x it.

### Two things the 271.3 does not include

```
Kafka was OFF during the campaign    publishing is two serialisations and two
                                     sends per request on the request thread,
                                     and its CPU cost has never been measured
Tier 2 was OFF too                   which is why embedding is costed separately
```

### The line

> *"The whole capacity plan rests on one measured number - 271 rps on one pod at
> a 69.6% hit ratio - and a set of assumptions. So I measured five of them. Four
> were conservative, and one was wrong by five times: the 6 ms embedding cost was
> really 30 ms, which took the fleet from 87 nodes to 158. The number I would be
> most careful about now is the 10% distinct-prompt rate, because it is a
> property of the customer's traffic and no amount of lab work settles it."*

Strong because it reports a result that made the plan **worse** - the only kind
that proves you were measuring rather than confirming.

---

## R10 — Measured vs derived vs assumed

> *"Which of those numbers do you trust?"*

```
MEASURED   a run produced this number, and I can name the run
DERIVED    arithmetic on measured numbers - traceable, only as good as its inputs
ASSUMED    somebody picked it. Including me. Especially me.
CHOSEN     a policy, not a guess  (0.70 utilisation, 3 pods for availability)
```

Every number in a capacity plan is exactly one of these. **The failure is never a
wrong number - it is a mislabelled one.**

### Three failures that happened on this project

**1. A derived number quoted as measured.**

```
81.8%  =  0.696 MEASURED  +  0.304 x 0.40 ASSUMED
```

It appears nowhere in the repo, cannot be traced to a run, and describes a
configuration that ships **disabled** (`tier2-enabled: false`). It was the
opening line of the pitch in `R1` until it was corrected to 69.6%.

**2. An assumed number wrong by 5x.** The 6 ms embedding cost sat for weeks with
nothing marking it as a guess, load-bearing for 94 nodes.

**3. An assumed number sizing the wrong thing entirely.**

```
"consumers: 1 vCPU each"   ->  measured 85 events/s per partition STREAM
                           ->  the plan's 19 pods implies 4,873/s each
                           ->  wrong by 34x, and wrong about the resource
```

The worst of the three: **the label was wrong at a deeper level than the value.**
No amount of re-measuring vCPUs would have found it. And `B14` then found five
more of the same shape.

### The four rules

**1. Write the label next to the number, always.** A number without a label gets
promoted to "measured" by the next person who reads it - usually you, three weeks
later.

**2. A derived number inherits the weakest label in its inputs.** 488 pods is a
measurement divided by a policy. The embedding fleet was a *guess* with a node
count attached.

**3. State the consequence, not just the number.**

```
6 ms -> 30 ms      ...drives 94 of 158 nodes
85 events/s        ...means 3,270 partitions against 32 planned
```

A wrong assumption that drives nothing can wait. One that drives half the fleet
cannot.

**4. Test whether the conclusion survives the input being wrong.** The rule to
keep if you could only keep one.

```
bandwidth    answers 8x longer than measured  ->  still under 3 Gbps  ->  holds
consumers    the rate 10x too pessimistic     ->  still 5x the planned
                                                  partitions          ->  holds
```

> **A conclusion that survives a 10x error in its input can be stated with
> confidence. One that does not is a guess with arithmetic on top.**

### The two refusals, which are the hard part

**Refusing to report a measurement you do not trust** - the 115-295 ms vector
search stayed labelled ASSUMED rather than being published as a result.

**Refusing to relax an assertion until it passes:**

```java
assertThat(speedUp).isGreaterThan(1.3d);   // failed at 0.91x
```

The tempting fix is `isGreaterThan(0.5)`: green build, finding erased. The
assertion was **removed**, and the three candidate causes plus the experiment
that would settle it written down instead.

> A benchmark that fails is reporting a finding. A benchmark that asserts a
> number it cannot explain is worse than no benchmark.

### The scoreboard

```
MEASURED      271.3 rps/pod, 0.696 hit ratio, 198 ms p50
              29.7 ms per embedding
              0.60 KiB per Redis entry
              2.19 KiB per Postgres row
              2.24 KiB per HNSW entry
              85 events/s per consumer stream
              96.5 ms replication delay; 1.073 s of lag trips the failover
              180 / 194 / 4,418 bytes per Kafka message

DERIVED       488 gateway pods, the bandwidth table, every tier count in B14

ASSUMED       10% distinct prompt rate     <- the biggest remaining lever
              40% Tier-2 hit rate          <- what the 81.8% was leaning on
              ~100 ms Tier-2 lookup        <- measured, not trustworthy
              4x peak-to-average
              100,000 Redis ops/s per instance
              100 MiB/s per Kafka broker

CHOSEN        0.70 utilisation, 3 control-plane pods, RF=3
```

**Eight measured, up from two.** Three of the eight refuted the plan. That ratio
is the point: **if measuring never changes anything, you were not measuring, you
were confirming.**

### The line

> *"Every number is labelled measured, derived, assumed or chosen, because the
> failure is never a wrong number - it is a number that got promoted from guess to
> fact while nobody was looking. That happened twice here: a 6 ms embedding cost
> that was really 30 and drove 94 nodes, and a consumer tier sized in vCPUs for a
> workload bound by partition streams, out by 34x. The test I apply now is whether
> the conclusion survives the input being wrong by ten times."*

---

### R4 follow-up — the token bucket, worked on the committed numbers

```yaml
gateway.rate-limit:
  enabled: true
  capacity: 100                 # the biggest burst allowed
  refill-per-second: 20         # the sustained rate
  fail-open: true
```

```
capacity 100   refill 20/s   ->   one token arrives every 50 ms
```

These are the committed **dev** defaults. Production limits would be per tenant,
from the `tenants` table.

```
REFILL (always first)
    tokens = min(capacity, tokens + elapsedMillis x refillPerSecond / 1000)

THE WAIT (only if short)
    deficit          = requested - tokens
    retryAfterMillis = ceil(deficit / refillPerSecond x 1000)
```

#### A burst

```
time       event                      tokens before   after    verdict
-----------------------------------------------------------------------------
   0 ms    idle, bucket full                      -    100.0
   0 ms    burst of 100 requests               100.0      0.0   all 100 ALLOWED
   0 ms    request 101                            0.0      0.0   429, retry in 50 ms
  50 ms    ...waiting                              -      1.0
 100 ms    ...waiting                              -      2.0
 500 ms    ...waiting                              -     10.0
1000 ms    ...waiting                              -     20.0
5000 ms    ...waiting                              -    100.0   full again
10000 ms   ...waiting                              -    100.0   capped
```

**All 100 at once are allowed** - the whole point of a token bucket. An idle
client saves up allowance, so a batch job firing 100 requests after a minute of
silence is well inside its average and is not punished for arriving together.

**Request 101 gets a number, not a guess:**

```
deficit = 1 - 0.0 = 1.0
retry   = ceil(1.0 / 20 x 1000) = 50 ms
```

`ceil`, not `round`: rounding down tells the client to return just *before* the
token exists, so it fails again - turning the limiter into a retry generator that
amplifies the overload it exists to prevent.

#### Steady state at exactly the limit, 20/second

```
second 1:  +20 refilled, -20 spent   sustainable
second 2:  +20 refilled, -20 spent   sustainable
second 3:  +20 refilled, -20 spent   sustainable
```

#### And slightly over, at 25/second

```
second 1:   75.0 left
second 2:   70.0 left
second 3:   65.0 left
second 4:   60.0 left
second 5:   55.0 left
```

```
each second: +20 arrive, -25 spent  ->  net -5
100 / 5 = TWENTY SECONDS of grace before the first 429
```

> **The bucket is a 20-second grace period at 125% of the limit.** Brief
> overshoots are absorbed; only persistent ones are throttled, and only after
> twenty seconds. A hard limit would reject the 21st request in the first second.

#### Two details inside the script

```lua
local clock = redis.call('TIME')
```

The clock comes from **Redis**, not the pod. Pods run on machines with drifting
clocks; one running five seconds fast would store a future timestamp, and every
other pod would then compute a negative elapsed time and **refill nothing** - the
bucket would stay empty forever. Redis is the one clock they already share.

```lua
if tokens == nil or lastRefill == nil then
  tokens = capacity          -- start FULL, not empty
```

A new or expired bucket starts full. Starting empty makes a tenant's very first
request fail, which is indistinguishable from an outage to them.
