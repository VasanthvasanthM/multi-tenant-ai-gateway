# B15 — API keys: what is stored, and what the customer holds

A tenant proves who it is with one long random string. Everything below follows
from a single decision: **that string is never stored.**

---

## The naive design, and the day it ends

```sql
CREATE TABLE api_keys (
    the_key    TEXT,      -- store sk-O3wfmk4tiwXGofc-...
    tenant_id  TEXT
);
```

Logging in is then a lookup. And then somebody copies a backup, or pastes a
query result into Slack, or a log line prints a row:

```
they hold every customer's key
-> they can act as any customer
-> and nothing distinguishes them, because the key IS the identity
```

There is no "change all passwords" button. Every key for every customer must be
revoked and every customer must redeploy, today.

> **If you store a credential, you can leak a credential.**

---

## A hash, in one paragraph

A paper shredder with a strange property: the same document always shreds into
the same pattern, a different document into a completely different pattern, and
**the pattern cannot be rebuilt into the document**.

```
"hello"  ->  2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824
"hellp"  ->  completely different 64 characters        (one letter changed)
"hello"  ->  2cf24dba5fb0a30e26e83b2ac5b9e29e...       (again - identical)
```

Two properties, both needed:

```
same input -> always the same output     lets us COMPARE
output     -> cannot be reversed          makes it SAFE TO STORE
```

---

## So the table has no key column

```sql
CREATE TABLE api_keys (
    key_hash     TEXT  PRIMARY KEY,     -- the SHA-256 of the key
    tenant_id    TEXT  NOT NULL REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    fingerprint  TEXT  NOT NULL,        -- first 16 characters of the hash
    label        TEXT  NOT NULL DEFAULT '',
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ,           -- NULL = never expires
    revoked_at   TIMESTAMPTZ            -- NULL = still valid
);
```

Not encrypted. **Absent.**

## A real row

```
the key the customer receives, ONCE:
    sk-O3wfmk4tiwXGofc-kNQriFn6bDAX3kuSpQgc9rPn0gQ      46 characters

key_hash     3474ab00dda69fbbb01329a317a00b0a888bfffbde68c4fc375db0f2f71da54b
tenant_id    acme
fingerprint  3474ab00dda69fbb
label        first key
created_at   2026-12-03 09:14:22+00
expires_at   NULL
revoked_at   NULL
```

Stare at that row and ask whether you could log in with it. You would have to
find a string that hashes to `3474ab00dda...`, and there is no way to do that.

---

## The lifecycle, with the real strings

### 1. Generate 256 random bits

```java
byte[] raw = new byte[32];        // 32 bytes = 256 bits
RANDOM.nextBytes(raw);            // SecureRandom, seeded by the OS
return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
```

```
the 32 raw bytes, in hex   3b7c1f9a4e2d8b05c6a1f73e90d42b8859fa6c3017de4b92a5081cf6b3e7d204
as base64url, prefixed     sk-O3wfmk4tiwXGofc-kNQriFn6bDAX3kuSpQgc9rPn0gQ
```

Base64 rather than hex: the same 32 bytes in **43** characters instead of 64, and
nothing needing escaping in a header or a URL.

### 2. Show it exactly once

```json
{
  "tenantId": "acme",
  "apiKey": "sk-O3wfmk4tiwXGofc-kNQriFn6bDAX3kuSpQgc9rPn0gQ",
  "fingerprint": "3474ab00dda69fbb",
  "quotaTokens": 2500000,
  "status": "ACTIVE"
}
```

### 3. Store only the digest

```sql
INSERT INTO api_keys (key_hash, tenant_id, fingerprint, label)
VALUES ('3474ab00dda69fbbb01329a317a00b0a888bfffbde68c4fc375db0f2f71da54b',
        'acme', '3474ab00dda69fbb', 'first key');
```

```
SET apikey:3474ab00dda69fbbb01329a317a00b0a888bfffbde68c4fc375db0f2f71da54b "acme" EX 86400
```

At this instant the key exists in exactly one place in the universe: the HTTP
response travelling to Acme.

### 4. A request arrives

```
Authorization: Bearer sk-O3wfmk4tiwXGofc-kNQriFn6bDAX3kuSpQgc9rPn0gQ
```

```java
String digest = sha256Hex(presentedKey);     // 3474ab00dda69fbb...
return redis.opsForValue().get(KEY_PREFIX + digest).map(TenantId::of);   // "acme"
```

Cost: one SHA-256 (~1 us) and one Redis GET (~2 ms). **The key itself was never
needed - only a value computed from it.**

### 5. The stolen database

```
Authorization: Bearer 3474ab00dda69fbbb01329a317a00b0a888bfffbde68c4fc375db0f2f71da54b
```

