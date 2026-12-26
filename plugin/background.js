/*
 * Palco Studio — plugin do navegador (service worker).
 *
 * Conversa com o aplicativo Palco Studio pela API local em 127.0.0.1
 * (porta padrão 47810; se estiver ocupada, o app usa a próxima livre e este
 * worker procura nas 10 portas seguintes). O app precisa estar aberto.
 */

const DEFAULT_PORT = 47810;
const PORT_ATTEMPTS = 10;
const PING_TIMEOUT_MS = 900;
const REQUEST_TIMEOUT_MS = 12000;

let cachedPort = null;

/** Extrai o id de 11 caracteres de um link do YouTube (watch, youtu.be, shorts, live, embed). */
function videoIdFromUrl(url) {
  if (!url) return null;
  try {
    const parsed = new URL(url);
    if (!/(^|\.)youtube\.com$|(^|\.)youtube-nocookie\.com$/.test(parsed.hostname)) return null;
    if (parsed.pathname === '/watch') {
      const v = parsed.searchParams.get('v');
      return /^[A-Za-z0-9_-]{11}$/.test(v || '') ? v : null;
    }
    const match = parsed.pathname.match(/^\/(shorts|live|embed|v)\/([A-Za-z0-9_-]{11})/);
    return match ? match[2] : null;
  } catch (e) {
    return null;
  }
}

async function ping(port) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), PING_TIMEOUT_MS);
  try {
    const response = await fetch(`http://127.0.0.1:${port}/api/v1/ping`, {
      signal: controller.signal,
      cache: 'no-store'
    });
    if (!response.ok) return null;
    const data = await response.json();
    return data && data.app === 'Palco Studio' ? data : null;
  } catch (e) {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

/** Descobre em qual porta o app está atendendo (guarda a última que funcionou). */
async function findPort(force) {
  if (cachedPort && !force) return cachedPort;
  const stored = await chrome.storage.local.get('port');
  const candidates = [];
  if (stored && stored.port) candidates.push(stored.port);
  for (let i = 0; i < PORT_ATTEMPTS; i++) {
    const port = DEFAULT_PORT + i;
    if (!candidates.includes(port)) candidates.push(port);
  }
  for (const port of candidates) {
    if (await ping(port)) {
      cachedPort = port;
      await chrome.storage.local.set({ port });
      return port;
    }
  }
  cachedPort = null;
  return null;
}

async function api(method, path, body) {
  let port = await findPort(false);
  if (!port) port = await findPort(true);
  if (!port) return { connected: false, error: 'app_closed' };

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);
  try {
    const response = await fetch(`http://127.0.0.1:${port}/api/v1${path}`, {
      method,
      signal: controller.signal,
      cache: 'no-store',
      headers: body ? { 'Content-Type': 'application/json' } : undefined,
      body: body ? JSON.stringify(body) : undefined
    });
    const data = await response.json().catch(() => ({}));
    if (!response.ok) return { connected: true, ok: false, status: response.status, ...data };
    return { connected: true, ...data };
  } catch (e) {
    cachedPort = null;
    return { connected: false, error: 'app_closed' };
  } finally {
    clearTimeout(timer);
  }
}

/** Mostra no ícone do plugin quantos vídeos do YouTube estão na fila (ou nada, se o app estiver fechado). */
async function refreshBadge() {
  const result = await api('GET', '/queue');
  if (!result.connected) {
    await chrome.action.setBadgeText({ text: '' });
    await chrome.action.setTitle({ title: 'Palco Studio — abra o aplicativo para conectar' });
    return result;
  }
  const youtube = (result.items || []).filter((item) => !item.local);
  await chrome.action.setBadgeBackgroundColor({ color: '#FF5A4F' });
  await chrome.action.setBadgeTextColor?.({ color: '#FFFFFF' });
  await chrome.action.setBadgeText({ text: youtube.length ? String(youtube.length) : '' });
  await chrome.action.setTitle({
    title: `Palco Studio — ${youtube.length} ${youtube.length === 1 ? 'vídeo do YouTube' : 'vídeos do YouTube'} na fila`
  });
  return result;
}

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  (async () => {
    try {
      switch (message && message.type) {
        case 'palco:ping': {
          const port = await findPort(true);
          sendResponse({ connected: !!port, port });
          break;
        }
        case 'palco:queue': {
          const result = await api('GET', '/queue');
          if (result.connected) {
            const youtube = (result.items || []).filter((item) => !item.local);
            await chrome.action.setBadgeText({ text: youtube.length ? String(youtube.length) : '' });
          } else {
            await chrome.action.setBadgeText({ text: '' });
          }
          sendResponse(result);
          break;
        }
        case 'palco:add': {
          const result = await api('POST', '/queue', { videoId: message.videoId, url: message.url });
          refreshBadge();
          sendResponse(result);
          break;
        }
        case 'palco:remove': {
          const result = await api('DELETE', `/queue/${encodeURIComponent(message.id)}`);
          refreshBadge();
          sendResponse(result);
          break;
        }
        default:
          sendResponse({ connected: false, ok: false, error: 'unknown_message' });
      }
    } catch (e) {
      sendResponse({ connected: false, ok: false, error: String(e && e.message ? e.message : e) });
    }
  })();
  return true; // resposta assíncrona
});

chrome.runtime.onInstalled.addListener(() => {
  refreshBadge();
});

chrome.runtime.onStartup.addListener(() => {
  refreshBadge();
});

// Atalho de teclado (Alt+Shift+P): adiciona o vídeo da aba ativa sem abrir o popup.
chrome.commands.onCommand.addListener(async (command) => {
  if (command !== 'add-to-palco') return;
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  const videoId = videoIdFromUrl(tab && tab.url);
  if (!videoId) return;
  await api('POST', '/queue', { videoId, url: `https://www.youtube.com/watch?v=${videoId}` });
  refreshBadge();
});
