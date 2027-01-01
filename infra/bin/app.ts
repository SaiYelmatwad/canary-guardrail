import { App } from 'aws-cdk-lib';
import { GuardrailStack } from '../lib/guardrail-stack';

const app = new App();
new GuardrailStack(app, 'CanaryGuardrail');
