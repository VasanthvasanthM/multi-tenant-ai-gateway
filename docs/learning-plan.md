# Work items and learning plan

Two lists. **Part A** is work to do on the system. **Part B** is the walkthrough,
one topic at a time, so it can be picked up after a break without losing place.

Tick items as they are finished. Nothing here is lost if the session ends — this
file is the record.

---

## Part A — work items

| # | Item | Status |
|---|---|---|
| A1 | Push the work on a branch — PR #13 | **done** |
| A1b | Add a CI check that the runtime base is glibc (CI never built `Dockerfile.jvm`, so the Alpine bug was invisible to it) | **done** |
| A10 | **Merge PR #13** once CI is green — 5 commits, currently open | **next** |
| A2 | Make Tier 2 Helm-deployable (image, model volume, env, resources) so `helm upgrade` stops reverting it | **done** |
| A3 | Rewrite `linkedin-post.md` to be more compelling, with the full skills and tools list | **done** |
| A4 | Rotate the Slack webhook — it was pasted into chat and is compromised | **you** |
| A5 | Put Tempo's raised memory limit (384Mi -> 768Mi) into the chart, not just the live cluster | todo |
| A6 | Three failing Dependabot PRs, incl. Spring Boot 3.5.16 -> 4.1.2 | todo |
| A7 | Dev-only Postgres password in `deploy/k8s/dev-infra.yaml` — decide before the repo goes public | todo |
| A8 | Two usage-path bugs: endpoint returns 200/zeros when its table is absent; nothing rejects a >100% hit ratio | todo |
| A12 | Shadow-mode log printed only the stored prompt, so a false hit was indistinguishable from a correct match | **done** |
| A13 | latency_ms meant a different thing per tier; no meter for embedding cost | **done** |
| A14 | A full miss embeds the SAME prompt twice (lookup, then write-back) — carrying the vector forward would halve the dominant cost | todo |
| A15 | HLD known-gaps 2 and 3 are stale — mutation testing has run, and streaming now draws down budget via recordStreamed | todo |
| A16 | Measure the real average Redis entry size. **MEASURED 2026-11-21: 0.60 KiB** (`used_memory_dataset / DBSIZE` over 500 real Tier-1 entries), against 2.00 KiB assumed - so the Redis working set is 114 GiB not 381, and the fleet halves from 8 nodes to 4 | **done** |
| A17 | Run the k6 ladder against a 2000m pod on a real node — the production fleet rests on an assumed 1.66x scaling from 1 to 2 vCPU | todo |
| A18 | Shard migration: planner + copy/verify/reset/cleanup tooling, verified against two real databases | **done** |
| A19 | Shard migration did not handle writes arriving DURING the copy. **Both options built**: `dual-write` (tenant served normally, writes fan out to both shards, reads pinned to the source) and `pause-writes` (503 + Retry-After). Redis-backed, polled every 2s, with a TTL and a staleness bound | **done** |
| A20 | Tier-2 length guard used String.length() not code points — the 1,000 limit was ~500 for emoji and non-BMP text | **done** |
| A21 | **max-in-flight 256 is 5x past the measured saturation point** - written 2026-11-06 in the first commit, eight days before any measurement existed, and never changed since. Little's Law on the measured 271.3 rps / 198 ms gives ~54 in flight, and the campaign recorded collapse at 90 VUs (347 rps -> 55 rps). **Now 64**, the highest level proven healthy, with the derivation in the comment | **done** |
| A22 | **Embedding queue-capacity 128 contradicts its own javadoc** - the comment derives against 256/4 workers (384 ms, rejected as far beyond the 15 ms budget) but shipped 128, which is 192 ms at 4 workers and 384 ms at the 2 workers a real pod has. **Now derived** from the worker count, 2 slots each | **done** |
| A23 | `maxInFlight` javadoc said "concurrent upstream calls" but the gate wraps the whole pipeline - at a 0.696 hit ratio ~70% of slots are held by requests that never reach a provider | **done** |
| A24 | **Streaming bypassed admission control** - `stream()` now goes through the same gate as `execute()`, sharing one counter, so the longest-lived requests can be shed too | **done** |
| A25 | The bulkhead's 64 had no derivation, and became **unreachable** once max-in-flight dropped to 64 - a limit that cannot fire. **Now derived** as maxInFlight/2 | **done** |
| A26 | `noSystemOut` caught `ShardMigrationCli` for real - but only in a full reactor build, since ArchUnit scans class directories and not jars. Rule now exempts `*Cli`, whose stdout is its output contract | **done** |
| A27 | **`ReplicaLagMonitor.start()` was never called** - the gauge was registered in the constructor so it read a healthy 0.0 forever, and the replica-health predicate answered "never behind". ADR-0007's monitoring condition was reporting perfect health without querying a database. Now `@PostConstruct` | **done** |
| A28 | **metering and audit do not route by shard** - each holds one `DatabaseClient`, so in a multi-shard deployment every tenant's `usage_ledger` row lands on one database while the gateway *reads* usage through the ring. Also why dual-write cannot cover those tables. Needs `ShardedDatabase` lifted into a shared module | todo |
| A29 | **The dashboard login form did not exist** - session endpoints and startSession/endSession were built and tested with no UI calling them. **Sign-in screen built**: key exchanged for an HttpOnly cookie, never stored; sign-out; 401 on a believed session drops back to the form; the build-time key still skips it for local dev | **done** |
| A30 | A dashboard test fails about one run in ten - it waits for two query round trips plus a re-render against a 5s default. Timeout raised to 20s; the underlying slowness (jsdom environment is ~65% of suite time) is untouched | **done** |
| A31 | **The outbox relay has no producers.** `OutboxRelay` is correctly wired and polls `control_outbox` every second, but nothing in `src/main` ever inserts a row - the control plane has no HTTP API and its saga has no steps, so no tenant is ever created. Distinct from A27: this one runs, it just has nothing to publish | todo |
| A32 | The lateral-move refusal tells the operator to "check --virtual-nodes", but `run()` builds BOTH rings from the same `--virtual-nodes`, so the CLI cannot produce a lateral move at all - the check guards a ring built wrongly in code. The real CLI hazard is the opposite and undetected: a vnode count that differs from the gateway's produces two self-consistent rings and a plausible, wrong plan | todo |
| A33 | **The audit log's partitions run out on 2027-04-01.** Two quarters are provisioned by hand; after that every event falls into the default partition, so DROP-TABLE retention stops working and window queries scan everything. Nothing creates the next one - no pg_partman, no job, no alert | todo |
| A34 | **The capacity plan's compute and storage halves described different systems.** Compute was measured with Tier 2 off; storage was sized for Tier 2. B5b compounded it: 2 vCPU pods chosen *for* embedding, costed at an extrapolated 450 rps/pod from a Tier-2-off run. Recalculated in B10 with embedding as its own fleet (488 + 242 vCPU, 87 nodes); the remaining gap is that 5 of its 6 inputs are assumptions | **done** |
| A35 | **271.3 rps was measured with Kafka off as well as Tier 2 off.** Publishing is two JSON serialisations and two sends per request on the request thread; its CPU cost has never been measured, so every pod count in B10 excludes it | todo |
| A36 | **No test anywhere used a real Kafka broker** - `grep -rln KafkaContainer` returned nothing. `UsageConsumerKafkaIT` now starts a real broker and a real Postgres and exercises the production path (EventConsumerRunner is a SmartLifecycle, so pointing bootstrap-servers at the container IS the wiring): field-for-field delivery, a cache hit recorded as non-billable, redelivery idempotent across a real offset commit, a poison message that does not block the partition, and an unknown schema version writing no row. 5 tests, green in CI | **done** |
| A37 | **The 6 ms embedding assumption is refuted: measured 24-34 ms over five runs** (mean 29.7, n=500 each). It drives the whole embedding fleet, which goes from 242 vCPU / 19 nodes to 1,193 vCPU / 94 nodes, and the total fleet from 87 to 158. Measured on a loaded laptop with one predictor, so it is an upper bound - the open work is to re-measure on a server-class core | **measured, needs a server** |
| A46 | **The consumer tier was sized by the wrong resource, and the number is out by ~34x.** B10 sized four services from the words "1 vCPU each", but `EventConsumerRunner` runs `groupBy(partition).flatMap(p -> p.concatMap(handle))` - one record at a time per partition, each costing a database round trip - so a stream is latency-bound and a second core buys nothing. **MEASURED 2026-12-02: 85 events/s per partition stream** (11.8 ms a record) end to end through the real consumer, Kafka and Postgres. The plan's 19 metering pods implies **4,873 events/s per pod**; a pod holding two of 32 partitions measured ~143. At 85/s, 92,593 events/s needs **1,556 partition streams** against 32 planned partitions - and pods can never exceed partitions. The gap is not a pod count to raise: the plan's figure is what batched writes would give (x50 -> 31 streams, x100 -> 16), so **the capacity plan and the consumer disagree about the architecture, and the plan describes the one that works**. The fix is batching within a partition, which keeps ordering and amortises the round trip | todo |
| A47 | **Partition parallelism is unverified - measured 0.91x from 1 to 4 partitions.** The whole consumer scaling story rests on that `flatMap`, and four partitions were not faster than one. Three candidates, none established: the `usage_rollup` upsert serialising on one row lock (argued against by phase two using 64 tenants and measuring the same); the R2DBC pool at max-size 8 (bounds concurrency without explaining 0.91x); or the machine - Kafka, Postgres and the JVM in containers on a laptop whose Docker daemon had crashed from memory pressure minutes earlier. The benchmark's assertion was **removed rather than relaxed**: it reports the figure and names the experiment that would settle it - time each record's parse, write and acknowledge separately, and sample `pg_stat_activity` during a run | todo |
| A43 | **One root cause, three bugs: `prompt_cache.id` is a per-shard BIGSERIAL.** (1) The Tier-2 hit counter was dual-written matching on `id`, so on the target shard it incremented whichever unrelated row held that id - corrupting the eviction ordering that dual-writing the counter exists to protect. Both sequences start at 1, so the collision was the normal case. Now matched on `cache_key`. (2) `shard-migrate.sh --include-cache` copied `SELECT *` with `ON CONFLICT DO NOTHING`, whose conflict target is the `(tenant_id, id)` primary key - so source rows whose id a dual-written target row already held were silently skipped, the verify failed, and no retry could repair it. The flag is now refused and names the replacement. (3) A content checksum must exclude `id` for the same reason | **done** |
| A44 | **The copy and verify steps now have a cache-aware tool.** `TenantMigrationTool` dedupes inside the INSERT on `(tenant_id, cache_key)` - necessary because that index is **non-unique**, so `ON CONFLICT` is unavailable and two concurrent misses may legitimately store the same prompt twice - commits per batch with keyset pagination so an interrupted run resumes, carries `created_at` across unchanged so migrated rows stay eligible for TTL and age-based eviction, and verifies with a SUM of per-row hashes: order-independent and constant-memory, where `md5(string_agg(...))` needs an ORDER BY and would hold every row of a 12-million-row tenant in one string on the server. 18 tests | **done** |
| A45 | **Two shards and a replica are written but not running in the cluster.** `deploy/k8s/dev-infra-sharded.yaml` adds shard-1 and a `pg_basebackup -R` standby of shard-0; the `host replication` pg_hba line the official image omits, plus `wal_level=replica`, moved into `dev-infra.yaml` where the primary is defined - a partial Deployment in a second apply-able file would be a trap, because apply three-way-merges against last-applied-configuration and would strip the image, env and probes it did not mention. The primary's half is applied and committed. The two new pods are **not** applied, and the blocker is measured rather than guessed: **591 MB free of 7,413 MB**, with the two k3d nodes already at 313% and 203% CPU just reconciling after a restart, so `kubectl rollout status` could not even reach the API server. Two more pods requesting 192Mi each do not fit. The mechanisms are proven by TwoShardRoutingIT and ReplicaReadIT; what stays unproven is the Helm wiring that points a deployed gateway at them | **blocked: needs a bigger machine** |
| A39 | **Sharding had never routed to a second database.** The ring had 67 known-answer hash tests, rebalancing tests and a dual-write implementation, and every one of them ran against a `TreeMap` with one Postgres deployed. `TwoShardRoutingIT` now starts two Postgres containers that each announce their identity in a `whoami` table, so a routed client is asked which physical server answered and the answer compared with the ring's prediction: writes land only on the owning shard, shards are isolated, dual-write reaches BOTH databases while reads stay on the source, and an unbacked shard is refused at construction. 8 tests | **done** |
| A40 | **No replica had ever served a read.** `ReplicaReadIT` builds a real streaming standby - `wal_level=replica` plus `pg_basebackup -R`, with `pg_is_in_recovery()` as the server's own proof it is not just a second primary - and measures what was previously assumed: a row reaches the standby in **96.5 ms**, lag on a healthy standby is **0.263 s**, `pg_wal_replay_pause()` drives it to **1.073 s** which trips `ReplicaLagMonitor` and sends `forRead` to the primary, and resuming replay returns reads to the standby unaided. A write to the standby fails read-only, which is why `forWrite` never returns a replica. 6 tests | **done** |
| A41 | **The outbox had no producer.** `control_outbox` was read by the relay and written by exactly one place: its own integration test. Tenant provisioning now writes the tenant, its API key and the `TENANT_CREATED` announcement in one transaction, so the unreachable state is "announced but not written" rather than the reverse; `TenantProvisioningIT` asserts a duplicate tenant leaves no outbox row. Joining it up also closed two more dead ends - nothing wrote the `apikey:<sha256>` index the gateway authenticates against, and nothing published to `gateway.tenant.v1` | **done** |
| A42 | **`TenantQuotaPublisher.start()` was never called** - the same defect as A27, a second time. Written, unit-tested, wired as a bean, and the reconcile loop never ran once, so every tenant silently kept the gateway's hard-coded default budget and `control_plane.quota.published` sat at zero looking like no tenants existed. Now `@PostConstruct`, with a `gateway.control-plane.reconcile-enabled` switch so an operator can stop a loop that is hammering a struggling Redis | **done** |
| A38 | The Tier-2 lookup latency measured 115-295 ms across runs over only 313-500 rows - too unstable, and far too few rows for HNSW to behave as it would at 12 million. The ~100 ms figure remains an assumption, now labelled untested rather than quietly carried | todo |
| A9 | Instrument child spans (Tier 1, Tier 2, embedding, upstream) — every trace is currently a single span | todo |
| A11 | README status section is stale — says no cluster run, no load campaign, PITest never run; all three have happened | todo |

