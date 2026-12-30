import fs from 'node:fs/promises';
import path from 'node:path';
import { webcrypto,createHash } from 'node:crypto';
import { db } from '../../web/dist/storage.js';
import { importMeeting,exportMeeting,readStoredZip,validateManifest,createStoredZip } from '../../web/dist/archive.js';
globalThis.crypto ??= webcrypto;
const directory=path.resolve(process.argv[2]);
const file=new Blob([await fs.readFile(path.join(directory,'native-video-report.zip'))]);
const files=await readStoredZip(file),raw=JSON.parse(await files.get('manifest.json').text());
let checks=0,operations;
const check=(value,label)=>{checks++;if(!value)throw Error(label)};
const digest=async blob=>createHash('sha256').update(Buffer.from(await blob.arrayBuffer())).digest('hex');
const reject=async(fn,label)=>{try{await fn()}catch{checks++;return}throw Error('Accepted '+label)};
db.batch=async value=>{operations=value};
const result=await importMeeting(file),videos=operations.filter(op=>op.store==='videos').map(op=>op.value),recordings=operations.filter(op=>op.store==='recordings').map(op=>op.value);
check(result.videoCount===2&&videos.length===2,'web imports both native videos');
for(let i=0;i<videos.length;i++){
  const current=videos[i],original=raw.videos[i];
  check(await digest(current.blob)===await digest(files.get(original.file)),'web exact MP4 bytes');
  check(current.id!==original.id,'web fresh video ID');
  check(current.recordingId===recordings[0].id&&current.talkId===recordings[0].talkId,'web remaps WAV association within report');
  for(const key of ['hasAudio','muxStatus','videoStartBootTimeNs','videoEndBootTimeNs','audioHasGaps','note','error','rotation'])check(current[key]===original[key],`web preserves video ${key}`);
}
const stores=new Map();for(const op of operations){if(!stores.has(op.store))stores.set(op.store,[]);stores.get(op.store).push(op.value)}
db.get=async(kind,id)=>stores.get(kind)?.find(value=>value.id===id);db.all=async kind=>stores.get(kind)||[];
const returned=await exportMeeting(result.meetingId);await fs.writeFile(path.join(directory,'video-via-web.zip'),Buffer.from(await returned.blob.arrayBuffer()));
const returnedFiles=await readStoredZip(returned.blob),manifest=validateManifest(JSON.parse(await returnedFiles.get('manifest.json').text()));
check(manifest.version===2&&manifest.videos.length===2,'web re-export declares v2 video schema');
for(const v of manifest.videos)check(await digest(returnedFiles.get(v.file))===await digest(files.get(raw.videos[0].file)),'web re-export original MP4 bytes');
const reader=await returnedFiles.get('index.html').text(),summary=await returnedFiles.get('summary.md').text();
check(reader.includes('<video controls')&&!reader.includes('<script>备注</script>'),'web offline reader video plus escaped text');
check(summary.includes('视频：[')&&summary.includes('videoStartBootTimeNs')===false,'web summary links videos');
await reject(()=>validateManifest({...raw,version:1}),'v1 containing video');
const missing=structuredClone(raw);delete missing.videos;await reject(()=>validateManifest(missing),'v2 missing videos');
for(const key of ['recordingId','mime','muxStatus','hasAudio','videoEndBootTimeNs']){const invalid=structuredClone(raw);invalid.videos[0][key]=key==='hasAudio'?false:key==='mime'?'audio/mp4':key==='muxStatus'?'pending':key==='videoEndBootTimeNs'?'1':'stale-wav';await reject(()=>validateManifest(invalid),'invalid '+key)}
const originalOps=operations;operations=undefined;
const truncated=await createStoredZip([...files].map(([name,data])=>({name,data:name===raw.videos[0].file?data.slice(0,data.size-10):data})));
await reject(()=>importMeeting(truncated),'truncated video MP4 with recomputed CRC');check(operations===undefined,'invalid video import changes no database');
const undeclared=await createStoredZip([...files].map(([name,data])=>({name,data})).concat({name:'media/videos/hidden.mp4',data:files.get(raw.videos[0].file)}));
await reject(()=>importMeeting(undeclared),'undeclared extra video');check(operations===undefined,'extra video import changes no database');
operations=originalOps;
await fs.writeFile(path.join(directory,'video-web-results.json'),JSON.stringify({result:'passed',assertions:checks,fixture:'native-video-report.zip',returned:'video-via-web.zip'},null,2));
console.log(`PASS ${checks} actual web video archive assertions`);
