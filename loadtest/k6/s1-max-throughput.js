// S1 — max throughput (docs/06 §3). Raises the arrival rate step by step and stops at the first step where ingest
// p99 > 100 ms or more than 0.1% of its requests fail. target_rate max is that step; the step before it is the max
// sustained rate.
//
//   k6 run -e BASE_URL=http://localhost:8080 -e START=100 -e STEP=100 -e MAX=3000 -e STEP_SECONDS=60 \
//          --summary-export loadtest/.run/s1-summary.json loadtest/k6/s1-max-throughput.js
import exec from 'k6/execution';
import { Trend } from 'k6/metrics';
import { sendEvent } from './common.js';
export { sendEvent };

const START = parseInt(__ENV.START || '100', 10);
const STEP = parseInt(__ENV.STEP || '100', 10);
const MAX = parseInt(__ENV.MAX || '3000', 10);
const STEP_SECONDS = parseInt(__ENV.STEP_SECONDS || '60', 10);
const WARMUP = parseInt(__ENV.WARMUP || '120', 10); // s at START before the first judged step (docs/06 §3)

const stages = WARMUP > 0 ? [{ target: START, duration: `${WARMUP}s` }] : [];
for (let rate = START; rate <= MAX; rate += STEP) {
  stages.push({ target: rate, duration: '5s' }); // ramp to the step
  stages.push({ target: rate, duration: `${STEP_SECONDS - 5}s` }); // hold it
}
const targetRate = new Trend('target_rate');

// k6 judges a threshold on every sample since the run started, not on a recent window. One threshold on all requests
// would trip only once the slow step drags the whole run's p99 over, a step or more late. So each step gets its own
// thresholds on requests tagged with that step, checked from 30 s into the step.
const thresholds = {};
for (let i = 0, rate = START; rate <= MAX; i++, rate += STEP) {
  const delayAbortEval = `${WARMUP + i * STEP_SECONDS + 30}s`;
  thresholds[`http_req_duration{name:send-event,step:${rate}}`] = [{ threshold: 'p(99)<100', abortOnFail: true, delayAbortEval }];
  thresholds[`http_req_failed{name:send-event,step:${rate}}`] = [{ threshold: 'rate<0.001', abortOnFail: true, delayAbortEval }];
}

export const options = {
  scenarios: {
    ramp: {
      executor: 'ramping-arrival-rate',
      exec: 'run',
      startRate: START,
      timeUnit: '1s',
      stages,
      preAllocatedVUs: 50,
      maxVUs: Math.max(200, MAX),
    },
  },
  thresholds,
  summaryTrendStats: ['min', 'med', 'p(95)', 'p(99)', 'max'],
};

export function run() {
  const judged = exec.instance.currentTestRunDuration / 1000 - WARMUP;
  if (judged < 0) {
    sendEvent({ step: 'warmup' }); // no thresholds on these
    return;
  }
  const step = Math.min(Math.floor(judged / STEP_SECONDS), Math.floor((MAX - START) / STEP));
  const rate = START + step * STEP;
  targetRate.add(rate);
  sendEvent({ step: String(rate) });
}
