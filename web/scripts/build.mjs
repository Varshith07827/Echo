#!/usr/bin/env node
/**
 * Builds the browser client straight into the Android app's assets.
 *
 * There is no bundler on purpose. The client is a handful of ES modules served
 * over a LAN from a phone, where the round-trip cost a bundler exists to
 * eliminate is a fraction of a millisecond. Skipping it means the code running
 * in the browser is the code in `src/`, line for line, which makes debugging in
 * DevTools trivial and keeps the toolchain to a single dev dependency.
 */

import { cp, mkdir, rm } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const webRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const assetRoot = resolve(webRoot, '../android/app/src/main/assets/web');
const publicDir = resolve(webRoot, 'public');

const shouldClean = process.argv.includes('--clean');

/** Runs a command, inheriting stdio, and exits the build if it fails. */
function run(command, args) {
  const result = spawnSync(command, args, {
    cwd: webRoot,
    stdio: 'inherit',
    shell: process.platform === 'win32',
  });

  if (result.error) {
    console.error(`Echo build: failed to run ${command}:`, result.error.message);
    process.exit(1);
  }
  if (result.status !== 0) {
    process.exit(result.status ?? 1);
  }
}

async function main() {
  // Always start from an empty output directory. Incremental output would let a
  // renamed or deleted source file leave a stale .js behind in the APK, which is
  // both confusing and shippable.
  await rm(assetRoot, { recursive: true, force: true });
  if (shouldClean) {
    console.log(`Echo build: removed ${assetRoot}`);
    return;
  }

  await mkdir(assetRoot, { recursive: true });

  const tscBin = resolve(
    webRoot,
    'node_modules/.bin',
    process.platform === 'win32' ? 'tsc.cmd' : 'tsc',
  );

  if (!existsSync(tscBin)) {
    console.error(
      'Echo build: TypeScript is not installed.\n' +
        'Run `npm install` in the web/ directory first.',
    );
    process.exit(1);
  }

  // tsc emits into assets/web/js as configured by tsconfig's outDir.
  run(tscBin, ['--project', 'tsconfig.json']);

  // Static files sit at the asset root so index.html is served from `/`.
  await cp(publicDir, assetRoot, { recursive: true });

  console.log(`Echo build: client written to ${assetRoot}`);
}

main().catch((error) => {
  console.error('Echo build: unexpected failure.', error);
  process.exit(1);
});
