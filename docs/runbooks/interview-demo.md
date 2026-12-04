# Interview demo — the two things to be able to *do*

Two sequences, from a cold laptop. If you can run both and narrate the output,
the k3d and k6 questions are finished.

```
1.  ./scripts/cluster-up.sh  ->  kubectl get pods  ->  all Running
2.  k6 run loadtest/k6/capacity.js -e VUS=64  ->  read CAPACITY_RESULT aloud
```

---

## Part 1 — the cluster

### The 30-second answer to lead with

> *"k3d runs a real multi-node Kubernetes cluster as Docker containers - a proper
> control plane, not a single-node toy. I use it because the gateway's behaviour
> depends on things a single node cannot give you: a real LoadBalancer via
> MetalLB, L7 balancing via ingress-nginx, and pods spread across more than one
> node so a rolling deploy actually drains connections."*

Then the sentence that shows you know what it is **not**:

> *"It is not production. Storage is `emptyDir`, Postgres and Redis are single
> Deployments, and the chart deliberately does not ship them - in a real
> deployment those are managed services or operator-owned StatefulSets."*

### The commands, in order

```bash
# 1. the cluster, plus the load-balancing layer
./scripts/cluster-up.sh                  # 1 server + 1 agent
AGENTS=2 ./scripts/cluster-up.sh         # spread replicas across nodes

# 2. the dependencies the chart does NOT ship
kubectl apply -f deploy/k8s/dev-infra.yaml       # Postgres (pgvector) + Redis + Secret

# 3. our services
helm upgrade --install aigw deploy/helm/ai-gateway \
     -f deploy/helm/ai-gateway/values-dev.yaml

# 4. reach it
kubectl port-forward svc/aigw-ai-gateway-gateway 18081:8080 &
```

### Who starts what — the division of labour

```
./scripts/cluster-up.sh          builds the PLACE
    k3d cluster                  nodes, API server
    MetalLB                      an L4 load balancer, so type: LoadBalancer gets an IP
    ingress-nginx                the L7 load balancer
    -> starts ZERO of our services

kubectl apply -f dev-infra.yaml  the DEPENDENCIES
    Postgres, Redis, the Secret
    -> still zero of our services

helm upgrade --install aigw      OUR SERVICES
    gateway, metering, audit, indexer, control-plane
```

Why the split: **the cluster is created once and lives for days; the services are
redeployed twenty times an hour.** Bundling them would mean rebuilding a cluster
to change a config value. And the dependencies stay out of the chart on purpose -
bundling a chart-managed Postgres invites somebody to run one in production.

### Who runs the Helm command — answer honestly

```
CI BUILDS the images                  automated  (GitHub Actions + Jenkins)
CI VALIDATES the chart                automated  (helm lint, helm template)
CI DEPLOYS the chart                  DOES NOT EXIST
```

The Jenkinsfile stops at `Build images`. There is no `helm upgrade` or
`kubectl apply` in either pipeline.

> *"CI builds and pushes the images and validates the chart against every values
> file. It does not deploy - deployment is a manual `helm upgrade` against my
> local k3d cluster. In a real environment that last step is either a Jenkins
> stage passing `--set image.tag=$GIT_SHA`, or GitOps with Argo CD watching a
> manifests repo. I stopped at images because I have one laptop and no cluster to
> deploy to."*

That is a strong answer. *"Jenkins deploys to production"* collapses on the next
question.

### Why MetalLB

Kubernetes has three service types, and the third one it does **not** implement:

```
ClusterIP      reachable only inside the cluster      <- all five of our services
NodePort       opens a high port on every node
LoadBalancer   "cloud, please give me an external IP"
```

`LoadBalancer` is a request to the *cloud provider*. On a laptop nobody is
listening:

```
kubectl get svc
NAME                       TYPE           EXTERNAL-IP   PORT(S)
ingress-nginx-controller   LoadBalancer   <pending>     80:31234/TCP
                                          ^^^^^^^^^ forever
```

MetalLB implements it locally: it takes a pool of IPs, assigns one to each
LoadBalancer Service, and answers ARP for it. The pool is **computed from the
Docker subnet** rather than hard-coded, because Docker's subnet differs per
machine.

```
MetalLB        LAYER 4. IP addresses and TCP ports. Knows nothing about HTTP.
ingress-nginx  LAYER 7. "Host: ai-gateway.local and /v1/* -> the gateway service,
                         balanced across its pods by least connections."
```

They stack: MetalLB gets packets to a node, ingress-nginx picks the service and
pod. On AWS an NLB does MetalLB's job and ingress-nginx's job is unchanged -
which is the point of installing it locally.

**And the wrinkle the script itself admits:**

```
the MetalLB address is NOT routable from a Windows or macOS host
   (Docker runs in a VM; that subnet is invisible)
so on this machine you reach the gateway through the k3d port mapping:
   curl -H 'Host: ai-gateway.local' http://localhost:8080/actuator/health
```

So why install it at all? Because of what it makes **testable**:

