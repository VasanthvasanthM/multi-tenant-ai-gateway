# B18 — Observability, and the money on the dashboard

Three signals, three paths, and one thing worth saying first: **the application
never ships anything anywhere.** It records and exposes; something else collects.

```
WRITTEN BY US       counters, timers, gauges, log lines, span context
NOT WRITTEN BY US   scraping, log shipping, storage, dashboards, alerting
```

That division is the design. Swapping Prometheus for something else needs no
application change.

---

## 1. How it is wired

```
METRICS   the app exposes an endpoint; Prometheus SCRAPES it
LOGS      the app writes stdout; a DaemonSet TAILS the files
TRACES    the app PUSHES to Tempo over OTLP
```

### Metrics

```java
Counter.builder("gateway.cache.lookup").tag("tier", tier).tag("result", "hit")
Timer.builder("gateway.request.duration").publishPercentileHistogram()
Gauge.builder("gateway.requests.in_flight", inFlight, AtomicInteger::get)
```

```yaml
management:
  endpoints: { web: { exposure: { include: health,info,prometheus,metrics } } }
  metrics:   { tags: { application: ${spring.application.name} } }
```

```
GET /actuator/prometheus
-> gateway_cache_lookup_total{tier="tier1",result="hit",application="..."} 11330
```

**The naming changes on the way out:** `gateway.cache.lookup` becomes
`gateway_cache_lookup_total` - dots to underscores, and counters gain `_total`.
That is why the dashboards query names you will not find in the Java.

Prometheus finds the endpoint through a **ServiceMonitor** rendered by the chart,
not a hard-coded target - which is why CI templates with
`--api-versions monitoring.coreos.com/v1`. Without that flag the ServiceMonitor
is silently skipped and a broken one passes.

### Logs

```yaml
logging:
  pattern:
    console: "%d{HH:mm:ss.SSS} %-5level [%X{traceId:-},%X{spanId:-}] %logger{36} - %msg%n"
```

```
09:14:22.137 INFO  [a3f9c1e2b7d84a06,b7d84a0612345678] i.v.g.pipeline.CompletionPipeline - ...
             ^^^^   ^^^^^^^^^^^^^^^^ ^^^^^^^^^^^^^^^^
             level  traceId          spanId
```

`%X{...}` reads the MDC, which Micrometer Tracing populates. **The format exists
so a machine can parse it** - see section 3.

### Traces

```
micrometer-tracing-bridge-otel      the API the app codes against
opentelemetry-exporter-otlp         the wire protocol
```

Pushed, not scraped: a trace is an event that happened, so there is nothing to
poll.

### The stack

```bash
./scripts/observability-up.sh                              # metrics only
WANT_LOGS=1 WANT_TRACES=1 ./scripts/observability-up.sh    # everything
```

```
kube-prometheus-stack   Prometheus + Grafana + Alertmanager
prometheus-adapter      <- without this the RPS-based HPA has no metric to scale on
Loki + Alloy            logs
Tempo                   traces
```

**`prometheus-adapter` is the non-obvious one.** A normal HPA scales on CPU; this
one scales on requests per second, which Kubernetes has never heard of. The
adapter exposes a Prometheus query as a custom metric so the HPA can read it.

And the dashboards are loaded as labelled ConfigMaps:

```bash
for dash in deploy/grafana/dashboards/*.json; do
  ... | kubectl label --local -f - grafana_dashboard=1 -o yaml | kubectl apply -f -
```

```
deploy/grafana/dashboards/gateway-red.json         Rate, Errors, Duration
deploy/grafana/dashboards/cache-economics.json     hit ratio, calls avoided, cost
```

**The dashboards are in git**, not clicked together in a UI - reviewable,
diffable, and they survive a Grafana reinstall. The second one is unusual: a
dashboard about **money** rather than health, answering "what did the cache save
today", which is the product thesis.

---

## 2. What one request leaves behind

The claim "we did not write observability code" is wrong, and this is the
correction. One request touches, in order:

