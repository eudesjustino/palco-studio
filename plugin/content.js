/*
 * Palco Studio — conteúdo injetado no YouTube.
 *
 * Coloca um botão "Adicionar à fila" ao lado de curtir/compartilhar na página
 * do vídeo (e um botão flutuante nos Shorts). O botão mostra o estado atual:
 * adicionar → enviando → na fila (ou aviso se o Palco Studio não estiver aberto).
 */

(() => {
  const PILL_ID = 'palco-add-btn';
  const FLOAT_ID = 'palco-add-float';
  const ID_PATTERN = /^[A-Za-z0-9_-]{11}$/;

  let lastVideoId = null;
  let state = 'idle'; // idle | sending | added | error
  let errorText = '';
  let queueIds = null; // Set com os ids do YouTube que já estão na fila (null = ainda não consultado)
  let tickTimer = null;
  let errorTimer = null;
  let hostMissingSince = 0;

  function videoIdFromLocation() {
    try {
      const url = new URL(location.href);
      if (url.pathname === '/watch') {
        const v = url.searchParams.get('v');
        return ID_PATTERN.test(v || '') ? v : null;
      }
      const match = url.pathname.match(/^\/(shorts|live|embed)\/([A-Za-z0-9_-]{11})/);
      return match ? match[2] : null;
    } catch (e) {
      return null;
    }
  }

  function isShorts() {
    return location.pathname.startsWith('/shorts');
  }

  function titleFromPage() {
    const heading = document.querySelector(
      'ytd-watch-metadata h1 yt-formatted-string, h1.ytd-video-primary-info-renderer, ytd-reel-video-renderer h2, #shorts-player ~ * h2'
    );
    const raw = (heading && heading.textContent ? heading.textContent : document.title || '').trim();
    return raw.replace(/\s*-\s*YouTube\s*$/, '').trim();
  }

  function iconSvg() {
    return '<svg width="20" height="20" viewBox="0 0 24 24" aria-hidden="true" focusable="false">'
      + '<rect x="1" y="1" width="22" height="22" rx="6" fill="#FF5A4F"></rect>'
      + '<path d="M10 7.6v8.8l7-4.4z" fill="#ffffff"></path></svg>';
  }

  function label() {
    if (state === 'sending') return 'Enviando...';
    if (state === 'added') return 'Na fila do Palco';
    if (state === 'error') return errorText || 'Palco Studio não está aberto';
    return 'Adicionar à fila';
  }

  function tooltip() {
    if (state === 'added') return 'Este vídeo já está na fila do Palco Studio';
    if (state === 'error') return 'Abra o Palco Studio neste computador e tente de novo';
    if (state === 'sending') return 'Enviando para o Palco Studio...';
    return 'Adicionar este vídeo à fila do Palco Studio (atalho: Alt+Shift+P)';
  }

  function render(button) {
    if (!button) return;
    button.classList.toggle('palco-added', state === 'added');
    button.classList.toggle('palco-error', state === 'error');
    button.classList.toggle('palco-sending', state === 'sending');
    button.setAttribute('aria-label', tooltip());
    button.title = tooltip();
    button.innerHTML = iconSvg() + '<span class="palco-btn-text">' + label() + '</span>';
  }

  function renderAll() {
    render(document.getElementById(PILL_ID));
    render(document.getElementById(FLOAT_ID));
  }

  async function onClick(event) {
    if (event) {
      event.preventDefault();
      event.stopPropagation();
    }
    const videoId = videoIdFromLocation();
    if (!videoId || state === 'sending') return;
    if (state === 'added') {
      return; // já está na fila do Palco
    }
    clearTimeout(errorTimer);
    state = 'sending';
    renderAll();
    let result = null;
    try {
      result = await chrome.runtime.sendMessage({
        type: 'palco:add',
        videoId,
        url: `https://www.youtube.com/watch?v=${videoId}`
      });
    } catch (e) {
      result = null;
    }
    if (result && result.connected && result.ok && (result.added || result.already)) {
      state = 'added';
      if (queueIds) queueIds.add(videoId);
    } else if (result && result.connected === false) {
      state = 'error';
      errorText = 'Palco Studio não está aberto';
    } else {
      state = 'error';
      errorText = 'Não foi possível adicionar';
    }
    renderAll();
    if (state === 'error') {
      errorTimer = setTimeout(() => {
        if (state === 'error') {
          state = 'idle';
          errorText = '';
          renderAll();
        }
      }, 5000);
    }
  }

  function makeButton(id, floating) {
    const button = document.createElement('div');
    button.id = id;
    button.className = 'palco-pill' + (floating ? ' palco-float' : '');
    button.setAttribute('role', 'button');
    button.setAttribute('tabindex', '0');
    button.addEventListener('click', onClick);
    button.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') onClick(event);
    });
    return button;
  }

  function removeFloating() {
    const floating = document.getElementById(FLOAT_ID);
    if (floating) floating.remove();
  }

  function ensureFloating() {
    let floating = document.getElementById(FLOAT_ID);
    if (!floating) {
      floating = makeButton(FLOAT_ID, true);
      (document.body || document.documentElement).appendChild(floating);
    }
    render(floating);
  }

  function syncStateWithQueue() {
    const videoId = videoIdFromLocation();
    if (videoId && queueIds) {
      if (state === 'idle' || state === 'added') {
        state = queueIds.has(videoId) ? 'added' : 'idle';
      }
    }
  }

  function tick() {
    const videoId = videoIdFromLocation();
    if (!videoId) {
      const pill = document.getElementById(PILL_ID);
      if (pill) pill.remove();
      removeFloating();
      lastVideoId = null;
      return;
    }
    if (videoId !== lastVideoId) {
      lastVideoId = videoId;
      state = 'idle';
      errorText = '';
      hostMissingSince = 0;
      syncStateWithQueue();
    }

    if (isShorts()) {
      const pill = document.getElementById(PILL_ID);
      if (pill) pill.remove();
      ensureFloating();
      return;
    }

    let pill = document.getElementById(PILL_ID);
    if (!pill) {
      const host = document.querySelector('ytd-watch-metadata #actions #top-level-buttons-computed')
        || document.querySelector('#top-level-buttons-computed');
      if (host) {
        pill = makeButton(PILL_ID, false);
        host.appendChild(pill);
        hostMissingSince = 0;
      } else {
        // Layout desconhecido ou página ainda carregando: depois de 2,5 s mostra o botão flutuante.
        if (!hostMissingSince) hostMissingSince = Date.now();
        if (Date.now() - hostMissingSince > 2500) ensureFloating();
        return;
      }
    }
    removeFloating();
    render(pill);
  }

  function schedule(delay) {
    clearTimeout(tickTimer);
    tickTimer = setTimeout(tick, delay);
  }

  async function refreshQueueState() {
    try {
      const result = await chrome.runtime.sendMessage({ type: 'palco:queue' });
      if (result && result.connected && Array.isArray(result.items)) {
        queueIds = new Set(result.items.filter((item) => !item.local).map((item) => item.id));
        syncStateWithQueue();
        renderAll();
      }
    } catch (e) {
      // app fechado ou service worker reiniciando: mantém o estado atual
    }
  }

  // O YouTube é uma SPA: avisa quando a navegação interna termina.
  document.addEventListener('yt-navigate-finish', () => {
    schedule(60);
    refreshQueueState();
  });
  document.addEventListener('yt-page-data-updated', () => schedule(120));

  // Re-renderizações do YouTube podem remover o botão: recoloca quando sumir.
  const observer = new MutationObserver(() => {
    if (!document.getElementById(PILL_ID) && !document.getElementById(FLOAT_ID)) schedule(180);
  });
  observer.observe(document.documentElement, { childList: true, subtree: true });

  // O popup pode pedir o título real da página.
  chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
    if (message && message.type === 'palco:video-info') {
      sendResponse({ videoId: videoIdFromLocation(), title: titleFromPage() });
      return false;
    }
    return false;
  });

  schedule(0);
  refreshQueueState();
})();
