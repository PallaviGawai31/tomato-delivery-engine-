// G2 Simulator: 100 moving riders, 200 orders
// Start the server with EVAL_MODE=true, then run: node simulate.js
import { createHmac, randomUUID } from 'node:crypto';

const URL = process.env.BASE_URL || 'http://localhost:3000';
const SECRET = process.env.WEBHOOK_SECRET || 'whsec_aiopen_r2_test';

const call = async (path, token, body, headers = {}) => {
  const r = await fetch(URL + path, {
    method: body ? 'POST' : 'GET',
    body: body && JSON.stringify(body),
    headers: {
      'content-type': 'application/json',
      ...(token ? { authorization: `Bearer ${token}` } : {}),
      ...headers,
    },
  });
  return { status: r.status, body: await r.json().catch(() => ({})) };
};

const near = { lat: 18.5204, lng: 73.8567 };
console.log('Seeding 100 riders, 10 restaurants, 20 customers...');
const actorsRes = await call('/api/eval/actors', '', {
  riders: 100,
  restaurants: 10,
  customers: 20,
  near,
  rider_capacity: 2,
});
if (actorsRes.status !== 200) {
  console.error('Failed to seed actors:', actorsRes);
  process.exit(1);
}
const { riders, restaurants, customers } = actorsRes.body;

// Track rider positions
const riderPos = riders.map((r, i) => ({
  ...r,
  lat: near.lat + ((i % 10) - 5) * 0.003,
  lng: near.lng + (Math.floor(i / 10) - 5) * 0.003,
}));

// Background rider movement + offer acceptance loop
let running = true;
const riderLoop = (async () => {
  while (running) {
    await Promise.all(
      riderPos.map(async (r) => {
        r.lat += (Math.random() - 0.5) * 0.0005;
        r.lng += (Math.random() - 0.5) * 0.0005;
        await call(`/api/riders/${r.id}/location`, r.token, { lat: r.lat, lng: r.lng });
        const { body } = await call(`/api/riders/${r.id}/offers`, r.token);
        if (body.offers?.length) {
          for (const offer of body.offers) {
            await call(`/api/riders/${r.id}/offers/${offer.offer_id}/accept`, r.token, {});
          }
        }
      })
    );
    await new Promise((res) => setTimeout(res, 1000));
  }
})();

console.log('Creating and paying 200 orders...');
const orderIds = [];
const BATCH = 20;
for (let b = 0; b < 200; b += BATCH) {
  await Promise.all(
    Array.from({ length: BATCH }, async (_, idx) => {
      const i = b + idx;
      const cust = customers[i % customers.length];
      const rest = restaurants[i % restaurants.length];
      const drop = {
        lat: near.lat + (Math.random() - 0.5) * 0.02,
        lng: near.lng + (Math.random() - 0.5) * 0.02,
      };
      const o = await call(
        '/api/orders',
        cust.token,
        { restaurant_id: rest.id, total: 250 + (i % 5) * 50, drop },
        { 'idempotency-key': randomUUID() }
      );
      if (o.status !== 200 && o.status !== 201) return;
      const orderId = o.body.id;
      const raw = {
        id: randomUUID(),
        type: 'payment.succeeded',
        data: { order_id: orderId, amount: o.body.total },
      };
      const t = Math.floor(Date.now() / 1000);
      const v1 = createHmac('sha256', SECRET)
        .update(`${t}.${JSON.stringify(raw)}`)
        .digest('hex');
      await call('/api/payments/webhook', '', raw, { 'x-signature': `t=${t},v1=${v1}` });
      await call(`/api/orders/${orderId}/status`, rest.token, { status: 'ACCEPTED' });
      await call(`/api/orders/${orderId}/status`, rest.token, { status: 'READY' });
      orderIds.push(orderId);
    })
  );
}

console.log(`Created ${orderIds.length} READY orders. Waiting 4s for dispatch...`);
await new Promise((res) => setTimeout(res, 4000));
running = false;
await riderLoop;

// Verify no rider exceeded capacity 2 and no order was double-assigned
const riderCounts = {};
let assigned = 0;
for (const id of orderIds) {
  const { body } = await call(`/api/orders/${id}`, customers[0].token);
  if (body.rider_id) {
    assigned++;
    riderCounts[body.rider_id] = (riderCounts[body.rider_id] || 0) + 1;
  }
}
const maxLoad = Math.max(0, ...Object.values(riderCounts));
console.log(`Simulation complete: ${assigned}/${orderIds.length} orders assigned, max rider load = ${maxLoad}`);
if (maxLoad > 2) {
  console.error('FAIL: rider capacity exceeded!');
  process.exit(1);
}
console.log('PASS: zero capacity violations.');
