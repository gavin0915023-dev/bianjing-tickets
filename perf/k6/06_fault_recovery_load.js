import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { BASE_URL, pickUser, authHeaders } from './common.js';

/**
 * Fault-Recovery Load Script: runs steady queries + rush orders while external fault script
 * kills app-2, restarts Redis/RabbitMQ, or pauses MySQL, measuring real degradation and recovery.
 */
const SESSION_ID = Number(__ENV.SESSION_ID || '1');
const RATE = Number(__ENV.RATE || '200');
const DURATION = __ENV.DURATION || '45s';
const RUN_TAG = __ENV.RUN_TAG || `flt_${Date.now()}`;

const queryOk = new Counter('query_ok');
const queryErr = new Counter('query_err');
const rushAccepted = new Counter('rush_accepted');
const rushSoldOut = new Counter('rush_sold_out');
const rushUnavailable = new Counter('rush_503_degraded');
const rushOtherErr = new Counter('rush_other_err');
const latTrend = new Trend('req_duration_ms', true);

export const options = {
  scenarios: {
    steady_during_fault: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 60,
      maxVUs: 200,
    },
  },
};

export default function () {
  const user = pickUser(__VU, __ITER);
  if (__ITER % 5 < 3) {
    const res = http.get(`${BASE_URL}/api/v1/sessions/${SESSION_ID}`, {
      headers: { Authorization: `Bearer ${user.token}` },
      timeout: '5s',
    });
    latTrend.add(res.timings.duration);
    if (res.status === 200) queryOk.add(1);
    else queryErr.add(1);
  } else {
    const idem = `flt-${RUN_TAG}-${__VU}-${__ITER}`;
    const res = http.post(
      `${BASE_URL}/api/v1/orders/rush`,
      JSON.stringify({ sessionId: SESSION_ID, quantity: 1, visitorName: `F${user.id}` }),
      { headers: authHeaders(user.token, { 'Idempotency-Key': idem }), timeout: '5s' }
    );
    latTrend.add(res.timings.duration);
    if (res.status === 202 || res.status === 200) rushAccepted.add(1);
    else if (res.status === 409) rushSoldOut.add(1);
    else if (res.status === 503 || res.status === 502) rushUnavailable.add(1);
    else rushOtherErr.add(1);
    check(res, { 'no 500 internal error': (r) => r.status !== 500 });
  }
}
