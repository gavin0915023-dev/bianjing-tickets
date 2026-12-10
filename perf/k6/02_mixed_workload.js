import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { BASE_URL, pickUser, authHeaders, signWebhook } from './common.js';

/**
 * Mixed business workload:
 *   70% Queries (spots, sessions with live Redis stock, user's historical orders on 1M-row table)
 *   20% Rush booking / order creation
 *   10% Full payment + callback + cancel/refund lifecycle
 */
const TOTAL_RPS = Number(__ENV.TOTAL_RPS || '1500');
const DURATION = __ENV.DURATION || '30s';
const SESSION_IDS = (__ENV.SESSION_IDS || '1,2,3,4,5').split(',').map(Number);
const RUN_TAG = __ENV.RUN_TAG || `mix_${Date.now()}`;

const queryDuration = new Trend('query_duration_ms', true);
const rushDuration = new Trend('rush_accept_duration_ms', true);
const lifecycleDuration = new Trend('lifecycle_duration_ms', true);

const queryReqs = new Counter('query_requests');
const rushAccepted = new Counter('rush_accepted');
const rushSoldOut = new Counter('rush_sold_out');
const payCompleted = new Counter('payment_completed');
const cancelCompleted = new Counter('cancel_completed');
const refundCompleted = new Counter('refund_completed');
const unexpectedErr = new Counter('unexpected_errors');
const businessReject = new Counter('business_rejections');

export const options = {
  scenarios: {
    queries_70pct: {
      executor: 'constant-arrival-rate',
      exec: 'runQuery',
      rate: Math.max(1, Math.round(TOTAL_RPS * 0.70)),
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 150,
      maxVUs: 500,
    },
    rush_20pct: {
      executor: 'constant-arrival-rate',
      exec: 'runRush',
      rate: Math.max(1, Math.round(TOTAL_RPS * 0.20)),
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 80,
      maxVUs: 300,
    },
    lifecycle_10pct: {
      executor: 'constant-arrival-rate',
      exec: 'runLifecycle',
      rate: Math.max(1, Math.round(TOTAL_RPS * 0.10)),
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 60,
      maxVUs: 250,
    },
  },
};

export function runQuery() {
  const user = pickUser(__VU, __ITER);
  const pick = __ITER % 10;
  let res;
  if (pick < 4) {
    res = http.get(`${BASE_URL}/api/v1/sessions?spotId=${(pick % 5) + 1}`, {
      headers: { Authorization: `Bearer ${user.token}` },
      tags: { op: 'query_sessions' },
    });
  } else if (pick < 7) {
    res = http.get(`${BASE_URL}/api/v1/spots`, {
      headers: { Authorization: `Bearer ${user.token}` },
      tags: { op: 'query_spots' },
    });
  } else {
    res = http.get(`${BASE_URL}/api/v1/orders?page=0&size=10`, {
      headers: { Authorization: `Bearer ${user.token}` },
      tags: { op: 'query_orders' },
    });
  }
  queryReqs.add(1);
  queryDuration.add(res.timings.duration);
  if (res.status !== 200) unexpectedErr.add(1);
  check(res, { 'query 200': (r) => r.status === 200 });
}

export function runRush() {
  const user = pickUser(__VU, __ITER);
  const sid = SESSION_IDS[(__VU + __ITER) % SESSION_IDS.length];
  const idem = `m-${RUN_TAG}-${__VU}-${__ITER}`;
  const res = http.post(
    `${BASE_URL}/api/v1/orders/rush`,
    JSON.stringify({ sessionId: sid, quantity: 1, visitorName: `U${user.id}` }),
    { headers: authHeaders(user.token, { 'Idempotency-Key': idem }), tags: { op: 'rush_accept' } }
  );
  rushDuration.add(res.timings.duration);
  if (res.status === 202 || res.status === 200) {
    rushAccepted.add(1);
  } else if (res.status === 409) {
    rushSoldOut.add(1);
    businessReject.add(1);
  } else {
    unexpectedErr.add(1);
  }
  check(res, { 'rush 202/409': (r) => r.status === 202 || r.status === 200 || r.status === 409 });
}

