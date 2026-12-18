# B17 — One request, through every service

`B4` describes the request flow. This follows a **single** request with a clock,
naming the service at each step, and carries on past the response into Kafka, the
consumers, the metrics, the logs and the tenant's dashboard.

```
tenant     acme
key        sk-O3wfmk4tiwXGofc-kNQriFn6bDAX3kuSpQgc9rPn0gQ
question   "What's the way to reset a password?"
and        this exact wording has NEVER been asked
           but "How do I reset my password?" was asked three hours ago
```

---

## t = 0 ms — arrival

```http
POST /v1/chat/completions
Authorization: Bearer sk-O3wfmk4tiwXGofc-kNQriFn6bDAX3kuSpQgc9rPn0gQ
{"model":"gpt-4o-mini","messages":[{"role":"user","content":"What's the way to reset a password?"}]}
```

```
SERVICE   ingress-nginx picks a gateway pod by least connections
          (MetalLB gave ingress-nginx its IP in the first place)
```

## t = 0.1 ms — AUTHENTICATION: who is this?

```
SERVICE   gateway -> Redis                              Redis op 1 of 3
```

```java
String digest = sha256Hex(presentedKey);     // 3474ab00dda69fbb...
redis.opsForValue().get("apikey:" + digest)  // -> "acme"
```

The customer sent a **key**; the gateway computes its **digest** and looks that
up. The digest never travels and the customer has never seen it.

**If Redis is down here: 401.** Authentication fails closed - *"there is no
acceptable reading of 'Redis is down so let everyone in'."*

```
OBSERVABILITY   no counter. One ERROR log only if the lookup itself fails.
```

## t = 2 ms — the migration gate

```
SERVICE   gateway, in memory
```

```java
MigrationPauseFilter: if (registry.isPaused(tenant)) -> 503 tenant_migrating
```

One volatile read of a map refreshed from Redis every 2 s, with a 60 s staleness
bound. Acme is not migrating; it falls through.

## t = 2.1 ms — AUTHORISATION 1: are you allowed to ask this often?

```
SERVICE   gateway -> Redis (a Lua script)                Redis op 2 of 3
```

```lua
tokens = min(capacity, tokens + elapsed * refill / 1000)
if tokens >= 1 then tokens = tokens - 1; allowed = 1
else retryAfterMillis = ceil(deficit / refill * 1000) end
```

```
capacity 100, refill 20/s  ->  allowed, 73 coins left
```

**Before the cache, deliberately:** a tenant hammering one cached prompt is free
in vendor money but still eats Redis connections, event-loop time and a pod's
attention.

## t = 2.6 ms — AUTHORISATION 2: budget

```
SERVICE   gateway        SKIPPED - gateway.budget.enabled is false by default
```

Were it on: two more Redis reads, and also before the cache - *a cache hit spends
the tenant's quota, so checking afterwards would serve an exhausted tenant every
cached answer for free.*

## t = 2.6 ms — admission control

```java
if (inFlight.incrementAndGet() > 64) { shed.increment(); return 503 Overloaded; }
```

```
17 in flight, limit 64 (MEASURED)  ->  admitted
OBSERVABILITY   gateway.requests.in_flight  gauge 17 -> 18
```

## t = 2.7 ms — TIER 1: this exact wording?

```
SERVICE   gateway -> Redis                               Redis op 3 of 3
```

```
cache key = SHA-256(schema byte, tenant, model, temperature, topP, maxTokens,
                    tools, message count, each role + normalised content)
GET {tenant:acme}:c1:6c93c827c3013d4f...   ->  NOTHING
```

```
OBSERVABILITY   gateway.cache.lookup{tier="tier1",result="miss"}  +1
```

## t = 5 ms — the Tier-2 guards, before any CPU is spent

```
tier2Enabled                 yes
isSemanticCacheEligible      yes - temperature 0, no tool definitions
promptCodePoints <= 1,000    yes - 36
```

Each guard is checked **before** the embedding, because embedding costs 29.7 ms
and a rejection should cost nothing.

## t = 5 ms — the EMBEDDING MODEL

```
SERVICE   gateway, in its OWN JVM - not a separate service
```

```
in    "What's the way to reset a password?"
out   [-0.013049, 0.0260830, ... ]   384 floats, length 1.0, 1,536 bytes
cost  29.7 ms of CPU        MEASURED - the most expensive step so far
```

```
OBSERVABILITY   gateway.embedding.duration  records 29.7 ms
                (this timer did not exist until 2026-11-15; the 29.7 ms finding
                 is downstream of adding it)
```

