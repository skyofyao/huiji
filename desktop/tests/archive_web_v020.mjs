// Real production web archive reader/writer, with only its IndexedDB adapter mocked.
// Usage: node tests/archive_web_v020.mjs desktop.zip web-return.zip web-dist-directory
import fs from 'node:fs/promises';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {webcrypto, createHash} from 'node:crypto';

const [inputPath, outputPath, webDist] = process.argv.slice(2);
if (!inputPath || !outputPath || !webDist) throw Error('Expected input ZIP, output ZIP, production web dist directory');
globalThis.crypto ??= webcrypto;
const archive = await import(pathToFileURL(path.join(webDist, 'archive.js')));
const {db} = await import(pathToFileURL(path.join(webDist, 'storage.js')));
const sourceBlob = new Blob([await fs.readFile(inputPath)]);
const inputFiles = await archive.readStoredZip(sourceBlob);
const source = archive.validateManifest(JSON.parse(await inputFiles.get('manifest.json').text()));
const check = (ok, message) => { if (!ok) throw Error(message); };
const hash = async blob => createHash('sha256').update(Buffer.from(await blob.arrayBuffer())).digest('hex');
let operations;
db.batch = async value => { operations = value; };
const result = await archive.importMeeting(sourceBlob);
const stores = new Map();
for (const op of operations) {
    if (!stores.has(op.store)) stores.set(op.store, []);
    stores.get(op.store).push(op.value);
}
db.get = async (store, id) => (stores.get(store) || []).find(row => row.id === id);
db.all = async store => stores.get(store) || [];
check(stores.get('talks').length === 1, 'Single-report isolation');
for (const kind of ['slides', 'recordings', 'transcripts'])
    check((stores.get(kind) || []).length === source[kind].length, `${kind} count survives production import`);
const exported = await archive.exportMeeting(result.meetingId);
const outputFiles = await archive.readStoredZip(exported.blob);
const target = archive.validateManifest(JSON.parse(await outputFiles.get('manifest.json').text()));
const signatures = async (manifest, files, kind) => {
    const values = [];
    for (const row of manifest[kind]) {
        const entry = {name: row.filename || row.name, file: await hash(files.get(row.file)), offset: row.audioOffsetMs ?? null};
        if (row.pptCrop) entry.crop = await hash(files.get(row.pptCrop.file));
        if (row.enhancement) entry.enhanced = await hash(files.get(row.enhancement.file));
        if (kind === 'recordings') for (const field of ['frames', 'durationMs', 'segments', 'events']) entry[field] = row[field];
        values.push(entry);
    }
    return values.sort((a,b) => a.name.localeCompare(b.name));
};
for (const kind of ['slides','recordings'])
    check(JSON.stringify(await signatures(source,inputFiles,kind)) === JSON.stringify(await signatures(target,outputFiles,kind)),
          `${kind} originals, derivative bytes, timing and audio offsets survive web roundtrip`);
const cleanText = rows => rows.map(row => JSON.stringify(row.segments)).sort();
check(JSON.stringify(cleanText(source.transcripts)) === JSON.stringify(cleanText(target.transcripts)), 'Subtitle corrections survive web roundtrip');
const idToSourceRecording = new Map(source.recordings.map(row => [row.id,row.name]));
const idToTargetRecording = new Map(target.recordings.map(row => [row.id,row.name]));
const photoLinks = (rows,recordings) => rows.map(row => [row.filename, recordings.get(row.recordingId) || null,row.audioOffsetMs ?? null]).sort((a,b)=>a[0].localeCompare(b[0]));
check(JSON.stringify(photoLinks(source.slides,idToSourceRecording)) === JSON.stringify(photoLinks(target.slides,idToTargetRecording)), 'No recording ID cross-link or invented link for unassociated slides');
await fs.writeFile(outputPath,Buffer.from(await exported.blob.arrayBuffer()));
console.log(JSON.stringify({result:'passed', source:'desktop v0.2', target:'production web import/export',
    counts:{slides:source.slides.length,recordings:source.recordings.length,transcripts:source.transcripts.length}}));
