import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
process.chdir(fileURLToPath(new URL('../', import.meta.url)));
const env = { ...process.env, ASTRO_TELEMETRY_DISABLED: '1' };
for (const [command, ...args] of [
  [process.execPath, 'scripts/prepare.mjs'],
  ['python3', 'scripts/icon.py'],
  [process.execPath, 'node_modules/astro/bin/astro.mjs', 'build'],
]) {
  const result = spawnSync(command, args, { stdio: 'inherit', env });
  if (result.error) throw result.error;
  if (result.status !== 0) process.exit(result.status ?? 1);
}