```
start           System.nanoTime(), and a UUID requestId that becomes `rid` in
                the usage and audit events - the thread tying a metric, a log
                and a database row to the same request
auth            no counter; one ERROR log if the lookup itself fails
rate limit      gateway.requests.rejected{reason="rate_limited"}
                gateway.ratelimit.degraded          <- TWO counters, not one:
                "rejected" is the customer's doing, "degraded" is ours, and a
                dashboard that cannot tell them apart cannot see that
                enforcement has silently stopped
admission       gateway.requests.rejected{reason="overloaded"}
                gateway.requests.in_flight          <- the only GAUGE on the path
tier 1          gateway.cache.lookup{tier,result} - exactly ONE of hit/miss/error
embedding       gateway.embedding.duration, recorded in doFinally so a failed or
                cancelled embedding still counts
tier 2          hits / near_miss / suppressed / shadow - five distinct outcomes
end             gateway.request.duration, with publishPercentileHistogram()
```

```
per request   ~8 counter increments, 2 timer recordings, 1 gauge movement,
              0-3 log lines (the happy path is silent), 1 trace, 3 Kafka events
```

Two of those carry a story:

**The Tier-1 miss counter sat in the wrong place.** After a `flatMap` it
double-counted stale entries - *"deflating the headline number of the whole
product, and worst during a rolling deploy, when stale entries are most common."*

**`gateway.embedding.duration` did not exist until 2026-11-15.** The 29.7 ms
finding - the one that doubled the fleet - is downstream of somebody adding a
timer.

> The app's job is to record the truth cheaply. Collecting, storing and graphing
> it is somebody else's problem.

---

## 3. The queries

### PromQL — all of them are the slope of a counter

```promql
# throughput
sum(rate(gateway_request_duration_seconds_count[1m]))

# the hit ratio - the headline number
sum(rate(gateway_cache_lookup_total{result="hit"}[5m]))
  / clamp_min(sum(rate(gateway_cache_lookup_total[5m])), 0.001)

# per tier
sum by (tier) (rate(gateway_cache_lookup_total{result="hit"}[5m]))
  / clamp_min(sum by (tier) (rate(gateway_cache_lookup_total[5m])), 0.001)

# p99
histogram_quantile(0.99, sum(rate(gateway_request_duration_seconds_bucket[5m])) by (le))

# the quiet failures - zero in a healthy system
sum(rate(gateway_ratelimit_degraded_total[5m]))
sum(rate(gateway_cache_tier2_skipped_total[5m]))
```

Three details worth knowing:

**`clamp_min(..., 0.001)`** - at 3 a.m. with no traffic the denominator is 0, and
`0/0` renders as a gap or `NaN`, which looks exactly like an outage. Clamping
makes idle traffic show 0% instead of a hole.

**`publishPercentileHistogram()`** emits `_bucket` series so **Prometheus**
computes the percentile. The app cannot: you cannot average a p99 across 488
pods.

**`[1m]` vs `[5m]`** - throughput uses a 1-minute window because you want to see
a spike now; the hit ratio uses 5 minutes because a ratio bouncing around is
useless.

### LogQL — and the label that is deliberately absent

Alloy promotes four Kubernetes labels:

```
namespace    __meta_kubernetes_namespace
pod          __meta_kubernetes_pod_name
component    __meta_kubernetes_pod_label_app_kubernetes_io_component
container    __meta_kubernetes_pod_container_name
```

`component` comes from the chart:

```yaml
# templates/_helpers.tpl
app.kubernetes.io/component: {{ .name }}
```

```
services: gateway -> component="gateway"
          metering -> component="metering"   ... and so on
```

They **match the Prometheus labels on purpose**, which is what lets you click from
a spike on a graph to the logs of the same pod.

```logql
{namespace="default", component="gateway"}
{namespace="default", component="gateway"} |= "ERROR"
{namespace="default", component="gateway"} |= "tier-2 SHADOW"
{namespace="default", component="metering"} |= "could not process record"
```

Only this project's pods are shipped at all:

```
source_labels = ["__meta_kubernetes_pod_label_app_kubernetes_io_part_of"]
// Without this filter Alloy ships every system pod's logs
```

**And the trace id is NOT a label:**

```
// The trace id is extracted to a STRUCTURED METADATA field rather than a
// label: a label with unbounded cardinality - and a trace id is the
// definition of unbounded - would create a new Loki stream per request and
// destroy the index.
```

```
Loki indexes LABELS, not content. Every distinct label combination = one STREAM.
namespace x component x pod x container   -> a few dozen streams. Fine.
+ traceId                                 -> 92,593 new streams per second. Dead.
```

