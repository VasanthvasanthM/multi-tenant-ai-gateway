# B16 — How to measure a rate, and why it is the same logic everywhere

The gateway was measured with k6. The metering consumer could not be, and the
method used instead turns out to be the same method Prometheus uses, `top` uses,
and the project's own dashboards use.

This document is that one idea, and the two knobs it has.

---

## The idea

> **To measure a *rate*, read a *total* twice and divide by the time between the
> readings.**

```
peek   clock         rows in the ledger
  1    0.000 s       12,000
  2    0.100 s       12,009
  3    0.201 s       12,017
  4    0.303 s       12,026
  5    0.402 s       12,034

rows added  =  12,034 - 12,000  =  34
time passed =   0.402 -  0.000  =  0.402 s
speed       =  34 / 0.402       =  84.6 rows/second
```

Subtract, subtract, divide. That is the whole technique.

---

## Counters and gauges

Everything measurable about a running system is one of two shapes.

```
A COUNTER only goes up
    total requests served since this pod started
    total rows in the ledger
    total bytes sent by this network card
    total nanoseconds the CPU has been busy

A GAUGE is a current value, up and down
    requests in flight right now
    replica lag in seconds
    memory used
```

**A counter cannot tell you a rate on its own.** `847,219` requests - is that
fast? There is no way to know; it is the total since start-up. Read it twice and
the rate appears.

## Why counters, rather than having the service report the rate

Suppose the gateway published a rate - *"70 requests in the last second"*:

```
10:00:00   "70 requests last second"
10:00:01   "68 requests last second"
10:00:02   SCRAPE MISSED - a network blip
10:00:03   "71 requests last second"
```

That second is **gone forever**. With a counter:

```
10:00:00   847,219
10:00:01   847,287
10:00:02   SCRAPE MISSED
10:00:03   847,428

847,428 - 847,287  =  141 over 2 seconds  =  70.5/second
```

Nothing is lost - the total still contains everything that happened while nobody
was looking.

> **A counter is self-healing against missed readings. A rate is not.** That is
> why every serious metrics system insists on counters and leaves the subtraction
> to the reader.

Same instinct as the control-plane's reconcile loop: **store the durable total,
derive the view.**

---

## Where this project already does it

### The dashboards

```promql
sum(rate(gateway_request_duration_seconds_count[1m]))
```

`..._count` is a counter - total requests ever. `rate(...[1m])` is Prometheus
taking the readings from the last minute, subtracting, and dividing. Exactly what
the benchmark below does by hand.

### The hit ratio

```promql
sum(rate(gateway_cache_lookup_total{result="hit"}[5m]))
  / clamp_min(sum(rate(gateway_cache_lookup_total[5m])), 0.001)
```

Read as English: *rate of hits / rate of all lookups*. **The 0.696 quoted
throughout this project is a slope divided by a slope.**

### The instruments the gateway publishes

```java
Counter.builder("gateway.cache.lookup")
Counter.builder("gateway.requests.rejected")
Counter.builder("gateway.cache.write")
```

The gateway never computes a rate. **It counts, and lets whoever is watching do
the subtraction.**

### Outside this project, the same logic

```
top showing CPU 23%     the kernel counts busy nanoseconds; top reads it twice
                        230 ms busy out of 1,000 ms -> 23%
                        (which is why top's first reading is useless)
"5 Mbps"                the NIC counts total bytes; read twice, divide, x8
iostat, vmstat,
kubectl top,
Kafka consumer lag,
cloud autoscaling       all the same
your own usage_rollup   requests = requests + 1 is a counter; a tenant's request
                        rate is its slope
```

---

## The consumer benchmark, and why k6 could not do it

```
the gateway       sits at a counter serving customers who walk up to it   -> k6 works
the metering      sits in a back room taking work off a conveyor belt     -> k6 cannot
   service        and never speaks to a customer                             reach it
```

k6 knocks on doors. The metering service has no door - it reads from Kafka. So
the harness has to put things **on the belt**.

### The method

```
1. start a real Kafka and a real Postgres (containers)
2. start the REAL metering service, pointed at them
3. throw 12,000 events onto the belt as fast as possible
4. every 100 ms, ask Postgres how many rows it has
5. take the middle half of those readings
6. rows added / seconds elapsed
```

**Step 3 matters.** Hand the consumer events one at a time and it waits on *you*
- you measure yourself. With a large backlog it is never waiting for work, so the
speed observed is its own. That is also what a production consumer faces.

**Step 5 matters too:**

```
the first quarter   it has just noticed the backlog, settling in   -> slower
the middle          steady rhythm                                  -> its REAL speed
the last quarter    the backlog is draining, it idles              -> slower again
```

Same reasoning as k6's warm-up phase, which is excluded from the measurement for
the same reason.

### Why real Kafka and real Postgres, not fakes

**The thing being measured IS the waiting.** 10 of the 11.8 ms is a round trip to
the database. Fake the database and it answers instantly, the consumer looks
superhumanly fast, and the number cannot happen in reality.

### And the parallelism test, in one topic

```java
publish(i -> "single-tenant");       // ALL events under one key -> ONE partition
                                     //   -> exactly one stream does the work
publish(i -> "tenant-" + (i % 64));  // 64 keys -> all four partitions
```

