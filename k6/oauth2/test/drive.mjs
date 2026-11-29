// Runs the login CLI and plays the browser against the mock identity server.
// As a script: node test/drive.mjs <cli args...>
import { spawn } from 'node:child_process';
import { fileURLToPath, pathToFileURL } from 'node:url';

const CLI = fileURLToPath(new URL('../bin/login.mjs', import.meta.url));

export function runCli(args, env = {}) {
  const child = spawn(process.execPath, [CLI, ...args], { env: { ...process.env, ...env } });
  let stdout = '';
  let stderr = '';
  let found;
  const authUrl = new Promise((resolve) => (found = resolve));
  child.stdout.on('data', (chunk) => (stdout += chunk));
  child.stderr.on('data', (chunk) => {
    stderr += chunk;
    const match = stderr.match(/^(https?:\/\/\S+response_type=code\S*)$/m);
    if (match) found(match[1]);
  });
  const done = new Promise((resolve) => {
    child.on('close', (code) => {
      found(undefined);
      resolve({ code, stdout, stderr });
    });
  });
  return { child, authUrl, done };
}

/** Logs in on the mock login page and returns the callback URL it redirects to. */
export async function browserLogin(authUrl, username = 'alice', password = 'wonderland') {
  const page = await (await fetch(authUrl)).text();
  const requestId = page.match(/name="request_id" value="([^"]+)"/)[1];
  const response = await fetch(new URL('/oauth/login', authUrl), {
    method: 'POST',
    body: new URLSearchParams({ request_id: requestId, username, password }),
    redirect: 'manual',
  });
  return response.headers.get('location');
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  const run = runCli(process.argv.slice(2));
  const authUrl = await run.authUrl;
  if (authUrl) await fetch(await browserLogin(authUrl));
  const { code, stdout, stderr } = await run.done;
  // The authorization URL is meant to be printed; it holds no secret, token or code.
  process.stdout.write(stdout + stderr);
  process.exitCode = code;
}
