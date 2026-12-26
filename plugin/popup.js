/*
 * Palco Studio — popup do plugin.
 *
 * Mostra o vídeo do YouTube aberto na aba atual (com botão para adicionar à
 * fila do Palco Studio) e os vídeos do YouTube que já estão na fila, com
 * botão de remover. Arquivos do computador não aparecem aqui.
 */

const $ = (id) => document.getElementById(id);

let connected = false;
let items = [];            // somente vídeos do YouTube (local === false)
let currentVideo = null;   // { id, title } do vídeo aberto na aba atual
let adding = false;
let messageTimer = null;
let booted = false;        // já houve a primeira leitura da fila?
let offlineNotice = false; // já avisamos que o Palco estava fora do ar?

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

async function send(message) {
  try {
    return await chrome.runtime.sendMessage(message);
  } catch (e) {
    return { connected: false, ok: false, error: 'sem_resposta' };
  }
}

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined && text !== null) node.textContent = text;
  return node;
}

function showMessage(text, isError) {
  const box = $('message');
  box.textContent = text;
  box.classList.remove('hidden', 'error');
  if (isError) box.classList.add('error');
  clearTimeout(messageTimer);
  messageTimer = setTimeout(() => box.classList.add('hidden'), 4500);
}

function inQueue(videoId) {
  return items.some((item) => item.id === videoId);
}

// ------------------------------------------------------------ aba atual

