# B19 — Moving a tenant, and reading from a replica

Two separate mechanisms that get conflated. **Sharding** decides *which* database
holds a tenant. **Replication** makes copies of one database. `B5d` and `B5e`
cover the ring itself; this is the operational picture, with the numbers that were
measured on 2026-12-02.

---

# Part A — Adding a shard

## Step 1: who has to move?

The ring is a **pure function**:

```
shard = f(tenant_id, shard_list, seed)
```

So "who moves" is answered by computing it **twice**:

```java
ShardMigrationPlan.between(before, after, tenants, virtualNodes)
```

```
for each tenant:
    oldOwner = route(tenant) on the BEFORE ring
    newOwner = route(tenant) on the AFTER ring
    if different -> it moves
```

```java
public record Move(TenantId tenant, ShardId from, ShardId to) { }
```

**No database is touched.** You feed it the tenant list and it answers by
arithmetic.

```bash
./scripts/shard-migrate.sh plan-check --tenants-file tenants.txt
```

## Step 2: how much moves?

```
each of 3 shards owns ~1/3 of the circle
the new shard takes ~1/4 of the circle, carved out of those three
-> about 25% of tenants move
```

```
 3 ->  4 shards    ~25% move
 4 ->  5           ~20%
 9 -> 10           ~10%
19 -> 20            ~5%
```

> **Growing gets cheaper as you grow** - the exact opposite of `hash % n`, which
> relocates ~80% every time.

## Step 3: the guard that proves the ring is right

```java
/**
 * With a consistent hash ring, adding a shard moves tenants ONLY onto the new
 * shard - never between two shards that both already existed. Removing one moves
 * them [only off the removed shard] ... a lateral move means the ring was built
 * differently on [the two sides]
 */
```

```
LEGAL     shard-1 -> shard-4      onto the NEW shard
LEGAL     shard-2 -> shard-4
ILLEGAL   shard-1 -> shard-2      a LATERAL move: both already existed
```

```
REFUSING to emit a plan: 3 lateral moves
```

The tool refuses rather than emitting a plan it cannot justify. And a story
attached: the first test for this guard asserted the wrong thing - a simultaneous
add **and** remove legitimately *can* move a tenant between two survivors. Writing
the test is what taught the rule.

---

# Part B — The move, in six commands

## The problem

```
lock the door and copy      downtime proportional to data size
copy with the door open     you chase your tail - new writes keep arriving in the
                            source, so you can never say "done"
```

## 1. Dual write

```bash
./scripts/shard-migrate.sh dual-write --tenant acme --redis "$REDIS" \
     --from-shard shard-1 --to-shard shard-4
```

```
redis> HSET gateway:migrating acme "dual:shard-1:shard-4"
redis> EXPIRE gateway:migrating 900
wait ~3 s for every pod to see it
```

```java
static final Duration REFRESH_INTERVAL = Duration.ofSeconds(2);
static final Duration MAX_STALENESS    = Duration.ofSeconds(60);
```

The write path changes shape:

```java
public List<DatabaseClient> forWriteAll(TenantId tenantId) {
    MigrationState state = migrationState.apply(tenantId);
    if (state == null || !state.isDual()) {
        return List.of(forWrite(tenantId));                  // ONE client, normally
    }
    return List.of(clientFor(state.from()).primary(),
                   clientFor(state.to()).primary());         // TWO clients
}
```

And the read path ignores the ring:

```java
private ShardId shardForRead(TenantId tenantId) {
    MigrationState state = migrationState.apply(tenantId);
    if (state != null && state.isDual()) {
        return state.from();        // the SOURCE - the only COMPLETE copy
    }
    return router.route(tenantId);
}
```

```
writes -> BOTH shard-1 and shard-4
reads  -> shard-1 only
```

**Why reads stay on the source:** the target holds every *new* row and only *some*
of the old ones. Reading it would miss rows not yet carried.

Callers loop over whatever they are given and never know which case they are in -
and they use `concatMap`, not `flatMap`, so the **source is written before the
target is attempted**. If the target is unreachable the row is still durable on
the shard currently serving reads.