```
the gateway does what it ALWAYS does - hashes what arrived:
    sha256("3474ab00dda69fbb...")  =  8be2f1c04ad73b95...   <- something else
    GET apikey:8be2f1c04ad73b95...                          <- not there
    401
```

There is no "is this already a hash?" branch. **Hand it a hash and it hashes the
hash.**

---

## The two strings, which are not the same thing

The most common confusion: the Redis **key** is the hash, but the **credential**
is not.

```
   CUSTOMER'S MACHINE              THE NETWORK                  THE GATEWAY

 secret store holds:          Authorization: Bearer        computes on arrival:
 sk-O3wfmk4tiwXGofc-...  --->  sk-O3wfmk4tiwXGofc-...  --->  sha256(what arrived)
                                                             = 3474ab00dda69f...
 has NEVER seen               the hash NEVER                       |
 3474ab00dda69fbb...          travels here                 GET apikey:3474ab...
                                                           -> "acme"
```

```
sk-O3wfmk4tiwXGofc-...   the CREDENTIAL.   Customer-side. Travels. Secret.
3474ab00dda69fbb...      the LOOKUP VALUE. Server-side. Computed fresh every
                         request. Never travels. Not a secret.
```

The fingerprint-scanner analogy: the door stores a *pattern* derived from your
finger. You present a **finger**, not a pattern. Steal the door's memory and
waving the printout achieves nothing, because the scanner reads whatever is
pressed against it and computes a pattern **from that**.

---

## Why show the key only once

Not a strictness policy - a **consequence**:

```
to show it twice, we must HAVE it
to have it, we must STORE it
and if we store it, a leak hands out working credentials
```

Three further reasons:

```
every display is a leak surface      shown twice = two screenshots, two support
                                     tickets, two terminal scrollbacks, and you
                                     no longer know how many copies exist
it forces correct handling           a key that can be re-fetched gets copied ad
                                     hoc; one that cannot goes into a secret
                                     manager immediately
losing it is cheap                   issue a new key, revoke the old one, two
                                     fully audited rows
```

Every cloud provider does the same for the same reason: AWS, GitHub and Stripe
all show a secret once.

## Where it is stored, then

```
GOOD, customer side   AWS/GCP/Azure secret manager, Vault, a Kubernetes Secret
                      injected as an env var, a CI secret store
BAD, and how keys
actually leak         committed to git (scanners find these first), a Dockerfile,
                      a frontend bundle, a log line, a chat message
OUR side              Postgres: the hash. Redis: the hash. Kafka: the hash.
                      Logs: the fingerprint. The key: nowhere.
```

---

## The fingerprint - a user-interface problem, not a cryptographic one

Acme has three keys and writes in: *"one of my keys stopped working - which one?"*

```
show them the key        IMPOSSIBLE - we threw it away
show the full 64 chars   works, and wraps in every log line, email and table cell,
                         and gets misread over the phone
show the first 16        "key 3474ab00dda69fbb was revoked on Tuesday"
```

```
 4 characters   with 1,000 keys two will collide - an ambiguous nickname
16 characters   64 bits; ~4 billion keys before a collision, short enough to read aloud
64 characters   unusable in a UI
```

> **The fingerprint is a short, safe nickname for a key you are not allowed to
> show and cannot recover.** It exists so humans can talk about a specific key.

It appears in the provisioning response, in log lines, and in `AuditEvent`, whose
javadoc states the point: *"Enough to identify which key was used without storing
anything that could authenticate."*

## And revocation keeps the row

```
revoked_at IS NULL   still valid
revoked_at = a date  dead, but THE ROW IS KEPT
```

Because six months later somebody asks what key `3474ab00` did last March. Which
is why the index is partial:

```sql
CREATE INDEX api_keys_active ON api_keys (tenant_id) WHERE revoked_at IS NULL;
```

Only live keys are ever looked up, so the index carries only live keys - not
every key the company has ever issued.

---

## Why plain SHA-256 and not bcrypt

Slow hashing exists because humans pick guessable passwords: make each guess cost
100 ms and guessing becomes hopeless. That reasoning does not transfer.

```
a password   "summer2024"              guessable; needs a slow hash
our key      256 bits of SecureRandom  no dictionary, no pattern, nothing to guess
```

A slow KDF would add milliseconds to **every request** against a 2 ms budget and
prevent nothing.

And the one place randomness genuinely matters is enforced by the build:

```java
noClasses().that().resideInAnyPackage("..auth..", "..common.tenant..")
    .should().callConstructor(java.util.Random.class)
    .because("java.util.Random is predictable; anything security-bearing needs SecureRandom");
```

`java.util.Random`'s state is recoverable from a couple of outputs, so one leaked
key would predict **every key issued afterwards**. The architecture test refuses
to let anyone make that mistake in those packages.

---

## Who decides a key must change