async function loadCurrentTab() {
  let tab = null;
  try {
    [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  } catch (e) {
    tab = null;
  }
  const videoId = videoIdFromUrl(tab && tab.url);
  if (!videoId) {
    currentVideo = null;
    return;
  }
  let title = ((tab && tab.title) || '').replace(/\s*-\s*YouTube\s*$/, '').trim();
  try {
    const info = await chrome.tabs.sendMessage(tab.id, { type: 'palco:video-info' });
    if (info && info.title) title = info.title;
  } catch (e) {
    // content script ainda não carregou: usa o título da aba
  }
  currentVideo = { id: videoId, title: title || `Vídeo do YouTube (${videoId})` };
}

// ------------------------------------------------------------ renderização

function renderStatus() {
  const status = $('status');
  status.classList.toggle('online', connected);
  status.classList.toggle('offline', !connected);
  $('statusText').textContent = connected ? 'Conectado' : 'Fora do ar';
  status.title = connected
    ? 'O Palco Studio está aberto e pronto para receber vídeos'
    : 'Abra o Palco Studio neste computador para conectar';
}

function renderCurrent() {
  const card = $('current');
  if (!currentVideo) {
    card.classList.add('hidden');
    return;
  }
  card.classList.remove('hidden');
  $('currentThumb').src = `https://i.ytimg.com/vi/${currentVideo.id}/mqdefault.jpg`;
  $('currentThumb').alt = '';
  $('currentTitle').textContent = currentVideo.title;

  const button = $('addCurrent');
  const text = $('addCurrentText');
  const already = inQueue(currentVideo.id);
  button.disabled = false;
  button.classList.remove('sending');
  if (adding) {
    button.classList.add('sending');
    button.disabled = true;
    text.textContent = 'Enviando...';
    $('currentHint').textContent = '';
  } else if (already) {
    button.disabled = true;
    text.textContent = 'Na fila do Palco';
    $('currentHint').textContent = 'Este vídeo já está na fila — remova na lista abaixo se quiser.';
  } else if (!connected) {
    button.disabled = true;
    text.textContent = 'Adicionar à fila do Palco';
    $('currentHint').textContent = 'Abra o Palco Studio para adicionar.';
  } else {
    text.textContent = 'Adicionar à fila do Palco';
    $('currentHint').textContent = 'Entra no fim da fila; o download continua sendo feito pela tela Fila do app.';
  }
}

function renderList() {
  const list = $('list');
  list.textContent = '';
  const offline = !connected;
  $('offline').classList.toggle('hidden', !offline);
  document.querySelector('.section-head').classList.toggle('hidden', offline);
  $('count').textContent = connected && items.length ? String(items.length) : '';
  $('empty').classList.toggle('hidden', offline || items.length > 0);
  if (offline) return;

  items.forEach((item, index) => {
    const li = el('li', 'item');
    li.dataset.id = item.id;

    li.appendChild(el('div', 'item-index', String(index + 1).padStart(2, '0')));

    const thumb = el('img', 'thumb item-thumb');
    thumb.src = (item.thumbnailUrl && item.thumbnailUrl.startsWith('https://i.ytimg.com/'))
      ? item.thumbnailUrl
      : `https://i.ytimg.com/vi/${item.id}/mqdefault.jpg`;
    thumb.alt = '';
    thumb.loading = 'lazy';
    li.appendChild(thumb);

    const info = el('div', 'item-info');
    const title = el('div', 'item-title', item.displayTitle || item.title || item.id);
    title.title = item.label && item.title ? `${item.displayTitle}\nOriginal: ${item.title}` : (item.title || item.id);
    info.appendChild(title);

    const meta = el('div', 'item-meta');
    meta.appendChild(el('span', 'item-channel', item.channel || 'YouTube'));
    if (item.downloaded) meta.appendChild(el('span', 'tag', 'BAIXADO'));
    info.appendChild(meta);
    li.appendChild(info);

    const remove = el('button', 'remove');
    remove.type = 'button';
    remove.title = 'Remover da fila do Palco (apaga o arquivo baixado, se houver)';
    remove.setAttribute('aria-label', `Remover ${item.displayTitle || item.title} da fila`);
    remove.innerHTML = '<svg width="16" height="16" viewBox="0 0 24 24" aria-hidden="true"><path fill="currentColor" d="M6 19a2 2 0 0 0 2 2h8a2 2 0 0 0 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z"></path></svg>';
    remove.addEventListener('click', () => removeItem(item, remove));
    li.appendChild(remove);

    list.appendChild(li);
  });
}

function render() {
  renderStatus();
  if (connected) {
    renderCurrent();
  } else {
    // Fora do ar: nada de vídeo atual nem lista — só a tela explicando o que fazer.
    $('current').classList.add('hidden');
  }
  renderList();
}

// ------------------------------------------------------------ ações

async function refresh(silent) {
  const result = await send({ type: 'palco:queue' });
  const wasConnected = connected;
  connected = !!(result && result.connected);
  items = connected ? (result.items || []).filter((item) => !item.local) : [];
  if (!connected) {
    if (booted) offlineNotice = true;
    if (!silent && wasConnected) {
      showMessage('A conexão com o Palco Studio caiu. Ele ainda está aberto?', true);
    }
  } else if (offlineNotice) {
    offlineNotice = false;
    showMessage('Palco Studio conectado — a fila está atualizada.');
  }
  booted = true;
  render();
}

async function addCurrent() {
  if (!currentVideo || adding) return;
  adding = true;
  renderCurrent();
  const result = await send({ type: 'palco:add', videoId: currentVideo.id, url: `https://www.youtube.com/watch?v=${currentVideo.id}` });
  adding = false;
  if (result && result.connected && result.ok) {
    if (result.added) {
      showMessage(`Adicionado à fila: ${(result.item && result.item.displayTitle) || currentVideo.title}`);
    } else if (result.already) {
      showMessage('Este vídeo já estava na fila.');
    }
    await refresh(true);
  } else if (result && result.connected === false) {
    connected = false;
    showMessage('O Palco Studio não está aberto neste computador.', true);
    render();
  } else {
    showMessage('Não foi possível adicionar o vídeo. Tente de novo.', true);
    renderCurrent();
  }
}

async function removeItem(item, button) {
  button.disabled = true;
  const row = button.closest('.item');
  if (row) row.classList.add('removing');
  const result = await send({ type: 'palco:remove', id: item.id });
  if (result && result.connected && result.ok) {
    showMessage(`Removido da fila: ${item.displayTitle || item.title}`
      + (result.deletedFile ? ' (arquivo baixado apagado)' : ''));
    await refresh(true);
  } else if (result && result.connected === false) {
    connected = false;
    showMessage('O Palco Studio não está aberto neste computador.', true);
    render();
  } else {
    showMessage('Não foi possível remover — o item pode já ter saído da fila.', true);
    await refresh(true);
  }
}

// ------------------------------------------------------------ início

document.addEventListener('DOMContentLoaded', async () => {
  $('addCurrent').addEventListener('click', addCurrent);
  $('refresh').addEventListener('click', async () => {
    $('refresh').disabled = true;
    await refresh(false);
    $('refresh').disabled = false;
  });
  $('retry').addEventListener('click', async () => {
    const button = $('retry');
    const probe = $('offlineProbe');
    button.disabled = true;
    button.textContent = 'Procurando...';
    probe.classList.remove('hidden');
    await send({ type: 'palco:ping' });
    await refresh(true);
    probe.classList.add('hidden');
    button.textContent = 'Tentar de novo';
    button.disabled = false;
    if (!connected) {
      showMessage('Ainda não encontramos o Palco Studio. Confira se ele está aberto neste computador.', true);
    }
  });

  await loadCurrentTab();
  render();
  await refresh(true);

  // Mantém a lista em dia enquanto o popup está aberto (o operador pode estar mexendo na fila no app).
  // Fora do ar, a mesma consulta serve de reconexão automática a cada 2,5 s.
  setInterval(() => {
    if (!adding && document.visibilityState === 'visible') refresh(true);
  }, 2500);
});