## 2. Copy the backlog

```bash
./scripts/shard-migrate.sh copy --tenant acme --from "$FROM" --to "$TO"
```

```
TABLES=(usage_ledger audit_log)
```

Streamed through a pipe into a temp table, then
`INSERT ... ON CONFLICT DO NOTHING`, so a retry after a network drop is safe.

**`prompt_cache` is deliberately excluded.** It is a cache: dropping it costs one
day of extra provider calls as it refills, and copying 1,536 bytes of vector per
row to avoid that is the wrong trade. If you do want it carried:

```bash
export PGPASSWORD_FROM=... PGPASSWORD_TO=...
java -cp gateway.jar io.vasanth.gateway.shard.TenantMigrationTool \
     --tenant acme --from <jdbc> --to <jdbc> --user aigw --mode both
```

`--include-cache` on the bash script is **refused**, because `prompt_cache`'s
primary key is `(tenant_id, id)` and `id` is a per-shard `BIGSERIAL`: with
dual-write on, the target has already assigned ids to live rows, so
`ON CONFLICT DO NOTHING` silently skips source rows whose id is taken. See `A43`.

## 3. Verify — and a count is not a verification

```bash
./scripts/shard-migrate.sh verify --tenant acme --from "$FROM" --to "$TO"
```

```sql
SELECT coalesce(md5(string_agg(row_md5, '' ORDER BY row_md5)), 'empty')
  FROM (SELECT md5(t::text) AS row_md5 FROM usage_ledger t WHERE tenant_id='acme') s;
```

```
// Counts alone pass when the right NUMBER of wrong rows arrived - a truncated
// TEXT column, a timestamp that lost its zone, a numeric that round-tripped
// through a float. md5 over the whole row catches all of those.
```

`TenantMigrationTool` does the same for `prompt_cache` but **sums per-row hashes**
instead: order-independent and constant memory, where `string_agg` would hold
every row of a 12-million-row tenant in one string on the database server. It also
excludes `id`, `hit_count` and `last_hit_at` - the first because it means a
different row on each shard, the other two because they move on their own while
traffic is served and would make every verification of a live tenant fail.

## 4-5. Flip, then end the migration

```bash
# add shard-4 to gateway.sharding.shards and reload
./scripts/shard-migrate.sh migration-end --tenant acme --redis "$REDIS"
```

```
redis> HDEL gateway:migrating acme
```

Within 2 seconds every pod stops dual-writing and the ring decides again - which
now says shard-4, for reads as well as writes.

## 6. Clean up, only once you trust it

```bash
./scripts/shard-migrate.sh cleanup --tenant acme --from "$FROM" --confirm
```

```
Nothing deletes anything until `cleanup` is run explicitly, so an abandoned
migration costs disk and never data.
```

## Why the order is safe at every instant

```
moment                   complete copy?     can a write be lost?
---------------------------------------------------------------------
before                   yes - shard-1      no
during dual write        yes - shard-1      no, both get it
during the copy          yes - shard-1      no, both get it
after the flip           yes - shard-4      no
```

**There is never a moment with no complete copy.** Abandon at 70% and nothing was
ever at risk.

## The two rails

```java
MAX_STALENESS = 60s     // state older than a minute -> FAIL OPEN to the ring
if (from.equals(to))    // refused at construction - always a typo, and it would
                        // double-write every row while looking correct
```

The fail-open choice: **a stuck `pause` is worse than an unfinished migration** -
one blocks a paying customer indefinitely, the other risks an inconsistency the
verify step catches.

```
migration state is older than PT1M and is being ignored; 1 tenant(s) are no
longer paused or dual-writing. Redis is unreachable. A migration in progress
is now at risk of losing writes.
```

## The alternative, for when dual-write cannot work

```bash
./scripts/shard-migrate.sh pause-writes --tenant acme --redis "$REDIS"
```

```
redis> HSET gateway:migrating acme "pause"
-> 503 tenant_migrating + Retry-After: 5, for THAT TENANT ONLY
```