```logql
{component="gateway"} | traceID="a3f9c1e2b7d84a06"
```

```
the label narrows to a few streams     cheap, uses the index
then the filter scans those lines      expensive, but over a tiny subset
```

> In Prometheus a high-cardinality label is expensive. **In Loki it is fatal.**

This is also why the log *pattern* was designed first: Alloy's `stage.regex`
parses the level and trace id out of exactly that shape. Change the pattern and
the pipeline silently stops extracting the level - logs still arrive, and
filtering by severity quietly breaks.

### Traces, and an honest limitation

```
app --OTLP push--> Tempo <--queried by-- Grafana
```

The Tempo datasource is added as a labelled ConfigMap with a **derived field** on
Loki's `traceID`, which makes a log line's trace id a clickable link into Tempo.

```
1. a p99 spike on gateway-red                     Prometheus
2. click into the logs for that pod and minute     Loki
3. a log line has a traceId - click it
4. the trace opens                                 Tempo
```

**And then it tells you almost nothing:**

```
| A9 | Instrument child spans (Tier 1, Tier 2, embedding, upstream)
     - every trace is currently a single span | todo |
```

```
today            one span: "POST /v1/chat/completions, 902 ms"
child spans
would give       auth 2 ms | rate limit 1 | tier-1 3 | embedding 31
                 | tier-2 search 180 | upstream 842   <- there it is
```

So tracing is **wired up and nearly useless**. The timers give the breakdown in
aggregate; for a single slow request you cannot see which stage was slow. A clean
example of this project's recurring shape: the infrastructure is connected and
the thing it exists to show is not instrumented.

---

## 4. The tenant's dashboard, and the money

Grafana is for operators and reads **Prometheus**. The tenant dashboard is a
React app reading **Postgres**.

```
Grafana          "are my 488 pods healthy?"     a sampled rate, retained weeks
the dashboard    "what did MY company use?"     exact hourly counts, auditable
```

```
you cannot invoice from a Prometheus rate - it is sampled, it resets on restart,
and it is retained for weeks not years
you cannot alert on usage_rollup - it lags by however far behind metering is
```

### The endpoints and the wire format

```
GET /v1/usage/summary?hours=24
GET /v1/usage/series?hours=24
```

```ts
interface UsageSummary {
  tenant_id, from, to, window_hours,
  requests, cache_hits, hit_ratio,
  prompt_tokens, completion_tokens, total_tokens,
  upstream_tokens,
  tokens_saved,
  estimated_saving_usd?        // OPTIONAL - see below
}
```

```
StatTile       the headline numbers
HitRatioChart  the hit ratio over time
TrafficChart   requests per hour, cache vs upstream
SeriesTable    the hourly table behind the charts
WindowPicker   1h / 6h / 24h / 7d / 30d
SignIn         the session login
ErrorPanel     when the API fails
```

The numbers come from `usage_rollup`, written by metering from the Kafka events -
not from Prometheus.

### Where the token numbers come from

**The vendor tells us.** Every upstream reply carries:

```json
"usage": {"prompt_tokens": 9, "completion_tokens": 38, "total_tokens": 47}
```

And a cache hit records consumption **without** generation:

```java
public static TokenUsage cacheHit(long promptTokens) {
    return new TokenUsage(promptTokens, 0L);     // completion is zero
}
```

```
tier=upstream       pt=9  ct=38     we paid for 47
tier=tier1_exact    pt=9  ct=0      the customer consumed, we paid nothing
```

### The two accumulated columns

```
total_tokens      every row's pt + ct, over ALL requests
upstream_tokens   the same, but only rows where tier = upstream
```

```java
public long tokensSaved() {
    return Math.max(0L, totalTokens() - upstreamTokens);
}
```

```java
// clamped: upstream_tokens should never exceed the metered total, but a
// mid-window schema change or a replayed event could make it so, and a
// NEGATIVE saving on a dashboard is worse than a zero.
```

And the javadoc's own reasoning for using two independent columns:

> *"a hit on a long prompt saves far more than a hit on a short one, and the ratio
> cannot see that."*

```
10 hits on 50-token prompts     =    500 tokens saved
10 hits on 5,000-token prompts  = 50,000 tokens saved
same hit ratio. 100x the saving.
```

### The price

