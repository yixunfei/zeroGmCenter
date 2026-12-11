import { spawn } from 'node:child_process';

const isWindows = process.platform === 'win32';
const command = isWindows ? 'cmd.exe' : 'npm';
const args = isWindows ? ['/d', '/s', '/c', 'scripts\\start-dev.bat'] : ['run', 'start-dev'];

if (!isWindows) {
  const child = spawn('bash', ['scripts/start-dev.sh'], { stdio: 'inherit' });
  child.on('exit', (code, signal) => process.exit(code ?? (signal ? 1 : 0)));
} else {
  const child = spawn(command, args, { stdio: 'inherit' });
  child.on('exit', (code, signal) => process.exit(code ?? (signal ? 1 : 0)));
}
