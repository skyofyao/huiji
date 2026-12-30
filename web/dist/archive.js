import { db } from './storage.js';

export const ARCHIVE_FORMAT = 'meeting-capture';
export const ARCHIVE_VERSION = 3;
export const MAX_ARCHIVE_BYTES = 2 * 1024 * 1024 * 1024 - 1;
const MAX_FILES = 20000;
const MAX_MANIFEST_BYTES = 16 * 1024 * 1024;
const BLOCK_SIZE = 4 * 1024 * 1024;
const encoder = new TextEncoder();
const decoder = new TextDecoder('utf-8', { fatal: true });
const IMAGE_TYPES = new Map([
  ['image/jpeg', 'jpg'], ['image/png', 'png'], ['image/webp', 'webp'],
  ['image/gif', 'gif'], ['image/avif', 'avif'], ['image/bmp', 'bmp'],
  ['image/heic', 'heic'], ['image/heif', 'heif'],
]);
const AUDIO_TYPES = new Map([
  ['audio/webm', 'webm'], ['audio/ogg', 'ogg'], ['audio/mp4', 'm4a'],
  ['audio/mpeg', 'mp3'], ['audio/wav', 'wav'], ['audio/x-wav', 'wav'],
  ['audio/aac', 'aac'], ['video/webm', 'webm'], ['video/mp4', 'mp4'],
]);
const VIDEO_TYPES = new Map([['video/mp4', 'mp4']]);
const crcTable = Uint32Array.from({ length: 256 }, (_, value) => {
  for (let bit = 0; bit < 8; bit++) value = value & 1 ? 0xedb88320 ^ (value >>> 1) : value >>> 1;
  return value >>> 0;
});