One topic, two phases, and the comparison answers *"do partitions actually
parallelise?"* - which nothing had ever tested, and on which every consumer pod
count depends.

```
BENCH  1 partition    6,213 rows over 73.41 s of steady state  =  85 events/s
BENCH  4 partitions   5,760 rows over 74.47 s of steady state  =  77 events/s
BENCH  speed-up 1 -> 4 partitions: 0.91x   (perfect would be 4.00x)
```

The second result is unexplained, and the assertion was **removed rather than
relaxed** - see `A47`.

---

## Why 100 ms, with the arithmetic

The clerk does 85 rows/second and the run lasts 73 seconds.

### Every 10 ms

```
rows between peeks   85 x 0.010  =  0.85 rows        <- less than one row
total peeks          73 / 0.010  =  7,300
my queries           7,300 / 73  =  100 per second
the consumer's work                 85 writes per second
```

```
I am sending MORE queries per second than the thing I am measuring.
-> the consumer queues behind MY queries -> it slows down -> I measure 70 instead
   of 85, with no way to know the missing 15 was me.
```

**The measurement becomes part of what is being measured.** That is what rules
out 10 ms. (The fractional 0.85 rows is untidy but not fatal - averaging 7,300
readings of mostly 0 and 1 still lands on the right number.)

### Every 5 seconds

```
rows between peeks   85 x 5  =  425        plenty
my queries           0.2 per second        free
total peeks          73 / 5  =  14
after discarding the first and last quarter:   7 peeks
```

Seven numbers. One stalled gap reads 51 instead of 85 and drags the average by
~10%, and - worse - **with seven points you cannot claim the rate was steady**,
which is the claim that makes a measurement meaningful.

### Every 100 ms

```
rows between peeks   85 x 0.1  =  8.5      every reading moves by 8 or 9
my queries           10 per second         ~12% of the load, and a count is far
                                           cheaper than an insert
total peeks          730                   365 in the middle half
```

```
                        10 ms          100 ms        5 s
rows per peek            0.85            8.5         425
total peeks             7,300            730          14
middle half             3,650            365           7
my queries/s              100             10         0.2
my share of the load      54%            12%        0.2%
                     I AM THE LOAD     correct   TOO FEW POINTS
```

**Anything from 50 ms to 500 ms would have worked.** What matters is the two
questions:

```
am I adding meaningful load?        -> peek less often
do I have enough points to trust?   -> peek more often
```

Prometheus makes the same two choices, visibly, in the project's own queries:

```promql
rate(gateway_request_duration_seconds_count[1m])   1-minute window: responsive, jumpy
rate(gateway_cache_lookup_total[5m])               5-minute window: smooth, slow to react
```

Throughput uses `[1m]` because you want to see a spike now. The hit ratio uses
`[5m]` because a ratio bouncing around is useless.

---

## Never trust the interval you asked for

```
0.000    0.100    0.201    0.303    0.402
         +100ms   +101ms   +102ms   +99ms
```

`Thread.sleep(100)` sleeps *at least* 100 ms, plus the query time, plus whatever
the scheduler felt like. Over 730 peeks that drift is seconds.

```java
samples.add(new long[] {System.nanoTime(), count});     // the ACTUAL clock
...
double seconds = (samples.get(to)[0] - samples.get(from)[0]) / 1e9;
long   rows    =  samples.get(to)[1] - samples.get(from)[1];
return rows / seconds;
```

```
WRONG   730 peeks x 100 ms = 73 s            <- an assumption
RIGHT   last clock - first clock = 73.411 s  <- a measurement
```

Had the interval been assumed, the error would grow the **harder** you measure -
peek more often, add more query time, drift further from the assumption. The most
embarrassing available failure mode.

---

## When this method stops working

`SELECT count(*)` in Postgres reads every row - there is no shortcut.

```
at     12,000 rows   microseconds. Free.
at  1,000,000 rows   ~100 ms
at 10,000,000 rows   seconds - ONE PEEK now takes longer than the interval
                     -> peeks queue behind each other
                     -> you are no longer sampling every 100 ms
                     -> and you are most of the database's load
```

**This works because the table is small.** For a longer run, read the consumer's
own `events_consumed` counter from its metrics endpoint - a number already in
memory, costing nothing. Which is exactly why the gateway publishes counters.

---

## The whole thing

```
WHAT       measure a rate by reading a total twice and dividing by elapsed time
WHY        a total survives a missed reading; a rate does not
WHERE      every rate() query in the runbook, every counter the gateway publishes,
           top, iostat, kubectl top, network speed, Kafka lag, autoscaling,
           and usage_rollup
KNOBS      how often you read   (cost vs number of points)
           how long a window    (responsive vs smooth)
TRAP       never assume the interval; record the clock
LIMIT      the peek must stay far cheaper than the work being measured
```

> **Services should count, not calculate.** A total is still correct when nobody
> was watching. A rate is not.

---

**See also:** [B12 — Testing with k3d and k6](B12-testing-with-k3d-and-k6.md),
[B14 — Fleet from unit values](B14-fleet-from-unit-values.md).
