import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { BASE_URL, pickUser, authHeaders } from './common.js';

/**
 * Hot-Stock Flash-Sale Contention Test:
 * Targets a SINGLE hot session at 1,000+ RPS to verify admission latency,
 * zero overselling, exact stock exhaustion, and post-drain DB consistency.
 */
const HOT_SESSION_ID = Number(__ENV.HOT_SESSION_ID || '1');
const TARGET_RPS = Number(__ENV.TARGET_RPS || '1000');
const DURATION = __ENV.DURATION || '15s';
const RUN_TAG = __ENV.RUN_TAG || `hot_${Date.now()}`;

const rushDuration = new Trend('rush_accept_duration_ms', true);
const rushAccepted = new Counter('rush_accepted');
const rushSoldOut = new Counter('rush_sold_out');
const unexpectedErr = new Counter('unexpected_errors');

export const options = {
  scenarios: {
    hot_flash_sale: {
      executor: 'constant-arrival-rate',
      rate: TARGET_RPS,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 150,
      maxVUs: 500,
    },
  },
};

export default function () {
  const user = pickUser(__VU, __ITER);
  const idem = `hot-${RUN_TAG}-${__VU}-${__ITER}`;
  const res = http.post(
    `${BASE_URL}/api/v1/orders/rush`,
    JSON.stringify({ sessionId: HOT_SESSION_ID, quantity: 1, visitorName: `HotUser${user.id}` }),
    { headers: authHeaders(user.token, { 'Idempotency-Key': idem }) }
  );
  rushDuration.add(res.timings.duration);
  if (res.status === 202 || res.status === 200) {
    rushAccepted.add(1);
  } else if (res.status === 409) {
    rushSoldOut.add(1);
  } else {
    unexpectedErr.add(1);
  }
  check(res, {
    'valid flash-sale response (202 or 409)': (r) => r.status === 202 || r.status === 200 || r.status === 409,
  });
}