**A human. Always. Nothing here detects a leak.**

```
the customer           "we pushed our .env to a public repo"
automated scanners     GitHub, GitLab and AWS scan public repos and email the owner
you                    a key suddenly doing 100x its normal rate from a new country
a breach report        somebody tells you
```

### And the honest state of revocation in this project

```
ApiKeyIndexPublisher.revoke()   built and unit-tested
callers in production code      NONE - only two tests call it
DELETE /v1/keys/...             does not exist
```

So revoking a key today means a manual `UPDATE` plus a manual Redis `DEL`.
**Exactly the shape the outbox had before it was wired up:** the hard half built,
and nothing able to reach it. The day you need revocation is the worst possible
day to discover it is a manual procedure.

The complete path should be:

```
1. the leak is reported
2. operator calls   DELETE /v1/tenants/acme/keys/3474ab00dda69fbb     <- the FINGERPRINT
3. ONE transaction: UPDATE api_keys SET revoked_at = now()
                    INSERT INTO control_outbox ("API_KEY_REVOKED")
4. immediately:     Redis DEL apikey:3474ab00dda...          <- stops working NOW
5. the relay publishes the event                             <- the durable record
6. a new key is issued; the old row stays forever for audit
```

Step 4 before step 5 deliberately: a credential should stop working **now**, not
eventually. The event is the guarantee; the delete is the mechanism.

---

## The two Redis keys, and why their TTLs differ

```
apikey:<sha256>       -> "acme"      WHO are you?            authentication
{tenant:acme}:quota   -> "2500000"   HOW MUCH may you use?   authorisation
```

```
SET apikey:3474ab00dda69fbbb01329a317a00b0a888bfffbde68c4fc375db0f2f71da54b "acme" EX 86400
SET {tenant:acme}:quota "2500000" EX 240
```

Only one has braces, and that is not cosmetic:

```
apikey:<hash>         NO hash tag  - a GLOBAL index. It must be: at lookup time
                                     the tenant is not yet known.
{tenant:acme}:quota   hash tagged  - lands on the same Redis node as that
                                     tenant's rate-limit bucket and cache entries
```

One tenant mid-flight:

```
apikey:3474ab00dda...                 -> "acme"
{tenant:acme}:quota                   -> "2500000"
{tenant:acme}:rl                      -> hash: tokens, ts
{tenant:acme}:c1:6c93c827c3013d4f...  -> the cached JSON answer
```

### And the TTLs are chosen by one question

```java
TenantQuotaPublisher.KEY_TTL = Duration.ofMinutes(4);    //    4x the 60 s interval
ApiKeyIndexPublisher.KEY_TTL = Duration.ofHours(24);     // 1,440x the interval
```

**What happens if this entry is missing?**

```
quota missing    -> falls back to a configured default
                 -> the tenant still works, maybe with the wrong budget
                 -> annoying, costs money, NOT an outage

api key missing  -> authentication fails, and it fails CLOSED
                 -> 401 on every request
                 -> TOTAL OUTAGE for that tenant
```

```
quota    4 minutes   tolerates 3 consecutive failed reconciles
api key  24 hours    tolerates 1,440
```

The short TTL on quota is a **feature**: delete a tenant and nobody republishes
its quota key, so the entitlement lapses by itself within four minutes. No
explicit Redis delete that someone could forget - and the failure mode of
forgetting one is *a deleted customer keeping their budget*.

The long TTL on the key index is the mirror image: a reconcile broken for five
minutes would lock out **every** tenant at a 4-minute TTL, and nobody at 24 hours.

> **TTL length is chosen by asking what a missing entry does. Missing and
> harmless -> short, so deletion is self-healing. Missing and catastrophic ->
> long, so a broken reconcile is survivable.**

---

## Why the other services are told at all

The gateway never reads the control-plane's database - a database call on the
request path would add 5 ms to a 2 ms cache hit, and a control-plane outage would
stop serving. So news must travel.

Forget creation; think about **revocation**:

```
a key leaks and is revoked in the control-plane
the gateway reads Redis, not Postgres, across 488 pods in three regions
if the news does not travel, the leaked key keeps working - and nothing is
    "wrong": each gateway is correctly serving a key its Redis says is valid
```

**A security control you cannot propagate is not a security control.** Which is
what the event types are for:

```java
TENANT_CREATED, TENANT_SUSPENDED, TENANT_DELETED,
API_KEY_ISSUED, API_KEY_REVOKED, QUOTA_CHANGED, THRESHOLD_CHANGED
```

Every one is *"the truth changed; whoever cached it must stop trusting their
copy."* And the control-plane **announces** rather than keeping a list of who to
call - add a sixth service tomorrow and it subscribes to a topic; nobody edits
the control-plane.

### The honest part