---

> **Problem log:** every bug found during development, how it was found, and why
> it was invisible, is in [`problems-and-solutions.md`](problems-and-solutions.md).
> Add to it as new ones appear.

## Part B — the walkthrough

Worked through in this order. Each is a section in its own file under
`docs/learning/`, written to be read standalone.

| # | Topic | Status |
|---|---|---|
| B1 | **Overview** — what the product is, who it is for, what it replaces | **done** → [B1](learning/B1-overview.md) |
| B2 | **The idea** — where it came from and why this problem is worth solving | **done** → [B2](learning/B2-the-idea.md) |
| B3 | **Problems it solves** — the concrete ones, with the numbers | **done** → [B3](learning/B3-problems-solved.md) |
| B4 | **The request flow** — one request end to end, every decision it passes | **done** → [B4](learning/B4-request-flow.md) |
| B4a | **Why a broken service does not break a request** — the three walls, and what you lose | **done** → [B4a](learning/B4a-failure-behaviour.md) |
| B5 | **HLD** — services, boundaries, what talks to what and why | **done** → [B5](learning/B5-hld.md) |
| B5a | **Every number explained** — derivations, sharding, replication, Kafka, MetalLB, providers, scenarios in full | **done** → [B5a](learning/B5a-numbers-explained.md) |
| B5b | **Real servers and mechanisms** — fleet recalculated on m7i/r7g, the 2 KiB derivation, HNSW, replication, MetalLB/ingress config, providers, the ring worked through | **done** → [B5b](learning/B5b-real-servers-and-mechanisms.md) |
| B5c | **Plain answers** — the node arithmetic, where 381 GiB comes from, what replication actually exists, the three background services, the ring and what happens when a shard is added or removed | **done** → [B5c](learning/B5c-plain-answers.md) |
| B5d | **Shard migration in plain words** — the five-customer story, and how a request finds the new shard after the cutover | **done** → [B5d](learning/B5d-shard-migration-in-plain-words.md) |
| B5e | **Shard operations, worked** - add/remove with real planner output, the 80% vs 20% derivation, and dual-write end to end | **done** -> [B5e](learning/B5e-shard-operations-worked.md) |
| B6 | **LLD** — the classes and data structures that carry the design | **done** → [B6](learning/B6-lld.md) |
| B6a | **LLD, one idea at a time** — all eight rewritten in plain style | **done** → folded into [B6](learning/B6-lld.md) |
| B6-steps | **LLD step by step** — the teaching version, all eight ideas | **done** → [B6-steps](learning/B6-steps.md) |
| B6b | **Which architecture did we use?** — the patterns and styles by name | **done** -> [B6b](learning/B6b-architecture-used.md) |
| B6b1 | **Each pattern: where and why** - all five groups: Caching, Messaging, Resilience, Data, Code-level | **done** -> [B6b1](learning/B6b1-patterns-where-and-why.md) |
| B6c0 | **What each service does** - one customer followed through, in plain words | **done** -> [B6c0](learning/B6c0-what-each-service-does.md) |
| B6c1 | **Metering explained** - the one-bill problem, where token counts come from, why two tables | **done** -> [B6c1](learning/B6c1-metering-explained.md) |
| B6c | **Which APIs did we use?** — the endpoints we expose, and the ones we call | **done** -> [B6c](learning/B6c-apis.md) |
| B7 | **Redis** — the seven key shapes, hash tags, why auth is the one thing that fails closed, and the 2 KiB assumption | **done** -> [B7](learning/B7-redis.md) |
| B8 | **Kafka** — five topics, tenant partitioning, the four consumer settings and the disaster each prevents, what gets dropped | **done** -> [B8](learning/B8-kafka.md) |
| B9 | **PostgreSQL** — hash vs range partitioning and why each, HNSW explained, replication's honest status, and three gaps | **done** -> [B9](learning/B9-postgresql.md) |
| B10 | **Capacity estimation** — recalculated with Tier 2 included, on named instances; 87 nodes, and the 40x case for moving embedding off the request path | **done** -> [B10](learning/B10-capacity-estimation.md) |
| B10a | **Where every number came from** - measured vs derived vs assumed, the k6 and cgroup commands, and the fact that 271.3 rps was measured with Kafka AND Tier 2 off | **done** -> [B10a](learning/B10a-where-every-number-came-from.md) |
| B11 | **Start and stop** — the dependency order and why each step precedes the next; wedge recovery, and why memory was always the root cause | **done** -> [B11](learning/B11-start-and-stop.md) |
| B12 | **Testing with k3d and k6** — the cluster, the corpus, the validity gates, and why 8 of 9 runs were discarded | **done** -> [B12](learning/B12-testing-with-k3d-and-k6.md) |
| B13 | **Challenges and how they were solved** — 20+ problems grouped by kind, and the one that actually crashed | **done** -> [B13](learning/B13-challenges.md) |

---

## How to use this

Ask for a topic by number (*"do B4"*) or just say *"next"* to continue in order.

Each topic gets written to `docs/learning/` as a permanent file, so this is
building a book about the system as we go, not a conversation that disappears.
