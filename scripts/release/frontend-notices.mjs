import { copyFile, mkdir, readFile, readdir } from 'node:fs/promises';
import { join } from 'node:path';

const destination = process.argv[2];
if (!destination) throw new Error('Supply a destination directory for frontend notices');

const lockfile = JSON.parse(await readFile('package-lock.json', 'utf8'));
const noticeName = /^(?:licen[cs]e|copying|notice|copyright|third[-_ ]party)(?:[._-]|$)/i;
await mkdir(destination, { recursive: true });

for (const directory of Object.keys(lockfile.packages)) {
  if (!directory.startsWith('node_modules/')) continue;
  const entries = await readdir(directory, { withFileTypes: true }).catch((error) => {
    // Optional native packages for other platforms are in the lockfile only.
    if (error.code === 'ENOENT') return [];
    throw error;
  });
  const notices = entries.filter((entry) => entry.isFile() && noticeName.test(entry.name));
  if (!notices.length) continue;
  const target = join(destination, directory);
  await mkdir(target, { recursive: true });
  await Promise.all(notices.map((entry) => copyFile(join(directory, entry.name), join(target, entry.name))));
}
