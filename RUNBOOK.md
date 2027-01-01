# AWS runbook: one fault benchmark, then teardown

None of these AWS commands has been run yet. Stop at the first unexpected result. Use one region throughout.
Needs: AWS CLI v2, Docker, Node 22, Python 3. Resources bill while they exist, so finish with step 6 the same day.

## 0. Gate: local must pass first
- [ ] `mvn -B verify` with `DB_URL` set (see README), no skipped tests
- [ ] `./scripts/local.sh DOUBLE_DISCOUNT` and `./scripts/local.sh NONE`

## 1. Budget alert (before anything else)
    export AWS_REGION=ap-south-1                 # your region
    export ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
    EMAIL=you@example.com
    aws budgets create-budget --account-id "$ACCOUNT" \
      --budget '{"BudgetName":"canary-demo","BudgetLimit":{"Amount":"10","Unit":"USD"},"TimeUnit":"MONTHLY","BudgetType":"COST","CostTypes":{"IncludeCredit":false,"IncludeRefund":false}}' \
      --notifications-with-subscribers "[
       {\"Notification\":{\"NotificationType\":\"ACTUAL\",\"ComparisonOperator\":\"GREATER_THAN\",\"Threshold\":50,\"ThresholdType\":\"PERCENTAGE\"},\"Subscribers\":[{\"SubscriptionType\":\"EMAIL\",\"Address\":\"$EMAIL\"}]},
       {\"Notification\":{\"NotificationType\":\"FORECASTED\",\"ComparisonOperator\":\"GREATER_THAN\",\"Threshold\":100,\"ThresholdType\":\"PERCENTAGE\"},\"Subscribers\":[{\"SubscriptionType\":\"EMAIL\",\"Address\":\"$EMAIL\"}]}]"
    aws budgets describe-budgets --account-id "$ACCOUNT" --query 'Budgets[].BudgetName'

A budget only alerts, with a delay. It does not stop spending.

## 2. Deploy the baseline
    export ALLOWED_CIDR=$(curl -s https://checkip.amazonaws.com)/32
    docker build --target jar --output build .
    (cd infra && npm ci && npx cdk synth -c allowedCidr=$ALLOWED_CIDR >/dev/null && npx cdk bootstrap -c allowedCidr=$ALLOWED_CIDR)
    ./scripts/deploy.sh baseline                 # read the IAM change prompt before approving
- [ ] Define this helper in **both** terminals:

        out() { aws cloudformation describe-stacks --stack-name CanaryGuardrail \
          --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text; }

- [ ] `curl -i "$(out Url)/health"` returns 200

## 3. One fault run
Terminal 2 (start first, let it finish; the log is written only at the end, about 30 minutes):

    python3 scripts/loadgen.py --url "$(out Url)" --requests 18000 --rps 10

Terminal 1:

    SINCE=$(date -u +%Y-%m-%dT%H:%M:%SZ); echo $SINCE
    ./scripts/deploy.sh bad-001 DOUBLE_DISCOUNT  # expected: deployment fails and rolls back
- [ ] Stack status ends as `UPDATE_ROLLBACK_COMPLETE`
- [ ] Evaluator log shows `status=FAILED reason=INV_TOTAL_MISMATCH`

## 4. Capture metrics (after loadgen finishes)
Detection time, blast radius, rollback latency, reconciliation:

    aws lambda invoke --function-name "$(out EvaluatorName)" --cli-binary-format raw-in-base64-out \
      --payload '{"mode":"reconcile","releaseId":"bad-001"}' /dev/stdout
    mkdir -p results/bad-001
    aws s3 cp "s3://$(out Bucket)/reports/bad-001/" results/bad-001/ --recursive
    cp reports/traffic.jsonl results/bad-001/
    python3 scripts/bench.py results/bad-001/traffic.jsonl results/bad-001/final-*.json \
      results/bad-001/FAILED-*.json --release bad-001 --since "$SINCE" | tee results/bad-001/metrics.json

p95 latency and 5xx, per target group:

    ids() { aws cloudformation describe-stack-resources --stack-name CanaryGuardrail \
      --query "StackResources[?ResourceType=='$1'].[LogicalResourceId,PhysicalResourceId]" --output text; }
    LB=$(ids AWS::ElasticLoadBalancingV2::LoadBalancer | awk '{print $2}'); LB=${LB#*loadbalancer/}
    END=$(date -u +%Y-%m-%dT%H:%M:%SZ)
    ids AWS::ElasticLoadBalancingV2::TargetGroup | while read -r NAME ARN; do
      D="Name=LoadBalancer,Value=$LB Name=TargetGroup,Value=${ARN##*:}"
      echo "== $NAME"
      aws cloudwatch get-metric-statistics --namespace AWS/ApplicationELB --metric-name TargetResponseTime \
        --dimensions $D --start-time "$SINCE" --end-time "$END" --period 60 --extended-statistics p95 --output table
      for M in HTTPCode_Target_5XX_Count RequestCount; do
        aws cloudwatch get-metric-statistics --namespace AWS/ApplicationELB --metric-name $M \
          --dimensions $D --start-time "$SINCE" --end-time "$END" --period 60 --statistics Sum --output table
      done
    done | tee results/bad-001/alb.txt

- On the first fault run after `baseline`, `Green...` is the canary. After a successful release the roles swap.
- No 5xx datapoints means none were recorded. `requestErrors` in metrics.json is the client-side count.
- A fault is caught quickly, so the canary p95 has few samples. For a latency comparison also run
  `./scripts/deploy.sh ok-001` under load and use that window.

Deployment timeline:

    CLUSTER=$(ids AWS::ECS::Cluster | awk '{print $2}'); SVC=$(ids AWS::ECS::Service | awk '{print $2}')
    aws ecs list-service-deployments --cluster "$CLUSTER" --service "$SVC" --output table | tee results/bad-001/ecs.txt

- [ ] `results/` saved. It is not git-ignored, so read it for account IDs before committing any of it.

## 5. Destroy
    ./scripts/destroy.sh                         # answer y; VPC-attached Lambda cleanup can be slow

If it fails, read the CloudFormation events, fix the cause and run it again.

## 6. Verify nothing is left
    aws cloudformation describe-stacks --stack-name CanaryGuardrail   # expect: does not exist
    aws rds describe-db-instances --query 'DBInstances[].DBInstanceIdentifier'
    aws rds describe-db-snapshots --query 'DBSnapshots[].DBSnapshotIdentifier'
    aws elbv2 describe-load-balancers --query 'LoadBalancers[].LoadBalancerName'
    aws ecs list-clusters
    aws ec2 describe-nat-gateways --filter Name=state,Values=available --query 'NatGateways[].NatGatewayId'
    aws ec2 describe-network-interfaces --query 'NetworkInterfaces[].Description'
    aws ec2 describe-addresses --query 'Addresses[].PublicIp'
    aws s3 ls
    aws secretsmanager list-secrets --query 'SecretList[].Name'
    aws logs describe-log-groups --query "logGroups[?contains(logGroupName,'CanaryGuardrail')].logGroupName"
    aws ecr describe-repositories --query 'repositories[].repositoryName'

Nothing from this stack should remain. Expected leftovers:
- The `CDKToolkit` stack, its S3 bucket and ECR repository (with your pushed image).
- A log group of the CDK S3 auto-delete helper Lambda. Delete it with `aws logs delete-log-group --log-group-name <name>`.

Check Billing / Cost Explorer again one and two days later, because cost data arrives late.