Needed in two cases:

```
usage_ledger, audit_log   metering and audit hold a single DatabaseClient and do
                          NOT route by shard at all, so dual-write cannot cover
                          their writes
a sub-sharded whale       dual-write cannot express a many-to-many move, and
                          forWriteBucketAll refuses it outright rather than doing
                          something plausible and wrong
```

---

# Part C — Removing a shard

```
take shard-2's 150 markers off the circle
-> its arcs are absorbed by whoever is next clockwise
-> ONLY shard-2's tenants move. Nobody else is disturbed.
```

Same six steps per tenant, with one difference:

```
ADDING     one new destination, many sources
REMOVING   one source, many destinations - each tenant follows its own arc, so
           different tenants on shard-2 go to DIFFERENT shards
```

So the dual-write direction is `dual:shard-2:<wherever the ring sends that
tenant>`, which the plan tells you per tenant.

---

# Part D — Replication, and how a read finds it

## How the copy is made

```bash
pg_basebackup -h postgres -p 5432 -U aigw \
     -D /var/lib/postgresql/data/pgdata -Fp -Xs -R -w -P
```

```
-R   writes standby.signal and primary_conninfo into the cloned directory
     <- this is what makes it a STANDBY rather than a third primary
```

**Not an `initdb`.** A standby must begin from a byte-identical copy plus the WAL
position it was taken at; a fresh `initdb` produces a different system identifier
that can never stream from this primary.

And the server's own proof, which a test cannot fake:

```sql
SELECT pg_is_in_recovery()      -- primary: false     standby: TRUE
```

One detail the official image omits: a **replication** connection does not match
`host all all all`, so `pg_basebackup` fails with *"no pg_hba.conf entry for
replication connection"* until a `host replication all all` line exists. That line
lives in `dev-infra.yaml` where the primary is defined.

## How a read finds the replica

```java
public DatabaseClient forRead(TenantId tenantId) {
    ShardId shard = shardForRead(tenantId);
    ShardClients shardClients = clients.get(shard);
    return replicaUnhealthy.test(shard) ? shardClients.primary() : shardClients.read();
}
```

```
1. which SHARD?   the ring, or the migration state
2. which COPY?    a replica, unless the lag monitor says it is too far behind
```

```java
return replicas.get(Math.floorMod(next.getAndIncrement(), replicas.size()));
```

```
// Math.floorMod, not %. getAndIncrement overflows to Integer.MIN_VALUE
// eventually, and a plain % then yields a NEGATIVE index and an
// ArrayIndexOutOfBoundsException - after roughly two billion reads, which is a
// fortnight at a few thousand requests per second
```

Round-robin and **deliberately not random**: *"with two replicas, random selection
gives an uneven split often enough to look like a replica problem."*

## Writes never go to a replica

```java
public DatabaseClient forWrite(TenantId tenantId) {
    return clients.get(router.route(tenantId)).primary();
}
```

A write to a standby fails with *"cannot execute INSERT in a read-only
transaction"* - loud, immediate, impossible to miss, and asserted by
`ReplicaReadIT`.

## Measuring lag

```sql
SELECT GREATEST(
         COALESCE(EXTRACT(EPOCH FROM (now() - pg_last_xact_replay_timestamp())), 0),
         0) AS lag_seconds
```

```
COALESCE(...,0)   null on a primary and on a standby that has replayed nothing;
                  null would make the gauge VANISH from Prometheus, and a missing
                  series cannot alert
GREATEST(...,0)   a standby whose clock runs ahead yields NEGATIVE lag, which
                  reads as perfectly healthy to any `>` alert
```

```
lag-probe-interval: 30s     how often each replica is asked
lag-probe-timeout:   2s     a hanging probe must not block the next
max-replica-lag:    30s     beyond this, reads fall back to the PRIMARY
```

## And what was MEASURED, 2026-12-02

```
a committed row reached the standby in     96.5 ms
lag on a healthy standby                    0.263 s
with pg_wal_replay_pause()                  1.073 s   -> FAILOVER fired
after pg_wal_replay_resume()                0.868 s   -> reads returned
```