function fail(message) { throw new Error(message); }
function assert(condition, message) { if (!condition) fail(message); }
function object(value, label) { assert(value && typeof value === 'object' && !Array.isArray(value), `${label}格式无效`); return value; }
function string(value, label, max = 2000000) {
  assert(typeof value === 'string' && value.length <= max && !value.includes('\0'), `${label}格式无效`);
  return value;
}
function id(value, label = '记录 ID') {
  string(value, label, 256);
  assert(value.length > 0 && !/[\u0000-\u001f\u007f]/.test(value), `${label}无效`);
  return value;
}
function finite(value, label, min = 0, max = Number.MAX_SAFE_INTEGER) {
  assert(typeof value === 'number' && Number.isFinite(value) && value >= min && value <= max, `${label}无效`);
  return value;
}
function integer(value, label, min = 0, max = Number.MAX_SAFE_INTEGER) {
  finite(value, label, min, max);
  assert(Number.isSafeInteger(value), `${label}必须是整数`);
  return value;
}
function timestamp(value, label, nullable = false) {
  if (nullable && value == null) return null;
  if (typeof value === 'number') return finite(value, label, 0, 8640000000000000);
  string(value, label, 64);
  assert(value.length > 0 && Number.isFinite(Date.parse(value)), `${label}无效`);
  return value;
}
function postprocessTimestamp(value, label) {
  if (typeof value === 'number') return integer(value, label, 0, 8640000000000000);
  timestamp(value, label); assert(/T.*(?:Z|[+-]\d\d:\d\d)$/i.test(value), `${label}必须包含时区`); return value;
}
function list(value, label, max) { assert(Array.isArray(value) && value.length <= max, `${label}数量或格式无效`); return value; }
function baseMime(mime) { return String(mime || '').split(';')[0].trim().toLowerCase(); }
function mime(value, types, label) {
  string(value, label, 200);
  assert(!/[\r\n<>"']/.test(value) && types.has(baseMime(value)), `${label}不受支持`);
  return value;
}
function safePath(value) {
  string(value, '文件路径', 1024);
  assert(value.length > 0 && /^[A-Za-z0-9_.\/-]+$/.test(value) && !value.startsWith('/') && !value.endsWith('/') && !value.includes('//'), '归档包含不安全的文件路径');
  assert(value.split('/').every(part => part !== '.' && part !== '..' && part.length > 0), '归档包含越界文件路径');
  return value;
}
function fileId(value) { return Array.from(encoder.encode(id(value)), byte => byte.toString(16).padStart(2, '0')).join(''); }
function mediaPath(kind, record) {
  const types = kind === 'slides' ? IMAGE_TYPES : kind === 'videos' ? VIDEO_TYPES : AUDIO_TYPES;
  return `media/${kind}/${fileId(record.id)}.${types.get(baseMime(record.mime))}`;
}
function cropPath(record) { return `media/slides/${fileId(record.id)}.ppt.jpg`; }
function enhancedPath(record) { return `media/recordings/${fileId(record.id)}.enhanced.wav`; }
function subtitlePaths(record) { return Object.fromEntries(['srt', 'vtt', 'txt'].map(type => [type, `transcripts/${fileId(record.id)}.${type}`])); }
function validQuad(points) {
  list(points, 'PPT 四角', 8); assert(points.length === 8, 'PPT 四角格式无效');
  points.forEach(value => finite(value, 'PPT 四角坐标', 0, 1));
  let sign = 0, area = 0;
  for (let i = 0; i < 4; i++) {
    const j = (i + 1) % 4, k = (i + 2) % 4;
    const cross = (points[j * 2] - points[i * 2]) * (points[k * 2 + 1] - points[j * 2 + 1]) - (points[j * 2 + 1] - points[i * 2 + 1]) * (points[k * 2] - points[j * 2]);
    assert(Math.abs(cross) > .000001 && (!sign || Math.sign(cross) === sign), 'PPT 四角必须组成凸四边形'); sign = Math.sign(cross);
    area += points[i * 2] * points[j * 2 + 1] - points[j * 2] * points[i * 2 + 1];
  }
  assert(Math.abs(area) / 2 > .0001, 'PPT 四角面积过小'); return [...points];
}
// Native BOOTTIME values can exceed 53 bits on phones with a long uptime.
// Keep them as decimal strings throughout web import/export without rounding.
function nanoseconds(value, label, nullable = false) {
  if (nullable && value == null) return null;
  assert(typeof value === 'string' || typeof value === 'number' && Number.isSafeInteger(value), `${label}时钟格式无效`);
  const decimal = String(value);
  assert(/^[0-9]{1,19}$/.test(decimal) && BigInt(decimal) <= 9223372036854775807n, `${label}时钟越界`);
  return BigInt(decimal).toString();
}
function recordingTiming(value, result) {
  for (const key of ['sampleRate', 'channels', 'bitsPerSample']) {
    if (value[key] != null) result[key] = integer(value[key], key, 1, key === 'sampleRate' ? 384000 : 64);
  }
  for (const key of ['frames', 'persistedMs', 'elapsedMs']) if (value[key] != null) result[key] = integer(value[key], key);
  if (value.timingVersion != null) result.timingVersion = integer(value.timingVersion, '录音时间版本', 1, 2);
  if (value.timingClock != null) {
    assert(value.timingClock === 'utc_boottime_frames', '录音时钟类型无效');
    result.timingClock = value.timingClock;
  }
  if (value.segments != null) {
    let previousEnd = -1n;
    const source = list(value.segments, '录音分段', 20000);
    result.segments = source.map((raw, index) => {
      const segment = object(raw, '录音分段');
      const out = {
        baseFrame: integer(segment.baseFrame, '分段起始帧'), frames: integer(segment.frames, '分段帧数'),
        anchorFrame: integer(segment.anchorFrame, '硬件锚点帧'),
        startBootTimeNs: nanoseconds(segment.startBootTimeNs, '分段开始'),
        endBootTimeNs: nanoseconds(segment.endBootTimeNs, '分段结束', true),
        anchorBootTimeNs: nanoseconds(segment.anchorBootTimeNs, '硬件锚点'),
        timestampSource: string(segment.timestampSource, '录音时间依据', 100),
      };
      const start = BigInt(out.startBootTimeNs), end = out.endBootTimeNs == null ? -1n : BigInt(out.endBootTimeNs);
      assert(start >= previousEnd && (end < 0 || end >= start), '录音分段时钟顺序无效');
      assert(end >= 0 || index === source.length - 1, '未结束的录音分段必须位于末尾');
      previousEnd = end;
      assert(['audio_hardware_boottime', 'start_estimate'].includes(out.timestampSource), '录音时间依据无效');
      if (segment.clockDiscontinuity != null) {
        assert(typeof segment.clockDiscontinuity === 'boolean', '录音时钟变更标记无效');
        out.clockDiscontinuity = segment.clockDiscontinuity;
      }
      if (segment.wallClockAnchors != null) {
        let previousBoot = -1n;
        out.wallClockAnchors = list(segment.wallClockAnchors, '录音时钟锚点', 200000).map(rawAnchor => {
          const anchor = object(rawAnchor, '录音时钟锚点');
          const item = { bootTimeNs: nanoseconds(anchor.bootTimeNs, 'UTC锚点'), epochMs: integer(anchor.epochMs, 'UTC时间', 0, 8640000000000000), frame: integer(anchor.frame, 'UTC锚点帧') };
          const boot = BigInt(item.bootTimeNs);
          assert(boot >= start && boot > previousBoot && (end < 0 || boot <= end), '录音时钟锚点顺序无效');
          previousBoot = boot;
          return item;
        });
      }
      return out;
    });
  }
  if (value.events != null) result.events = list(value.events, '录音事件', 20000).map(raw => {
    const event = object(raw, '录音事件');
    return { type: string(event.type, '事件类型', 100), reason: string(event.reason, '事件原因', 2000), at: timestamp(event.at, '事件时间'), bootTimeNs: nanoseconds(event.bootTimeNs, '事件'), offsetMs: finite(event.offsetMs, '事件位置', 0, 30 * 24 * 3600000) };
  });
}
function uuid() {
  if (globalThis.crypto?.randomUUID) return crypto.randomUUID();
  const bytes = new Uint8Array(16);
  assert(globalThis.crypto?.getRandomValues, '当前环境无法生成安全的记录 ID');
  crypto.getRandomValues(bytes);
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

/** Compute CRC incrementally without loading an entire photo or recording. */
export async function crc32(blob) {
  assert(blob instanceof Blob, 'CRC 输入必须是 Blob');
  let value = 0xffffffff;
  for (let offset = 0; offset < blob.size; offset += BLOCK_SIZE) {
    const bytes = new Uint8Array(await blob.slice(offset, offset + BLOCK_SIZE).arrayBuffer());
    for (let i = 0; i < bytes.length; i++) value = crcTable[(value ^ bytes[i]) & 255] ^ (value >>> 8);
  }
  return (value ^ 0xffffffff) >>> 0;
}

/** Minimal ZIP STORE writer. Blob parts reuse media rather than copying it. */
export async function createStoredZip(entries) {
  assert(Array.isArray(entries) && entries.length > 0 && entries.length <= MAX_FILES, '归档文件数量无效');
  const seen = new Set();
  const localParts = [];
  const centralParts = [];
  let offset = 0;
  let centralSize = 0;
  for (const entry of entries) {
    object(entry, '归档文件');
    const name = safePath(entry.name);
    assert(!seen.has(name), '归档中存在重复文件');
    seen.add(name);
    const encodedName = encoder.encode(name);
    const data = entry.data instanceof Blob ? entry.data : new Blob([entry.data]);
    assert(offset + data.size + 30 + encodedName.length <= MAX_ARCHIVE_BYTES, '归档超过 2 GB，请拆分会议后导出');
    const crc = await crc32(data);
    const header = new Uint8Array(30 + encodedName.length);
    const view = new DataView(header.buffer);
    view.setUint32(0, 0x04034b50, true);
    view.setUint16(4, 20, true);
    view.setUint16(6, 0x0800, true);
    view.setUint16(12, 0x21, true); // 1980-01-01; no dependence on host timezone.
    view.setUint32(14, crc, true);
    view.setUint32(18, data.size, true);
    view.setUint32(22, data.size, true);
    view.setUint16(26, encodedName.length, true);
    header.set(encodedName, 30);
    const central = new Uint8Array(46 + encodedName.length);
    const centralView = new DataView(central.buffer);
    centralView.setUint32(0, 0x02014b50, true);
    centralView.setUint16(4, 20, true);
    centralView.setUint16(6, 20, true);
    centralView.setUint16(8, 0x0800, true);
    centralView.setUint16(14, 0x21, true);
    centralView.setUint32(16, crc, true);
    centralView.setUint32(20, data.size, true);
    centralView.setUint32(24, data.size, true);
    centralView.setUint16(28, encodedName.length, true);
    centralView.setUint32(42, offset, true);
    central.set(encodedName, 46);
    localParts.push(header, data);
    centralParts.push(central);
    offset += header.length + data.size;
    centralSize += central.length;
  }
  assert(offset + centralSize + 22 <= MAX_ARCHIVE_BYTES, '归档超过 2 GB，请拆分会议后导出');
  const end = new Uint8Array(22);
  const view = new DataView(end.buffer);
  view.setUint32(0, 0x06054b50, true);
  view.setUint16(8, entries.length, true);
  view.setUint16(10, entries.length, true);
  view.setUint32(12, centralSize, true);
  view.setUint32(16, offset, true);
  return new Blob([...localParts, ...centralParts, end], { type: 'application/zip' });
}

/** Strict parser for this app's uncompressed archives; every file is CRC checked. */
export async function readStoredZip(file) {
  assert(file instanceof Blob && file.size >= 22 && file.size <= MAX_ARCHIVE_BYTES, '请选择小于 2 GB 的有效会议 ZIP');
  const endBytes = new Uint8Array(await file.slice(file.size - 22).arrayBuffer());
  const end = new DataView(endBytes.buffer);
  assert(end.getUint32(0, true) === 0x06054b50 && end.getUint16(20, true) === 0, '仅支持本应用导出的完整会议 ZIP（无压缩）');
  assert(end.getUint16(4, true) === 0 && end.getUint16(6, true) === 0, '不支持分卷归档');
  const count = end.getUint16(10, true);
  assert(count > 0 && count <= MAX_FILES && count === end.getUint16(8, true), '归档文件数量无效');
  const centralSize = end.getUint32(12, true);
  const centralOffset = end.getUint32(16, true);
  assert(centralSize <= 24 * 1024 * 1024 && centralOffset + centralSize === file.size - 22, '归档目录损坏');
  const central = new Uint8Array(await file.slice(centralOffset, centralOffset + centralSize).arrayBuffer());
  const directory = new DataView(central.buffer);
  const records = [];
  const names = new Set();
  let cursor = 0;
  for (let i = 0; i < count; i++) {
    assert(cursor + 46 <= central.length && directory.getUint32(cursor, true) === 0x02014b50, '归档文件目录损坏');
    const flags = directory.getUint16(cursor + 8, true);
    const method = directory.getUint16(cursor + 10, true);
    const size = directory.getUint32(cursor + 24, true);
    const compressedSize = directory.getUint32(cursor + 20, true);
    const nameSize = directory.getUint16(cursor + 28, true);
    const extraSize = directory.getUint16(cursor + 30, true);
    const commentSize = directory.getUint16(cursor + 32, true);
    assert(flags === 0x0800 && method === 0 && compressedSize === size && extraSize === 0 && commentSize === 0 && directory.getUint16(cursor + 34, true) === 0, '归档格式不受支持，请使用本应用原始导出文件');
    assert(nameSize > 0 && nameSize <= 1024 && cursor + 46 + nameSize <= central.length, '归档文件名无效');
    assert(central.subarray(cursor + 46, cursor + 46 + nameSize).every(byte => byte < 128), '归档路径必须使用 ASCII ID');
    let name;
    try { name = decoder.decode(central.subarray(cursor + 46, cursor + 46 + nameSize)); } catch { fail('归档文件名编码无效'); }
    safePath(name);
    assert(!names.has(name), '归档包含重复文件');
    names.add(name);
    records.push({ name, size, crc: directory.getUint32(cursor + 16, true), offset: directory.getUint32(cursor + 42, true), nameSize });
    cursor += 46 + nameSize;
  }
  assert(cursor === central.length, '归档目录存在多余内容');
  records.sort((a, b) => a.offset - b.offset);
  let expectedOffset = 0;
  const files = new Map();
  for (const record of records) {
    assert(record.offset === expectedOffset && record.offset + 30 + record.nameSize + record.size <= centralOffset, '归档包含重叠或越界文件');
    const headerBytes = new Uint8Array(await file.slice(record.offset, record.offset + 30 + record.nameSize).arrayBuffer());
    const header = new DataView(headerBytes.buffer);
    assert(header.getUint32(0, true) === 0x04034b50 && header.getUint16(6, true) === 0x0800 && header.getUint16(8, true) === 0 && header.getUint32(14, true) === record.crc && header.getUint32(18, true) === record.size && header.getUint32(22, true) === record.size && header.getUint16(26, true) === record.nameSize && header.getUint16(28, true) === 0, '归档文件头与目录不一致');
    assert(decoder.decode(headerBytes.subarray(30)) === record.name, '归档文件名与目录不一致');
    const dataStart = record.offset + 30 + record.nameSize;
    const blob = file.slice(dataStart, dataStart + record.size);
    assert(await crc32(blob) === record.crc, `文件校验失败：${record.name}`);
    files.set(record.name, blob);
    expectedOffset = dataStart + record.size;
  }
  assert(expectedOffset === centralOffset, '归档包含多余内容');
  return files;
}

/** Normalizes only documented fields, so imported metadata cannot smuggle values. */
export function validateManifest(input) {
  object(input, '会议清单');
  assert(input.format === ARCHIVE_FORMAT && [1, 2, 3].includes(input.version), '归档版本不受支持，请导入本应用导出的会议 ZIP');
  const rawVideos = input.videos === undefined && input.version === 1 ? [] : list(input.videos, '视频', 2000);
  const rawTranscripts = input.transcripts == null ? [] : list(input.transcripts, '字幕', 2000);
  assert(input.version === 3 || !rawTranscripts.length && !(input.slides || []).some(value => value?.pptCrop != null) && !(input.recordings || []).some(value => value?.enhancement != null), '后处理内容需要版本 3 归档');
  assert(input.version !== 1 || rawVideos.length === 0, '版本 1 归档不能包含视频，请使用新版重新导出');
  const source = object(input.meeting, '会议');
  const meeting = {
    id: id(source.id), title: string(source.title, '会议名称', 1000),
    date: string(source.date, '会议日期', 64), location: string(source.location, '会议地点', 2000),
    createdAt: timestamp(source.createdAt, '会议创建时间'), updatedAt: timestamp(source.updatedAt, '会议更新时间'),
  };
  assert(!meeting.date || Number.isFinite(Date.parse(meeting.date)), '会议日期无效');
  const ids = new Set([meeting.id]);
  function unique(value) { id(value); assert(!ids.has(value), '清单中存在重复记录 ID'); ids.add(value); return value; }
  function belong(value) { assert(value === meeting.id, '记录指向了其他会议'); return meeting.id; }
  const talks = list(input.talks, '报告', 2000).map(raw => {
    const value = object(raw, '报告');
    return {
      id: unique(value.id), meetingId: belong(value.meetingId), title: string(value.title, '报告标题', 2000),
      speaker: string(value.speaker, '报告人', 1000), tags: string(value.tags, '报告标签', 10000),
      notes: string(value.notes, '报告笔记'), createdAt: timestamp(value.createdAt, '报告创建时间'),
    };
  });
  const talkIds = new Set(talks.map(value => value.id));
  function talk(value) { assert(talkIds.has(value), '记录引用了不存在的报告'); return value; }
  const paths = new Set(['manifest.json', 'summary.md', 'index.html']);
  function file(value, kind, record) {
    safePath(value);
    assert(value === mediaPath(kind, record), '媒体文件路径与记录 ID 不匹配');
    assert(!paths.has(value), '多个记录引用了同一文件');
    paths.add(value);
    return value;
  }
  function derivedFile(value, expected) {
    assert(safePath(value) === expected && !paths.has(value), '派生文件路径与记录 ID 不匹配或重复'); paths.add(value); return value;
  }
  const recordings = list(input.recordings, '录音', 2000).map(raw => {
    const value = object(raw, '录音');
    const result = {
      id: unique(value.id), meetingId: belong(value.meetingId), talkId: talk(value.talkId),
      name: string(value.name, '录音名称', 2000), mime: mime(value.mime, AUDIO_TYPES, '录音类型'),
      startedAt: timestamp(value.startedAt, '录音开始时间'), endedAt: timestamp(value.endedAt, '录音结束时间', true),
      durationMs: finite(value.durationMs, '录音时长', 0, 30 * 24 * 3600000), status: string(value.status, '录音状态', 100),
      chunkCount: integer(value.chunkCount, '归档录音分片数', 0, 1),
    };
    assert(['recording', 'paused', 'complete', 'interrupted'].includes(result.status), '录音状态无效');
    assert(result.chunkCount > 0 || result.status === 'interrupted', '没有音频片段的录音必须标记为中断');
    recordingTiming(value, result);
    result.file = file(value.file, 'recordings', result);
    if (value.enhancement != null) {
      const enhanced = object(value.enhancement, '音频增强');
      assert(enhanced.version === 1 && enhanced.method === 'local-conservative-v1' && result.chunkCount > 0, '音频增强版本或状态无效');
      result.enhancement = { version: 1, method: enhanced.method, createdAt: postprocessTimestamp(enhanced.createdAt, '音频增强时间'), frames: integer(enhanced.frames, '增强音频帧数'), durationMs: integer(enhanced.durationMs, '增强音频时长'), warning: string(enhanced.warning, '增强音频提示', 2000), file: derivedFile(enhanced.file, enhancedPath(result)) };
    }
    return result;
  });
  const recordingMap = new Map(recordings.map(value => [value.id, value]));
  function audioReference(value, talkId) {
    if (value.recordingId == null) {
      assert(value.audioOffsetMs == null, '没有录音的记录不能设置音频位置');
      return { recordingId: null, audioOffsetMs: null };
    }
    const recording = recordingMap.get(value.recordingId);
    assert(recording && recording.talkId === talkId, '音频引用无效或不属于当前报告');
    const audioOffsetMs = value.audioOffsetMs == null ? null : finite(value.audioOffsetMs, '音频位置', 0, 30 * 24 * 3600000);
    return { recordingId: recording.id, audioOffsetMs };
  }
  const videos = rawVideos.map(raw => {
    const value = object(raw, '视频');
    const result = {
      id: unique(value.id), meetingId: belong(value.meetingId), talkId: talk(value.talkId),
      filename: string(value.filename, '原始视频名', 2000), mime: mime(value.mime, VIDEO_TYPES, '视频类型'),
      createdAt: timestamp(value.createdAt, '视频创建时间'), startedAt: timestamp(value.startedAt, '视频开始时间'),
      endedAt: timestamp(value.endedAt, '视频结束时间', true), durationMs: finite(value.durationMs, '视频时长', 0, 30 * 24 * 3600000),
      width: integer(value.width, '视频宽度', 0, 16384), height: integer(value.height, '视频高度', 0, 16384),
      rotation: integer(value.rotation, '视频旋转', 0, 270), status: string(value.status, '视频状态', 100),
      hasAudio: value.hasAudio, muxStatus: string(value.muxStatus, '视频声音状态', 100),
      videoStartBootTimeNs: nanoseconds(value.videoStartBootTimeNs, '视频开始'),
      videoEndBootTimeNs: nanoseconds(value.videoEndBootTimeNs, '视频结束', true),
      alignmentSource: string(value.alignmentSource, '视频对齐来源', 100),
      error: string(value.error, '视频错误说明', 2000), note: string(value.note, '视频备注'),
      ...audioReference(value, value.talkId),
    };
    assert(value.mime === 'video/mp4' && [0, 90, 180, 270].includes(result.rotation), '视频类型或旋转值无效');
    assert(['complete', 'interrupted'].includes(result.status) && ['embedded', 'failed', 'silent'].includes(result.muxStatus), '视频尚未保存完成');
    assert(typeof result.hasAudio === 'boolean' && result.hasAudio === (result.muxStatus === 'embedded'), '视频声音状态不一致');
    assert(result.videoEndBootTimeNs == null || BigInt(result.videoEndBootTimeNs) >= BigInt(result.videoStartBootTimeNs), '视频采集时间顺序无效');
    assert(result.alignmentSource === 'start_estimate', '视频对齐来源无效');
    if (value.audioHasGaps != null) { assert(typeof value.audioHasGaps === 'boolean', '视频录音空隙标记无效'); result.audioHasGaps = value.audioHasGaps; }
    result.file = file(value.file, 'videos', result);
    return result;
  });
  const slides = list(input.slides, '照片', 15000).map(raw => {
    const value = object(raw, '照片');
    const result = {
      id: unique(value.id), meetingId: belong(value.meetingId), talkId: talk(value.talkId),
      createdAt: timestamp(value.createdAt, '照片创建时间'), capturedAt: timestamp(value.capturedAt, '拍摄时间', true),
      filename: string(value.filename, '原始照片名', 2000), mime: mime(value.mime, IMAGE_TYPES, '照片类型'),
      note: string(value.note, '照片笔记'), important: value.important, question: value.question,
      order: finite(value.order, '照片排序', -1000000000, 1000000000),
      rotation: integer(value.rotation, '照片旋转', 0, 270),
      ...audioReference(value, value.talkId),
    };
    assert(typeof result.important === 'boolean' && typeof result.question === 'boolean' && [0, 90, 180, 270].includes(result.rotation), '照片标记或旋转值无效');
    if (value.source != null) {
      assert(['camera', 'gallery'].includes(value.source), '照片来源无效');
      result.source = value.source;
    }
    if (value.alignmentSource != null) {
      assert(['sensor_timestamp', 'shutter_estimate', 'photo_exif', 'photo_exif_offset', 'media_store', 'system_photo_time', 'manual'].includes(value.alignmentSource), '对齐来源无效');
      result.alignmentSource = value.alignmentSource;
    }
    if (value.captureBootTimeNs != null) result.captureBootTimeNs = nanoseconds(value.captureBootTimeNs, '拍摄');
    if (value.audioTimestampSource != null) result.audioTimestampSource = string(value.audioTimestampSource, '音频时间依据', 100);
    if (value.captureTime != null) {
      const source = object(value.captureTime, '照片拍摄时间依据'), captured = {};
      for (const key of ['captureEpochMs', 'mediaStoreDateTakenMs']) {
        if (source[key] != null) captured[key] = integer(source[key], key, 0, 8640000000000000);
        else if (Object.hasOwn(source, key)) captured[key] = null;
      }
      if (source.precisionMs != null) captured.precisionMs = integer(source.precisionMs, '拍摄时间精度', 0, 30 * 24 * 3600000);
      for (const key of ['source', 'confidence', 'container', 'dateTimeOriginal', 'subSecTimeOriginal', 'offsetTimeOriginal', 'warning', 'reason']) {
        if (source[key] != null) captured[key] = string(source[key], key, ['warning', 'reason'].includes(key) ? 2000 : 100);
      }
      result.captureTime = captured;
    }
    if (value.timeMatch != null) {
      const match = object(value.timeMatch, '照片时间匹配');
      assert(typeof match.matched === 'boolean', '照片匹配标记无效');
      result.timeMatch = { matched: match.matched, reason: string(match.reason, '匹配原因', 2000), warning: string(match.warning, '匹配提示', 2000), ...audioReference(match, value.talkId) };
      if (match.precisionMs != null) result.timeMatch.precisionMs = integer(match.precisionMs, '匹配时间精度', 0, 30 * 24 * 3600000);
      assert(!match.matched || result.timeMatch.recordingId != null && result.timeMatch.audioOffsetMs != null, '照片匹配证据无效');
    }
    result.file = file(value.file, 'slides', result);
    if (value.pptCrop != null) {
      const crop = object(value.pptCrop, 'PPT 裁剪');
      assert(crop.version === 1 && typeof crop.detected === 'boolean' && [0, 90, 180, 270].includes(crop.baseRotation), 'PPT 裁剪版本或旋转无效');
      result.pptCrop = { version: 1, points: validQuad(crop.points), baseRotation: crop.baseRotation, detected: crop.detected, updatedAt: postprocessTimestamp(crop.updatedAt, 'PPT 裁剪时间'), file: derivedFile(crop.file, cropPath(result)) };
    }
    return result;
  });
  const marks = list(input.marks, '标记', 15000).map(raw => {
    const value = object(raw, '标记');
    return {
      id: unique(value.id), meetingId: belong(value.meetingId), talkId: talk(value.talkId),
      type: string(value.type, '标记类型', 100), text: string(value.text, '标记内容'),
      createdAt: timestamp(value.createdAt, '标记创建时间'), ...audioReference(value, value.talkId),
    };
  });
  const transcripts = rawTranscripts.map(raw => {
    const value = object(raw, '字幕');
    const recording = recordingMap.get(value.recordingId);
    assert(value.status === 'complete' && recording && recording.talkId === value.talkId && recording.chunkCount > 0, '字幕尚未完成或录音引用无效');
    assert(value.source === 'original' || value.source === 'enhanced' && recording.enhancement, '字幕音源无效');
    const result = { id: unique(value.id), meetingId: belong(value.meetingId), talkId: talk(value.talkId), recordingId: recording.id, status: 'complete', provider: string(value.provider, '字幕服务', 100), source: value.source, createdAt: postprocessTimestamp(value.createdAt, '字幕创建时间'), updatedAt: postprocessTimestamp(value.updatedAt, '字幕更新时间') };
    assert(result.provider === 'xfyun-file-llm', '字幕服务无效');
    let previous = -1;
    result.segments = list(value.segments, '字幕分句', 100000).map(rawSegment => {
      const segment = object(rawSegment, '字幕分句');
      const out = { startMs: integer(segment.startMs, '字幕开始', 0, Math.min(86400000, recording.durationMs + 1000)), endMs: integer(segment.endMs, '字幕结束', 0, Math.min(86400000, recording.durationMs + 1000)), text: string(segment.text, '字幕文字', 20000).replace(/\r\n?/g, '\n').replace(/^[\x00-\x20]+|[\x00-\x20]+$/g, ''), speaker: string(segment.speaker ?? '', '字幕说话人', 128) };
      assert(out.text.length > 0 && !/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/.test(out.text) && !/[\r\n]/.test(out.speaker), '字幕文字或说话人无效');
      assert(out.startMs >= previous && out.endMs > out.startMs, '字幕时间顺序无效'); previous = out.startMs; return out;
    });
    object(value.files, '字幕文件'); result.files = Object.fromEntries(Object.entries(subtitlePaths(result)).map(([type, expected]) => [type, derivedFile(value.files[type], expected)]));
    return result;
  });
  assert(paths.size <= MAX_FILES, '归档文件数量过多');
  return { format: ARCHIVE_FORMAT, version: input.version, meeting, talks, slides, recordings, videos, marks, transcripts };
}

export function escapeHtml(value) {
  return String(value ?? '').replace(/[&<>"']/g, character => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[character]);
}
export function subtitleText(transcript, type) {
  const time = ms => `${String(Math.floor(ms / 3600000)).padStart(2, '0')}:${String(Math.floor(ms / 60000) % 60).padStart(2, '0')}:${String(Math.floor(ms / 1000) % 60).padStart(2, '0')}${type === 'vtt' ? '.' : ','}${String(ms % 1000).padStart(3, '0')}`;
  if (type === 'txt') return transcript.segments.map(row => row.text + '\n').join('');
  assert(type === 'srt' || type === 'vtt', '字幕文件格式无效');
  return (type === 'vtt' ? 'WEBVTT\n\n' : '') + transcript.segments.map((row, index) => {
    const text = (type === 'vtt' ? row.text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;') : row.text).replace(/\n{2,}/g, '\n');
    return `${index + 1}\n${time(row.startMs)} --> ${time(row.endMs)}\n${text}\n\n`;
  }).join('');
}
export function escapeMarkdown(value) {
  return String(value ?? '').replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g, '').replace(/\\/g, '\\\\').replace(/[\[\]`*_{}()#+.!|>~-]/g, '\\$&').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/&(?!(?:lt|gt);)/g, '&amp;');
}
function timeLabel(milliseconds) {
  const seconds = Math.floor(Math.max(0, milliseconds || 0) / 1000);
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}
function oneLine(value) { return String(value ?? '').replace(/\s+/g, ' ').trim(); }
function recordingStatus(recording) {
  return ({ recording: '录制中', paused: '已暂停', complete: '已完成', interrupted: '录音意外中断；已保存可恢复的音频' })[recording.status] || recording.status;
}
function alignmentLabel(slide) {
  if (slide.alignmentSource === 'manual') return '已手动校准录音位置';
  if (slide.timeMatch) return `${slide.timeMatch.matched ? '按原图拍摄时间对应讲解' : '尚未自动关联讲解'}${slide.timeMatch.warning ? ` · ${slide.timeMatch.warning}` : ''}`;
  if (slide.alignmentSource === 'shutter_estimate') return '讲解位置由快门时刻估计';
  if (slide.source === 'gallery' && (slide.recordingId == null || slide.audioOffsetMs == null)) return '相册导入 · 未自动对齐录音';
  if (slide.recordingId == null || slide.audioOffsetMs == null) return '未关联音频位置（相册导入不会自动对齐）';
  return '';
}
function sortedSlides(manifest, talkId) {
  return manifest.slides.filter(value => value.talkId === talkId).sort((a, b) => a.order - b.order || String(a.capturedAt).localeCompare(String(b.capturedAt)));
}
function dateLabel(value) {
  if (value == null) return '';
  const date = new Date(value);
  return Number.isFinite(date.getTime()) ? date.toLocaleString('zh-CN', { hour12: false }) : '';
}
function slideTimeLabel(slide) {
  return slide.capturedAt == null ? `拍摄时间未知 · 导入时间 ${dateLabel(slide.createdAt)}` : `拍摄时间 ${dateLabel(slide.capturedAt)}`;
}

export function renderSummary(manifest) {
  const md = escapeMarkdown;
  const lines = [`# ${md(oneLine(manifest.meeting.title) || '未命名会议')}`, '', `日期：${md(manifest.meeting.date)}`, '', `地点：${md(manifest.meeting.location)}`, '', '> 此文件由会议随记导出。解压后打开 index.html 可浏览照片、播放录音和视频，并回听关联讲解。', '', '> 仅包含已完成字幕，待完成任务不随 ZIP 导出。', ''];
  for (const current of manifest.talks) {
    lines.push(`## ${md(oneLine(current.title) || '未命名报告')}`, '', `报告人：${md(current.speaker)}`, '', `标签：${md(current.tags)}`, '', md(current.notes), '');
    const recordings = manifest.recordings.filter(value => value.talkId === current.id);
    for (const recording of recordings) lines.push(recording.chunkCount
      ? `录音：[${md(oneLine(recording.name) || '会议录音')}](${recording.file}) · ${timeLabel(recording.durationMs)} · ${md(recordingStatus(recording))}`
      : `录音：${md(oneLine(recording.name) || '会议录音')} · 未保存到音频片段 · ${md(recordingStatus(recording))}`, '');
    for (const recording of recordings) if (recording.enhancement) lines.push(`增强版音频：[试听或保存](${recording.enhancement.file}) · ${md(recording.enhancement.warning)}`, '');
    for (const transcript of (manifest.transcripts || []).filter(value => value.talkId === current.id)) {
      lines.push('### 自动字幕（请校对）', '', `[SRT](${transcript.files.srt}) · [VTT](${transcript.files.vtt}) · [文字稿](${transcript.files.txt})`, '');
      for (const segment of transcript.segments) lines.push(`[${timeLabel(segment.startMs)}] ${md(segment.speaker)} ${md(segment.text)}`, '');
    }
    for (const video of (manifest.videos || []).filter(value => value.talkId === current.id)) {
      lines.push(`视频：[${md(video.filename)}](${video.file}) · ${timeLabel(video.durationMs)} · ${video.hasAudio ? '已含声音' : '无内嵌声音，原报告录音单独保留'}`, '', md(video.error), '', md(video.note), '');
      const recording = manifest.recordings.find(value => value.id === video.recordingId);
      if (recording?.chunkCount && video.audioOffsetMs != null) lines.push(`视频开始对应录音：[${timeLabel(video.audioOffsetMs)}](${recording.file}#t=${video.audioOffsetMs / 1000}) · 按开始时刻估计`, '');
    }
    sortedSlides(manifest, current.id).forEach((slide, index) => {
      lines.push(`### 第 ${index + 1} 页${slide.important ? ' · 重点' : ''}${slide.question ? ' · 待提问' : ''}`, '', `![第 ${index + 1} 页](${slide.pptCrop?.file || slide.file})`, '', `原始文件：[${md(slide.filename)}](${slide.file})`, '', md(slide.note), '');
      lines.push(md(slideTimeLabel(slide)), '');
      if (alignmentLabel(slide)) lines.push(md(alignmentLabel(slide)), '');
      if (slide.recordingId && slide.audioOffsetMs != null) {
        const recording = manifest.recordings.find(value => value.id === slide.recordingId);
        lines.push(recording.chunkCount ? `音频位置：[${timeLabel(slide.audioOffsetMs)}](${recording.file}#t=${(slide.audioOffsetMs / 1000).toFixed(3)})` : '关联录音未保存到音频片段。', '');
      }
    });
    const marks = manifest.marks.filter(value => value.talkId === current.id).sort((a, b) => new Date(a.createdAt) - new Date(b.createdAt));
    if (marks.length) {
      lines.push('### 现场标记', '');
      for (const mark of marks) lines.push(`- ${mark.audioOffsetMs != null ? `[${timeLabel(mark.audioOffsetMs)}] ` : ''}${md(mark.type)}：${md(oneLine(mark.text))}`);
      lines.push('');
    }
  }
  if (!manifest.talks.length) lines.push('此会议尚未添加报告。', '');
  return lines.join('\n');
}

export function renderReader(manifest) {
  const h = escapeHtml;
  const recordingIndexes = new Map(manifest.recordings.map((value, index) => [value.id, index]));
  const playableRecordings = new Set(manifest.recordings.filter(value => value.chunkCount > 0).map(value => value.id));
  const seek = (value, label = '播放此刻') => value.recordingId && value.audioOffsetMs != null && playableRecordings.has(value.recordingId)
    ? `<button class="seek" data-player="audio-${recordingIndexes.get(value.recordingId)}" data-time="${value.audioOffsetMs / 1000}">${h(label)} · ${timeLabel(value.audioOffsetMs)}</button>` : '';
  const navigation = manifest.talks.map((talk, index) => `<a href="#talk-${index}">${h(talk.title || '未命名报告')}</a>`).join('');
  const sections = manifest.talks.map((talk, talkIndex) => {
    const recordings = manifest.recordings.filter(value => value.talkId === talk.id).map(value => `<div class="recording"><strong>${h(value.name || '会议录音')}</strong><span>${timeLabel(value.durationMs)} · ${h(recordingStatus(value))}</span>${value.chunkCount ? `<audio id="audio-${recordingIndexes.get(value.id)}" controls preload="metadata" src="${h(value.file)}"></audio>${value.enhancement ? `<label>试听版本 <select data-source-player="audio-${recordingIndexes.get(value.id)}"><option value="${h(value.file)}">原始录音</option><option value="${h(value.enhancement.file)}">轻度增强版</option></select></label><p>${h(value.enhancement.warning)}</p><a download href="${h(value.enhancement.file)}">保存增强版</a>` : ''}<a download href="${h(value.file)}">保存原始录音</a>` : '<p>未保存到音频片段。本次中断记录已保留。</p>'}</div>`).join('');
    const videos = (manifest.videos || []).filter(value => value.talkId === talk.id).map(value => `<div class="recording"><strong>${h(value.filename)}</strong><span>${timeLabel(value.durationMs)} · ${value.hasAudio ? '已含声音' : '无内嵌声音，原报告录音单独保留'}</span><video controls playsinline preload="metadata" style="display:block;width:100%;max-height:70vh;background:#111" src="${h(value.file)}"></video><a download href="${h(value.file)}">保存视频</a>${seek(value, '回听视频开始时刻')}<p>${h(value.error)}${value.audioHasGaps ? ' · 视频期间录音曾暂停，声音存在空隙。' : ''}</p><p>${h(value.note)}</p></div>`).join('');
    const slides = sortedSlides(manifest, talk.id).map((slide, index) => { const rotation = (slide.rotation - (slide.pptCrop?.baseRotation || 0) + 360) % 360; return `<article class="slide"><header><h3>第 ${index + 1} 页</h3><span>${slide.important ? '<b>重点</b>' : ''}${slide.question ? '<b class="question">待提问</b>' : ''}</span>${seek(slide)}</header><a class="photo${rotation % 180 ? ' rotated' : ''}" href="${h(slide.pptCrop?.file || slide.file)}" target="_blank" rel="noopener"><img loading="lazy" src="${h(slide.pptCrop?.file || slide.file)}" style="transform:rotate(${rotation}deg)" alt="${h(`第 ${index + 1} 页：${slide.filename}`)}"></a><div class="slide-note">${h(slide.note || '暂无笔记')}</div><footer>${slide.pptCrop ? '已校正 PPT 页面 · ' : ''}${alignmentLabel(slide) ? `${h(alignmentLabel(slide))}<br>` : ''}${h(slideTimeLabel(slide))} · <a download href="${h(slide.file)}">${h(slide.filename || '原始照片')}（原图）</a></footer></article>`; }).join('');
    const transcripts = (manifest.transcripts || []).filter(value => value.talkId === talk.id).map(value => `<details class="transcript"><summary>自动字幕 · 请校对（${value.source === 'enhanced' ? '增强版音频' : '原始录音'}）</summary><p><a download href="${h(value.files.srt)}">SRT</a> · <a download href="${h(value.files.vtt)}">VTT</a> · <a download href="${h(value.files.txt)}">文字稿</a></p>${value.segments.map(segment => `<p>${seek({ recordingId: value.recordingId, audioOffsetMs: segment.startMs }, '播放')} ${h(segment.speaker)} ${h(segment.text)}</p>`).join('')}</details>`).join('');
    const marks = manifest.marks.filter(value => value.talkId === talk.id).map(value => `<li><strong>${h(value.type)}</strong> ${h(value.text)} ${seek(value, '回听')}</li>`).join('');
    return `<section id="talk-${talkIndex}"><div class="section-heading"><p>报告 ${String(talkIndex + 1).padStart(2, '0')}</p><h2>${h(talk.title || '未命名报告')}</h2><div>${h(talk.speaker)}${talk.tags ? ` · ${h(talk.tags)}` : ''}</div></div>${talk.notes ? `<div class="talk-notes">${h(talk.notes)}</div>` : ''}${recordings}${transcripts}${videos}${marks ? `<details open><summary>现场标记 · ${manifest.marks.filter(value => value.talkId === talk.id).length}</summary><ul>${marks}</ul></details>` : ''}<div class="slides">${slides || '<p class="empty">此报告尚未拍摄照片。</p>'}</div></section>`;
  }).join('');
  return `<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="referrer" content="no-referrer"><title>${h(manifest.meeting.title || '会议随记')} · 离线归档</title><style>
:root{font-family:system-ui,-apple-system,"Segoe UI",sans-serif;color:#203834;background:#f3f5f1;line-height:1.65}*{box-sizing:border-box}body{margin:0}a{color:#176757;text-underline-offset:3px}button,a{touch-action:manipulation}body>header{background:#153f38;color:#fff;padding:40px max(24px,calc((100vw - 1040px)/2)) 34px}header p{margin:0;opacity:.72;font-size:13px}h1{font-size:clamp(25px,5vw,40px);margin:12px 0}h2{margin:5px 0;font-size:27px}h3{font-size:16px;margin:0}nav{display:flex;flex-wrap:wrap;gap:8px;margin:20px 0 0}nav a{color:white;font-size:13px;padding:5px 12px;border:1px solid #ffffff40;border-radius:99px}main{max-width:1040px;margin:auto;padding:20px}section{scroll-margin-top:20px;margin-bottom:56px}.section-heading{padding:20px 0}.section-heading p{color:#598077;font-size:12px;letter-spacing:2px;margin:0}.section-heading div{color:#64746f}.talk-notes,.slide-note{white-space:pre-wrap;overflow-wrap:anywhere}.talk-notes{padding:20px;background:#e6eee7;border-radius:14px;margin-bottom:18px}.recording{padding:18px;background:#fff;border:1px solid #dce6df;border-radius:14px;margin:12px 0;display:flex;flex-wrap:wrap;align-items:center;gap:12px}.recording span,.recording a{font-size:13px}.recording audio{width:100%;height:42px}.slides{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,380px),1fr));gap:22px;margin-top:20px}.slide{background:#fff;border:1px solid #dde6df;border-radius:16px;overflow:hidden;min-width:0}.slide header{display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:15px 18px}.slide header span{display:flex;gap:5px}.slide b{font-size:11px;font-weight:600;background:#f6e5b8;color:#805619;padding:3px 9px;border-radius:8px}.slide b.question{background:#eee5f6;color:#755895}.photo{display:grid;place-items:center;background:#e8ece7;overflow:hidden;min-height:180px}.photo img{max-width:100%;max-height:65vh;display:block;object-fit:contain}.photo.rotated{height:420px}.photo.rotated img{max-width:420px;max-height:min(420px,90vw)}.slide-note{padding:18px;font-size:14px}.slide footer{padding:0 18px 18px;font-size:11px;color:#7b8983;overflow-wrap:anywhere}.seek{border:0;border-radius:8px;background:#e1eee7;color:#17624e;padding:7px 10px;font:inherit;font-size:12px;cursor:pointer}details{background:#fff;border:1px solid #dce6df;border-radius:12px;padding:14px 18px;margin:14px 0}summary{cursor:pointer;font-size:14px}li{padding:7px 0;white-space:pre-wrap;overflow-wrap:anywhere}.empty{padding:25px;color:#7b8983}body>footer{text-align:center;padding:26px;color:#7b8983;font-size:12px}#message{position:fixed;bottom:20px;left:20px;right:20px;max-width:620px;margin:auto;padding:12px 18px;background:#163f38;color:white;border-radius:12px;display:none}@media print{body{background:white}body>header{color:#203834;background:white;padding:20px}nav,audio,.seek{display:none}.slides{display:block}.slide{break-inside:avoid;margin:20px 0}.photo img{max-height:70vh}body>footer{display:none}}
</style></head><body><header><p>会议随记 / 离线归档</p><h1>${h(manifest.meeting.title || '未命名会议')}</h1><div>${h(manifest.meeting.date)}${manifest.meeting.location ? ` · ${h(manifest.meeting.location)}` : ''}</div><nav>${navigation}</nav></header><main>${sections || '<p class="empty">此会议尚未添加报告。</p>'}</main><footer>解压后可直接打开本文件。照片、录音和视频保留在 media 文件夹。<br>仅包含已完成字幕，待完成任务不随 ZIP 导出。<br>音频能否播放取决于浏览器对录制格式的支持。</footer><div id="message" role="status"></div><script>
document.addEventListener('change',function(event){const select=event.target.closest('select[data-source-player]');if(!select)return;const player=document.getElementById(select.dataset.sourcePlayer);if(!player)return;const position=player.currentTime||0,playing=!player.paused,source=select.value;player.pause();player.src=source;player.addEventListener('loadedmetadata',function(){if(player.getAttribute('src')!==source)return;player.currentTime=Math.min(position,Math.max(0,player.duration-.1));if(playing)player.play().catch(function(){})},{once:true});player.load()});
document.addEventListener('play',function(event){if(event.target.matches('audio,video'))document.querySelectorAll('audio,video').forEach(function(other){if(other!==event.target)other.pause()})},true);document.addEventListener('click', async function(event){const button=event.target.closest('button[data-player]');if(!button)return;const player=document.getElementById(button.dataset.player);if(!player)return;try{document.querySelectorAll('audio,video').forEach(function(other){if(other!==player)other.pause()});const target=Number(button.dataset.time);if(player.readyState<1)await new Promise(function(resolve,reject){const timer=setTimeout(function(){cleanup();reject(new Error('音频加载超时'))},15000);function cleanup(){clearTimeout(timer);player.removeEventListener('loadedmetadata',loaded);player.removeEventListener('error',failed)}function loaded(){cleanup();resolve()}function failed(){cleanup();reject(new Error('音频无法加载'))}player.addEventListener('loadedmetadata',loaded,{once:true});player.addEventListener('error',failed,{once:true});player.load()});player.currentTime=Number.isFinite(player.duration)?Math.min(target,Math.max(0,player.duration-.1)):target;await player.play();player.scrollIntoView({behavior:'smooth',block:'center'})}catch(error){const message=document.getElementById('message');message.textContent='无法播放该格式。请使用支持此格式的浏览器，或保存录音后用播放器打开。';message.style.display='block';setTimeout(function(){message.style.display='none'},6000)}});
</script></body></html>`;
}

export async function recordingBlob(recordingId) {
  id(recordingId);
  const [recording, allChunks] = await Promise.all([db.get('recordings', recordingId), db.all('chunks')]);
  assert(recording, '找不到此录音');
  const chunks = allChunks.filter(value => value.recordingId === recordingId).sort((a, b) => a.index - b.index);
  chunks.forEach((chunk, index) => {
    assert(chunk.index === index && chunk.blob instanceof Blob, '录音分片缺失或损坏');
  });
  assert(chunks.length === recording.chunkCount, '录音分片数量不一致，请等待录音保存完成后重试');
  return new Blob(chunks.map(value => value.blob), { type: recording.mime || 'audio/webm' });
}

export async function exportMeeting(meetingId) {
  id(meetingId);
  const [meeting, allTalks, allSlides, allRecordings, allMarks, allChunks, allVideos, allTranscripts] = await Promise.all([
    db.get('meetings', meetingId), db.all('talks'), db.all('slides'), db.all('recordings'), db.all('marks'), db.all('chunks'), db.all('videos'), db.all('transcripts'),
  ]);
  assert(meeting, '找不到此会议');
  const talks = allTalks.filter(value => value.meetingId === meetingId);
  const slides = allSlides.filter(value => value.meetingId === meetingId);
  const recordings = allRecordings.filter(value => value.meetingId === meetingId);
  const marks = allMarks.filter(value => value.meetingId === meetingId);
  const videos = allVideos.filter(value => value.meetingId === meetingId);
  const transcripts = allTranscripts.filter(value => value.meetingId === meetingId && value.status === 'complete');
  const hasPostprocess = transcripts.length || slides.some(value => value.pptCrop) || recordings.some(value => value.enhancement);
  const source = {
    format: ARCHIVE_FORMAT, version: hasPostprocess ? 3 : videos.length ? 2 : 1, meeting, talks, marks,
    slides: slides.map(({ blob, processedBlob, ...value }) => ({ ...value, file: mediaPath('slides', value), ...(value.pptCrop ? { pptCrop: { ...value.pptCrop, file: cropPath(value) } } : {}) })),
    recordings: recordings.map(({ enhancedBlob, ...value }) => ({ ...value, file: mediaPath('recordings', value), chunkCount: value.chunkCount > 0 ? 1 : 0, ...(value.enhancement ? { enhancement: { ...value.enhancement, file: enhancedPath(value) } } : {}) })),
    videos: videos.map(({ blob, ...value }) => ({ ...value, file: mediaPath('videos', value) })),
    transcripts: transcripts.map(value => ({ ...value, files: subtitlePaths(value) })),
  };
  const manifest = validateManifest(source);
  const entries = [];
  const sourceSlides = new Map(slides.map(value => [value.id, value]));
  for (const slide of manifest.slides) {
    const blob = sourceSlides.get(slide.id).blob;
    assert(blob instanceof Blob && blob.size > 0 && blob.size <= 100 * 1024 * 1024, '照片内容无效或超过 100 MB');
    entries.push({ name: slide.file, data: blob });
    if (slide.pptCrop) {
      const processed = sourceSlides.get(slide.id).processedBlob;
      await validateDerivedImage(processed); entries.push({ name: slide.pptCrop.file, data: processed });
    }
  }
  for (const recording of recordings) {
    const chunks = allChunks.filter(value => value.recordingId === recording.id).sort((a, b) => a.index - b.index);
    assert(chunks.length === recording.chunkCount, '录音尚未保存完成，请停止录音后再导出');
    chunks.forEach((chunk, index) => assert(chunk.index === index && chunk.blob instanceof Blob, '录音分片缺失或损坏'));
    const blob = new Blob(chunks.map(value => value.blob), { type: recording.mime });
    assert(blob.size > 0 || (recording.status === 'interrupted' && recording.chunkCount === 0), '录音尚未保存到音频片段，请先停止录音后再导出');
    entries.push({ name: mediaPath('recordings', recording), data: blob });
    if (recording.enhancement) {
      await validateEnhancedAudio(blob, recording.enhancedBlob, recording);
      entries.push({ name: enhancedPath(recording), data: recording.enhancedBlob });
    }
  }
  for (const video of videos) {
    assert(video.blob instanceof Blob, '视频内容缺失，请重新导入完整归档');
    await validateVideo(video.blob);
    entries.push({ name: mediaPath('videos', video), data: video.blob });
  }
  for (const transcript of manifest.transcripts) for (const [type, path] of Object.entries(transcript.files)) { const text = subtitleText(transcript, type); assert(encoder.encode(text).length <= 64 * 1024 * 1024, '字幕文件过大'); entries.push({ name: path, data: text }); }
  const manifestText = JSON.stringify({ ...manifest, exportedAt: new Date().toISOString() }, null, 2);
  assert(encoder.encode(manifestText).length <= MAX_MANIFEST_BYTES, '会议文字内容过多，请拆分会议后重试');
  entries.unshift({ name: 'manifest.json', data: manifestText }, { name: 'summary.md', data: renderSummary(manifest) }, { name: 'index.html', data: renderReader(manifest) });
  const blob = await createStoredZip(entries);
  const title = oneLine(meeting.title || '会议随记').replace(/[<>:"/\\|?*\u0000-\u001f]/g, '_').replace(/[. ]+$/g, '').slice(0, 80) || '会议随记';
  const date = /^\d{4}-\d{2}-\d{2}/.exec(meeting.date || '')?.[0] || new Date().toISOString().slice(0, 10);
  return { blob, filename: `${title}_${date}.zip` };
}

async function validateImage(blob, expectedMime) {
  assert(blob.size > 0 && blob.size <= 100 * 1024 * 1024, '照片为空或超过 100 MB');
  const bytes = new Uint8Array(await blob.slice(0, 32).arrayBuffer());
  const type = baseMime(expectedMime);
  const ascii = (offset, length) => String.fromCharCode(...bytes.slice(offset, offset + length));
  const signatures = {
    'image/jpeg': () => bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff,
    'image/png': () => bytes.length >= 8 && bytes.slice(0, 8).every((value, index) => value === [137, 80, 78, 71, 13, 10, 26, 10][index]),
    'image/gif': () => ['GIF87a', 'GIF89a'].includes(ascii(0, 6)),
    'image/webp': () => ascii(0, 4) === 'RIFF' && ascii(8, 4) === 'WEBP',
    'image/bmp': () => ascii(0, 2) === 'BM',
    'image/avif': () => ascii(4, 4) === 'ftyp' && /avif|avis/.test(ascii(8, 24)),
    'image/heic': () => ascii(4, 4) === 'ftyp' && /heic|heix|hevc|hevx|mif1/.test(ascii(8, 24)),
    'image/heif': () => ascii(4, 4) === 'ftyp' && /heic|heix|hevc|hevx|mif1|msf1/.test(ascii(8, 24)),
  };
  assert(signatures[type]?.(), '照片实际格式与清单不一致或文件已损坏');
}

async function validateDerivedImage(blob) {
  assert(blob instanceof Blob, 'PPT 裁剪图缺失'); await validateImage(blob, 'image/jpeg');
  const end = new Uint8Array(await blob.slice(-2).arrayBuffer()); assert(end[0] === 255 && end[1] === 217, 'PPT 裁剪图未保存完整');
}
async function standardPcm(blob) {
  assert(blob instanceof Blob && blob.size >= 44, '增强音频需要完整 PCM WAV');
  const bytes = new Uint8Array(await blob.slice(0, 44).arrayBuffer()), v = new DataView(bytes.buffer);
  const word = (start, count) => String.fromCharCode(...bytes.slice(start, start + count));
  const channels = v.getUint16(22, true), rate = v.getUint32(24, true), bits = v.getUint16(34, true), align = v.getUint16(32, true), length = v.getUint32(40, true);
  assert(word(0, 4) === 'RIFF' && word(8, 4) === 'WAVE' && word(12, 4) === 'fmt ' && v.getUint32(16, true) === 16 && v.getUint16(20, true) === 1 && word(36, 4) === 'data' && v.getUint32(4, true) === blob.size - 8 && length === blob.size - 44, 'PCM WAV 结构或长度无效');
  assert(channels >= 1 && channels <= 8 && rate >= 8000 && rate <= 384000 && [8, 16, 24, 32].includes(bits) && align === channels * bits / 8 && v.getUint32(28, true) === rate * align && length % align === 0, 'PCM WAV 参数无效');
  return { channels, rate, bits, frames: length / align };
}
async function validateEnhancedAudio(original, enhanced, recording) {
  const before = await standardPcm(original), after = await standardPcm(enhanced);
  assert(['channels', 'rate', 'bits', 'frames'].every(key => before[key] === after[key]), '音频增强改变了格式或时间坐标');
  assert(recording.enhancement.frames === after.frames && recording.enhancement.durationMs === Math.floor(after.frames * 1000 / after.rate), '增强音频元数据与文件不一致');
  for (const [key, actual] of Object.entries({ sampleRate: before.rate, channels: before.channels, bitsPerSample: before.bits, frames: before.frames })) if (recording[key] != null) assert(recording[key] === actual, '原始录音元数据与 WAV 不一致');
}

async function validateAudio(blob, expectedMime, chunkCount) {
  if (chunkCount === 0) {
    assert(blob.size === 0, '标记为空的中断录音包含未声明音频');
    return;
  }
  assert(blob.size > 0, '录音文件为空');
  const bytes = new Uint8Array(await blob.slice(0, 32).arrayBuffer());
  const ascii = (offset, length) => String.fromCharCode(...bytes.slice(offset, offset + length));
  const type = baseMime(expectedMime);
  const webm = bytes[0] === 0x1a && bytes[1] === 0x45 && bytes[2] === 0xdf && bytes[3] === 0xa3;
  const signatures = {
    'audio/webm': webm, 'video/webm': webm,
    'audio/ogg': ascii(0, 4) === 'OggS',
    'audio/mp4': ascii(4, 4) === 'ftyp', 'video/mp4': ascii(4, 4) === 'ftyp',
    'audio/wav': ascii(0, 4) === 'RIFF' && ascii(8, 4) === 'WAVE',
    'audio/x-wav': ascii(0, 4) === 'RIFF' && ascii(8, 4) === 'WAVE',
    'audio/mpeg': ascii(0, 3) === 'ID3' || (bytes[0] === 0xff && (bytes[1] & 0xe0) === 0xe0),
    'audio/aac': bytes[0] === 0xff && (bytes[1] & 0xf6) === 0xf0,
  };
  assert(signatures[type], '录音实际格式与清单不一致或文件已损坏');
}

async function validateVideo(blob) {
  assert(blob instanceof Blob && blob.size >= 32 && blob.size <= MAX_ARCHIVE_BYTES, '视频为空或未保存完整');
  let position = 0, count = 0, type = false, movie = false, data = false;
  while (position < blob.size) {
    assert(blob.size - position >= 8 && ++count <= 100000, '视频 MP4 结构损坏');
    const bytes = new Uint8Array(await blob.slice(position, position + 16).arrayBuffer()), view = new DataView(bytes.buffer);
    let size = view.getUint32(0), header = 8;
    const name = String.fromCharCode(...bytes.slice(4, 8));
    if (size === 1) { assert(bytes.length >= 16, '视频 MP4 结构损坏'); const large = view.getBigUint64(8); assert(large <= BigInt(Number.MAX_SAFE_INTEGER), '视频 MP4 长度越界'); size = Number(large); header = 16; }
    else if (size === 0) size = blob.size - position;
    assert(size >= header && size <= blob.size - position, '视频 MP4 文件被截断');
    if (name === 'ftyp') { assert(position === 0 && size >= 16, '视频 MP4 类型无效'); type = true; }
    if (name === 'moov') { assert(size > header, '视频缺少播放索引'); movie = true; }
    if (name === 'mdat') { assert(size > header, '视频没有画面数据'); data = true; }
    position += size;
  }
  assert(type && movie && data, '视频未保存完整或缺少播放索引');
}

export async function importMeeting(file) {
  const files = await readStoredZip(file);
  const manifestFile = files.get('manifest.json');
  assert(manifestFile && manifestFile.size <= MAX_MANIFEST_BYTES, '归档缺少有效会议清单');
  let input;
  try { input = JSON.parse(decoder.decode(await manifestFile.arrayBuffer())); } catch { fail('会议清单不是有效的 UTF-8 JSON'); }
  const manifest = validateManifest(input);
  const expected = new Set(['manifest.json', 'summary.md', 'index.html', ...manifest.slides.flatMap(value => [value.file, ...(value.pptCrop ? [value.pptCrop.file] : [])]), ...manifest.recordings.flatMap(value => [value.file, ...(value.enhancement ? [value.enhancement.file] : [])]), ...manifest.videos.map(value => value.file), ...manifest.transcripts.flatMap(value => Object.values(value.files))]);
  assert(files.size === expected.size && [...expected].every(name => files.has(name)), '归档文件缺失或包含未声明的文件');
  assert(files.get('summary.md').size <= MAX_MANIFEST_BYTES && files.get('index.html').size <= 64 * 1024 * 1024, '归档阅读文件过大');
  for (const slide of manifest.slides) await validateImage(files.get(slide.file), slide.mime);
  for (const recording of manifest.recordings) await validateAudio(files.get(recording.file), recording.mime, recording.chunkCount);
  for (const video of manifest.videos) await validateVideo(files.get(video.file));
  for (const slide of manifest.slides) if (slide.pptCrop) await validateDerivedImage(files.get(slide.pptCrop.file));
  for (const recording of manifest.recordings) if (recording.enhancement) await validateEnhancedAudio(files.get(recording.file), files.get(recording.enhancement.file), recording);
  for (const transcript of manifest.transcripts) for (const [type, path] of Object.entries(transcript.files)) {
    const blob = files.get(path); assert(blob.size <= 64 * 1024 * 1024 && decoder.decode(await blob.arrayBuffer()) === subtitleText(transcript, type), '字幕文件内容与清单不一致');
  }

  // Only after every file and relationship has passed validation do we touch the DB.
  // All imported records receive fresh IDs, including references and audio chunks.
  const remap = new Map([manifest.meeting, ...manifest.talks, ...manifest.slides, ...manifest.recordings, ...manifest.videos, ...manifest.marks, ...manifest.transcripts].map(value => [value.id, uuid()]));
  const meetingId = remap.get(manifest.meeting.id);
  const operations = [{ type: 'put', store: 'meetings', value: { ...manifest.meeting, id: meetingId } }];
  for (const talk of manifest.talks) operations.push({ type: 'put', store: 'talks', value: { ...talk, id: remap.get(talk.id), meetingId } });
  for (const recording of manifest.recordings) {
    const { file: path, ...metadata } = recording;
    const recordingId = remap.get(recording.id);
    const blob = files.get(path).slice(0, files.get(path).size, recording.mime);
    if (metadata.enhancement) { const { file, ...enhancement } = metadata.enhancement; metadata.enhancement = enhancement; metadata.enhancedBlob = files.get(file).slice(0, files.get(file).size, 'audio/wav'); }
    operations.push({ type: 'put', store: 'recordings', value: { ...metadata, id: recordingId, meetingId, talkId: remap.get(recording.talkId) } });
    if (recording.chunkCount) operations.push({ type: 'put', store: 'chunks', value: { id: uuid(), recordingId, index: 0, blob } });
  }
  for (const slide of manifest.slides) {
    const { file: path, ...metadata } = slide;
    const blob = files.get(path).slice(0, files.get(path).size, slide.mime);
    if (metadata.pptCrop) { const { file, ...pptCrop } = metadata.pptCrop; metadata.pptCrop = pptCrop; metadata.processedBlob = files.get(file).slice(0, files.get(file).size, 'image/jpeg'); }
    const timeMatch = slide.timeMatch ? { ...slide.timeMatch, recordingId: slide.timeMatch.recordingId == null ? null : remap.get(slide.timeMatch.recordingId) } : undefined;
    operations.push({ type: 'put', store: 'slides', value: { ...metadata, ...(timeMatch ? { timeMatch } : {}), id: remap.get(slide.id), meetingId, talkId: remap.get(slide.talkId), recordingId: slide.recordingId ? remap.get(slide.recordingId) : null, blob } });
  }
  for (const video of manifest.videos) {
    const { file: path, ...metadata } = video;
    const blob = files.get(path).slice(0, files.get(path).size, video.mime);
    operations.push({ type: 'put', store: 'videos', value: { ...metadata, id: remap.get(video.id), meetingId, talkId: remap.get(video.talkId), recordingId: video.recordingId == null ? null : remap.get(video.recordingId), blob } });
  }
  for (const mark of manifest.marks) operations.push({ type: 'put', store: 'marks', value: { ...mark, id: remap.get(mark.id), meetingId, talkId: remap.get(mark.talkId), recordingId: mark.recordingId ? remap.get(mark.recordingId) : null } });
  for (const transcript of manifest.transcripts) { const { files: _files, ...metadata } = transcript; operations.push({ type: 'put', store: 'transcripts', value: { ...metadata, id: remap.get(transcript.id), meetingId, talkId: remap.get(transcript.talkId), recordingId: remap.get(transcript.recordingId) } }); }
  await db.batch(operations);
  return { meetingId, slideCount: manifest.slides.length, videoCount: manifest.videos.length, transcriptCount: manifest.transcripts.length };
}
