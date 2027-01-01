import * as path from 'path';
import { CfnOutput, Duration, RemovalPolicy, Stack, StackProps } from 'aws-cdk-lib';
import * as cw from 'aws-cdk-lib/aws-cloudwatch';
import * as ec2 from 'aws-cdk-lib/aws-ec2';
import * as ecrAssets from 'aws-cdk-lib/aws-ecr-assets';
import * as ecs from 'aws-cdk-lib/aws-ecs';
import * as elbv2 from 'aws-cdk-lib/aws-elasticloadbalancingv2';
import * as iam from 'aws-cdk-lib/aws-iam';
import * as lambda from 'aws-cdk-lib/aws-lambda';
import * as logs from 'aws-cdk-lib/aws-logs';
import * as rds from 'aws-cdk-lib/aws-rds';
import * as s3 from 'aws-cdk-lib/aws-s3';
import { Construct } from 'constructs';

export class GuardrailStack extends Stack {
  constructor(scope: Construct, id: string, props?: StackProps) {
    super(scope, id, props);
    const root = path.join(__dirname, '..', '..');
    const releaseId: string = this.node.tryGetContext('releaseId') ?? 'baseline';
    const fault: string = this.node.tryGetContext('fault') ?? 'NONE';
    const allowedCidr: string | undefined = this.node.tryGetContext('allowedCidr');
    if (!allowedCidr) throw new Error('pass -c allowedCidr=<your-ip>/32');

    // No NAT Gateway: tasks sit in public subnets, reachable only from the ALB.
    const vpc = new ec2.Vpc(this, 'Vpc', {
      maxAzs: 2,
      natGateways: 0,
      subnetConfiguration: [
        { name: 'public', subnetType: ec2.SubnetType.PUBLIC },
        { name: 'isolated', subnetType: ec2.SubnetType.PRIVATE_ISOLATED },
      ],
      gatewayEndpoints: { s3: { service: ec2.GatewayVpcEndpointAwsService.S3 } },
    });
    const isolated = { subnetType: ec2.SubnetType.PRIVATE_ISOLATED };

    const albSg = new ec2.SecurityGroup(this, 'AlbSg', { vpc });
    albSg.addIngressRule(ec2.Peer.ipv4(allowedCidr), ec2.Port.tcp(80));
    const taskSg = new ec2.SecurityGroup(this, 'TaskSg', { vpc });
    const fnSg = new ec2.SecurityGroup(this, 'FnSg', { vpc });

    const db = new rds.DatabaseInstance(this, 'Db', {
      engine: rds.DatabaseInstanceEngine.postgres({ version: rds.PostgresEngineVersion.VER_16 }),
      instanceType: ec2.InstanceType.of(ec2.InstanceClass.T4G, ec2.InstanceSize.MICRO),
      vpc,
      vpcSubnets: isolated,
      databaseName: 'guard',
      credentials: rds.Credentials.fromGeneratedSecret('guard'),
      iamAuthentication: true,
      allocatedStorage: 20,
      storageEncrypted: true,
      backupRetention: Duration.days(0),
      deletionProtection: false,
      removalPolicy: RemovalPolicy.DESTROY,
    });
    db.connections.allowDefaultPortFrom(taskSg);
    db.connections.allowDefaultPortFrom(fnSg);

    const bucket = new s3.Bucket(this, 'Incidents', {
      versioned: true,
      blockPublicAccess: s3.BlockPublicAccess.BLOCK_ALL,
      enforceSSL: true,
      removalPolicy: RemovalPolicy.DESTROY,
      autoDeleteObjects: true,
    });

    const fn = new lambda.Function(this, 'Evaluator', {
      runtime: lambda.Runtime.JAVA_21,
      handler: 'guard.lambda.Handler::handleRequest',
      code: lambda.Code.fromAsset(path.join(root, 'build', 'evaluator.jar')),
      memorySize: 1024,
      timeout: Duration.seconds(60),
      logGroup: new logs.LogGroup(this, 'EvaluatorLogs', {
        retention: logs.RetentionDays.ONE_WEEK,
        removalPolicy: RemovalPolicy.DESTROY,
      }),
      vpc,
      vpcSubnets: isolated,
      securityGroups: [fnSg],
      environment: {
        RELEASE_ID: releaseId,
        DB_HOST: db.dbInstanceEndpointAddress,
        DB_NAME: 'guard',
        DB_USER: 'evaluator',
        BUCKET: bucket.bucketName,
        MIN_SAMPLE: '300',
        MIN_COUPON: '50',
        GRACE_SECONDS: '60',
        TIMEOUT_SECONDS: '900',
      },
    });
    db.grantConnect(fn, 'evaluator');
    fn.addToRolePolicy(new iam.PolicyStatement({ actions: ['s3:PutObject'], resources: [bucket.arnForObjects('reports/*')] }));

    const task = new ecs.FargateTaskDefinition(this, 'Task', { cpu: 512, memoryLimitMiB: 1024 });
    task.addContainer('api', {
      image: ecs.ContainerImage.fromAsset(root, { target: 'app', platform: ecrAssets.Platform.LINUX_AMD64 }),
      portMappings: [{ containerPort: 8080 }],
      environment: {
        RELEASE_ID: releaseId,
        FAULT: fault,
        SPRING_DATASOURCE_URL: `jdbc:postgresql://${db.dbInstanceEndpointAddress}:5432/guard?sslmode=require`,
      },
      secrets: {
        SPRING_DATASOURCE_USERNAME: ecs.Secret.fromSecretsManager(db.secret!, 'username'),
        SPRING_DATASOURCE_PASSWORD: ecs.Secret.fromSecretsManager(db.secret!, 'password'),
      },
      logging: ecs.LogDrivers.awsLogs({
        streamPrefix: 'api',
        logGroup: new logs.LogGroup(this, 'ApiLogs', {
          retention: logs.RetentionDays.ONE_WEEK,
          removalPolicy: RemovalPolicy.DESTROY,
        }),
      }),
    });

    const alb = new elbv2.ApplicationLoadBalancer(this, 'Alb', { vpc, internetFacing: true, securityGroup: albSg });
    const targetGroup = (name: string) =>
      new elbv2.ApplicationTargetGroup(this, name, {
        vpc,
        port: 8080,
        protocol: elbv2.ApplicationProtocol.HTTP,
        targetType: elbv2.TargetType.IP,
        healthCheck: { path: '/health', interval: Duration.seconds(15) },
        deregistrationDelay: Duration.seconds(10),
      });
    const blue = targetGroup('Blue');
    const green = targetGroup('Green');
    const listener = alb.addListener('Http', {
      port: 80,
      open: false,
      defaultAction: elbv2.ListenerAction.fixedResponse(404),
    });
    const rule = new elbv2.ApplicationListenerRule(this, 'ProdRule', {
      listener,
      priority: 1,
      conditions: [elbv2.ListenerCondition.pathPatterns(['/*'])],
      action: elbv2.ListenerAction.weightedForward([
        { targetGroup: blue, weight: 100 },
        { targetGroup: green, weight: 0 },
      ]),
    });

    // Technical backstop only; business correctness is the hook's job.
    const errors = new cw.Alarm(this, 'Target5xx', {
      alarmName: `${this.stackName}-target-5xx`,
      metric: alb.metrics.httpCodeTarget(elbv2.HttpCodeTarget.TARGET_5XX_COUNT, { period: Duration.minutes(1) }),
      threshold: 5,
      evaluationPeriods: 3,
      datapointsToAlarm: 2,
      treatMissingData: cw.TreatMissingData.NOT_BREACHING,
    });

    const service = new ecs.FargateService(this, 'Service', {
      cluster: new ecs.Cluster(this, 'Cluster', { vpc }),
      taskDefinition: task,
      desiredCount: 1,
      minHealthyPercent: 100,
      circuitBreaker: { rollback: true },
      assignPublicIp: true,
      vpcSubnets: { subnetType: ec2.SubnetType.PUBLIC },
      securityGroups: [taskSg],
      healthCheckGracePeriod: Duration.seconds(120),
      deploymentStrategy: ecs.DeploymentStrategy.CANARY,
      canaryConfiguration: { stepPercent: 10, stepBakeTime: Duration.minutes(5) },
      bakeTime: Duration.minutes(5),
      deploymentAlarms: { alarmNames: [errors.alarmName], behavior: ecs.AlarmBehavior.ROLLBACK_ON_ALARM },
      lifecycleHooks: [
        new ecs.DeploymentLifecycleLambdaTarget(fn, 'Hook', {
          lifecycleStages: [ecs.DeploymentLifecycleStage.PRODUCTION_TRAFFIC_SHIFT],
        }),
      ],
    });
    service.node.addDependency(errors, fn, db);

    const target = service.loadBalancerTarget({
      containerName: 'api',
      containerPort: 8080,
      alternateTarget: new ecs.AlternateTarget('Alternate', {
        alternateTargetGroup: green,
        productionListener: ecs.ListenerRuleConfiguration.applicationListenerRule(rule),
      }),
    });
    target.attachToApplicationTargetGroup(blue);
    taskSg.addIngressRule(albSg, ec2.Port.tcp(8080));

    new CfnOutput(this, 'Url', { value: `http://${alb.loadBalancerDnsName}` });
    new CfnOutput(this, 'Bucket', { value: bucket.bucketName });
    new CfnOutput(this, 'EvaluatorName', { value: fn.functionName });
  }
}