```
publishers of gateway.tenant.v1   TenantProvisioner, and two tests
consumers                         NONE
```

What actually makes provisioning work today is the two direct Redis writes plus
the reconcile loops. The event is the **durable announcement** - guaranteed by the
outbox to exist if the tenant exists - sitting there for the consumer that will
need it.

---

**See also:** [B6c0 — What each service does](B6c0-what-each-service-does.md),
[B7 — Redis](B7-redis.md), [B14 — Fleet from unit values](B14-fleet-from-unit-values.md).

---

## Which service issues the key, and how

```
POST /v1/tenants
        │
        ▼
TenantHandler         control-plane    validates the request
        │
        ▼
TenantProvisioner     control-plane    <- the key is born here
        │
        ├─ ApiKeys.newSecret()         the code lives in `common`
        ├─ ApiKeys.sha256Hex(secret)
        └─ ApiKeys.fingerprint(digest)
```

```
the CODE       common/.../auth/ApiKeys.java   a shared library, framework-free
the CALLER     control-plane, TenantProvisioner - the ONLY service that issues keys
the gateway    never generates one. It only ever hashes and compares.
```

### Three steps

```java
public static String newSecret() {
    byte[] raw = new byte[SECRET_BYTES];      // 32 bytes = 256 bits
    RANDOM.nextBytes(raw);                    // SecureRandom, seeded by the OS
    return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
}
```

```
1. ask the OS for 32 random bytes
       3b7c1f9a4e2d8b05c6a1f73e90d42b8859fa6c3017de4b92a5081cf6b3e7d204
2. encode as base64url
       O3wfmk4tiwXGofc-kNQriFn6bDAX3kuSpQgc9rPn0gQ        43 characters
3. prefix it
       sk-O3wfmk4tiwXGofc-kNQriFn6bDAX3kuSpQgc9rPn0gQ     46 characters
```

```
32 bytes = 256 bits   brute force is not a consideration at any scale
SecureRandom          the OS entropy pool, not a pseudo-random generator
base64url             43 characters instead of 64 in hex, and nothing needing
                      escaping in a header or a URL
"sk-"                 so a human - or a secret scanner - recognises it on sight.
                      GitHub's scanners look for prefixes exactly like this.
```

---

## What happens when Redis is down

The short answer, and it corrects an impression the rest of this project's
"fail open" language can leave: **a total Redis outage is an outage.**

Redis does four jobs and they do not fail the same way:

```
job                   if Redis is down         effect
--------------------------------------------------------------------------
authentication        fails CLOSED             401 on EVERY request
rate limiting         fails open (config)      everyone allowed through
Tier-1 cache          fails open (a miss)      expensive, still works
budget                off by default           n/a
```

```java
// Authentication fails closed, unconditionally. Unlike the rate limiter, which
// trades enforcement for availability, there is no acceptable reading of
// "Redis is down so let everyone in".
```

```
Redis loses the CACHE      ->  the product costs more and keeps working
Redis disappears ENTIRELY  ->  every request is 401. THE PRODUCT IS DOWN.
```

And there is **no local cache** in front of the lookup:

```java
private final Map<String, TenantId> bootstrapKeys;   // empty in production
```

Those bootstrap entries are a development convenience, and the gateway says so
loudly at startup:

```
"{} static bootstrap API key(s) configured. These are for local development
 only and MUST NOT be set in a deployed environment."
```

### Why it is built this way, and it is defensible

The alternative - *accept any key when the store is unreachable* - means anyone
on the internet can use the gateway, spend the vendor budget, and leave no
attributable trace.

> **A cost optimisation should fail open. A security control must fail closed.**
> The price of that rule is that the security control's datastore becomes a
> dependency of availability.

### What actually mitigates it

```
1. REPLICAS, and this is why Redis has them
   5 primaries + 5 replicas. Lose a primary and its replica is promoted;
   only that shard's tenants blip. Redis is a CACHE for three of its jobs and a
   SYSTEM OF RECORD for one - the replicas exist for that one.

2. THE RECONCILE LOOP
   Redis comes back EMPTY after a restart. The control-plane rewrites every key
   digest within 60 seconds. Without it, one restart would lock every tenant out
   permanently while Postgres still said they were active.

3. THE 24-HOUR TTL rather than four minutes
   1,440 failed reconciles of headroom, precisely because this failure is
   catastrophic rather than merely annoying.

4. NOT BUILT: an in-process auth cache
   30 seconds of local caching would make a brief outage invisible - at the cost
   of a revoked key working for up to 30 seconds, and ~1 ms off every request
   and three fewer Redis nodes besides. That trade is not obviously right, which
   is why it has not been made. See A57.
```

So the complete answer: **a Redis outage is an availability incident, mitigated by
replication and made recoverable by the reconcile - not something the system
shrugs off.**
