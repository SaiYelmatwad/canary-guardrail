# Business-Aware Canary Release Guardrail

![CI](../../actions/workflows/ci.yml/badge.svg)
A release can return HTTP 200 with normal CPU and still corrupt money. This project sends 10% of traffic to a new
revision, checks order and payment invariants with an independent oracle, and fails the ECS deployment when they break.
It is a portfolio demo with synthetic orders and simulated payments. It does not fix or reproduce any real company's outage.

## Reproduce locally

Run from the repo root. Needs Docker (Compose v2), Python 3, curl; ports 8081 and 8082 free.

    ./scripts/local.sh DOUBLE_DISCOUNT
    ./scripts/local.sh PAYMENT_MISMATCH
    ./scripts/local.sh DUPLICATE_ORDER
    ./scripts/local.sh PARTIAL_FAILURE
    ./scripts/local.sh NONE                # clean release, expected SUCCEEDED
    docker compose down -v                 # local teardown (also deletes the database)

Each run clears `reports/`. Copy it elsewhere first if you want to keep the numbers.

### Unit tests and the Docker-free smoke test
These need a disposable PostgreSQL; order tables are dropped. `mvn` needs JDK 21 and Maven; the smoke test also
needs `psql`.

    docker run -d --rm --name guard-test -e POSTGRES_PASSWORD=guard -p 127.0.0.1:55432:5432 postgres:16
    until docker exec guard-test pg_isready -h 127.0.0.1 -U postgres; do sleep 1; done
    export DB_URL=jdbc:postgresql://127.0.0.1:55432/postgres DB_USER=postgres DB_PASSWORD=guard

    mvn -B verify                          # without DB_URL the database tests are SKIPPED, not passed
    ./scripts/selftest.sh                  # also downloads build/postgresql.jar
    python3 tests/test_bench.py
    PGJDBC=build/postgresql.jar ./scripts/smoke.sh

    docker stop guard-test
    unset DB_URL DB_USER DB_PASSWORD

Without Docker, point `DB_URL`, `DB_USER` and `DB_PASSWORD` at any disposable PostgreSQL and set `PGJDBC`.

### AWS teardown

    ./scripts/destroy.sh                   # same AWS credentials and region as the deploy

See "Destroy" under Step 2 for what remains afterwards.

## Verified vs. Pending

| Area | What was checked | Status |
|---|---|---|
| Order service + evaluator on PostgreSQL 16 | 12 JUnit cases (JUnit console, not Maven), 9 self-test checks | **Verified** |
| 4 faults + clean release, end to end | `smoke.sh` logic with a JDK HTTP server instead of Spring; rollback simulated | **Verified** |
| Metric formulas | `tests/test_bench.py` | **Verified** |
| CDK stack | Type-check and `cdk synth` with a placeholder jar | **Verified (synth only)** |
| Spring Boot application | Never compiled or started | **Pending** |
| Lambda handler, including IAM database auth | Never compiled or invoked | **Pending** |
| Maven build | Fails where authored: Maven Central unreachable | **Pending** |
| Dockerfile, Compose, `local.sh` | Docker unavailable where authored; YAML parses | **Pending** |
| Live AWS: deploy, canary hook, rollback, S3 report, destroy | Never run | **Pending** |
| AWS benchmarks | No numbers yet | **Pending** |

## Doc Drift & Trade-offs

The earlier design document describes a larger system. This README describes what the code does.

| Dropped or changed | Why for the MVP | What it costs / when to add it back |
|---|---|---|
| SQS + worker | The ALB's 90/10 split does not apply to queue consumers, so a canary worker could process far more than 10% | No async processing or load buffering; add with version-aware consumers |
| SNS | Notifications do not affect the four money and order invariants | No customer or operator notifications |
| DynamoDB | Idempotency is a PostgreSQL unique constraint; hook start time travels in `hookDetails`; failed releases are found from S3 reports | The block is enforced only by `deploy.sh`, so a manual `cdk deploy` bypasses it |
| Transactional outbox | With no broker there is no event to publish; order and simulated payment commit in one transaction | A real payment provider cannot join that transaction; it needs an outbox or saga with reconciliation |
| Custom CloudWatch metrics and p95 latency alarm | The hook reads invariants straight from the database; only a 5xx alarm remains | No business dashboard, and slow releases are not rolled back |
| S3 Object Lock | Locked versions cannot be deleted until retention ends (governance mode needs a special bypass), which breaks one-command teardown | Reports are versioned but **not immutable**: a principal with delete rights can remove them. Production should use Object Lock in a retained bucket |