```java
/**
 * Matches the figure derived in docs/architecture/scaling-model.md: $0.15 per
 * million input tokens and $0.60 per million output at an even split is $0.375
 * blended.
 */
public static final double DEFAULT_USD_PER_MILLION = 0.375d;
```

```
gpt-4o-mini:  input $0.15/M, output $0.60/M
blended at an even split:  ($0.15 + $0.60) / 2 = $0.375/M
```

**Not overridden in any values file**, so $0.375 applies in dev, in tests,
everywhere.

```java
public double estimatedSavingUsd(double usdPerMillionTokens) {
    return tokensSaved() / 1_000_000.0d * usdPerMillionTokens;
}
```

### Why one blended rate rather than two

The rollup stores prompt and completion separately, so it *could* price them
separately. But it does **not** record the provider or the model - and `gpt-4o`
costs about 20x `gpt-4o-mini`. Splitting input from output would give two-decimal
precision over an unknown model.

```java
// A CALCULATION, not a measurement, and the dashboard labels it as one... it
// keeps one blended rate rather than pretending to a precision it does not have.
```

### And the field is optional for a reason

```ts
/** ABSENT when the deployment has no per-token cost - a self-hosted model */
readonly estimated_saving_usd?: number;
```

Run Ollama locally and tokens cost nothing, so a dollar figure would be a lie.
**The field's absence is the honest answer**, not a zero.

### What the tiles actually show

```
Requests           128,400
Cache hit rate        69.6%
Total tokens      12,891,400
Upstream tokens    6,635,780      what we paid for
Tokens saved       6,255,620      the product, in tokens
Estimated saving       $2.35      the product, in money - IF a price is set
```

**There is no cost tile.** The dashboard answers *"what did this save me?"*, not
*"what do I owe?"* - billing reads `usage_ledger` directly.

### The undercount — see A55

Walk two requests by hand and the formula breaks:

```
row  tier          pt    ct
 1   upstream       9    38      we paid 47
 2   tier1_exact    9     0      free

total_tokens     = 47 + 9 = 56
upstream_tokens  =          47
tokens_saved     = 56 - 47 =  9
```

But what would request 2 have cost with no cache? **47 tokens** - 9 prompt and 38
completion. The formula reports 9.

At scale the error is exact and provable:

```
requests 128,400   hits 89,366 (69.6%)   prompt 70, answer 100 tokens

total_tokens    = 128,400x70 + 39,034x100  = 12,891,400
upstream_tokens =  39,034x(70+100)         =  6,635,780
tokens_saved    = 12,891,400 - 6,635,780   =  6,255,620

and              89,366 hits x 70 prompt   =  6,255,620   <- IDENTICAL
```

**`tokens_saved` is exactly the prompt tokens of the cached requests, and nothing
else.**

```
TRUE avoided  =  89,366 x (70 + 100)  =  15,192,220
reported                               =   6,255,620
understated by 2.43x  -  8,936,600 tokens, worth $3.35 at $0.375/M
```

Two reasonable decisions that are wrong together:

```
ct = 0 on a hit                CORRECT - nothing was generated, and the customer
                               should not be billed for generation that did not
                               happen
saved = total - upstream       WRONG - it assumes total_tokens contains what the
                               customer RECEIVED, and the first decision removed it
```

The fix is already in the table: `prompt_cache` stores the original call's
`prompt_tokens` **and `completion_tokens`**, and the Tier-2 lookup already selects
both - so the avoided figure is in memory at the moment of the hit, and then
discarded by `cacheHit(promptTokens)`.

### And the caveat on every money figure here

```
real money ever spent on vendor calls     $0.00
```

The load campaign used `GATEWAY_PROVIDERS_PRIMARY: "mock"`. `MockLlmProvider`
waits a configured latency, generates an answer deterministically from the
prompt, and **estimates token counts from character counts**. So:

```
the $0.375 rate       a documented figure from OpenAI's price list, never
                      validated against an invoice
the token counts      the mock's character-count estimate, not a vendor's
                      usage field
```

> Every money figure in this project is arithmetic over a published price list.
> No invoice has ever been received.

---

**See also:** [B17 — One request through everything](B17-one-request-through-everything.md),
[B16 — Measuring things](B16-measuring-things.md),
[observability-queries.md](../runbooks/observability-queries.md).
