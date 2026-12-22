// Drives the real dashboard. Needs the stack running and demo.py already executed.
import { chromium } from 'playwright';

const password = process.env.METERMIND_DEMO_PASSWORD;
const browser = await chromium.launch();
async function signIn(email) {
  const page = await browser.newPage({ viewport: { width: 1200, height: 900 } });
  await page.goto('http://127.0.0.1:3000');
  await page.fill('[name=tenant]', 'acme');
  await page.fill('[name=email]', email);
  await page.fill('[name=password]', password);
  await page.click('text=Sign in');
  await page.waitForSelector('h2:has-text("Invoices")');
  await page.waitForSelector('tbody tr');
  return page;
}
const open = (page, state) => page.locator('tbody tr', { hasText: state }).first().locator('button').click();

const admin = await signIn('admin@acme.test');
await open(admin, 'BLOCKED');
await admin.waitForSelector('text=LEDGER_VS_AGGREGATE');
await admin.waitForSelector('text=INR 1040.00');
await admin.screenshot({ path: 'screenshots/blocked.png', fullPage: true });
if ((await admin.locator('button:has-text("Finalize")').count()) !== 1) throw new Error('admin should see Finalize');
await admin.click('text=Back');
await open(admin, 'FINALIZED');
await admin.waitForSelector('text=Tier breakdown');
await admin.screenshot({ path: 'screenshots/finalized.png', fullPage: true });

await admin.click('text=Back');
await admin.click('nav >> text=Webhooks');
await admin.waitForSelector('h2:has-text("Webhook deliveries")');
await admin.waitForSelector('td:has-text("DELIVERED")');
await admin.screenshot({ path: 'screenshots/webhooks.png', fullPage: true });

const viewer = await signIn('viewer@acme.test');
await open(viewer, 'BLOCKED');
await viewer.waitForSelector('text=LEDGER_VS_AGGREGATE');
if ((await viewer.locator('button:has-text("Finalize")').count()) !== 0) throw new Error('viewer must not see Finalize');
if ((await viewer.locator('nav >> text=Webhooks').count()) !== 0) throw new Error('viewer must not see Webhooks');

// The hidden button is not the protection: a viewer calling the API directly is refused too.
const api = 'http://127.0.0.1:8080/api';
const post = (path, body, token) => fetch(api + path, { method: 'POST', headers: { 'Content-Type': 'application/json',
  ...(token ? { Authorization: `Bearer ${token}` } : {}) }, body: body ? JSON.stringify(body) : undefined });
const { accessToken } = await (await post('/auth/login', { tenant: 'acme', email: 'viewer@acme.test', password })).json();
const invoices = await (await fetch(api + '/invoices', { headers: { Authorization: `Bearer ${accessToken}` } })).json();
const blocked = invoices.find(i => i.state === 'BLOCKED');
const direct = await post(`/invoices/${blocked.id}/finalize`, null, accessToken);
if (direct.status !== 403) throw new Error(`viewer finalize API returned ${direct.status}, expected 403`);
console.log('viewer direct finalize API call: 403 as expected');
await browser.close();
console.log('browser checks passed');
