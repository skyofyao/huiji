import fs from 'node:fs';
import path from 'node:path';
import { createHash } from 'node:crypto';

const dist = path.join(import.meta.dirname, 'dist');
const files = fs.readdirSync(dist).filter(name => name !== 'sw.js').sort();
const hash = createHash('sha256');
for (const name of files) hash.update(fs.readFileSync(path.join(dist, name)));
const file = path.join(dist, 'sw.js');
fs.writeFileSync(file, fs.readFileSync(file, 'utf8').replace(/const CACHE='[^']+';/, `const CACHE='huiji-shell-${hash.digest('hex').slice(0, 16)}';`));
console.log('Offline release updated.');
