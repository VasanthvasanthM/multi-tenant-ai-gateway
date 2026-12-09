# Measuring virtual-node balance against the real ring

Four programs that compile against the project's own
`io.vasanth.gateway.common.shard.ConsistentHashRing` — the real `MurmurHash3`,
the real seed `0x9747b28c`, the real `TreeMap`. Nothing is simulated.

They exist because `ConsistentHashRing.DEFAULT_VIRTUAL_NODES = 150` was a
convention carried from Ketama, never measured here.

## Running them

```bash
cd ai-gateway
mvn -q -pl common install -DskipTests          # or any build that refreshes common/target/classes

SP=/tmp/vnode
mkdir -p "$SP"
cp -r common/target/classes/io "$SP/"
javac -cp "$SP" -d "$SP" scripts/learning/vnode-balance/*.java

java -cp "$SP" VNodeTrend     # the balance curve, averaged over 40 trials
java -cp "$SP" VNodeShow      # the SAME number, with every step of the arithmetic printed
java -cp "$SP" VNodeCost      # build time and lookup time per vnode count
java -cp "$SP" VNodeDemo      # one trial per vnode count, raw per-shard counts
```

One Windows note: `java -cp "a;b"` is mangled by Git Bash, which is why the
recipe copies the compiled `io/` tree into a single classpath directory rather
than listing two.

## What each one answers

```
VNodeTrend   "how uneven is the load at N virtual nodes?"
             -> mean and worst deviation from fair, over 40 independent
                shard-name sets, so the answer is not one lucky arrangement

VNodeShow    "where does +10.2% come from?"
             -> prints three trials in full (per-shard counts, the ideal,
                max/ideal, ideal/min, which is worse) then all 40 deviations,
                their sum, and the mean

VNodeCost    "what does raising it cost?"
             -> ring build time and per-lookup time at 1 / 150 / 500 / 2000

VNodeDemo    "show me one run"
             -> raw percentages per shard at a range of vnode counts
```

## The measured answer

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

```
16 shards

vnodes   ringSize   build time   lookup
1        16         0.04 ms      188 ns
150      2400       0.64 ms      281 ns
500      8000       2.93 ms      287 ns
2000     32000      16.92 ms     319 ns
```

The lookup column includes building the tenant string, so the absolute figures
are inflated; the comparison between rows is the valid part.

## And the conclusion, which contradicts a comment in the ring itself

`ConsistentHashRing` says:

```java
// 150 is the usual choice (Ketama uses 160). Below about 100 the load spread
// becomes visibly uneven; above a few hundred the ring costs memory and build
// time for no measurable improvement in balance.
```

**The last clause is wrong.**

```
150 -> +10.2%        500 -> +5.0%        TWICE AS BALANCED
cost: 0.64 ms -> 2.93 ms of ring BUILD time, once per start or config reload
      lookup unchanged (281 -> 287 ns; a TreeMap is O(log n))
```

```
1 vnode per shard is the row that matters most: a 17x average imbalance,
191x in the worst arrangement. The scheme simply does not work without
virtual nodes - that is what they are for.
```

On these numbers **500 is defensible and 150 is convention**. The honest
position is that 150 is a reasonable default rather than a tuned one, and the
comment should be corrected.
