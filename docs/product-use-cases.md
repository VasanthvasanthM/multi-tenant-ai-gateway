# Where this product is actually used

Every other document here is an engineering document. This one is not — it is
the answer to *"who would buy this, and where would it break?"*

The second half matters more than the first. **Knowing where your own product
is the wrong answer is more convincing than claiming it always wins**, and this
project has a measured reason to say so.

---

## What it does, with the engineering stripped out

```
It sits between YOUR APP and OPENAI, and stops you paying twice
for the same answer.
```

```
                 ┌──────────────┐
your app  ──────> │  THE GATEWAY │ ──────> OpenAI / Anthropic / any vendor
                 └──────────────┘
                        |
                  "seen this question before?"
                  YES -> answer it myself, free, in 2 ms
                  NO  -> pay the vendor, and remember the answer
```

Three things come free with sitting in the middle, and for some buyers they
matter more than the cache:

```
1. you can SEE who used what      -> billing, chargeback
2. you can LIMIT who uses what    -> no tenant can starve another
3. you can SWITCH vendors         -> OpenAI down? use Anthropic
```

---

# Ten real places it fits

## 1. Customer support platforms

```
Zendesk · Intercom · Freshdesk · Salesforce Service Cloud · HubSpot
```

Zendesk has roughly 100,000 business customers. Each one gets an AI assistant
to auto-answer tickets.

```
a customer of Shopify asks        "how do I track my order"
a customer of Nike asks            "how do I track my order"
a customer of Zara asks            "how do I track my order"
```

```
100,000 businesses x the same 20 questions
Zendesk pays OpenAI EVERY SINGLE TIME
```

**This is the exact shape the product was designed for.** Multi-tenant, high
repetition, stable answers. *"Multi-tenant"* is in the name because a support
SaaS already thinks in tenants, already bills per customer, and already has
noisy-neighbour problems — which is what the per-tenant cache keys, metering and
rate limiting solve, 1:1.

## 2. E-commerce product Q&A

```
Amazon · Flipkart · Myntra · Shopify stores · Nykaa
```

The *"Ask a question about this product"* box.

```
one iPhone 16 listing:
    "is it waterproof"           asked 8,000 times
    "does it come with charger"  asked 5,000 times
    "what is the warranty"       asked 3,000 times
```

The product does not change. The answer does not change. Amazon pays for the
same answer 8,000 times.

## 3. Banking and insurance

```
HDFC · ICICI · Kotak · Axis · SBI · LIC · Bajaj Allianz
```

A chatbot in the app, and a compliance team watching it.

```
"what documents for a home loan"
"what is the minimum balance"
"how do I block my card"
```

**But here the cache is not the point.**

```
RBI asks:  "prove no customer data left India"
           "show me every prompt your AI received in March"
           "which team spent the AI budget"
```

> They buy the gateway for the **audit log and the single control point**. The
> 69.6% saving is a bonus line in the business case, not the reason.

That is why `audit` is its own service with its own retention policy and
range-partitioned table. Not for us — for them.

## 4. Customer support automation — the best technical fit

```
the HIGHEST-REPETITION TRAFFIC THAT EXISTS
```

```
a support bot on an e-commerce site:
    "where is my order"            asked 10,000x/day
    "how do I return something"    asked 4,000x/day
    "what is your refund policy"   asked 2,000x/day
```

The answers do not change. The refund policy is the refund policy.

```
the 1-hour Tier-1 TTL and the 24-hour Tier-2 TTL were sized for exactly this:
answers that are stable for a day.
```

**Read this together with Warning 1 below.** *"Where is my order"* with an order
number attached is the single most dangerous prompt for the semantic tier.

## 5. Ed-tech

```
BYJU'S · Unacademy · Vedantu · Coursera · Udemy · Khan Academy
```

50,000 students, one course, one assignment deadline.

```
"explain recursion"                   hundreds ask, the same week
"why is my code showing IndexError"   the same 20 errors, every term
```

```
and the traffic is SPIKY - everyone works the night before
-> which is what the token bucket with capacity 100 absorbs
-> and what the HPA scales for
```

## 6. IT service companies — the internal platform

```
TCS · Infosys · Wipro · Accenture · Cognizant · HCL
```

300,000 employees, and IT will not hand out 300,000 OpenAI keys.

