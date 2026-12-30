import fs from 'node:fs/promises';
import path from 'node:path';
import { createRequire } from 'node:module';
const require=createRequire(import.meta.url);
const { chromium }=require(process.env.HUIJI_PLAYWRIGHT || 'playwright');
const out=path.resolve(process.argv[2]),origin=process.argv[3]||'http://127.0.0.1:8788';
const browser=await chromium.launch({channel:process.env.HUIJI_BROWSER_CHANNEL || undefined,headless:true,args:['--autoplay-policy=no-user-gesture-required']});
let checks=0;const check=(value,label)=>{checks++;if(!value)throw Error(label)};
try{
 const context=await browser.newContext({viewport:{width:390,height:844}}),page=await context.newPage(),errors=[];
 page.on('pageerror',error=>errors.push(error.message));
 await page.goto(origin+'/icon.svg');
 await page.evaluate(()=>new Promise((resolve,reject)=>{
   const request=indexedDB.open('meeting-capture-v1',1);request.onupgradeneeded=()=>{
     const db=request.result;for(const name of ['meetings','talks','slides','recordings','chunks','marks']){const store=db.createObjectStore(name,{keyPath:'id'});if(!['meetings','chunks'].includes(name))store.createIndex('meetingId','meetingId');if(['slides','recordings','marks'].includes(name))store.createIndex('talkId','talkId');if(name==='chunks')store.createIndex('recordingId','recordingId')}
   };request.onerror=()=>reject(request.error);request.onsuccess=()=>{const db=request.result,tx=db.transaction(['meetings','talks'],'readwrite');tx.objectStore('meetings').put({id:'old-meeting',title:'升级前保留的会议',date:'2026-10-17',location:'',createdAt:1000,updatedAt:1000});tx.objectStore('talks').put({id:'old-talk',meetingId:'old-meeting',title:'升级前报告',speaker:'',tags:'',notes:'旧笔记必须保留',createdAt:1000});tx.oncomplete=()=>{db.close();resolve()};tx.onerror=()=>reject(tx.error)};
 }));
 await page.goto(origin+'/');await page.waitForFunction(()=>document.querySelector('#meeting-title').textContent==='升级前保留的会议');
 const upgraded=await page.evaluate(async()=>{const {db}=await import('./storage.js');const req=indexedDB.open('meeting-capture-v1');const version=await new Promise((resolve,reject)=>{req.onsuccess=()=>{const d=req.result;resolve(d.version);d.close()};req.onerror=()=>reject(req.error)});return{version,old:await db.get('talks','old-talk'),videos:await db.all('videos')}});
 check(upgraded.version===2&&upgraded.videos.length===0,'real IndexedDB 1→2 creates videos store');check(upgraded.old.notes==='旧笔记必须保留','real migration preserves existing reports and notes');
 await page.locator('#backup-input').setInputFiles(path.join(out,'native-video-report.zip'));
 await page.waitForFunction(()=>document.querySelector('#meeting-title').textContent==='视频报告'&&!document.querySelector('#busy-dialog').open);
 await page.locator('[data-view="library"]:visible').first().click();
 await page.waitForFunction(()=>document.querySelectorAll('#videos-list video').length===2&&[...document.querySelectorAll('#videos-list video')].every(video=>video.readyState>=1));
 const playback=await page.locator('#videos-list video').first().evaluate(async video=>{await video.play();const until=Date.now()+5000;while(video.currentTime===0&&Date.now()<until)await new Promise(resolve=>setTimeout(resolve,100));video.pause();return{duration:video.duration,currentTime:video.currentTime,width:video.videoWidth,height:video.videoHeight}});
 check(playback.duration>0&&playback.currentTime>0&&playback.width>0&&playback.height>0,'imported real MP4 plays in browser '+JSON.stringify(playback));
 const saved=await page.evaluate(async()=>{const {db}=await import('./storage.js');return{old:await db.get('talks','old-talk'),videos:(await db.all('videos')).map(value=>({mime:value.mime,bytes:value.blob.size})),overflow:document.documentElement.scrollWidth>innerWidth}});
 check(saved.old.notes==='旧笔记必须保留'&&saved.videos.length===2&&saved.videos.every(v=>v.mime==='video/mp4'&&v.bytes>0),'real import retains old data and persists video blobs');check(!saved.overflow,'390px video layout does not overflow');check(errors.length===0,'browser has no uncaught errors');
 await page.locator('#videos-list').scrollIntoViewIfNeeded();await page.screenshot({path:path.join(out,'video-browser-mobile.png'),fullPage:false});
 await fs.writeFile(path.join(out,'video-browser-results.json'),JSON.stringify({result:'passed',assertions:checks,playback,errors},null,2));
 console.log(`PASS ${checks} browser upgrade/video playback assertions`);await context.close();
}finally{await browser.close()}