The failover loop in full, driven by real replication lag:

```
1. pg_wal_replay_pause() on the standby; writes keep arriving at the primary
2. lag climbs past the threshold        -> 1.073 s
3. monitor.replicaTooFarBehind(shard)   -> true
4. forRead(tenant)                      -> pg_is_in_recovery() = FALSE
                                           reads are on the primary now
5. pg_wal_replay_resume()
6. lag falls back under the threshold   -> 0.868 s
7. forRead(tenant)                      -> pg_is_in_recovery() = TRUE again
```

**No human, no restart, no deploy.**

## The deliberate weakness

```java
// A stale gauge reads as healthy here, DELIBERATELY. If probes are failing the
// last value persists, and this will keep sending reads to the replica. The
// alternative - treating "unknown" as unhealthy - would move an entire shard's
// reads onto its primary because of a MONITORING failure, which is a bigger
// outage than the one it guards against.
```

Made visible by a separate counter, `gateway_replica_lag_probe_failures_total`:
**"lag is high" and "I cannot measure lag" are different alerts with different
fixes.**

## Why asynchronous replication is safe for THIS data

```
a stale CACHE row      -> a MISS -> one vendor call -> costs MONEY
a stale BALANCE        -> a wrong number           -> costs CORRECTNESS
```

```
writes                 -> primary, always
read-after-write       -> primary (you just wrote it; you must see it)
Tier-2 cache lookups   -> replica (a stale miss costs money, not correctness)
budget / quota checks  -> primary (a stale read lets a tenant overspend)
```

> The question is never *"can this go to a replica?"* It is **"what does this query
> do if it reads data five seconds old?"** Wrong result -> primary. Slightly more
> money -> replica.

Postgres can be made strongly consistent on replicas with
`synchronous_commit = remote_apply`, at the cost of a full round trip on **every**
commit - and commits block entirely if the sync standby is down. That is a CAP
trade made by one config line, and paying it to avoid a cache miss is a bad deal
in both directions.

---

# What is proven, and what is not

```
PROVEN BY TEST   routing to two real databases                TwoShardRoutingIT, 8 tests
                 dual-write reaching BOTH while reads stay on the source
                 shard isolation - a read for a tenant owned elsewhere finds nothing
                 an unbacked shard refused at construction
                 a real streaming standby serving reads        ReplicaReadIT, 6 tests
                 96.5 ms replication, failover at 1.073 s, unaided recovery
                 writes to a standby failing read-only
                 copy, verify, idempotence, single-character drift
                                                               TenantMigrationToolIT, 9 tests

NOT PROVEN       any of it in the deployed cluster. The manifest for a second shard
                 and a standby exists; applying it needs a bigger machine than this
                 laptop - 650 MB free of 7,413, with both k3d nodes already at
                 200-300% CPU. See A45.

NOT SHARDED      metering and audit hold a single DatabaseClient and do not route by
                 shard. They are the first thing that breaks when a second shard goes
                 live, and `pause-writes` exists because of it.

NO TOOL          nothing computes WHICH tenants to migrate automatically from the
                 live tenant list; `plan-check` takes a file you provide.
```

---

## The line

> *"Adding a shard moves 1/n of the data instead of 80%, and which tenants move is
> computed by running the ring twice - before and after - with no database
> involved. The move is dual-write: write both shards and read the source, so the
> old data stops changing and the copy can actually finish, then verify with a
> content checksum because a row count passes when the right number of wrong rows
> arrived. Replication is asynchronous, so the rule is per query - I measured
> 96.5 ms to reach the standby, and pausing WAL replay drove lag to 1.073 s, which
> tripped the failover onto the primary and recovered on its own when replay
> resumed."*

---

**See also:** [B5d — Shard migration in plain words](B5d-shard-migration-in-plain-words.md),
[B5e — Shard operations worked](B5e-shard-operations-worked.md),
[shard-migration.md](../runbooks/shard-migration.md).