```
one gateway. Every team behind it.
    -> chargeback: bill each project for its own usage
    -> quotas: no team burns the budget in a day
    -> audit: prove no client code was pasted into a vendor
```

> This is the case most likely to actually get funded, because it solves a
> **governance** problem — and governance has a budget line where
> "optimisation" does not.

## 7. Travel and food delivery

```
MakeMyTrip · Zomato · Swiggy · Uber · Ola · Booking.com
```

```
"what is your cancellation policy"
"how long does a refund take"
"why was I charged a surge fee"
```

Millions of users, the same handful of policy questions, and the policy changes
maybe twice a year.

## 8. Healthcare

```
Practo · Apollo 24/7 · Tata 1mg · PharmEasy
```

```
"what are the side effects of paracetamol"
"how do I prepare for a blood test"
```

HIPAA and DPDP compliance make the audit log **mandatory, not optional**. Same
shape as banking: bought for the control point, kept for the saving.

## 9. AI wrapper startups — where it matters most

```
Jasper · Copy.ai · Harvey (legal) · Hippocratic (medical)
    and every "AI for X" on Product Hunt
```

```
you charge $50/month. You pay OpenAI per token.
YOUR WHOLE BUSINESS IS THE GAP BETWEEN THOSE TWO NUMBERS.
```

One heavy user can cost more than they pay you.

> For these, a 69.6% cut in vendor bills is **not an optimisation — it is the
> difference between a business and a hobby.**

## 10. Telecom, and government services

```
Jio · Airtel · Vi · BSNL
DigiLocker · UMANG · IRCTC · income-tax portal · Passport Seva
```

```
400 million subscribers. A self-care app with a chatbot.
"how do I check my data balance"  -  asked a few million times a day
```

```
THIS IS THE ONE THAT ACTUALLY NEEDS 2 BILLION A DAY.
```

Every other example on this page runs on a handful of pods. **Telecom and
national-scale public services are where the capacity plan stops being
theoretical.** Enormous volume, identical questions, answers set by policy, and
an absolute audit requirement.

---

# The money, with the committed price

```java
public static final double DEFAULT_USD_PER_MILLION = 0.375d;
// $0.15/M input and $0.60/M output at an even split
```

## A mid-size SaaS — 10 million requests a month

```
170 tokens per request  (70 prompt + 100 completion, the benchmark corpus)

10,000,000 x 170        =  1,700 million tokens/month
x $0.375 / million      =  $638 per month in vendor bills
69.6% never reach a vendor  ->  ~$444/month saved
```

```
HONEST VERDICT: $444/month does NOT justify running this.
```

> **At small scale, use the vendor directly.** Under roughly a million requests
> a month the saving is a few hundred dollars and the gateway is a liability.

## The same volume with realistic prompts

Production prompts carry context — retrieved documents, chat history, system
instructions:

```
2,000 prompt tokens + 300 completion  =  2,300 tokens per request

10,000,000 x 2,300      =  23,000 million tokens/month
x $0.375 / million      =  $8,625 per month
69.6% saved             ->  ~$6,003/month,  ~$72,000/year
```

Now it pays for itself many times over. **The deciding variable is prompt size,
not request count** — which is worth knowing, because request count is the number
everyone quotes.

## At the design target

```
2,000,000,000 requests/day x 170 tokens  =  340,000 million tokens/day
x $0.375 / million                       =  $127,500/day
69.6% saved                              ->  ~$88,740/day
                                         ->  ~$2,660,000/month

and the infrastructure to do it:  158 nodes, roughly $80,000/month
```

## The caveat that must travel with every figure above

```
A56:  No money figure in this project has ever been validated against an
      invoice. Every measurement used a MOCK provider, and the mock ESTIMATES
      token counts from character counts.
```

> Quote these as **arithmetic on a published price list**, never as a measured
> saving. The honest phrasing is *"at list price, this works out to…"*

---

# Where NOT to use it

This half matters more, and all of it is backed by a measurement.

## Warning 1 — anything with an identifier in the prompt

```
Amazon:  "where is order 403-7761234"
         "where is order 403-7761235"
```

```
ONE DIGIT different. 98% identical text. Scored 0.9987 SIMILAR.
```

Measured pairs from this project's own corpus:

