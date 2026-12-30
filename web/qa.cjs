const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const BASE = process.env.QA_BASE || 'http://127.0.0.1:8788/';
const CAMERA_SMOKE = process.env.QA_CAMERA_SMOKE === '1';
const OUT = path.join(__dirname, 'qa-output');
const results = [];
const browserErrors = [];
let mediaEvents = [];
let browser;
let context;
let page;
let original;
let backup;
const earlyDraft = '未点保存的总结草稿：拍照与整理备注后仍应保留。';
const finalDraft = '主要结论：改进控制器可降低振荡。\n待办：复现图 3；联系报告人。\n未点击保存：导出前的总结草稿。';
async function step(name, fn) {
  const start = Date.now();
  try {
    const evidence = await fn();
    results.push({ name, status: 'passed', milliseconds: Date.now() - start, evidence });
    console.log(`PASS ${name}${evidence ? ': ' + JSON.stringify(evidence) : ''}`);
    return true;
  } catch (error) {
    results.push({ name, status: 'failed', milliseconds: Date.now() - start, error: error.stack });
    console.log(`FAIL ${name}: ${error.message}`);
    await page?.screenshot({ path: path.join(OUT, `failure-${results.length}.png`), fullPage: true }).catch(() => {});
    return false;
  }
}
async function snapshot() {
  return page.evaluate(async () => {
    const { db } = await import('./storage.js');
    const { recordingBlob } = await import('./archive.js');
    const data = {};
    const hash = async blob => Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', await blob.arrayBuffer())), b => b.toString(16).padStart(2, '0')).join('');
    for (const store of ['meetings', 'talks', 'slides', 'recordings', 'marks', 'chunks']) data[store] = await db.all(store);
    for (const slide of data.slides) { slide.hash = await hash(slide.blob); slide.size = slide.blob.size; delete slide.blob; }
    for (const recording of data.recordings) { const blob = await recordingBlob(recording.id); recording.hash = await hash(blob); recording.size = blob.size; }
    for (const chunk of data.chunks) { chunk.size = chunk.blob.size; delete chunk.blob; }
    return data;
  });
}
async function dbWait(expression, argument) {
  const deadline = Date.now() + 15000;
  while (Date.now() < deadline) {
    const ready = await page.evaluate(async ({ expression, argument }) => {
      const { db } = await import('./storage.js');
      return await new Function('db', 'argument', `return (async()=>{${expression}})()`)(db, argument);
    }, { expression, argument });
    if (ready === true) return;
    await page.waitForTimeout(50);
  }
  throw new Error(`Timed out waiting for committed database state: ${expression}`);
}
async function overflow() {
  return page.evaluate(() => ({ viewport: innerWidth, document: document.documentElement.scrollWidth, body: document.body.scrollWidth, offenders: [...document.querySelectorAll('body *')].filter(el => { const r = el.getBoundingClientRect(); const s = getComputedStyle(el); return s.display !== 'none' && s.position !== 'fixed' && r.width && (r.left < -1 || r.right > innerWidth + 1); }).slice(0, 12).map(el => `${el.tagName}.${el.className}`) }));
}
async function submitEntity() {
  await page.locator('#entity-form button[type=submit]').click();
  await page.waitForFunction(() => !document.querySelector('#form-dialog').open);
}
async function library() { await page.locator('#nav [data-view=library]').click(); }
async function capture() { await page.locator('#nav [data-view=capture]').click(); }
async function openSlide(id) { await library(); await page.locator(`#slide-grid [data-slide="${id}"]`).click(); }
async function closeSlide() { await page.locator('#slide-dialog [data-close]').click(); }
async function cameraShot() {
  await page.locator('#open-camera').click();
  await page.waitForFunction(() => !document.querySelector('#shutter').disabled, null, { timeout: 15000 });
  await page.waitForFunction(() => document.querySelector('#camera-video').readyState >= 2, null, { timeout: 15000 });
  await page.waitForTimeout(500);
  await page.locator('#shutter').click();
  await page.waitForFunction(() => document.querySelector('#camera-count').textContent.includes('已保存 1 页'));
  await page.locator('#close-camera').click();
}

