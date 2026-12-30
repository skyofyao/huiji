// Execute the deployed web archive module unchanged against native-generated ZIPs.
import fs from 'node:fs/promises';
import path from 'node:path';
import { createHash, webcrypto } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { exportMeeting, importMeeting, readStoredZip, validateManifest } from '../../web/dist/archive.js';
import { db } from '../../web/dist/storage.js';
globalThis.crypto ??= webcrypto;
const directory=path.resolve(process.argv[2] || fileURLToPath(new URL('../qa-output/archive/',import.meta.url)));
let assertions=0;
const check=(condition,message)=>{assertions++;if(!condition)throw Error(message)};
const sha=async blob=>createHash('sha256').update(Buffer.from(await blob.arrayBuffer())).digest('hex');
const canonical=value=>JSON.stringify(value,(_key,item)=>item&&typeof item==='object'&&!Array.isArray(item)?Object.fromEntries(Object.entries(item).sort(([a],[b])=>a.localeCompare(b))):item);
const results=[];
for(const name of ['native-export.zip','web-roundtrip.zip','native-empty-export.zip',...(await fs.readdir(directory)).filter(name=>name==='native-single-report.zip'||name==='native-report-with-audio.zip')]) {
  const file=new Blob([await fs.readFile(path.join(directory,name))]);
  const files=await readStoredZip(file);
  const raw=JSON.parse(await files.get('manifest.json').text());
  const manifest=validateManifest(raw);
  let operations;
  db.batch=async value=>{operations=value};
  const result=await importMeeting(file);
  check(result.slideCount===manifest.slides.length,`${name}: slide count`);
  check(result.meetingId!==manifest.meeting.id,`${name}: fresh meeting id`);
  const added=store=>operations.filter(op=>op.store===store).map(op=>op.value);
  check(added('meetings').length===1,`${name}: one meeting transaction`);
  const importedRecordings=added('recordings');
  const chunks=added('chunks');
  check(importedRecordings.length===manifest.recordings.length,`${name}: recording count`);
  for(let i=0;i<manifest.recordings.length;i++) {
    const original=manifest.recordings[i], imported=importedRecordings[i];
    check(original.mime===imported.mime,`${name}: recording MIME preserved`);
    const chunk=chunks.find(chunk=>chunk.recordingId===imported.id);
    if(original.chunkCount)check(await sha(chunk.blob)===await sha(files.get(original.file)),`${name}: audio bytes`);
    else check(!chunk && imported.status==='interrupted',`${name}: empty interruption`);
    for(const key of ['sampleRate','channels','bitsPerSample','timingVersion','timingClock','segments','events']) {
      if(raw.recordings[i][key]!=null) {
        check(canonical(original[key])===canonical(raw.recordings[i][key]),`${name}: normalize preserves recording ${key}`);
        check(canonical(imported[key])===canonical(original[key]),`${name}: import preserves recording ${key}`);
      }
    }
  }
  const importedSlides=added('slides');
  for(let i=0;i<manifest.slides.length;i++) {
    const source=manifest.slides[i],current=importedSlides[i];
    check(await sha(current.blob)===await sha(files.get(source.file)),`${name}: photo bytes ${i}`);
    if(raw.slides[i].capturedAt===null)check(source.capturedAt===null&&current.capturedAt===null&&current.createdAt===raw.slides[i].createdAt,`${name}: unknown capture time is not replaced by import time`);
    for(const key of ['alignmentSource','captureBootTimeNs','audioTimestampSource','captureTime']) {
      if(raw.slides[i][key]!=null) {
        check(canonical(source[key])===canonical(raw.slides[i][key]),`${name}: normalize preserves photo ${key}`);
        check(canonical(current[key])===canonical(source[key]),`${name}: import preserves photo ${key}`);
      }
    }
    if(source.timeMatch) {
      const expectedId=source.timeMatch.recordingId==null?null:importedRecordings[manifest.recordings.findIndex(recording=>recording.id===source.timeMatch.recordingId)].id;
      check((current.timeMatch.recordingId??null)===expectedId,`${name}: nested recording remapped ${i}`);
      check(current.timeMatch.reason===source.timeMatch.reason&&current.timeMatch.matched===source.timeMatch.matched,`${name}: photo match evidence ${i}`);
    }
    if(source.recordingId!=null) {
      const sourceIndex=manifest.recordings.findIndex(recording=>recording.id===source.recordingId);
      check(current.recordingId===importedRecordings[sourceIndex].id,`${name}: recording remapped ${i}`);
      check(current.audioOffsetMs===source.audioOffsetMs,`${name}: offset preserved ${i}`);
    }
  }
  if(name==='native-export.zip') {
    check(manifest.recordings[0].segments[0].wallClockAnchors[0].bootTimeNs==='9876543210123456','web retains exact >53-bit clock');
    const stored=new Map();for(const operation of operations){if(!stored.has(operation.store))stored.set(operation.store,[]);stored.get(operation.store).push(operation.value)}
    db.get=async (store,id)=>stored.get(store)?.find(value=>value.id===id);
    db.all=async store=>stored.get(store)||[];
    const reexport=await exportMeeting(result.meetingId);
    await fs.writeFile(path.join(directory,'native-via-web.zip'),Buffer.from(await reexport.blob.arrayBuffer()));
    const returned=validateManifest(JSON.parse(await (await readStoredZip(reexport.blob)).get('manifest.json').text()));
    check(returned.recordings[0].segments[0].wallClockAnchors[0].bootTimeNs==='9876543210123456','actual web export retains precise timing evidence');
    const gallery=returned.slides.find(slide=>slide.filename==='系统相机.png');
    check(gallery.timeMatch.recordingId===gallery.recordingId,'actual web export retains remapped nested association');
    const missing=returned.slides.find(slide=>slide.filename==='缺少时间.png');
    check(missing.capturedAt===null&&missing.createdAt!=null,'actual web export retains unknown capture time');
    const reader=await (await readStoredZip(reexport.blob)).get('index.html').text();
    check(reader.includes('拍摄时间未知 · 导入时间')&&!reader.includes('1970/1/1'),'web reader distinguishes import time from unknown capture time');
    const invalid=structuredClone(raw);invalid.slides[1].timeMatch.recordingId='stale-recording-id';
    try{validateManifest(invalid);throw Error('accepted stale nested reference')}catch(error){check(!error.message.includes('accepted stale'),'web rejects stale nested recording')}
  }
  results.push({file:name,files:files.size,slides:manifest.slides.length,recordings:manifest.recordings.length,result:'passed'});
}
const report={assertions,result:'passed',engine:'Original dist/archive.js readStoredZip + validateManifest + importMeeting, in-memory batch capture',results};
await fs.writeFile(path.join(directory,'web-interop-results.json'),JSON.stringify(report,null,2));
console.log(`PASS ${assertions} actual web archive assertions across ${results.length} native ZIPs`);
