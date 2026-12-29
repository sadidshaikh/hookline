// S2 — steady rate until EVENTS events (docs/06 §3); also the load for S3, S4, S5 and S6, which break things around
// it (see loadtest/run.sh). The first WARMUP seconds run as a separate scenario, so the thresholds and the
// "main" latency figures exclude them.
//
//   k6 run -e BASE_URL=http://localhost:8080 -e RATE=500 -e EVENTS=100000 -e WARMUP=30 \
//          --summary-export loadtest/.run/s2-summary.json loadtest/k6/s2-steady.js
import { sendEvent } from './common.js';
export { sendEvent };

const RATE = parseInt(__ENV.RATE || '100', 10);
const EVENTS = parseInt(__ENV.EVENTS || '10000', 10);
const WARMUP = Math.min(parseInt(__ENV.WARMUP || '120', 10), Math.floor(EVENTS / RATE));
const MAIN = Math.max(1, Math.round(EVENTS / RATE) - WARMUP);

function arrival(duration, startTime) {
  return {
    executor: 'constant-arrival-rate', // open model: sends on schedule even when Hookline is slow
    exec: 'sendEvent',
    rate: RATE,
    timeUnit: '1s',
    duration: `${duration}s`,
    startTime: `${startTime}s`,
    // VUs needed = rate × response time. Pre-start enough for 1 s responses (cold start, a stalled dependency);
    // starting VUs mid-run is slow and shows up as dropped_iterations.
    preAllocatedVUs: Math.max(50, RATE),
    maxVUs: Math.max(500, RATE * 4),
  };
}

export const options = {
  scenarios: WARMUP > 0
    ? { warmup: arrival(WARMUP, 0), main: arrival(MAIN, WARMUP) }
    : { main: arrival(MAIN, 0) },
  thresholds: {
    // Reported, not aborting: an S2 run is judged by reconciliation, and S4 expects errors while things are down.
    'http_req_duration{scenario:main,name:send-event}': ['p(99)<50'],
    'http_req_failed{scenario:main,name:send-event}': ['rate<0.001'],
    dropped_iterations: ['count==0'], // k6 couldn't keep the rate: the load generator, not Hookline, is short
  },
  summaryTrendStats: ['min', 'med', 'p(95)', 'p(99)', 'max'],
};
