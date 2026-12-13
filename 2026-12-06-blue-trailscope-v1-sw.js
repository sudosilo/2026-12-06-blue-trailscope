const SHELL_CACHE = '2026-12-06-blue-trailscope-v7-shell';
const SHELL = [
  './',
  './2026-12-06-blue-trailscope-v1.html',
  './2026-12-06-blue-trailscope-v1.webmanifest',
  './2026-12-06-blue-trailscope-v1-icon.svg',
  './leaflet/leaflet.min.css',
  './leaflet/leaflet.min.js',
  './parks/2026-12-06-blue-trailscope-v1-relation1438880.json'
];
const TILE_HOSTS = ['tile.opentopomap.org', 'tile.openstreetmap.org', 'server.arcgisonline.com', 's3.amazonaws.com'];
const IMG_HOSTS = ['upload.wikimedia.org', 'inaturalist-open-data.s3.amazonaws.com', 'static.inaturalist.org', 'staticflickr.com', 'images.pexels.com', 'fbcdn.net'];
const API_HOSTS = ['api.open-meteo.com', 'commons.wikimedia.org', 'api.inaturalist.org', 'nominatim.openstreetmap.org', 'api.openverse.org', 'api.pexels.com', 'graph.mapillary.com', 'api.flickr.com', 'carto.nationalmap.gov', 'maps.clarkcountynv.gov', 'api.openstreetmap.org', 'overpass-api.de', 'overpass.kumi.systems', 'overpass.private.coffee'];

self.addEventListener('install', e => {
  e.waitUntil(caches.open(SHELL_CACHE).then(c => Promise.all(SHELL.map(u => c.add(u).catch(() => null)))).then(() => self.skipWaiting()));
});

self.addEventListener('activate', e => {
  e.waitUntil(caches.keys().then(keys => Promise.all(keys.filter(k => k.endsWith('-shell') && k !== SHELL_CACHE).map(k => caches.delete(k)))).then(() => self.clients.claim()));
});

function hostIn(url, list) {
  return list.some(h => url.hostname === h || url.hostname.endsWith('.' + h));
}

async function cacheFirst(req, name) {
  const hit = await caches.match(req.url);
  if (hit) return hit;
  try {
    const res = await fetch(req);
    if (res && (res.ok || res.type === 'opaque')) {
      const c = await caches.open(name);
      c.put(req.url, res.clone());
    }
    return res;
  } catch (err) {
    return new Response('', { status: 504 });
  }
}

async function networkFirst(req, name) {
  try {
    const res = await fetch(req);
    if (res && res.ok) {
      const c = await caches.open(name);
      c.put(req, res.clone());
    }
    return res;
  } catch (err) {
    const hit = await caches.match(req);
    if (hit) return hit;
    if (req.mode === 'navigate') {
      const page = await caches.match(new URL('./2026-12-06-blue-trailscope-v1.html', self.registration.scope).href);
      if (page) return page;
    }
    return new Response('', { status: 504 });
  }
}

self.addEventListener('fetch', e => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (hostIn(url, TILE_HOSTS)) { e.respondWith(cacheFirst(req, 'ts-tiles')); return; }
  if (hostIn(url, IMG_HOSTS)) { e.respondWith(cacheFirst(req, 'ts-img')); return; }
  if (hostIn(url, API_HOSTS)) { e.respondWith(networkFirst(req, 'ts-api')); return; }
  if (url.origin === self.location.origin) { e.respondWith(networkFirst(req, SHELL_CACHE)); }
});