The full AWS checklist is in [RUNBOOK.md](RUNBOOK.md).

## Known limitation
The evaluator trusts the order lines and coupon saved by the release under test. If that release saves a wrong
quantity, or drops the coupon and charges full price, every check can still pass. A fix needs a request snapshot
captured outside the candidate's code; it is not implemented.

## Step 1: Gaps and fixes
| Edge case | Risk | Fix in this repo |
|---|---|---|
| Idempotency race | Two retries insert two orders | `UNIQUE(customer_id, idem_key)` + `ON CONFLICT`; same key with another body is 409 |
| Buggy release changes the key | Unique constraint cannot see it | Oracle flags more than one order per customer + cart |
| Metric window pollution | Old releases or clocks blamed | Rows carry `release_id` (new ID per deploy); DB clock only |
| False rollback / promotion on low sample | A few orders prove nothing | A confirmed violation fails at once; promotion needs 300 orders, 50 with coupon; else fail at timeout |
| In-flight payment | False mismatch | One transaction; 60 s grace for a missing payment |
| Hook timeout vs eval latency | Long evaluation dies mid-way | Short polls (`IN_PROGRESS`, 30 s), Lambda 60 s, socket 30 s, own 900 s deadline |
| Evaluator error | Unchecked promotion | Returns `FAILED` |
| Inconsistent reads | Order seen without its payment | `REPEATABLE READ` snapshot |
| Rollback flapping | Bad release redeployed | `deploy.sh` refuses a releaseId that has a FAILED report |
| Bad rows after rollback | Preliminary report incomplete | Run final reconciliation after traffic drains |

Not covered: bugs that corrupt older releases' rows by UPDATE, wrong catalog prices shared by app and oracle
assumptions, schema-migration rollback, multi-region. `releaseId` is an operator label, not a verified git SHA.

## Step 2: AWS architecture

    load generator -> ALB --90%--> Fargate (stable) --+--> RDS PostgreSQL
                          \---10%--> Fargate (canary) -+
    ECS PRODUCTION_TRAFFIC_SHIFT hook -> Lambda (IAM DB auth, read-only) -> S3 report
    ALB 5xx alarm -> ECS rollback

Code: `infra/lib/guardrail-stack.ts`. No NAT Gateway, no SQS. The ALB only accepts your IP; it is plain HTTP, so send
only fake data. Reports are versioned but **not** immutable (Object Lock is off so that teardown works).