export function runLifecycle() {
  const user = pickUser(__VU, __ITER);
  const sid = SESSION_IDS[(__VU + __ITER) % SESSION_IDS.length];
  const idem = `lc-${RUN_TAG}-${__VU}-${__ITER}`;

  const rushRes = http.post(
    `${BASE_URL}/api/v1/orders/rush`,
    JSON.stringify({ sessionId: sid, quantity: 1, visitorName: `LC${user.id}` }),
    { headers: authHeaders(user.token, { 'Idempotency-Key': idem }), tags: { op: 'lc_rush' } }
  );
  if (rushRes.status === 409) {
    businessReject.add(1);
    return;
  }
  if (rushRes.status !== 202 && rushRes.status !== 200) {
    unexpectedErr.add(1);
    return;
  }
  const rushJson = rushRes.json();
  const orderNo = rushJson.data.orderNo;
  const amountCents = rushJson.data.totalAmountCents;

  // Poll briefly until consumer persists PENDING_PAYMENT
  let persisted = false;
  for (let i = 0; i < 40; i++) {
    sleep(0.08);
    const poll = http.get(`${BASE_URL}/api/v1/orders/${orderNo}`, {
      headers: { Authorization: `Bearer ${user.token}` },
      tags: { op: 'lc_poll' },
    });
    if (poll.status === 200 && poll.json('data.status') === 'PENDING_PAYMENT') {
      persisted = true;
      break;
    }
    if (poll.status === 200 && poll.json('data.status') === 'FAILED') {
      businessReject.add(1);
      return;
    }
  }
  if (!persisted) {
    return;
  }

  const branch = (__VU + __ITER) % 10;
  if (branch < 3) {
    // 30% of lifecycle operations: Cancel
    const cancelRes = http.post(`${BASE_URL}/api/v1/orders/${orderNo}/cancel`, null, {
      headers: { Authorization: `Bearer ${user.token}` },
      tags: { op: 'lc_cancel' },
    });
    lifecycleDuration.add(cancelRes.timings.duration);
    if (cancelRes.status === 200) cancelCompleted.add(1);
    else if (cancelRes.status === 409) businessReject.add(1);
    else unexpectedErr.add(1);
    return;
  }

  // 70% of lifecycle operations: Initiate Payment + Signed HMAC Callback
  const payRes = http.post(
    `${BASE_URL}/api/v1/payments`,
    JSON.stringify({ orderNo, channel: 'MOCK_ALIPAY' }),
    { headers: authHeaders(user.token, { 'Idempotency-Key': `pay-${idem}` }), tags: { op: 'lc_pay_init' } }
  );
  if (payRes.status !== 201 && payRes.status !== 200) {
    if (payRes.status === 409) businessReject.add(1);
    else unexpectedErr.add(1);
    return;
  }
  const paymentNo = payRes.json('data.paymentNo');
  const cbPayload = JSON.stringify({
    paymentNo,
    orderNo,
    providerTradeNo: `GW_${RUN_TAG}_${__VU}_${__ITER}`,
    amountCents,
    result: 'SUCCESS',
  });
  const ts = String(Math.floor(Date.now() / 1000));
  const nonce = `n_${RUN_TAG}_${__VU}_${__ITER}`;
  const sig = signWebhook(ts, nonce, cbPayload);

  const cbRes = http.post(`${BASE_URL}/api/v1/payments/callback`, cbPayload, {
    headers: {
      'Content-Type': 'application/json',
      'X-Pay-Timestamp': ts,
      'X-Pay-Nonce': nonce,
      'X-Pay-Signature': sig,
    },
    tags: { op: 'lc_pay_callback' },
  });
  lifecycleDuration.add(cbRes.timings.duration);
  if (cbRes.status === 200) {
    payCompleted.add(1);
  } else {
    unexpectedErr.add(1);
    return;
  }

  // 30% of paid orders: Refund
  if (branch >= 7) {
    const rfdRes = http.post(
      `${BASE_URL}/api/v1/orders/${orderNo}/refund`,
      JSON.stringify({ reason: 'Load test refund' }),
      { headers: authHeaders(user.token, { 'Idempotency-Key': `rfd-${idem}` }), tags: { op: 'lc_refund' } }
    );
    lifecycleDuration.add(rfdRes.timings.duration);
    if (rfdRes.status === 200) refundCompleted.add(1);
    else if (rfdRes.status === 409) businessReject.add(1);
    else unexpectedErr.add(1);
  }
}
