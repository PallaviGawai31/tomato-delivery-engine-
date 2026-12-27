// Race test: start the server with EVAL_MODE=true, then `npm test`
import { createHmac, randomUUID } from 'node:crypto';
import assert from 'node:assert';
const URL = process.env.BASE_URL || 'http://localhost:3000';
const call = async (path, token, body, headers = {}) => {
  const r = await fetch(URL + path, { method: body ? 'POST' : 'GET', body: body && JSON.stringify(body),
    headers: { 'content-type': 'application/json', authorization: `Bearer ${token}`, ...headers } });
  return { status: r.status, body: await r.json() };
};
const near = { lat: 18.52, lng: 73.85 };
const { riders, restaurants: [rest], customers: [cust] } = (await call('/api/eval/actors', '', { riders: 10, restaurants: 1, customers: 1, near })).body;
const ids = [];
for (let i = 0; i < 30; i++) {
  const o = (await call('/api/orders', cust.token, { restaurant_id: rest.id, total: 100, drop: near }, { 'idempotency-key': randomUUID() })).body;
  const raw = { id: randomUUID(), type: 'payment.succeeded', data: { order_id: o.id, amount: 100 } };
  const t = Math.floor(Date.now() / 1000);
  const v1 = createHmac('sha256', 'whsec_aiopen_r2_test').update(`${t}.${JSON.stringify(raw)}`).digest('hex');
  await call('/api/payments/webhook', '', raw, { 'x-signature': `t=${t},v1=${v1}` });
  for (const status of ['ACCEPTED', 'READY']) assert.equal((await call(`/api/orders/${o.id}/status`, rest.token, { status })).status, 200);
  ids.push(o.id);
}
await new Promise(r => setTimeout(r, 1000));
for (const r of riders) {
  const { offers } = (await call(`/api/riders/${r.id}/offers`, r.token)).body;
  await Promise.all(offers.flatMap(f => [1, 2].map(() => call(`/api/riders/${r.id}/offers/${f.offer_id}/accept`, r.token, {}))));
}
const count = {};
for (const id of ids) { const o = (await call(`/api/orders/${id}`, cust.token)).body; if (o.rider_id) count[o.rider_id] = (count[o.rider_id] || 0) + 1; }
assert(Object.values(count).every(n => n <= 2), 'capacity exceeded');
assert.equal(Object.values(count).reduce((a, b) => a + b, 0), 20, 'expected 20 assigned');
console.log('PASS: 20 orders assigned, no rider over capacity');