```
with MetalLB     ingress-nginx gets an IP and becomes Ready; the Ingress resource
                 is actually evaluated; host routing and least-connections
                 balancing are real; the chart takes the SAME path it will on EKS
without          ingress-nginx sits <pending> forever, and every piece of
                 load-balancing config in the chart is code nobody has ever run
```

### Verifying

```bash
kubectl get nodes                      # Ready?
kubectl get pods -A                    # anything CrashLoopBackOff?
kubectl get svc                        # did the LoadBalancer get an IP, or <pending>?
kubectl logs deploy/aigw-ai-gateway-gateway | head -40
```

### The failure to volunteer

```bash
# symptom: kubectl hangs with "TLS handshake timeout"
# cause:   the k3s API server is starved - too little RAM, too much load
k3d cluster stop ai-gateway && sleep 10 && k3d cluster start ai-gateway
docker restart k3d-ai-gateway-server-0      # faster, ~20 seconds
```

And `cluster-up.sh` refuses to start below 2 GB, with the reason stated:

```bash
REQUIRED_MB=2000
# Below it the cluster comes up far enough to LOOK healthy and then pods are
# OOMKilled one at a time, which is a far more confusing failure than
# refusing to start.
```

> **A saturated machine looks like a broken application.** The Tier-2 suite
> "failed" with 4 failures and 6 errors on 2026-12-02; stopping the cluster and
> re-running gave 19/19 in 45 seconds instead of 385. Nearly debugged a
> non-existent bug.

### Teardown

```bash
k3d cluster stop ai-gateway     # keep it, free the RAM
k3d cluster delete ai-gateway   # gone, including the data
```

---

## Part 2 — the load test

```
loadtest/k6/capacity.js    228 lines   the one that measured 271.3 rps
loadtest/k6/completions.js 246 lines   correctness + latency under normal load
loadtest/k6/lib/corpus.js  134 lines   the prompt corpus
```

### Run it

```bash
k6 run loadtest/k6/capacity.js \
   -e GATEWAY=http://localhost:18081 \
   -e API_KEY=sk-local-dev-acme-00000000000000000000 \
   -e VUS=64 -e DURATION=60s -e WARMUP=30s
```

### The line to have memorised

```
CAPACITY_RESULT vus=64 throughput=271.30 completed=16278 seconds=60 \
  p50=198.00 p95=476.00 p99=812.00 hit_ratio=0.6960 \
  tier1=11330 tier2=0 upstream=4948 rate_limited=0 errors=0
```

**Every capacity number in this project comes from that one line.**

### The four design decisions in it

**1. A warm-up phase, excluded from the measurement.**

```js
warmup:  { vus: VUS/4, duration: WARMUP, exec: 'warmupRequest' },
measure: { vus: VUS, duration: DURATION, startTime: WARMUP, exec: 'measuredRequest' },
```

Without it you measure an **empty cache**: everything goes upstream, the hit ratio
is 0, and the throughput is the vendor's rather than yours.

**2. A controlled repeat rate — the hit ratio is an INPUT.**

```js
const EXACT_PERCENT      = 0.55;   // 55% already-seen prompts
const PARAPHRASE_PERCENT = 0.15;   // 15% rewordings
```

The most important thing in the script. A run serving mostly 2 ms cache hits does
far more rps than one serving 800 ms upstream calls, so if the repeat rate drifts
the throughput figure is meaningless. Fixing it is what made these comparable:

```
1 pod -> 0.696     2 pods -> 0.694     3 pods -> 0.699
```

**3. The tier is read from a response header, not guessed.**

```js
const tier = response.headers['X-Cache-Tier'] || '';
```

Counted from what the server said answered. Inferring it from latency would be
circular - using the thing being measured to measure itself.

**4. Thresholds that invalidate the run.**

```js
'gateway_rate_limited{phase:measure}': ['count < 1'],
'http_req_failed{phase:measure}':      ['rate < 0.01'],
```

**One 429 fails the whole run.** If the limiter rejected anything, you measured
the limiter - the number would be the token-bucket refill rate wearing a
throughput costume.

### Demonstrating the collapse

```bash
for v in 16 32 64 90; do
  k6 run loadtest/k6/capacity.js -e VUS=$v -e DURATION=60s | grep CAPACITY_RESULT
done
```

```
vus=16   throughput=~110   p50=~145
vus=32   throughput=~200   p50=~160
vus=64   throughput=271.30 p50=198.00    <- healthy ceiling
vus=90   throughput=55     p50=>2000     <- COLLAPSE, not a plateau
```

> *"It does not flatten, it falls off a cliff - 347 rps down to 55. The queue gets
> deeper than the 500 ms Redis timeout, so every Tier-1 lookup times out and
> becomes a paid upstream call. The cheap path disappears exactly when you need
> it, and the extra load deepens the queue further. That is why max-in-flight is
> 64: it is the measured ceiling, not a guess."*

---

## Part 3 — "did you measure the other services?"

```
MEASURED with k6                 the gateway: 271.3 rps/pod, 0.696 hit ratio, 198 ms p50
MEASURED with a JUnit benchmark  metering: 85 events/s per partition stream
NOT MEASURED                     audit, indexer, control-plane, Redis ops/s,
                                 Kafka per-broker throughput, Tier-2 search latency
```

