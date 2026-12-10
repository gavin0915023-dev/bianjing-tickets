import crypto from 'k6/crypto';
import { SharedArray } from 'k6/data';

export const BASE_URL = __ENV.BASE_URL || 'http://nginx:80';

const rawAuth = JSON.parse(open('./tokens.json'));
export const WEBHOOK_SECRET = rawAuth.webhookSecret;
export const ADMIN_TOKEN = rawAuth.adminToken;

export const USERS = new SharedArray('users', function () {
  return rawAuth.users;
});

export function pickUser(vu, iter) {
  const idx = ((vu * 31) + iter) % USERS.length;
  return USERS[idx];
}

export function authHeaders(token, extra = {}) {
  return Object.assign({
    'Authorization': `Bearer ${token}`,
    'Content-Type': 'application/json',
  }, extra);
}

export function signWebhook(timestamp, nonce, rawBody) {
  const canonical = `${timestamp}.${nonce}.${rawBody}`;
  return crypto.hmac('sha256', WEBHOOK_SECRET, canonical, 'hex');
}
