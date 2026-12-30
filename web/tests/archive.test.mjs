import test from 'node:test';
import assert from 'node:assert/strict';
import {
  createStoredZip, readStoredZip, crc32, validateManifest,
  renderReader, renderSummary, subtitleText,
} from '../dist/archive.js';

const at = '2026-01-01T08:00:00.000Z';
function fixture() {
  return {
    format: 'meeting-capture', version: 3,
    meeting: { id: 'meeting-1', title: '合成测试会议', date: '2026-01-01', location: '测试会场', createdAt: at, updatedAt: at },
    talks: [{ id: 'talk-1', meetingId: 'meeting-1', title: '合成测试报告', speaker: '测试讲者', tags: '', notes: '', createdAt: at }],
    recordings: [], slides: [], videos: [], marks: [], transcripts: [],
  };
}
function slide() {
  return { id: 'slide-1', meetingId: 'meeting-1', talkId: 'talk-1', createdAt: at, capturedAt: null,
    filename: '测试图片.png', mime: 'image/png', note: '<script>synthetic</script>', important: false, question: false,
    order: 0, rotation: 0, recordingId: null, audioOffsetMs: null, source: 'gallery', file: 'media/slides/736c6964652d31.png' };
}

test('ZIP round trip preserves binary bytes, UTF-8 text and empty files', async () => {
  const bytes = Uint8Array.from([0, 1, 127, 128, 254, 255]);
  const zip = await createStoredZip([
    { name: 'manifest.json', data: JSON.stringify(fixture()) },
    { name: 'media/slides/fixture.png', data: new Blob([bytes]) },
    { name: 'summary.md', data: '合成测试会议\n' },
    { name: 'empty.txt', data: '' },
  ]);
  const files = await readStoredZip(zip);
  assert.equal(files.size, 4);
  assert.deepEqual(new Uint8Array(await files.get('media/slides/fixture.png').arrayBuffer()), bytes);
  assert.equal(await files.get('summary.md').text(), '合成测试会议\n');
  assert.equal(files.get('empty.txt').size, 0);
  assert.equal(JSON.parse(await files.get('manifest.json').text()).meeting.id, 'meeting-1');
});

test('CRC is standard and payload damage is rejected', async () => {
  assert.equal(await crc32(new Blob(['123456789'])), 0xcbf43926);
  const zip = await createStoredZip([{ name: 'sample.txt', data: 'original sample bytes' }]);
  const bytes = new Uint8Array(await zip.arrayBuffer());
  bytes[30 + 'sample.txt'.length] ^= 1;
  await assert.rejects(readStoredZip(new Blob([bytes])), /校验失败/);
});

test('ZIP rejects duplicate, absolute and traversal names', async () => {
  await assert.rejects(createStoredZip([{ name: 'same.txt', data: '' }, { name: 'same.txt', data: '' }]), /重复/);
  for (const name of ['../outside.txt', '/outside.txt', 'media/../../outside.txt', 'C:/outside.txt', 'media\\outside.txt']) {
    await assert.rejects(createStoredZip([{ name, data: 'synthetic' }]));
  }
});

test('Truncated and central-directory-modified archives are rejected', async () => {
  const zip = await createStoredZip([{ name: 'sample.txt', data: 'synthetic' }]);
  await assert.rejects(readStoredZip(zip.slice(0, zip.size - 1)));
  const bytes = new Uint8Array(await zip.arrayBuffer());
  const end = new DataView(bytes.buffer, bytes.length - 22);
  end.setUint32(16, end.getUint32(16, true) + 1, true);
  await assert.rejects(readStoredZip(new Blob([bytes])), /目录损坏/);
});

test('Manifest preserves unassociated photo without guessing a recording', () => {
  const raw = fixture(); raw.slides.push(slide());
  const normalized = validateManifest(raw);
  assert.equal(normalized.slides[0].recordingId, null);
  assert.equal(normalized.slides[0].audioOffsetMs, null);
  assert.equal(normalized.slides[0].capturedAt, null);
  assert.notEqual(normalized.slides[0], raw.slides[0]);
});

test('Manifest rejects cross-meeting/report references, duplicate IDs and mismatched paths', () => {
  let raw = fixture(); raw.slides.push({ ...slide(), meetingId: 'another-meeting' });
  assert.throws(() => validateManifest(raw), /其他会议/);
  raw = fixture(); raw.slides.push({ ...slide(), talkId: 'missing-report' });
  assert.throws(() => validateManifest(raw), /不存在的报告/);
  raw = fixture(); raw.slides.push({ ...slide(), id: 'talk-1' });
  assert.throws(() => validateManifest(raw), /重复记录 ID/);
  raw = fixture(); raw.slides.push({ ...slide(), file: 'media/slides/another.png' });
  assert.throws(() => validateManifest(raw), /路径与记录 ID 不匹配/);
  raw = fixture(); raw.slides.push({ ...slide(), audioOffsetMs: 200 });
  assert.throws(() => validateManifest(raw), /没有录音/);
});

test('Version 1 archives normalize missing videos while unknown versions fail', () => {
  const old = fixture(); old.version = 1; delete old.videos; delete old.transcripts;
  assert.deepEqual(validateManifest(old).videos, []);
  assert.deepEqual(validateManifest(old).transcripts, []);
  const future = fixture(); future.version = 99;
  assert.throws(() => validateManifest(future), /版本不受支持/);
});

test('Offline reader and summary escape supplied HTML text', () => {
  const raw = fixture(); raw.meeting.title = '<script>meeting</script>'; raw.slides.push(slide());
  const normalized = validateManifest(raw);
  const reader = renderReader(normalized);
  assert.ok(reader.includes('&lt;script&gt;meeting&lt;/script&gt;'));
  assert.ok(reader.includes('&lt;script&gt;synthetic&lt;/script&gt;'));
  assert.ok(!reader.includes('<script>synthetic</script>'));
  assert.ok(renderSummary(normalized).includes('合成测试报告'));
});

test('Subtitle exports keep sentence timing and Chinese text', () => {
  const transcript = { segments: [{ startMs: 1234, endMs: 5678, text: '合成字幕', speaker: '' }] };
  assert.ok(subtitleText(transcript, 'srt').includes('00:00:01,234 --> 00:00:05,678'));
  assert.ok(subtitleText(transcript, 'vtt').startsWith('WEBVTT'));
  assert.ok(subtitleText(transcript, 'vtt').includes('00:00:01.234 --> 00:00:05.678'));
  assert.ok(subtitleText(transcript, 'txt').includes('合成字幕'));
});