## t = 35 ms — TIER 2: the vector search

```
SERVICE   gateway -> PostgreSQL (a REPLICA, unless it is >30 s behind)
```

```sql
SELECT id, cache_key, response, model_id, prompt_tokens, completion_tokens,
       provider, created_at, prompt_text,
       -(embedding <#> CAST(:query AS vector)) AS similarity
  FROM prompt_cache
 WHERE tenant_id = 'acme' AND model_id = 'gpt-4o-mini'
   AND embedding_model = 'all-MiniLM-L6-v2' AND expires_at > now()
 ORDER BY embedding <#> CAST(:query AS vector)
 LIMIT 1
```

HNSW walks its layered graph, arrives at the nearest vector, and what it holds is
a **row pointer** - not the answer. Postgres follows it into the heap and returns
the columns asked for, **including `response`**. One statement does the search and
the retrieval.

```
result   "How do I reset my password?"   similarity 0.9412
         response: "Click 'Forgot password' on the sign-in page..."
```

> The index gets you to the row; the row holds the answer. That is why the index
> entry measured 2.24 KiB and the row 2.19 KiB - two copies of related data, both
> required.

## t = 60 ms — THE DECISION, and where shadow mode diverges

```
similarity 0.9412        threshold 0.95
```

### Shadow mode OFF

```
0.9412 < 0.95  ->  NEAR MISS  ->  return empty  ->  fall through to the vendor
OBSERVABILITY  gateway.cache.lookup{tier="tier2",result="near_miss"} +1
LOG            tier-2 near miss ... best similarity 0.9412 below threshold 0.95
```

Had it been 0.9987 it would have been **served here**, and the request would end
at t = 62 ms having cost nothing.

### Shadow mode ON

Even at 0.9987:

```java
shadowWouldHave.increment();
shadowed.increment();
log.info("tier-2 SHADOW tenant={} similarity={} asked=\"{}\" wouldHaveServed=\"{}\"", ...);
return Mono.empty();          // serve the VENDOR's answer anyway
```

```
OBSERVABILITY  gateway.cache.shadow_would_have_served  +1
               gateway.cache.lookup{tier="tier2",result="shadow"}  +1
               <- its OWN outcome. Not a hit, not a miss: counting it as a miss
                  would deflate the hit ratio and make shadow mode look like the
                  cache had stopped working.
LOG            tier-2 SHADOW tenant=acme similarity=0.9412
                   asked="What's the way to reset a password?"
                   wouldHaveServed="How do I reset my password?"
```

```
costs     the 29.7 ms AND the search AND the vendor call
buys      a reviewer can judge whether that match was safe, with the customer
          unaffected
```

**Both prompts on one line** - and that was a bug until 2026-11-15, when only the
stored prompt was logged: *"a reviewer saw 'would have served requirement 7' with
no way to know whether the caller asked about 7 or 8 - the correct match and the
false hit printed identically. The whole false-hit rate was uncountable."*

## t = 60 ms — THE VENDOR

```
SERVICE   gateway -> OpenAI   (or MockLlmProvider in dev)
wrapped   Retry ( CircuitBreaker ( TimeLimiter ( Bulkhead ( call ) ) ) )
```

```json
POST https://api.openai.com/v1/chat/completions
Authorization: Bearer <OUR key - never the customer's>
{"model":"gpt-4o-mini","messages":[...],"temperature":0.0,"top_p":1.0,"max_tokens":500}
```

```json
{"choices":[{"message":{"content":"Click 'Forgot password' on the sign-in page..."}}],
 "usage":{"prompt_tokens":9,"completion_tokens":38,"total_tokens":47}}
```

```
842 ms. The expensive step. WE PAID.
the gateway takes exactly two things: choices[0].message.content, and usage
```

The customer's key never leaves the system - the vendor never learns which tenant
this was. And the body is OpenAI's own wire format unchanged, which is what makes
any compatible endpoint work and the customer's existing SDK work unmodified.

## t = 902 ms — the customer is served

```json
{"content":"Click 'Forgot password' on the sign-in page...",
 "model":"gpt-4o-mini",
 "usage":{"promptTokens":9,"completionTokens":38},
 "servedBy":"upstream","provider":"openai",
 "createdAt":"2026-12-04T09:14:22.137Z","latency":"PT0.902S"}
```

```
X-Cache-Tier: upstream
```

