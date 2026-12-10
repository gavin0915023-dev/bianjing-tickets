import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { BASE_URL, pickUser, authHeaders } from './common.js';

/**
 * Stepped Ramp-Up Test (500 -> 1500 -> 3000 -> 5000 -> 8000 -> 10000 RPS)
 * Mixed 70% Query / 30% Rush admission to honestly locate hardware saturation knee & P99 behavior.
 */
const SESSION_IDS = (__ENV.SESSION_IDS || '1,2,3,4,5').split(',').map(Number);
const RUN_TAG = __ENV.RUN_TAG || `step_${Date.now()}`;

const queryDuration = new Trend('query_duration_ms', true);
const rushDuration = new Trend('rush_accept_duration_ms', true);
const unexpectedErr = new Counter('unexpected_errors');
const businessReject = new Counter('business_rejections');

export const options = {
  scenarios: {
    step_ramp: {
      executor: 'ramping-arrival-rate',
      startRate: 500,
      timeUnit: '1s',
      preAllocatedVUs: 200,
      maxVUs: 800,
      stages: [
        { target: 500, duration: '10s' },
        { target: 1500, duration: '10s' },
        { target: 3000, duration: '10s' },
        { target: 5000, duration: '10s' },
        { target: 8000, duration: '10s' },
        { target: 10000, duration: '10s' },
      ],
    },
  },
};

export default function () {
  const user = pickUser(__VU, __ITER);
  const bucket = __ITER % 10;
  if (bucket < 7) {
    const res = http.get(`${BASE_URL}/api/v1/sessions?spotId=${(bucket % 5) + 1}`, {
      headers: { Authorization: `Bearer ${user.token}` },
    });
    queryDuration.add(res.timings.duration);
    if (res.status !== 200) unexpectedErr.add(1);
    check(res, { 'query 200': (r) => r.status === 200 });
  } else {
    const sid = SESSION_IDS[(__VU + __ITER) % SESSION_IDS.length];
    const idem = `st-${RUN_TAG}-${__VU}-${__ITER}`;
    const res = http.post(
      `${BASE_URL}/api/v1/orders/rush`,
      JSON.stringify({ sessionId: sid, quantity: 1, visitorName: `S${user.id}` }),
      { headers: authHeaders(user.token, { 'Idempotency-Key': idem }) }
    );
    rushDuration.add(res.timings.duration);
    if (res.status === 409) businessReject.add(1);
    else if (res.status !== 202 && res.status !== 200) unexpectedErr.add(1);
    check(res, { 'rush 202/409': (r) => r.status === 202 || r.status === 200 || r.status === 409 });
  }
}
