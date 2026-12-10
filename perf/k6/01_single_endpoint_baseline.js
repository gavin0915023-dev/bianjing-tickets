import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { BASE_URL, pickUser, authHeaders } from './common.js';

const ENDPOINT = __ENV.ENDPOINT || 'sessions'; // spots | sessions | orders | rush
const SESSION_ID = Number(__ENV.SESSION_ID || '1');
const TARGET_RPS = Number(__ENV.TARGET_RPS || '1500');
const DURATION = __ENV.DURATION || '20s';
const PRE_VUS = Number(__ENV.PRE_VUS || '120');
const MAX_VUS = Number(__ENV.MAX_VUS || '400');

const unexpectedErr = new Counter('unexpected_errors');
const businessReject = new Counter('business_rejections');
const epDuration = new Trend('endpoint_duration_ms', true);

export const options = {
  scenarios: {
    baseline: {
      executor: 'constant-arrival-rate',
      rate: TARGET_RPS,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: PRE_VUS,
      maxVUs: MAX_VUS,
    },
  },
  thresholds: {
    unexpected_errors: ['count>=0'],
  },
};

export default function () {
  const user = pickUser(__VU, __ITER);
  let res;

  if (ENDPOINT === 'spots') {
    res = http.get(`${BASE_URL}/api/v1/spots`, { headers: { Authorization: `Bearer ${user.token}` } });
  } else if (ENDPOINT === 'sessions') {
    res = http.get(`${BASE_URL}/api/v1/sessions?spotId=1`, { headers: { Authorization: `Bearer ${user.token}` } });
  } else if (ENDPOINT === 'orders') {
    res = http.get(`${BASE_URL}/api/v1/orders?page=0&size=10`, { headers: { Authorization: `Bearer ${user.token}` } });
  } else if (ENDPOINT === 'rush') {
    const idem = `b-${__ENV.RUN_TAG || 'r1'}-${__VU}-${__ITER}`;
    const payload = JSON.stringify({
      sessionId: SESSION_ID,
      quantity: 1,
      visitorName: `V${user.id}`,
    });
    res = http.post(`${BASE_URL}/api/v1/orders/rush`, payload, {
      headers: authHeaders(user.token, { 'Idempotency-Key': idem }),
    });
  }

  epDuration.add(res.timings.duration);

  if (ENDPOINT === 'rush') {
    const ok = res.status === 202 || res.status === 200;
    const soldOut = res.status === 409;
    if (soldOut) businessReject.add(1);
    if (!ok && !soldOut) unexpectedErr.add(1);
    check(res, { 'rush accepted or sold_out': () => ok || soldOut });
  } else {
    const ok = res.status === 200;
    if (!ok) unexpectedErr.add(1);
    check(res, { 'query 200': () => ok });
  }
}
