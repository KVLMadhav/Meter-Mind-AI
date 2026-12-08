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

const viewer = await signIn('viewer@acme.test');
await open(viewer, 'BLOCKED');
await viewer.waitForSelector('text=LEDGER_VS_AGGREGATE');
if ((await viewer.locator('button:has-text("Finalize")').count()) !== 0) throw new Error('viewer must not see Finalize');
await browser.close();
console.log('browser checks passed');
