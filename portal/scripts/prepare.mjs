// Canonical Markdown remains in docs/. Generate a temporary Starlight content tree.
import { cp, mkdir, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { execFileSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
process.chdir(fileURLToPath(new URL('../', import.meta.url)));

const docs = path.resolve('../docs');
const output = path.resolve('src/content/docs');
const base = (process.env.DOCS_BASE || '/').replace(/\/$/, '');
if (base && (!/^\/[A-Za-z0-9._~-]+(?:\/[A-Za-z0-9._~-]+)*$/.test(base) || base.split('/').some(part => part === '.' || part === '..'))) {
  throw Error('Invalid DOCS_BASE');
}
const revision = execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim();
if (!/^[0-9a-f]{40}(?:[0-9a-f]{24})?$/.test(revision)) throw Error('Invalid docs revision');
const banner = `Unreleased documentation · <a href="https://github.com/datapagan1/wifi-heatmap/tree/${revision}">source ${revision.slice(0, 7)}</a> · experimental app`;

function route(file) {
  if (file === 'index.md') return 'overview/';
  return file.replace(/(^|\/)index\.md$/, '$1').replace(/\.md$/, '/');
}

async function markdownFiles(dir, prefix = '') {
  const files = [];
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    const name = path.posix.join(prefix, entry.name);
    if (entry.isDirectory()) files.push(...await markdownFiles(path.join(dir, entry.name), name));
    else if (entry.name.endsWith('.md')) files.push(name);
  }
  return files;
}

await rm(output, { recursive: true, force: true });
await rm('public', { recursive: true, force: true });
await mkdir(output, { recursive: true });
await mkdir('public/img', { recursive: true });
const files = await markdownFiles(docs);
const known = new Set(files);
const assets = new Set();
for (const file of files) {
  if (file === 'developer/reference-module.md') continue; // Dokka module/package description, not handbook.
  const text = await readFile(path.join(docs, file), 'utf8');
  const match = text.match(/^# ([^\n]+)\n/);
  if (!match) throw Error(`Missing H1: ${file}`);
  const body = text.slice(match[0].length).replace(/\]\(([^\s)#]+\.md)(#[^)]*)?\)/g, (all, link, anchor = '') => {
    if (/^[a-z]+:/i.test(link)) return all;
    const target = path.posix.normalize(path.posix.join(path.posix.dirname(file), link));
    if (target === '../portal/README.md') return `](https://github.com/datapagan1/wifi-heatmap/blob/${revision}/portal/README.md${anchor})`;
    if (!known.has(target) || target === 'developer/reference-module.md') throw Error(`Unknown handbook target: ${file}: ${link}`);
    return `](${base}/${route(target)}${anchor})`;
  }).replace(/(\]\()([^\s)#]+\.(?:csv|json))\)/gi, (all, start, link) => {
    if (/^[a-z]+:/i.test(link)) return all;
    const target = path.posix.normalize(path.posix.join(path.posix.dirname(file), link));
    if (!target.startsWith('user-guide/depth-data/')) throw Error(`Invalid handbook download: ${file}: ${link}`);
    assets.add(target);
    return `${start}${base}/docs-assets/${target})`;
  }).replace(/(!\[[^\]]*\]\()([^\s)#]+\.(?:svg|png|jpe?g))\)/gi, (all, start, link) => {
    if (/^[a-z]+:/i.test(link)) return all;
    const target = path.posix.normalize(path.posix.join(path.posix.dirname(file), link));
    if (target.startsWith('../') || path.posix.isAbsolute(target)) throw Error(`Invalid handbook asset: ${file}: ${link}`);
    assets.add(target);
    return `${start}${base}/docs-assets/${target})`;
  }).replaceAll(/(https:\/\/github\.com\/datapagan1\/wifi-heatmap\/(?:blob|tree)\/)main\//g, `$1${revision}/`);
  const destination = path.join(output, file === 'index.md' ? 'overview.md' : file);
  await mkdir(path.dirname(destination), { recursive: true });
  const extra = file === 'developer/index.md'
    ? `\n\n[Browse the generated Kotlin implementation reference](${base}/reference/).\n`
    : '';
  await writeFile(destination, `---\ntitle: ${JSON.stringify(match[1])}\nbanner:\n  content: ${JSON.stringify(banner)}\n---\n${body}${extra}`);
}
for (const asset of assets) {
  const destination = path.join('public/docs-assets', asset);
  await mkdir(path.dirname(destination), { recursive: true });
  await cp(path.join(docs, asset), destination);
}
const landing = (await readFile('landing.mdx', 'utf8'))
  .replace('template: splash', `template: splash\nbanner:\n  content: ${JSON.stringify(banner)}`)
  .replaceAll(/(src="|href="|link: |\()\//g, `$1${base}/`);
await writeFile(path.join(output, 'index.mdx'), landing);
await cp(path.join(docs, 'heatmap.png'), 'public/img/heatmap.png');
const llms = (await readFile('../llms.txt', 'utf8'))
  .replace('Links below point to main, not a stable release.', `Links below point to source commit ${revision}, not a stable release.`)
  .replaceAll('/main/', `/${revision}/`);
await writeFile('public/llms.txt', llms);