### Deploy
Needs AWS CLI credentials, Docker, Node 22. Set an AWS Budget alert first.

    export ALLOWED_CIDR=$(curl -s https://checkip.amazonaws.com)/32
    docker build --target jar --output build .                 # builds the Lambda jar
    (cd infra && npm install && npx cdk bootstrap -c allowedCidr=$ALLOWED_CIDR)   # once
    ./scripts/deploy.sh baseline                     # first deploy; hook auto-passes
    # terminal 2, keep running for the whole deployment (about 30 min of traffic):
    python3 scripts/loadgen.py --url <Url output> --requests 18000 --rps 10
    # terminal 1:
    date -u +%Y-%m-%dT%H:%M:%SZ                      # note as SINCE
    ./scripts/deploy.sh bad-001 DOUBLE_DISCOUNT      # expected to fail and roll back

### Destroy

    ./scripts/destroy.sh

This deletes the stack including data and reports. The CDK bootstrap stack, its asset bucket and pushed images remain;
delete them yourself if you no longer use CDK. Check the billing console afterwards.

## Step 3: Fault-injection suite
| FAULT | What breaks | Expected code |
|---|---|---|
| DOUBLE_DISCOUNT | Coupon applied twice | `INV_TOTAL_MISMATCH` |
| PAYMENT_MISMATCH | Charge ignores the discount | `INV_PAYMENT_MISMATCH` |
| DUPLICATE_ORDER | Retry creates a second order | `INV_DUPLICATE_ORDER` |
| PARTIAL_FAILURE | Order commits, payment lost (about 1 in 5 carts) | `INV_MISSING_PAYMENT` |

Manual check against the canary container (port 8082):

    FAULT=DOUBLE_DISCOUNT docker compose up -d --build      # change FAULT per scenario
    send() { curl -s localhost:8082/orders -H 'Content-Type: application/json' -H "Idempotency-Key: $1" \
      -d "{\"customerId\":\"c1\",\"cartId\":\"$2\",\"coupon\":\"SAVE10\",\"lines\":{\"SKU-A\":1}}"; echo; }

    send k1 cart-1     # DOUBLE_DISCOUNT: totalPaise 40001, correct is 45000
    send k1 cart-1     # PAYMENT_MISMATCH: paymentPaise 49999 vs totalPaise 45000
                       # DUPLICATE_ORDER: run twice, two different orderIds
    send k2 cart-2     # PARTIAL_FAILURE: paymentPaise null

Run `docker compose down -v` between scenarios. Full automated run: `./scripts/local.sh <FAULT>`.

## Step 4: Benchmarks
| Metric | Formula |
|---|---|
| Time to Detect | report `evaluatedAt` - first bad order `createdAt` |
| Blast Radius % | bad orders / all orders, both within the deployment window (start to last canary-served order) |
| Rollback Latency | last canary-served order `createdAt` - verdict `evaluatedAt` (0 if none later) |
| Reconciliation recall | reported bad IDs that are truly bad / all truly bad IDs |
| Reconciliation precision | reported bad IDs that are truly bad / all reported IDs |

Ground truth comes from the load generator, which computes prices itself. After the deployment has rolled back and the
load generator has finished:

    out() { aws cloudformation describe-stacks --stack-name CanaryGuardrail \
      --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text; }
    aws lambda invoke --function-name "$(out EvaluatorName)" --cli-binary-format raw-in-base64-out \
      --payload '{"mode":"reconcile","releaseId":"bad-001"}' /dev/stdout
    aws s3 cp "s3://$(out Bucket)/reports/bad-001/" reports/ --recursive
    python3 scripts/bench.py reports/traffic.jsonl reports/final-*.json reports/FAILED-*.json \
      --release bad-001 --since <SINCE>

Use a clean `reports/` per run. Repeat each fault 10 times with new releaseIds and record median and worst case,
detection rate, and the false-rollback rate over 10 clean releases. If the alarm rolled back instead of the hook,
there is no FAILED report: omit that argument and count it separately.

## Week 2 must-verify list
1. The hook runs after 10% traffic has shifted, and `FAILED` restores 100% stable.
2. The second traffic-shift invocation passes for a clean release.
3. CloudFormation rollback completes (the baseline task definition and Lambda env return).
4. Grace period, sample sizes and timeout against measured latency.

## Resume bullet (use only after AWS benchmarks, with your numbers)
> Built a business-aware canary guardrail (Java 21, Spring Boot, PostgreSQL, ECS, CDK) that caught **M/N** injected
> order-correctness releases with median detection of **X s** and **R%** reconciliation recall.

## Repo layout

    .dockerignore
    .gitignore
    Dockerfile
    README.md
    app/pom.xml
    app/src/main/java/guard/app/Application.java
    app/src/main/java/guard/app/OrderService.java
    app/src/main/resources/schema.sql
    core/pom.xml
    core/src/main/java/guard/core/Decision.java
    core/src/main/java/guard/core/Evaluator.java
    core/src/main/java/guard/core/LocalEvaluator.java
    core/src/main/java/guard/core/Report.java
    docker-compose.yml
    infra/bin/app.ts
    infra/cdk.json
    infra/lib/guardrail-stack.ts
    infra/package-lock.json
    infra/package.json
    infra/tsconfig.json
    lambda/pom.xml
    lambda/src/main/java/guard/lambda/Handler.java
    pom.xml
    scripts/bench.py
    scripts/deploy.sh
    scripts/destroy.sh
    scripts/loadgen.py
    scripts/local.sh
    scripts/selftest.sh
    tests/SelfTest.java
    tests/test_bench.py
