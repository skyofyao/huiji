// Exercise the shipped web archive module against native v3 fixtures.
import fs from 'node:fs/promises';
import path from 'node:path';
import { webcrypto, createHash } from 'node:crypto';
import { importMeeting, exportMeeting, readStoredZip, validateManifest, createStoredZip, subtitleText } from '../../web/dist/archive.js';
import { db } from '../../web/dist/storage.js';
globalThis.crypto ??= webcrypto;
const directory = path.resolve(process.argv[2] || 'qa-output/postprocess');
let assertions = 0;
const check = (condition, message) => { assertions++; if (!condition) throw Error(message); };
const digest = async blob => createHash('sha256').update(Buffer.from(await blob.arrayBuffer())).digest('hex');
const input = new Blob([await fs.readFile(path.join(directory, 'native-postprocess.zip'))]);
const files = await readStoredZip(input), raw = JSON.parse(await files.get('manifest.json').text());
const manifest = validateManifest(raw);
check(manifest.version === 3, 'native postprocessing uses v3');
check(manifest.slides.some(slide => slide.pptCrop) && manifest.recordings.some(recording => recording.enhancement) && manifest.transcripts.length > 0, 'fixture includes all three postprocessing features');
let operations;
db.batch = async value => { operations = value; };
const imported = await importMeeting(input);
const stored = new Map();
for (const operation of operations) { if (!stored.has(operation.store)) stored.set(operation.store, []); stored.get(operation.store).push(operation.value); }
for (let i = 0; i < manifest.slides.length; i++) if (manifest.slides[i].pptCrop) {
  const original = manifest.slides[i], current = stored.get('slides')[i];
  check(await digest(current.blob) === await digest(files.get(original.file)), 'original PPT unchanged');
  check(await digest(current.processedBlob) === await digest(files.get(original.pptCrop.file)), 'processed PPT byte-preserved');
  check(!('file' in current.pptCrop), 'derived filename regenerated after remapping');
  check(JSON.stringify(current.pptCrop.points) === JSON.stringify(original.pptCrop.points), 'PPT corners preserved');
}
for (let i = 0; i < manifest.recordings.length; i++) if (manifest.recordings[i].enhancement) {
  const original = manifest.recordings[i], current = stored.get('recordings')[i];
  check(await digest(current.enhancedBlob) === await digest(files.get(original.enhancement.file)), 'enhanced WAV byte-preserved');
  check(!('file' in current.enhancement), 'enhanced filename regenerated after remapping');
}
for (let i = 0; i < manifest.transcripts.length; i++) {
  const original = manifest.transcripts[i], current = stored.get('transcripts')[i];
  const recording = stored.get('recordings')[manifest.recordings.findIndex(value => value.id === original.recordingId)];
  check(current.recordingId === recording.id && current.recordingId !== original.recordingId, 'transcript recordingId remapped');
  check(current.status === 'complete' && !('orderId' in current) && !('queryCount' in current) && !('files' in current), 'transcript import excludes cloud jobs');
  for (const [type, file] of Object.entries(original.files)) check(await files.get(file).text() === subtitleText(original, type), `${type} matches native canonical text`);
}
db.get = async (store, id) => stored.get(store)?.find(value => value.id === id);
db.all = async store => stored.get(store) || [];
stored.get('transcripts').push({ ...stored.get('transcripts')[0], id: 'pending-cloud-job', status: 'processing', orderId: 'private-order', queryCount: 7, error: 'private-error' });
const exported = await exportMeeting(imported.meetingId);
await fs.writeFile(path.join(directory, 'native-via-web-postprocess.zip'), Buffer.from(await exported.blob.arrayBuffer()));
const returnedFiles = await readStoredZip(exported.blob), returned = validateManifest(JSON.parse(await returnedFiles.get('manifest.json').text()));
check(returned.transcripts.length === manifest.transcripts.length, 'pending jobs excluded from export');
check(!JSON.stringify(returned).includes('private-order') && !JSON.stringify(returned).includes('queryCount'), 'no cloud task state leaked');
const reader = await returnedFiles.get('index.html').text(), summary = await returnedFiles.get('summary.md').text();
check(reader.includes('仅包含已完成字幕') && summary.includes('待完成任务不随 ZIP 导出'), 'pending-job exclusion documented');
check(reader.includes('data-source-player') && reader.includes('data-player=') && reader.includes('已校正 PPT 页面'), 'reader supports audio versions, subtitle seeks and cropped PPT');
const rejectManifest = (mutate, label) => { const invalid = structuredClone(raw); mutate(invalid); try { validateManifest(invalid); } catch { check(true, label); return; } throw Error(`accepted ${label}`); };
rejectManifest(value => { value.version = 2; }, 'v2 cannot smuggle derived data');
rejectManifest(value => { value.version = 1; }, 'v1 cannot smuggle derived data');
rejectManifest(value => { value.slides.find(slide => slide.pptCrop).pptCrop.file = 'media/slides/wrong.ppt.jpg'; }, 'crop ID path mismatch');
rejectManifest(value => { value.slides.find(slide => slide.pptCrop).pptCrop.points = [0, 0, 1, 1, 0, 1, 1, 0]; }, 'crossed PPT corners');
rejectManifest(value => { value.recordings.find(recording => recording.enhancement).enhancement.file = '../enhanced.wav'; }, 'enhanced path traversal');
rejectManifest(value => { value.transcripts[0].recordingId = 'missing'; }, 'subtitle stale recording');
rejectManifest(value => { value.transcripts[0].status = 'processing'; }, 'pending transcript forbidden in archive');
rejectManifest(value => { value.transcripts[0].segments[0].endMs = value.transcripts[0].segments[0].startMs; }, 'zero-length cue');
const rejectFiles = async (mutate, label) => {
  const changed = new Map(files); await mutate(changed);
  const zip = await createStoredZip([...changed].map(([name, data]) => ({ name, data })));
  let writes = false; db.batch = async () => { writes = true; };
  try { await importMeeting(zip); } catch { check(!writes, `${label} rejected before DB mutation`); return; }
  throw Error(`accepted ${label}`);
};
await rejectFiles(value => { const file = manifest.transcripts[0].files.srt; value.set(file, 'changed words'); }, 'tampered subtitle text');
await rejectFiles(async value => { const file = manifest.recordings.find(recording => recording.enhancement).enhancement.file, bytes = new Uint8Array(await value.get(file).arrayBuffer()); bytes[24] ^= 1; value.set(file, new Blob([bytes])); }, 'changed enhanced sample rate');
await rejectFiles(async value => { const file = manifest.slides.find(slide => slide.pptCrop).pptCrop.file, blob = value.get(file); value.set(file, blob.slice(0, blob.size - 1)); }, 'truncated derived JPEG');
await fs.writeFile(path.join(directory, 'postprocess-web-results.json'), JSON.stringify({ assertions, result: 'passed' }, null, 2));
console.log(`PASS ${assertions} production web postprocessing assertions`);