(async () => {
  await fs.mkdir(OUT, { recursive: true });
  const cameraFixture = path.join(OUT, 'fake-camera.y4m');
  const frame = Buffer.alloc(640 * 360 * 3 / 2, 128);
  for (let row = 0; row < 360; row++) for (let column = 0; column < 640; column++) frame[row * 640 + column] = column > 50 && column < 590 && row > 50 && row < 300 ? (row < 90 ? 190 : 235) : 110;
  await fs.writeFile(cameraFixture, Buffer.concat([Buffer.from('YUV4MPEG2 W640 H360 F30:1 Ip A0:0 C420\n'), ...Array.from({ length: 30 }, () => [Buffer.from('FRAME\n'), frame]).flat()]));
  browser = await chromium.launch({ ...(process.env.QA_BROWSER_CHANNEL ? { channel: process.env.QA_BROWSER_CHANNEL } : {}), headless: true, args: ['--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream', `--use-file-for-fake-video-capture=${cameraFixture}`, '--autoplay-policy=no-user-gesture-required'] });
  context = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1, isMobile: true, hasTouch: true, acceptDownloads: true, timezoneId: 'Asia/Shanghai', locale: 'zh-CN', permissions: ['camera', 'microphone'] });
  context.setDefaultTimeout(15000);
  await context.addInitScript(() => {
    window.__qaMediaEvents = [];
    if (!navigator.mediaDevices?.getUserMedia) return;
    const native = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.getUserMedia = async constraints => {
      const event = { constraints, at: performance.now() }; window.__qaMediaEvents.push(event);
      try { const stream = await native(constraints); event.status = 'success'; event.settings = stream.getTracks().map(track => track.getSettings()); return stream; }
      catch (error) { event.status = 'error'; event.name = error.name; event.message = error.message; throw error; }
    };
  });
  page = await context.newPage();
  page.on('pageerror', error => browserErrors.push(error.message));
  page.on('console', message => { if (message.type() === 'error') browserErrors.push(message.text()); });
  page.on('dialog', dialog => dialog.accept());
  await page.goto(BASE, { waitUntil: 'networkidle' });
  await page.waitForFunction(() => document.querySelector('#offline-ready').textContent.includes('离线使用') || !document.querySelector('#fatal').hidden);
  assert.equal(await page.locator('#fatal').isVisible(), false, 'App failed initialization');

  if (CAMERA_SMOKE) {
    await step('Latest camera patch: three open/shoot/close cycles during recording, pause and resume', async () => {
      await page.locator('[data-action=new-meeting]').last().click(); await page.locator('#field-title').fill('相机首帧回归 QA'); await submitEntity();
      await page.locator('#top-record').click(); await page.waitForFunction(() => document.querySelector('#rec-badge').textContent === '正在录音');
      await cameraShot(); await page.locator('#rec-pause').click(); await page.waitForFunction(() => document.querySelector('#rec-badge').textContent === '已暂停');
      await cameraShot(); await page.locator('#rec-pause').click(); await page.waitForFunction(() => document.querySelector('#rec-badge').textContent === '正在录音');
      await cameraShot(); await page.locator('#rec-stop').click(); await page.waitForFunction(() => document.querySelector('#rec-badge').textContent === '未录音');
      const data = await snapshot(); assert.equal(data.slides.length, 3); assert.equal(data.slides.filter(s => s.recordingId).length, 2); assert.equal(data.slides.filter(s => s.recordingId === null).length, 1); assert.ok(data.slides.every(s => s.size > 2000)); assert.equal(data.recordings[0].status, 'complete');
      mediaEvents = await page.evaluate(() => window.__qaMediaEvents); assert.equal(mediaEvents.filter(e => e.status === 'error').length, 0); assert.equal(mediaEvents.filter(e => e.constraints.video).length, 3);
      const sizes = await overflow(); assert.ok(sizes.document <= 390, JSON.stringify(sizes)); await page.screenshot({ path: path.join(OUT, '09-camera-patch-smoke.png'), fullPage: true });
      return { photoSizes: data.slides.map(s => s.size), alignedPhotos: 2, pausedUnalignedPhotos: 1, recordingDurationMs: data.recordings[0].durationMs, mediaRequests: mediaEvents.map(e => ({ status: e.status, video: !!e.constraints.video, name: e.name, message: e.message })), layout: sizes };
    });
    await step('Camera smoke has no unexpected browser exceptions', async () => { assert.deepEqual(browserErrors, []); });
    return;
  }

  await step('390px mobile initial layout', async () => {
    const sizes = await overflow(); assert.ok(sizes.document <= sizes.viewport, JSON.stringify(sizes));
    await page.screenshot({ path: path.join(OUT, '01-mobile-empty.png'), fullPage: true }); return sizes;
  });
  const created = await step('Create meeting and edit report', async () => {
    await page.locator('[data-action=new-meeting]').last().click();
    await page.locator('#field-title').fill('2026 学术会议 QA'); await page.locator('#field-date').fill('2026-10-17'); await page.locator('#field-location').fill('上海 · A 分会场'); await submitEntity();
    await page.locator('[data-action=edit-talk]').click(); await page.locator('#field-title').fill('无人系统与智能控制'); await page.locator('#field-speaker').fill('张老师 / 测试大学'); await page.locator('#field-tags').fill('控制, AI'); await submitEntity();
    const data = await snapshot(); assert.equal(data.meetings.length, 1); assert.equal(data.talks.length, 1); assert.equal(data.talks[0].title, '无人系统与智能控制'); return { meetingId: data.meetings[0].id, talkId: data.talks[0].id };
  });
  if (!created) throw new Error('Setup failed');

  const fixtureUrls = await page.evaluate(() => [1, 2, 3].map((number) => {
    const canvas = document.createElement('canvas'); canvas.width = 1280; canvas.height = 720;
    const c = canvas.getContext('2d'); c.fillStyle = ['#eaf2ed', '#f3ead3', '#e4e9f2'][number - 1]; c.fillRect(0, 0, 1280, 720); c.fillStyle = '#234e43'; c.font = 'bold 58px sans-serif'; c.fillText(`Conference Slide ${number}`, 90, 130); c.font = '32px sans-serif'; c.fillText('A reproducible test image', 90, 200); for (let i = 0; i < 6; i++) c.fillRect(100 + i * 150, 500 - i * 45, 70, 100 + i * 45); return canvas.toDataURL('image/png');
  }));
  await step('Batch gallery import preserves originals and remains unaligned', async () => {
    await page.locator('#album-input').setInputFiles(fixtureUrls.map((url, index) => ({ name: `slide-${index + 1}.png`, mimeType: 'image/png', buffer: Buffer.from(url.split(',')[1], 'base64') })));
    await dbWait('return (await db.all("slides")).length === 3;');
    const data = await snapshot(); assert.equal(data.slides.length, 3); assert.ok(data.slides.every(s => s.source === 'gallery' && s.recordingId === null && s.audioOffsetMs === null)); return { count: data.slides.length, sizes: data.slides.map(s => s.size) };
  });
  const gallery = (await snapshot()).slides.sort((a, b) => a.order - b.order);
  await step('Edit slide note, importance/question, rotation and order', async () => {
    await library(); await page.locator('#report-notes').fill(earlyDraft);
    await openSlide(gallery[1].id); await page.locator('#slide-note').fill('核心结论：闭环稳定性 <script>不可执行</script>'); await page.locator('#slide-important').check(); await page.locator('#slide-question').check(); await page.locator('#rotate-slide').click();
    await page.waitForFunction(() => document.querySelector('#slide-dialog').open && document.querySelector('#slide-dialog .detail-image img')?.style.transform === 'rotate(90deg)');
    assert.equal(await page.locator('#slide-note').inputValue(), '核心结论：闭环稳定性 <script>不可执行</script>'); await page.locator('#move-up').click();
    await page.waitForFunction(() => document.querySelector('#slide-dialog-title').textContent.includes('01'));
    await page.locator('#slide-form button[type=submit]').click(); await page.waitForFunction(() => !document.querySelector('#slide-dialog').open);
    assert.equal(await page.locator('#report-notes').inputValue(), earlyDraft, 'Unsaved report notes must survive slide edits');
    const slide = (await snapshot()).slides.find(s => s.id === gallery[1].id); assert.equal(slide.rotation, 90); assert.equal(slide.important, true); assert.equal(slide.question, true); assert.equal(slide.order, 1); assert.equal(slide.hash, gallery[1].hash); return { order: slide.order, rotation: slide.rotation, originalHash: slide.hash };
  });

  await step('Fake-device live recording, camera shutter automatic audio timestamp and quick note', async () => {
    await capture(); await page.locator('#top-record').click(); await page.waitForFunction(() => document.querySelector('#rec-badge').textContent === '正在录音');
    await page.waitForTimeout(5600); await cameraShot();
    await page.locator('#quick-text').fill('问题：模型能否在边缘设备运行？'); await page.locator('input[name=kind][value=question]').check(); await page.locator('#quick-form button[type=submit]').click(); await dbWait('return (await db.all("marks")).length === 1;');
    assert.equal(await page.locator('#report-notes').inputValue(), earlyDraft, 'Unsaved report notes must survive camera capture');
    const sizes = await overflow(); assert.ok(sizes.document <= 390, JSON.stringify(sizes));
    const data = await snapshot(); const camera = data.slides.find(s => s.source === 'camera'); assert.ok(camera); assert.ok(camera.audioOffsetMs >= 1000); assert.equal(camera.recordingId, data.recordings[0].id); assert.equal(data.marks[0].recordingId, data.recordings[0].id); return { cameraOffsetMs: camera.audioOffsetMs, cameraBytes: camera.size, markOffsetMs: data.marks[0].audioOffsetMs };
  });
  await step('Pause excludes wall time and paused camera is unaligned, then resume and finish', async () => {
    await page.locator('#rec-pause').click(); await page.waitForFunction(() => document.querySelector('#rec-badge').textContent === '已暂停');
    const paused = await page.locator('#rec-time').textContent(); await page.waitForTimeout(2000); assert.equal(await page.locator('#rec-time').textContent(), paused);
    await cameraShot();
    const cameras = (await snapshot()).slides.filter(s => s.source === 'camera').sort((a, b) => a.order - b.order); assert.equal(cameras[1].recordingId, null); assert.equal(cameras[1].audioOffsetMs, null);
    await page.locator('#rec-pause').click(); await page.waitForFunction(() => document.querySelector('#rec-badge').textContent === '正在录音'); await page.waitForTimeout(1300); await page.locator('#rec-stop').click(); await page.waitForFunction(() => document.querySelector('#rec-badge').textContent === '未录音');
    const data = await snapshot(); assert.equal(data.recordings[0].status, 'complete'); assert.ok(data.recordings[0].size > 1000); assert.ok(data.recordings[0].chunkCount >= 2); return { durationMs: data.recordings[0].durationMs, chunkCount: data.recordings[0].chunkCount, audioBytes: data.recordings[0].size, pausedCamera: 'unaligned' };
  });
  await step('Page-linked audio playback', async () => {
    const camera = (await snapshot()).slides.find(s => s.source === 'camera' && s.recordingId); await openSlide(camera.id); await page.locator('#slide-note').fill('通过回听按钮自动保存的备注'); await page.locator('#slide-play').click();
    await dbWait('return (await db.get("slides", argument)).note === "通过回听按钮自动保存的备注";', camera.id);
    const expected = Math.max(0, camera.audioOffsetMs / 1000 - 5);
    await page.waitForFunction(expected => { const a = document.querySelector('audio[data-audio]'); return a && !a.hidden && !a.paused && a.readyState >= 2 && a.currentTime >= expected + 0.05 && a.currentTime < expected + 3; }, expected, { timeout: 15000 });
    const evidence = await page.locator('audio[data-audio]').evaluate(a => ({ currentTime: a.currentTime, duration: Number.isFinite(a.duration) ? a.duration : String(a.duration), paused: a.paused, readyState: a.readyState }));
    await page.locator('audio[data-audio]').evaluate(a => a.pause()); return evidence;
  });
  await step('Save report notes, create another report and switch back', async () => {
    await library(); await page.locator('#report-notes').fill('主要结论：改进控制器可降低振荡。\n待办：复现图 3；联系报告人。'); await page.locator('#save-report-notes').click(); await dbWait('return (await db.all("talks"))[0].notes.includes("复现图 3");');
    const first = (await snapshot()).talks[0]; await page.locator('[data-action=new-talk]').click(); await page.locator('#field-title').fill('第二场：机器人导航'); await page.locator('#field-speaker').fill('李老师'); await submitEntity();
    assert.equal((await snapshot()).talks.length, 2); await page.locator('#talk-select').selectOption(first.id); await page.waitForFunction(() => document.querySelector('#report-notes').value.includes('复现图 3')); return { talkCount: 2, notesPreserved: true };
  });

  await step('390px populated layouts and slide dialog do not overflow', async () => {
    await capture(); let sizes = await overflow(); assert.ok(sizes.document <= 390, JSON.stringify(sizes)); await page.screenshot({ path: path.join(OUT, '02-mobile-capture.png'), fullPage: true });
    await library(); sizes = await overflow(); assert.ok(sizes.document <= 390, JSON.stringify(sizes)); await page.screenshot({ path: path.join(OUT, '03-mobile-library.png'), fullPage: true });
    await openSlide(gallery[1].id); sizes = await overflow(); assert.ok(sizes.document <= 390, JSON.stringify(sizes)); await page.screenshot({ path: path.join(OUT, '04-mobile-slide.png'), fullPage: true }); await closeSlide(); return sizes;
  });
  await step('Export ZIP via UI download, validate independent reader metadata', async () => {
    await library(); await page.locator('#report-notes').fill(finalDraft); await openSlide(gallery[0].id); await page.locator('#slide-note').fill('验证总结草稿保留的页备注'); await page.locator('#slide-form button[type=submit]').click(); await page.waitForFunction(() => !document.querySelector('#slide-dialog').open); assert.equal(await page.locator('#report-notes').inputValue(), finalDraft);
    const downloadEvent = page.waitForEvent('download'); await page.locator('.topbar [data-action=export]').click(); const download = await downloadEvent;
    backup = path.join(OUT, 'meeting-backup.zip'); await download.saveAs(backup); assert.equal(await download.failure(), null);
    original = await snapshot(); assert.equal(original.talks.find(t => t.title === '无人系统与智能控制').notes, finalDraft, 'Export must commit unsaved report notes');
    const archive = await import(pathToFileURL(path.join(__dirname, 'dist', 'archive.js')).href); const files = await archive.readStoredZip(new Blob([await fs.readFile(backup)])); const manifest = JSON.parse(await files.get('manifest.json').text());
    assert.equal(manifest.slides.length, 5); assert.equal(manifest.talks.length, 2); assert.equal(manifest.recordings.length, 1); assert.equal(manifest.marks.length, 1); assert.ok((await files.get('index.html').text()).includes('未自动对齐录音')); assert.ok((await files.get('index.html').text()).includes('&lt;script&gt;不可执行&lt;/script&gt;'));
    assert.equal(manifest.talks.find(t => t.title === '无人系统与智能控制').notes, finalDraft);
    for (const [name, blob] of files) { const target = path.join(OUT, 'reader', name); await fs.mkdir(path.dirname(target), { recursive: true }); await fs.writeFile(target, new Uint8Array(await blob.arrayBuffer())); }
    return { bytes: (await fs.stat(backup)).size, entries: files.size, manifestSlides: manifest.slides.length };
  });
  await step('Restore ZIP creates new IDs and preserves all photo/audio bytes and notes', async () => {
    await page.locator('#backup-input').setInputFiles(backup); await dbWait('return (await db.all("meetings")).length === 2;'); await page.waitForFunction(() => !document.querySelector('#busy-dialog').open);
    const restored = await snapshot(); const importedMeeting = restored.meetings.find(m => m.id !== original.meetings[0].id); assert.ok(importedMeeting); const importedSlides = restored.slides.filter(s => s.meetingId === importedMeeting.id); assert.equal(importedSlides.length, original.slides.length);
    for (const s of original.slides) { const copy = importedSlides.find(c => c.filename === s.filename); assert.ok(copy); assert.notEqual(copy.id, s.id); for (const field of ['note', 'important', 'question', 'order', 'rotation', 'source', 'hash', 'audioOffsetMs']) assert.deepEqual(copy[field], s[field], `${s.filename} ${field}`); if (s.recordingId) assert.notEqual(copy.recordingId, s.recordingId); }
    const importedAudio = restored.recordings.find(r => r.meetingId === importedMeeting.id); assert.equal(importedAudio.hash, original.recordings[0].hash); assert.equal(importedAudio.durationMs, original.recordings[0].durationMs); assert.equal(importedAudio.chunkCount, 1); assert.equal(restored.talks.find(t => t.meetingId === importedMeeting.id && t.title === original.talks[0].title).notes, original.talks[0].notes);
    return { originalMeetingId: original.meetings[0].id, restoredMeetingId: importedMeeting.id, exactPhotoHashes: importedSlides.length, exactAudioHash: importedAudio.hash };
  });
  await step('Second tab is locked and cannot mutate shared storage', async () => {
    const second = await context.newPage(); await second.goto(BASE); await second.locator('#fatal').waitFor({ state: 'visible' }); const warning = await second.locator('#fatal').textContent(); assert.ok(warning.includes('另一个标签页')); assert.equal(await second.locator('#rec-start').isDisabled(), true); await second.close(); return warning;
  });
  await step('Offline reload retains meetings, photos, recordings and notes', async () => {
    await page.evaluate(async () => { await navigator.serviceWorker.ready; }); await context.setOffline(true); await page.reload({ waitUntil: 'domcontentloaded' }); await page.waitForFunction(() => document.querySelector('#stat-slides').textContent === '5'); assert.equal(await page.locator('#fatal').isVisible(), false);
    const offline = await snapshot(); assert.equal(offline.meetings.length, 2); assert.equal(offline.slides.length, 10); assert.equal(offline.recordings.length, 2); assert.equal(offline.recordings[1].hash, original.recordings[0].hash); await library(); await page.screenshot({ path: path.join(OUT, '05-mobile-offline.png'), fullPage: true }); await context.setOffline(false); return { meetings: offline.meetings.length, photos: offline.slides.length, recordings: offline.recordings.length };
  });
  await step('1440px desktop capture/library do not overflow', async () => {
    await page.setViewportSize({ width: 1440, height: 1000 }); await capture(); let sizes = await overflow(); assert.ok(sizes.document <= 1440, JSON.stringify(sizes)); await page.screenshot({ path: path.join(OUT, '06-desktop-capture.png'), fullPage: true }); await library(); sizes = await overflow(); assert.ok(sizes.document <= 1440, JSON.stringify(sizes)); await page.screenshot({ path: path.join(OUT, '07-desktop-library.png'), fullPage: true }); return sizes;
  });
  await step('Exported reader opens without app/server and plays linked audio', async () => {
    const reader = await context.newPage(); await reader.goto(pathToFileURL(path.join(OUT, 'reader', 'index.html')).href); await reader.waitForFunction(() => [...document.images].every(i => i.complete && i.naturalWidth > 0)); assert.equal(await reader.locator('article.slide').count(), 5); await reader.locator('button.seek').first().click(); await reader.waitForFunction(() => { const a = document.querySelector('audio'); return a && !a.paused && a.currentTime > 0; }, null, { timeout: 15000 });
    await reader.screenshot({ path: path.join(OUT, '08-offline-reader.png'), fullPage: true }); const evidence = await reader.locator('audio').evaluate(a => ({ currentTime: a.currentTime, paused: a.paused, readyState: a.readyState })); await reader.close(); return evidence;
  });
  await step('No unexpected browser exceptions', async () => { assert.deepEqual(browserErrors, []); return browserErrors; });
})().catch(error => { results.push({ name: 'Fatal test runner error', status: 'failed', error: error.stack }); console.error(error); process.exitCode = 1; }).finally(async () => {
  await fs.mkdir(OUT, { recursive: true }); await fs.writeFile(path.join(OUT, CAMERA_SMOKE ? 'camera-results.json' : 'results.json'), JSON.stringify({ at: new Date().toISOString(), base: BASE, browserErrors, mediaEvents, results }, null, 2));
  await context?.close(); await browser?.close(); const failures = results.filter(r => r.status === 'failed'); console.log(`RESULT ${results.length - failures.length} passed, ${failures.length} failed`); if (failures.length) process.exitCode = 1;
});
