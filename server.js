import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const ROOT_DIR = path.resolve(__dirname);
const PUBLIC_DIR = path.join(ROOT_DIR, 'public');
const PORT = Number(process.env.PORT) || 3000;
const HOST = '0.0.0.0';

const IGNORED_DIRS = new Set(['node_modules', '.git', 'public', 'build', '.gradle']);
const IGNORED_FILES = new Set(['package.json', 'package-lock.json', 'server.js']);
const ALLOWED_EXTS = new Set(['.kt', '.xml', '.kts', '.properties', '.pro', '.md', '.yml', '.yaml', '']);
const ALLOWED_DOTFILES = new Set(['.gitignore']);

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

function isAllowedProjectFile(relPath) {
  if (!relPath || relPath.includes('\0')) return false;
  const parts = relPath.split('/');
  if (parts.some((p) => p === '..' || p === '.')) return false;
  if (parts[0] && IGNORED_DIRS.has(parts[0])) return false;
  if (parts.length === 1 && IGNORED_FILES.has(parts[0])) return false;
  const base = parts[parts.length - 1];
  if (base.startsWith('.env')) return false;
  if (ALLOWED_DOTFILES.has(base)) return true;
  const ext = path.extname(base).toLowerCase();
  return ALLOWED_EXTS.has(ext) && ext !== '';
}

function collectFiles(dir, prefix = '') {
  const results = [];
  let entries;
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return results;
  }
  entries.sort((a, b) => a.name.localeCompare(b.name));
  for (const entry of entries) {
    const rel = prefix ? `${prefix}/${entry.name}` : entry.name;
    if (entry.isDirectory()) {
      if (IGNORED_DIRS.has(entry.name)) continue;
      results.push(...collectFiles(path.join(dir, entry.name), rel));
    } else if (entry.isFile() && isAllowedProjectFile(rel)) {
      const stat = fs.statSync(path.join(dir, entry.name));
      results.push({ path: rel, size: stat.size });
    }
  }
  return results;
}

function sendJson(res, status, payload) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(JSON.stringify(payload));
}

const server = http.createServer((req, res) => {
  const reqUrl = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
  const pathname = decodeURIComponent(reqUrl.pathname);

  if (pathname === '/api/health') {
    return sendJson(res, 200, { ok: true });
  }

  if (pathname === '/api/files') {
    const files = collectFiles(ROOT_DIR);
    return sendJson(res, 200, { count: files.length, files });
  }

  if (pathname === '/api/file') {
    const relPath = reqUrl.searchParams.get('path') || '';
    if (!isAllowedProjectFile(relPath)) {
      return sendJson(res, 400, { error: 'Invalid or disallowed file path' });
    }
    const resolved = path.resolve(ROOT_DIR, relPath);
    if (!resolved.startsWith(ROOT_DIR + path.sep)) {
      return sendJson(res, 403, { error: 'Access denied' });
    }
    try {
      const content = fs.readFileSync(resolved, 'utf8');
      return sendJson(res, 200, { path: relPath, content });
    } catch {
      return sendJson(res, 404, { error: 'File not found' });
    }
  }

  // Serve static files from /public with SPA fallback to index.html
  const safePath = pathname === '/' ? '/index.html' : pathname;
  const targetFile = path.resolve(PUBLIC_DIR, `.${safePath}`);
  if (!targetFile.startsWith(PUBLIC_DIR + path.sep) && targetFile !== path.join(PUBLIC_DIR, 'index.html')) {
    res.writeHead(403);
    res.end('Forbidden');
    return;
  }

  const fileToServe = fs.existsSync(targetFile) && fs.statSync(targetFile).isFile()
    ? targetFile
    : path.join(PUBLIC_DIR, 'index.html');

  try {
    const ext = path.extname(fileToServe).toLowerCase();
    const content = fs.readFileSync(fileToServe);
    res.writeHead(200, { 'Content-Type': MIME_TYPES[ext] || 'application/octet-stream' });
    res.end(content);
  } catch {
    res.writeHead(404);
    res.end('Not found');
  }
});

server.listen(PORT, HOST, () => {
  console.log(`Click preview server running at http://${HOST}:${PORT}`);
});
