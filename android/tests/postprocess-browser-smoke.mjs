import fs from 'node:fs/promises';
import path from 'node:path';
import http from 'node:http';
import { createRequire } from 'node:module';
import { readStoredZip } from '../../web/dist/archive.js';
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.HUIJI_PLAYWRIGHT || 'playwright');
const output = path.resolve(process.argv[2] || 'qa-output/archive-v040');
const root = path.resolve(import.meta.dirname, '../../web/dist');
const fixture = await readStoredZip(new Blob([await fs.readFile(path.join(output, 'native-postprocess.zip'))]));
const webReader = await readStoredZip(new Blob([await fs.readFile(path.join(output, 'native-via-web-postprocess.zip'))]));
const types = { html: 'text/html;charset=utf-8', js: 'text/javascript;charset=utf-8', css: 'text/css', svg: 'image/svg+xml', jpg: 'image/jpeg', png: 'image/png', wav: 'audio/wav' };
const server = http.createServer(async (request, response) => {
  try {
    const pathname = new URL(request.url, 'http://localhost').pathname;
    if (pathname === '/blank') { response.writeHead(200, { 'Content-Type': 'text/html' }); return response.end('<!doctype html><title>migration setup</title>'); }
    let bytes, filename;
    if (pathname.startsWith('/native/')) { filename = decodeURIComponent(pathname.slice(8)); const blob = fixture.get(filename); if (!blob) throw Error('missing'); bytes = Buffer.from(await blob.arrayBuffer()); }
    else if (pathname.startsWith('/reader/')) { filename = decodeURIComponent(pathname.slice(8)); const blob = webReader.get(filename); if (!blob) throw Error('missing'); bytes = Buffer.from(await blob.arrayBuffer()); }
    else { filename = pathname === '/' ? 'index.html' : decodeURIComponent(pathname.slice(1)); const target = path.resolve(root, filename); if (!target.startsWith(root + path.sep)) throw Error('path'); bytes = await fs.readFile(target); }
    response.writeHead(200, { 'Content-Type': types[path.extname(filename).slice(1)] || 'application/octet-stream', 'Cache-Control': 'no-cache' }); response.end(bytes);
  } catch { response.writeHead(404); response.end(); }
});
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
const origin = `http://127.0.0.1:${server.address().port}`;
let checks = 0;
const check = (value, label) => { checks++; if (!value) throw Error(label); };
let browser;
try {
  browser = await chromium.launch({ channel: process.env.HUIJI_BROWSER_CHANNEL || undefined, headless: true, args: ['--autoplay-policy=no-user-gesture-required'] });
  const context = await browser.newContext({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block' }), page = await context.newPage(), errors = [];
  context.setDefaultTimeout(12000);
  page.on('pageerror', error => errors.push(error.message));
  await page.goto(origin + '/blank');
  await page.evaluate(() => new Promise((resolve, reject) => {
    const request = indexedDB.open('meeting-capture-v1', 2);
    request.onupgradeneeded = () => { for (const name of ['meetings', 'talks', 'slides', 'recordings', 'videos', 'chunks', 'marks']) request.result.createObjectStore(name, { keyPath: 'id' }); };
    request.onerror = () => reject(request.error);
    request.onsuccess = () => {
      const connection = request.result, transaction = connection.transaction(['meetings', 'talks'], 'readwrite');
      transaction.objectStore('meetings').put({ id: 'old-meeting', title: '升级前的会议', date: '2026-10-17', location: '', createdAt: 1000, updatedAt: 1000 });
      transaction.objectStore('talks').put({ id: 'old-talk', meetingId: 'old-meeting', title: '旧报告', speaker: '', tags: '', notes: '旧笔记必须保留', createdAt: 1000 });
      transaction.oncomplete = () => { connection.close(); resolve(); }; transaction.onerror = () => reject(transaction.error);
    };
  }));
  await page.goto(origin + '/');
  await page.waitForFunction(() => document.querySelector('#meeting-title').textContent === '升级前的会议');
  const migration = await page.evaluate(async () => {
    const { db } = await import('./storage.js');
    const version = await new Promise((resolve, reject) => { const request = indexedDB.open('meeting-capture-v1'); request.onsuccess = () => { const connection = request.result; resolve(connection.version); connection.close(); }; request.onerror = () => reject(request.error); });
    return { version, notes: (await db.get('talks', 'old-talk')).notes, transcripts: await db.all('transcripts') };
  });
  check(migration.version === 3 && migration.transcripts.length === 0, 'real IndexedDB 2→3 creates transcripts');
  check(migration.notes === '旧笔记必须保留', 'real database migration preserves old notes');
  await page.locator('#backup-input').setInputFiles(path.join(output, 'native-postprocess.zip'));
  await page.waitForFunction(() => document.querySelector('#meeting-title').textContent === '后处理往返' && !document.querySelector('#busy-dialog').open);
  await page.locator('[data-view="library"]:visible').first().click();
  check(await page.locator('[data-audio-version]').count() === 2, 'web has original/enhanced audio controls');
  check(await page.locator('.transcript-panel').count() === 1, 'web displays imported complete transcript');
  const photo = await page.locator('#slide-grid img').evaluate(async image => { await image.decode(); return { width: image.naturalWidth, rotation: image.style.transform }; });
  check(photo.width > 0 && photo.rotation === 'rotate(90deg)', 'cropped JPEG decodes and uses rotation minus baseRotation');
  await page.locator('[data-audio-version][data-version="enhanced"]').click();
  await page.waitForFunction(() => document.querySelector('[data-audio]')?.dataset.variant === 'enhanced' && document.querySelector('[data-audio]').readyState >= 1);
  check(await page.locator('[data-audio]').evaluate(audio => audio.duration === 2), 'enhanced WAV loads with original duration');
  await page.locator('.transcript-panel summary').click();
  await page.locator('[data-subtitle-play]').nth(1).click();
  await page.waitForFunction(() => document.querySelector('[data-audio]').currentTime >= 1);
  check(await page.locator('[data-audio]').evaluate(audio => audio.dataset.variant === 'enhanced'), 'subtitle seek retains selected enhanced version');
  await page.locator('[data-audio]').evaluate(audio => audio.pause());
  await page.locator('[data-audio-version][data-version="original"]').click();
  await page.waitForFunction(() => document.querySelector('[data-audio]').dataset.variant === 'original' && document.querySelector('[data-audio]').readyState >= 1);
  await page.locator('[data-audio]').evaluate(audio => audio.pause());
  const state = await page.evaluate(async () => { const { db } = await import('./storage.js'); return { old: (await db.get('talks', 'old-talk')).notes, overflow: document.documentElement.scrollWidth > innerWidth }; });
  check(state.old === '旧笔记必须保留', 'real v3 import leaves old notes intact');
  check(!state.overflow, '390px postprocessing UI does not overflow');
  await page.screenshot({ path: path.join(output, 'postprocess-web-mobile.png'), fullPage: false });
  const reader = await context.newPage(); reader.on('pageerror', error => errors.push(error.message));
  await reader.goto(origin + '/reader/index.html');
  check(await reader.locator('select[data-source-player]').count() === 1, 'offline reader provides original/enhanced selector');
  check(await reader.locator('.photo img').evaluate(async image => { await image.decode(); return image.style.transform === 'rotate(90deg)' && image.naturalWidth > 0; }), 'offline reader crop display rotation correct');
  await reader.locator('.transcript summary').click();
  await reader.locator('.transcript button[data-player]').nth(1).click();
  try { await reader.waitForFunction(() => document.querySelector('audio').currentTime >= 1, null, { timeout: 8000 }); } catch (error) { console.log(await reader.evaluate(() => ({ audio: [...document.querySelectorAll('audio')].map(a => ({ src: a.src, ready: a.readyState, time: a.currentTime, error: a.error?.message })), buttons: [...document.querySelectorAll('.transcript button')].map(b => b.dataset), message: document.querySelector('#message').textContent })), errors); throw error; }
  check(await reader.locator('audio').evaluate(audio => audio.readyState >= 1), 'offline transcript click loads and seeks real WAV');
  await reader.locator('audio').evaluate(audio => audio.pause());
  await reader.locator('select[data-source-player]').selectOption({ index: 1 });
  await reader.waitForFunction(() => document.querySelector('audio').readyState >= 1 && document.querySelector('audio').getAttribute('src').includes('.enhanced.wav'));
  check(await reader.locator('audio').evaluate(audio => audio.duration === 2), 'offline reader loads enhanced WAV');
  const native = await context.newPage(); native.on('pageerror', error => errors.push(error.message));
  await native.goto(origin + '/native/index.html');
  check(await native.locator('img').first().evaluate(async image => { await image.decode(); return image.style.transform === 'rotate(90deg)' && image.naturalWidth > 0; }), 'native exported reader crop decodes with correct rotation');
  await native.locator('button[data-source][data-src$=".enhanced.wav"]').click();
  await native.waitForFunction(() => document.querySelector('audio').readyState >= 1 && document.querySelector('audio').getAttribute('src').includes('.enhanced.wav'));
  check(await native.locator('audio').evaluate(audio => audio.duration === 2), 'native exported reader switches to enhanced WAV');
  await native.locator('button[data-player][data-time="0.1"]').click();
  await native.waitForFunction(() => document.querySelector('audio').currentTime >= .1);
  check(await native.locator('audio').evaluate(audio => audio.readyState >= 1), 'native exported reader subtitle click seeks audio');
  await native.locator('audio').evaluate(audio => audio.pause());
  check(errors.length === 0, 'no uncaught browser errors');
  await fs.writeFile(path.join(output, 'postprocess-browser-results.json'), JSON.stringify({ result: 'passed', assertions: checks, errors }, null, 2));
  console.log(`PASS ${checks} real browser migration/postprocessing assertions`);
  await context.close();
} finally { await browser?.close(); await new Promise(resolve => server.close(resolve)); }