> *"k6 measures things with an HTTP interface. The consumers do not have one -
> they read from Kafka - so I measured metering with a Testcontainers benchmark
> instead: produce 12,000 events, watch the ledger fill, take the slope of the
> middle half. That found the plan had sized the consumer tier by vCPU when it is
> actually bound by partition streams - out by 34x."*

See [B16](../learning/B16-measuring-things.md) for the method and
[B14](../learning/B14-fleet-from-unit-values.md) for what it changed.

---

## Part 4 — what is actually running, at each scale

Asked "how many replicas did you run?", this is the honest inventory.

### Locally, `values-dev.yaml`

```
service          enabled   replicaCount
gateway            yes          1
control-plane      NO           -
metering           NO           -
indexer            NO           -
audit              NO           -

Kafka      enabled: false     off entirely
Tier 2     off                the ONNX model costs ~90 MiB and seconds of startup
provider   "mock"             no real vendor calls
Postgres   1 pod              dev-infra.yaml
Redis      1 pod              dev-infra.yaml
sharding   none               one database, the unsharded path
```

**Exactly one of the five services runs locally by default.** A laptop-memory
decision, stated in the file. `values-full.yaml` turns it all on.

### The chart's own defaults, `values.yaml`

```
gateway        replicaCount: 2    <- 2 so a PodDisruptionBudget can be satisfied
control-plane  replicaCount: 1
metering       replicaCount: 1
indexer        replicaCount: 1
audit          replicaCount: 1
```

```yaml
# One replica cannot satisfy a PodDisruptionBudget of minAvailable: 1 without
# blocking every voluntary eviction - including `kubectl drain` and a routine
# node upgrade. A PDB that can never be satisfied is worse than no PDB.
```

### In the integration tests

```
test                            Postgres       Redis  Kafka                 sharding
---------------------------------------------------------------------------------------
Tier2SemanticCacheIT            1 (pgvector)     -      -                   none
TenantProvisioningIT            1                1      -                   none
OutboxRelayIT                   1                -      -                   none
UsageConsumerKafkaIT            1                -      1 broker, RF=1,     none
                                                          1 partition
ConsumerThroughputBenchmarkIT   1                -      1 broker, RF=1,     none
                                                          4 partitions
TwoShardRoutingIT               2  <- TWO        -      -                   2 SHARDS
ReplicaReadIT                   2  <- primary +  -      -                   1 shard,
                                     streaming                               1 replica
                                     standby
TenantMigrationToolIT           2 (pgvector)     -      -                   source + target
```

**RF=1 everywhere in Kafka tests**, because one broker cannot hold three copies.
So:

```
PROVEN       the wire format, consumer logic, idempotency on redelivery,
             poison-message handling, throughput per partition
NOT PROVEN   anything about replication - leader election, ISR shrinking, or
             acks=all behaviour when a follower dies.
             acks=all has NEVER actually waited for a follower.
```

### And the plan, for contrast

```
                 tests                  local k3d      the plan
gateway          unit + IT              1 pod          488 pods / 39 nodes
metering         1 pod, real broker     not running     122 nodes
audit            unit only              not running     122 nodes
indexer          unit only              not running      13 nodes
control-plane    1 pod, real Postgres   not running       3 pods
Postgres         1, or 2 for shards     1 pod            12 nodes, 4 shards
Redis            1                      1 pod            10 nodes, 5 primaries
Kafka            1 broker, RF=1         OFF               4 brokers, RF=3
sharding         2 databases  PROVEN    1 database        4 shards
replication      1 standby    PROVEN    none              2 standbys per shard
```

> **The largest thing ever run at once is two Postgres containers.** Everything
> beyond that is arithmetic from measured unit values - which is why the
> measured/derived/assumed labelling matters so much.

---

## Part 5 — Helm and Terraform, honestly

```
Helm       USED. It is the only path from code to a running pod, and CI lints and
           templates it against EVERY values file on every push - including
           `--api-versions monitoring.coreos.com/v1`, without which the
           ServiceMonitor is silently skipped and a broken one would pass.

Terraform  WRITTEN and VALIDATED, never APPLIED. CI runs fmt -check, validate and
           tflint over terraform/local and terraform/aws with
           `init -backend=false` - no remote state, no credentials, no provider.
           No infrastructure has ever been created from it.
```

Say exactly that. The Terraform is still worth discussing, because the reasoning
in it is real:

```hcl
# Two node groups, because the workloads have genuinely different shapes:
#   gateway   - CPU-heavy on the Tier-2 path (ONNX inference), scales with
#               request rate, must tolerate being replaced at any time
#   platform  - the consumers and control plane, which scale with event volume
#               and barely scale at all respectively
```

That is R3's "different scaling axes" argument expressed as infrastructure - the
design thinking is genuine even though the `apply` never ran.

---

**See also:** [B11 — Starting and stopping](../learning/B11-start-and-stop.md),
[B12 — Testing with k3d and k6](../learning/B12-testing-with-k3d-and-k6.md),
[load-testing.md](load-testing.md).
