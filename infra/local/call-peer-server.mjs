// Phase 20 (docs/adr/0050): a second call endpoint for checking real calls against the phone.
//
//   node infra/local/call-peer-server.mjs            # then open http://localhost:8090/
//
// Serves call-peer.html and passes /v1/* (including the realtime WebSocket) through to the local
// backend, so the page and the API share one origin — no CORS, and `localhost` is a secure context,
// which the browser requires before it will touch a microphone. Development only: it listens on the
// loopback interface and talks to the backend at CIRAVA_BASE (default http://127.0.0.1:8080).
import http from 'node:http';
import net from 'node:net';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';

const backend = new URL(process.env.CIRAVA_BASE ?? 'http://127.0.0.1:8080');
const port = Number(process.env.PEER_PORT ?? 8090);
const page = fileURLToPath(new URL('./call-peer.html', import.meta.url));

const server = http.createServer(async (req, res) => {
  if (req.url === '/' || req.url === '/index.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(await readFile(page));
    return;
  }
  if (!req.url.startsWith('/v1/')) { res.writeHead(404); res.end(); return; }
  const upstream = http.request({ host: backend.hostname, port: backend.port, method: req.method, path: req.url, headers: { ...req.headers, host: backend.host } }, (r) => {
    res.writeHead(r.statusCode, r.headers);
    r.pipe(res);
  });
  upstream.on('error', () => { res.writeHead(502); res.end('backend unreachable'); });
  req.pipe(upstream);
});

// The realtime socket: forward the upgrade request byte for byte and splice the two connections.
server.on('upgrade', (req, socket, head) => {
  if (!req.url.startsWith('/v1/')) { socket.destroy(); return; }
  const upstream = net.connect(Number(backend.port), backend.hostname, () => {
    const headers = Object.entries({ ...req.headers, host: backend.host }).map(([k, v]) => `${k}: ${v}`).join('\r\n');
    upstream.write(`${req.method} ${req.url} HTTP/1.1\r\n${headers}\r\n\r\n`);
    if (head?.length) upstream.write(head);
    upstream.pipe(socket); socket.pipe(upstream);
  });
  upstream.on('error', () => socket.destroy());
  socket.on('error', () => upstream.destroy());
});

server.listen(port, '127.0.0.1', () => console.log(`call peer on http://localhost:${port}/ -> ${backend.origin}`));
