// Shared by every scenario: one "send event" call against a random seeded app (docs/06 §3).
//
// The API key and the number of apps come from loadtest/.run (written by seed.sh), so the key never appears on a
// command line or in the process list.
import http from 'k6/http';
import { Counter } from 'k6/metrics';

const KEY = open('../.run/api-key').trim();
const APPS = parseInt(open('../.run/apps').trim(), 10);
export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';

// R1 compares this with the rows in `events`: every 202 (new) or 200 (repeat of a finished idempotent request).
export const accepted = new Counter('events_accepted');
export const rejected = new Counter('events_rejected');

const TYPES = ['order.created', 'order.paid', 'order.refunded', 'customer.updated'];
const PADDING = 'x'.repeat(900); // the requirements assume ~1 KB payloads (01 §8)
const RUN = Date.now().toString(36);

// extraTags: added to the request's tags (S1 tags each request with its step).
export function sendEvent(extraTags = {}) {
  const app = 'app-' + String(1 + Math.floor(Math.random() * APPS)).padStart(5, '0');
  const body = {
    eventType: TYPES[Math.floor(Math.random() * TYPES.length)],
    payload: { orderId: `${RUN}-${__VU}-${__ITER}`, amountCents: Math.floor(Math.random() * 100000), note: PADDING },
  };
  // Half the events carry an idempotency key, so both ingest paths (with and without Redis) are loaded.
  if (Math.random() < 0.5) {
    body.idempotencyKey = `${RUN}-${__VU}-${__ITER}`;
  }
  const res = http.post(`${BASE_URL}/v1/apps/${app}/events`, JSON.stringify(body), {
    headers: { Authorization: `Bearer ${KEY}`, 'Content-Type': 'application/json' },
    tags: Object.assign({ name: 'send-event' }, extraTags),
    timeout: '10s',
  });
  if (res.status === 202 || res.status === 200) {
    accepted.add(1);
  } else {
    rejected.add(1, { status: String(res.status) });
  }
}
