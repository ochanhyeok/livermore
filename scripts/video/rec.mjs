// Records the Livermore demo video: drives the demo console, kills/restarts the real server,
// and writes scene timestamps so narration can be laid on top with ffmpeg.
import { chromium } from 'playwright';
import { spawn } from 'node:child_process';
import fs from 'node:fs';

const REPO = '/Users/ochanhyeog/dev/hskChain';
const PORT = 18082;
const BASE = `http://localhost:${PORT}`;
const OUT = process.env.OUT_DIR || new URL('.', import.meta.url).pathname;
const scenes = Object.fromEntries(JSON.parse(fs.readFileSync(OUT + 'scenes.json')).map(s => [s.id, s]));
const sleep = (ms) => new Promise(r => setTimeout(r, ms));
const log = fs.openSync(OUT + 'app.log', 'a');

function startApp() {
  const p = spawn('java', ['-jar', 'build/libs/livermore-0.1.0.jar'], {
    cwd: REPO, env: { ...process.env, PORT: String(PORT), HSP_POLL_INTERVAL: '4s', CHAOS_ENABLED: 'true' },
    stdio: ['ignore', log, log], detached: false });
  return p;
}
async function healthy() { try { return (await fetch(BASE + '/actuator/health')).ok; } catch { return false; } }
async function waitFor(fn, ms, what) {
  const end = Date.now() + ms;
  while (Date.now() < end) { if (await fn()) return; await sleep(250); }
  throw new Error('timeout waiting for ' + what);
}

let app = startApp();
await waitFor(healthy, 60000, 'app start');

const browser = await chromium.launch();
const ctx = await browser.newContext({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1,
  recordVideo: { dir: OUT + 'video', size: { width: 1920, height: 1080 } } });
const page = await ctx.newPage();
const t0 = Date.now();
const marks = [];
await page.goto(BASE + '/demo/index.html?z=1.3');
await page.waitForFunction(() => document.getElementById('r-name').textContent !== '–');
await sleep(400);

const status = () => page.evaluate(() => window.state());
async function scene(id, action, until) {
  const s = scenes[id];
  marks.push({ id, at: (Date.now() - t0) / 1000 });
  console.log(`[${((Date.now() - t0) / 1000).toFixed(1)}s] ${id}`);
  await page.evaluate((c) => window.caption(c), s.cap);
  const minEnd = Date.now() + (s.dur + 0.6) * 1000;
  if (action) await action();
  if (until) await waitFor(until, 90000, id);
  const left = minEnd - Date.now();
  if (left > 0) await sleep(left);
}

await scene('title', async () => page.evaluate(() => window.titleCard(true)));
await page.evaluate(() => window.titleCard(false));

await scene('agents', async () => {
  await page.evaluate(() => window.focusCard('receiver'));
  await sleep(4500);
  await page.evaluate(() => window.focusCard('payer'));
});

await scene('create', async () => {
  await page.evaluate(() => window.focusCard('action-card'));
  await sleep(800);
  await page.check('#arm');
  await sleep(600);
  await page.click('#pay');
  await sleep(1500);
  await page.evaluate(() => window.focusCard('state-card'));
}, async () => (await status()) === 'AWAITING_SIGN_APPROVAL');

await scene('retry', async () => {
  await page.evaluate(() => window.focusCard('action-card'));
  await page.click('#retry');
});

await scene('sign', async () => {
  await sleep(2500);
  await page.click('#approve');
  await sleep(1000);
  await page.evaluate(() => window.focusCard('state-card'));
}, async () => (await status()) === 'AWAITING_SUBMIT_APPROVAL');

await scene('submit', async () => {
  await page.evaluate(() => window.focusCard('action-card'));
  await sleep(2500);
  await page.click('#approve');
}, async () => !(await healthy()) && (await page.evaluate(() => document.getElementById('server').classList.contains('down'))));

await scene('down', async () => page.evaluate(() => window.focusCard('state-card')));

await scene('restart', async () => {
  app = startApp();
  await waitFor(healthy, 60000, 'restart');
  await page.evaluate(() => window.focusCard('trail-card'));
}, async () => !['SUBMITTING', null, undefined].includes(await status()));

await scene('final', async () => page.evaluate(() => window.focusCard('state-card')),
  async () => (await status()) === 'RECORDED_ONCHAIN');
await page.evaluate(() => window.focusCard('receipt-card'));
await sleep(1500);

await scene('dup', async () => {
  await page.click('#dup');
}, async () => page.evaluate(() => document.getElementById('dup-slot').textContent.includes('reverted')));

const payment = await page.evaluate(() => last);
await scene('score', async () => {
  await page.evaluate(() => window.focusCard('score-card'));
  await sleep(2500);
  await page.goto('https://testnet-explorer.hskchain.net/tx/' + payment.registryTxHash, { timeout: 20000 }).catch(() => {});
  await page.waitForFunction(() => document.body.innerText.includes('Success'), null, { timeout: 25000 }).catch(() => {});
  await page.evaluate(() => { document.documentElement.style.zoom = '1.3'; }).catch(() => {});
  await page.evaluate((c) => {
    const d = document.createElement('div');
    d.textContent = c;
    Object.assign(d.style, { position: 'fixed', left: '50%', bottom: '14px', transform: 'translateX(-50%)', zIndex: 99999,
      background: 'rgba(2,6,23,.88)', color: '#f8fafc', padding: '10px 16px', borderRadius: '12px', font: '17px -apple-system, sans-serif' });
    document.body.appendChild(d);
  }, 'Receipt on HSK Chain Testnet explorer · LivermoreSettlementRegistry 0x0b1e…E2d6').catch(() => {});
  await sleep(5500);
});

await page.goto(BASE + '/demo/index.html?z=1.3');
await scene('outro', async () => page.evaluate(() =>
  window.titleCard(true, 'github.com/ochanhyeok/livermore · HSK testnet registry 0x0b1e10EfbB52cb5004023B59DcB3faF16ea1E2d6')));
await sleep(1200);

const video = page.video();
await ctx.close();
await browser.close();
fs.renameSync(await video.path(), OUT + 'raw.webm');
fs.writeFileSync(OUT + 'marks.json', JSON.stringify({ marks, payment }, null, 1));
console.log('payment', payment.id, payment.status, 'submitCalls', payment.submitCalls, 'registryTx', payment.registryTxHash);
app.kill();
process.exit(0);