```
OBSERVABILITY  gateway.request.duration  records 902 ms  (feeds p50/p95/p99)
               gateway.requests.in_flight  gauge 18 -> 17
```

`createdAt` is when the content was **generated**, not served - so on a later
cache hit the customer can see the answer is three hours old.

**The request is finished.** Everything below happens after the customer has gone.

---

## t = 902 ms+ — four fire-and-forget writes

### 1. Tier 1 — Redis

```
SET {tenant:acme}:c1:6c93c827... <the JSON> EX 3600
```

The next identical wording costs 2 ms and nobody is paid.

### 2. Kafka `gateway.cache-write.v1` -> the INDEXER

```json
{"v":1,"tid":"acme","key":"6c93c827...","model":"gpt-4o-mini",
 "em":"all-MiniLM-L6-v2","prompt":"What's the way to reset a password?",
 "vec":"[-0.013049,0.0260830,...]","resp":"Click 'Forgot password'...",
 "pt":9,"ct":38,"prov":"openai","at":"...","exp":"..."}
```

```
4,418 bytes - the largest message in the system, because the vector travels as
decimal text (3,841 of those bytes)
partition key: "acme"
```

The indexer inserts the row **and triggers an HNSW index insertion** - a graph
search plus ~32 neighbour link updates with pruning. The gateway does not wait,
which is the entire reason the indexer exists: *"a cache miss would pay
index-maintenance cost on the user's critical path - so a miss gets slower
precisely when the system is already missing."*

**The vector is not recomputed.** The gateway produced it during its lookup and
ships it in the event.

```
from now on, a REWORDING of this question hits Tier 2
```

### 3. Kafka `gateway.usage.v1` -> METERING

```json
{"v":1,"rid":"7f3b2c81-...","tid":"acme","model":"gpt-4o-mini",
 "tier":"upstream","prov":"openai","pt":9,"ct":38,"ms":902,"at":"..."}
```

```
180 bytes
```

```sql
INSERT INTO usage_ledger (...) ON CONFLICT (tenant_id, request_id) DO NOTHING
-- 1 row inserted, so ALSO:
ON CONFLICT (tenant_id, period_hour) DO UPDATE
   SET requests = requests + 1, upstream_tokens = upstream_tokens + 47, ...
```

**`tier="upstream"` is what makes this billable.** Had it been `tier1_exact`, `ct`
would be 0 and `upstream_tokens` would not move.

The rollup is only incremented **because the ledger insert actually inserted** -
otherwise a Kafka redelivery would leave the detail correct and the aggregate
drifting upward, which is an over-billed customer whose detailed rows all look
right.

### 4. Kafka `gateway.audit.v1` -> AUDIT

```json
{"v":1,"rid":"7f3b2c81-...","tid":"acme","key":"3474ab00dda69fbb",
 "model":"gpt-4o-mini","tier":"upstream","out":"200","ip":"203.0.113.47","at":"..."}
```

```
194 bytes - and "key" is the FINGERPRINT, never the key
-> audit_log, range-partitioned by quarter
```

---

## Where this request shows up afterwards

### Prometheus / Grafana, seconds later

```promql
sum(rate(gateway_request_duration_seconds_count[1m]))         +1 request
sum(rate(gateway_cache_lookup_total{result="hit"}[5m])) / ...  the ratio dips slightly
histogram_quantile(0.99, ...)                                  902 ms lands in a bucket
```

### Loki, seconds later

```logql
{namespace="default", component="gateway"} |= "tier-2 SHADOW"
```

```
09:14:22.137 INFO [a3f9c1e2b7d84a06,b7d84a06...] i.v.g.cache.Tier2SemanticCache -
   tier-2 SHADOW tenant=acme similarity=0.9412 asked="..." wouldHaveServed="..."
```

### Tempo

```
one span: "POST /v1/chat/completions, 902 ms"
```

And nothing else - **every trace is a single span** (`A9`). Tempo cannot tell you
that 842 of those 902 ms were the vendor and 30 were the embedding. The timers
know in aggregate; the trace does not know at all.

### The tenant's dashboard, within the hour

```
requests          +1
total_tokens      +47        (9 prompt + 38 completion)
upstream_tokens   +47        (because tier was "upstream")
tokens_saved      +0         <- this request saved nothing. We paid.
```

Contrast a **Tier-1 hit** on the same question tomorrow:

```
requests          +1
total_tokens      +9         prompt only - ct is 0 on a hit
upstream_tokens   +0
tokens_saved      +9         <- and the 38 completion tokens avoided are
                                INVISIBLE. See A55.
```