```
0.9987   "Explain requirement demo-...-8-1" vs "...-7-1"   <- WRONG ANSWER
0.9101   genuine paraphrase, payment methods
0.8308   genuine paraphrase, resetting a password
0.5093   genuine paraphrase, business hours
```

```
the WRONG answer scores HIGHER than every genuine paraphrase.
There is NO threshold that admits a real paraphrase and rejects that pair.
```

```
so for Amazon:  TIER 1 YES.  TIER 2 NO.
```

And the symptom is the worst part:

```
switch it on and the hit ratio GOES UP
the dashboard looks BETTER
the customer gets the wrong order summarised
```

> **The failure mode of this bug is a metric improving.** That is why
> `tier2-enabled: false` with `shadow-mode: true` is the shipped default, and
> why the semantic tier is safe for *policy* questions and dangerous for
> *record lookups* — and most real apps have both on the same endpoint.

## Warning 2 — personal data

```
HDFC:  "what is MY account balance"
       "summarise MY documents"
       "what did I order last week"
```

```
every answer is DIFFERENT BY DEFINITION.
a cache hit here is a DATA BREACH, not a saving.
```

```
our keys are scoped per TENANT, not per USER.
Acme cannot see Globex. User A CAN see user B inside Acme.
```

Putting the user id in the key would fix the safety and collapse the hit rate to
near zero — which tells you caching was the wrong tool for that route. **Route
per-user lookups straight through.**

## Warning 3 — creative generation

```
"write me a poem"
"give me ten marketing taglines"
```

```
the customer WANTS a different answer each time.
Returning the same one is a BROKEN PRODUCT, not a fast one.
```

## Warning 4 — agents and long multi-turn conversations

```
every turn carries the whole conversation so far
-> every prompt is unique
-> the hit rate is ~0
-> you pay the embedding CPU and get nothing back
```

## Warning 5 — too small to need it

```
under ~1 million requests a month   ->   use the vendor directly
```

---

# The one-line test

```
WILL MANY DIFFERENT PEOPLE ASK THE SAME QUESTION
AND BE HAPPY WITH THE SAME ANSWER?
```

```
YES  ->  refund policy, warranty, how-to, course material, documentation,
         onboarding, product Q&A, internal knowledge base
NO   ->  my balance, my order, my documents, write me a poem, agent turns
```

```
and nearly every real app has BOTH kinds of traffic on the SAME endpoint -
which is why the cache must be able to say "not this one" rather than being
globally on or off.
```

That is the real product gap: **eligibility is currently a global flag and a
1,000-character guard, where it should be per route.** Logged against the Tier-2
findings.

---

# The three to lead with in an interview

```
1. ZENDESK-SHAPED        a support SaaS with 100,000 tenants asking the same
                         20 questions. Our multi-tenancy maps 1:1.

2. A BANK'S INTERNAL     40 teams, one control point, audit + chargeback +
   AI PLATFORM           quotas. Bought for governance, kept for the saving.

3. A TELECOM             400M subscribers, a few million identical questions
   SELF-CARE APP         a day. The only one that genuinely needs the
                         billions-per-day design.
```

> Lead with Zendesk because it is the cleanest fit. Mention the bank because it
> shows you understand that **the cache is not always the selling point.** Keep
> telecom in your pocket for when they ask *"but who actually needs 2 billion a
> day?"*

## And the spoken version

> *"It fits a SaaS product that has added an AI feature and now has a vendor
> bill that scales with usage — Zendesk-shaped, where 100,000 tenants ask the
> same twenty questions. It already thinks in tenants, already bills per
> customer, and already has noisy-neighbour problems, which is exactly what the
> per-tenant cache keys, metering and rate limiting solve.*
>
> *For enterprises the cache is actually the least interesting part: a bank
> wants a single control point with an audit log, chargeback and quotas, and the
> saving is a line in the business case.*
>
> *And I would be clear about where it does not fit. Anything with an order
> number or a requirement ID in the prompt is dangerous for the semantic tier —
> two prompts differing in one digit scored 0.9987, higher than every genuine
> paraphrase I measured — so Tier 2 ships disabled. Per-user data should not be
> cached at all; my keys are scoped per tenant, not per user. Creative
> generation should not be cached because the customer wants a different answer.
> And under about a million requests a month the saving is a few hundred dollars
> and you should just call the vendor directly."*