---

## Every service this one request touched

```
ingress-nginx   routed it, L7                                  SYNCHRONOUS
gateway         did all the work                               SYNCHRONOUS
Redis           3 ops: auth, rate limit, Tier-1 lookup          SYNCHRONOUS
PostgreSQL      1 vector search, via a replica                  SYNCHRONOUS
OpenAI          1 completion, 842 ms, billed                    SYNCHRONOUS
-----------------------------------------------------------------------------
Kafka           3 messages                                     after the response
indexer         1 row + 1 HNSW insertion                        after
metering        2 rows                                          after
audit           1 row                                           after
control-plane   not involved at all                              -
```

```
the customer waited 902 ms, of which 842 was the vendor.
everything else happened after they had already gone.
```

> **Five services exist; one is in the request path.** That is `R3`'s argument,
> and this timeline is the proof.

---

**See also:** [B4 — Request flow](B4-request-flow.md),
[B18 — Observability](B18-observability.md),
[B15 — API keys](B15-api-keys-and-identity.md).

---

## Shadow mode — which service does what, and what still gets stored

First a clarification that changes the whole answer: **shadow mode is a Tier-2
setting only.**

```
Tier 1   has NO shadow mode. It serves normally - all 69.6% of hits.
Tier 2   is the one being withheld.
```

So shadow mode costs Tier 2's extra savings, not the cache's.

### With it ON, step by step

```
1. Tier 1 lookup              GATEWAY -> Redis
      hit?  -> SERVED NORMALLY. Shadow mode is not involved at all.
      miss? -> continue

2. embed the prompt           GATEWAY, in-process, 29.7 ms

3. vector search              GATEWAY -> PostgreSQL (a replica)
      returns the nearest row INCLUDING its `response` text

4. the decision               GATEWAY
      similarity 0.9987 >= 0.95 -> it WOULD have served
      but shadow mode: log it, count it, return EMPTY

5. the vendor                 GATEWAY -> OpenAI        <- WE PAY
```

The gateway does **all** of Tier 2's work and then throws the answer away.

### And the result is still stored

```
6. Tier 1 write               GATEWAY -> Redis
      SET {tenant:acme}:c1:<hash> <the VENDOR's answer> EX 3600

7. cache-write event          GATEWAY -> Kafka (gateway.cache-write.v1)
      4,418 bytes, carrying the vector

8. the indexer consumes it    INDEXER -> PostgreSQL
      INSERT INTO prompt_cache (..., embedding, response, ...)
      + an HNSW index insertion
```

```
which service writes REDIS?      the GATEWAY, directly (Tier 1)
which service writes POSTGRES?   the INDEXER, via Kafka (Tier 2)
```

**The gateway never writes Tier 2 itself**, in shadow mode or out of it. That is
the indexer's entire reason to exist: an HNSW insertion is a graph search plus
~32 neighbour link updates, and *"a cache miss would pay index-maintenance cost
on the user's critical path - so a miss gets slower precisely when the system is
already missing."*

### The consequence worth understanding

```
shadow mode ON:
    Tier 2 is still FILLED        <- the indexer keeps writing rows
    Tier 2 is never READ for serving
    Tier 1 keeps serving normally
```

**The cache keeps growing while being withheld** - which is exactly what you
want, because the moment shadow mode is switched off:

```
the rows are already there
the HNSW index is already built
you get the full hit rate immediately, not after a day of refilling
```

### What it costs, and what it buys

```
COSTS   29.7 ms of embedding + a vector search on every Tier-1 miss, and the
        vendor call anyway: Tier 2's full CPU cost with none of its savings.
        Tier 1's 69.6% is unaffected.

BUYS    the only honest evidence about a feature that can return a confidently
        wrong answer
```

Every line below came out of a shadow log, and nobody was served a wrong answer
to obtain them:

```
0.9987   requirement 7 vs 8      <- WRONG ANSWER, and it scores HIGHEST
0.9101   genuine paraphrase
0.8308   genuine paraphrase
0.5093   genuine paraphrase
```

### And the budget gate's shadow mode, for contrast

Nothing to store - it logs and allows:

```
budget SHADOW would have refused tenant acme: used 10200000 of 10000000
```

Same pattern, different control, and the same rule behind both: **any control
that can refuse a request, or substitute a different answer, should have a shadow
mode** - because the only honest way to find out what it would do is to let it
decide on real traffic without letting it act.
