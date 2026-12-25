(() => {
  const state = {
    self: null,
    peers: [],
    messages: [],
    currentRoom: 'all',
    unread: {},
    freeDiskBytes: 0,
    mobileView: 'list' // 'list' | 'chat'
  };

  const $ = (id) => document.getElementById(id);

  // Theme init (default dark)
  function applyTheme(theme) {
    document.documentElement.setAttribute('data-theme', theme);
    localStorage.setItem('lanflow_theme', theme);
    if (window.AndroidBridge && window.AndroidBridge.setTheme) {
      window.AndroidBridge.setTheme(theme);
    }
  }
  const savedTheme = localStorage.getItem('lanflow_theme') || 'dark';
  applyTheme(savedTheme);

  const ICONS = {
    android: '<svg class="icon" viewBox="0 0 24 24"><rect x="5" y="2" width="14" height="20" rx="2"/><line x1="12" y1="18" x2="12.01" y2="18"/></svg>',
    desktop: '<svg class="icon" viewBox="0 0 24 24"><rect x="2" y="3" width="20" height="14" rx="2"/><line x1="8" y1="21" x2="16" y2="21"/><line x1="12" y1="17" x2="12" y2="21"/></svg>',
    file: '<svg class="icon" viewBox="0 0 24 24"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>',
    video: '<svg class="icon" viewBox="0 0 24 24"><polygon points="23 7 16 12 23 17 23 7"/><rect x="1" y="5" width="15" height="14" rx="2"/></svg>',
    image: '<svg class="icon" viewBox="0 0 24 24"><rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><polyline points="21 15 16 10 5 21"/></svg>',
    copy: '<svg class="icon" viewBox="0 0 24 24"><rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>'
  };

  function esc(str) {
    return String(str || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function linkify(text) {
    return esc(text).replace(/(https?:\/\/[^\s]+)/g, '<a href="$1" target="_blank" rel="noopener">$1</a>');
  }

  function formatBytes(b) {
    if (!b || b <= 0) return '0 B';
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let i = 0;
    let v = b;
    while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
    return (i >= 2 ? v.toFixed(2) : v.toFixed(0)) + ' ' + units[i];
  }

  function formatTime(ts) {
    if (!ts) return '';
    const d = new Date(ts);
    const hh = String(d.getHours()).padStart(2, '0');
    const mm = String(d.getMinutes()).padStart(2, '0');
    return `${hh}:${mm}`;
  }

  function fileIcon(name) {
    const ext = (name || '').split('.').pop().toLowerCase();
    if (['mp4', 'mkv', 'mov', 'avi', 'webm', 'ts'].includes(ext)) return ICONS.video;
    if (['jpg', 'jpeg', 'png', 'gif', 'webp', 'heic', 'bmp'].includes(ext)) return ICONS.image;
    return ICONS.file;
  }

  let toastTimer = null;
  function toast(msg) {
    const el = $('toast');
    el.textContent = msg;
    el.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.add('hidden'), 2400);
  }

  let bannerTimer = null;
  let bannerRoomId = 'all';
  function showNotifyBanner(roomId, title, text) {
    bannerRoomId = roomId;
    $('notify-title').textContent = title;
    $('notify-text').textContent = text;
    $('notify-banner').classList.remove('hidden');
    clearTimeout(bannerTimer);
    bannerTimer = setTimeout(() => $('notify-banner').classList.add('hidden'), 4800);
  }

  function playSubtleTone() {
    try {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      const ctx = new AC();
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(660, ctx.currentTime);
      osc.frequency.exponentialRampToValueAtTime(880, ctx.currentTime + 0.08);
      gain.gain.setValueAtTime(0.04, ctx.currentTime);
      gain.gain.exponentialRampToValueAtTime(0.0001, ctx.currentTime + 0.14);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start();
      osc.stop(ctx.currentTime + 0.15);
      setTimeout(() => ctx.close().catch(() => {}), 250);
    } catch {}
  }

  function updateDocumentTitle() {
    const total = Object.values(state.unread).reduce((sum, n) => sum + (n || 0), 0);
    document.title = total > 0 ? `(${total}) LANFlow` : 'LANFlow';
  }

  function notifyIncomingMessage(msg) {
    const isSelf = state.self && msg.senderId === state.self.deviceId;
    if (isSelf) return;

    const roomLabel = msg.roomId === 'all' ? '所有人' : (msg.senderName || '设备');
    const title = msg.roomId === 'all' ? `所有人 · ${msg.senderName || '设备'}` : roomLabel;
    const preview = msg.kind === 'file'
      ? `[文件] ${(msg.file && msg.file.name) || '文件'} (${formatBytes(msg.file && msg.file.size)})`
      : (msg.text || '');

    const isMobile = window.innerWidth <= 680;
    const viewingThisRoom = !document.hidden && msg.roomId === state.currentRoom && (!isMobile || state.mobileView === 'chat');

    const allowInApp = !state.self || state.self.notifyInApp !== false;
    const allowSystem = !state.self || state.self.notifySystem !== false;

    if (!viewingThisRoom) {
      state.unread[msg.roomId] = (state.unread[msg.roomId] || 0) + 1;
      updateDocumentTitle();
      if (!document.hidden && allowInApp) {
        showNotifyBanner(msg.roomId, title, preview);
        playSubtleTone();
      }
    }

    if (document.hidden && allowSystem && !window.AndroidBridge && 'Notification' in window && Notification.permission === 'granted') {
      try {
        const n = new Notification(title, { body: preview, silent: false });
        n.onclick = () => {
          window.focus();
          selectRoom(msg.roomId);
          n.close();
        };
      } catch {}
    }
  }

  async function api(path, body) {
    const opts = body !== undefined
      ? { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }
      : { method: 'GET' };
    const res = await fetch(path, opts);
    if (!res.ok) {
      const txt = await res.text().catch(() => '');
      throw new Error(txt || res.statusText);
    }
    const ct = res.headers.get('content-type') || '';
    return ct.includes('application/json') ? res.json() : res.text();
  }

  function updateMobileMode() {
    const app = $('app');
    app.classList.remove('mobile-list', 'mobile-chat');
    if (window.innerWidth <= 680) {
      app.classList.add(state.mobileView === 'chat' ? 'mobile-chat' : 'mobile-list');
    }
  }

  function isImageName(name) {
    const ext = (name || '').split('.').pop().toLowerCase();
    return ['jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp', 'avif'].includes(ext);
  }

  function openLightbox(src, name) {
    $('lightbox-img').src = src;
    $('lightbox-name').textContent = name || '';
    $('lightbox').classList.remove('hidden');
  }

  function closeLightbox() {
    $('lightbox').classList.add('hidden');
    $('lightbox-img').src = '';
  }

  // Native Android back button / gesture handler
  window.handleAndroidBack = () => {
    const lb = $('lightbox');
    if (lb && !lb.classList.contains('hidden')) {
      closeLightbox();
      return true;
    }
    const modal = $('settings-modal');
    if (modal && !modal.classList.contains('hidden')) {
      modal.classList.add('hidden');
      return true;
    }
    if (window.innerWidth <= 680 && state.mobileView === 'chat') {
      state.mobileView = 'list';
      updateMobileMode();
      renderSidebar();
      return true;
    }
    return false;
  };

  function selectRoom(roomId) {
    state.currentRoom = roomId;
    state.unread[roomId] = 0;
    state.mobileView = 'chat';
    $('notify-banner').classList.add('hidden');
    updateDocumentTitle();
    updateMobileMode();
    renderSidebar();
    renderHeader();
    renderMessages(true);
  }

  function latestMsgForRoom(roomId) {
    let latest = null;
    for (const m of state.messages) {
      if (m.roomId === roomId && (!latest || m.timestamp > latest.timestamp)) {
        latest = m;
      }
    }
    return latest;
  }

  function previewTextForMsg(m, includeSender) {
    if (!m) return '';
    const body = m.kind === 'file'
      ? `[文件] ${(m.file && m.file.name) || '文件'}`
      : (m.text || '');
    if (includeSender && m.senderName) {
      return `${m.senderName}: ${body}`;
    }
    return body;
  }

  function renderSidebar() {
    if (state.self) {
      $('self-name').textContent = state.self.name;
    }

    const onlineCount = state.peers.filter(p => p.online).length + 1;
    const allUnread = state.unread['all'] || 0;
    const allBadge = $('all-unread');
    const allCountEl = $('all-online-count');
    if (allBadge) {
      allBadge.textContent = allUnread > 99 ? '99+' : String(allUnread);
      allBadge.classList.toggle('hidden', allUnread <= 0);
    }
    if (allCountEl) {
      allCountEl.textContent = `${onlineCount} 在线`;
      allCountEl.classList.toggle('hidden', allUnread > 0);
    }

    const allLatest = latestMsgForRoom('all');
    $('all-preview').textContent = allLatest ? previewTextForMsg(allLatest, true) : '暂无消息';
    $('all-time').textContent = allLatest ? formatTime(allLatest.timestamp) : '';
    $('nav-all').classList.toggle('active', state.currentRoom === 'all');

    // Sort devices: latest message activity rises to the top, then online devices, then name
    const sorted = [...state.peers].sort((a, b) => {
      const la = latestMsgForRoom(a.deviceId);
      const lb = latestMsgForRoom(b.deviceId);
      const ta = la ? la.timestamp : 0;
      const tb = lb ? lb.timestamp : 0;
      if (ta !== tb) return tb - ta;
      if (a.online !== b.online) return a.online ? -1 : 1;
      return (a.name || '').localeCompare(b.name || '');
    });

    const listEl = $('peer-list');
    listEl.innerHTML = sorted.map(p => {
      const active = state.currentRoom === p.deviceId ? 'active' : '';
      const offline = p.online ? '' : 'offline';
      const icon = p.platform === 'android' ? ICONS.android : ICONS.desktop;
      const unread = state.unread[p.deviceId] || 0;
      const pendingOffer = state.messages.some(m =>
        m.roomId === p.deviceId && m.kind === 'file' && m.file && m.file.status === 'offered' && m.senderId !== state.self?.deviceId
      );
      const badge = pendingOffer
        ? '<span class="unread-badge">文件</span>'
        : (unread > 0 ? `<span class="unread-badge">${unread > 99 ? '99+' : unread}</span>` : '');
      const latest = latestMsgForRoom(p.deviceId);
      const prevText = latest ? previewTextForMsg(latest, false) : (p.online ? '在线' : '离线');
      const timeText = latest ? formatTime(latest.timestamp) : '';
      return `
        <button class="nav-item ${active} ${offline}" data-room="${esc(p.deviceId)}">
          <span class="nav-icon-wrap">
            ${icon}
            <span class="status-dot ${p.online ? 'online' : ''}"></span>
          </span>
          <span class="nav-main">
            <span class="nav-row-top">
              <span class="nav-label">${esc(p.name)}</span>
              <span class="nav-time">${esc(timeText)}</span>
            </span>
            <span class="nav-row-bot">
              <span class="nav-preview">${esc(prevText)}</span>
              ${badge}
            </span>
          </span>
        </button>
      `;
    }).join('');

    listEl.querySelectorAll('.nav-item').forEach(btn => {
      btn.onclick = () => selectRoom(btn.dataset.room);
    });
  }

  function renderHeader() {
    const title = $('room-title');
    const dot = $('room-dot');
    const badge = $('room-badge');
    const openBtn = $('btn-open-public');

    if (state.currentRoom === 'all') {
      title.textContent = '所有人';
      dot.classList.add('hidden');
      const archiver = (state.self && state.self.archiveEnabled)
        ? state.self
        : state.peers.find(p => p.online && p.archiveEnabled);
      if (archiver) {
        badge.textContent = '电脑保存';
        badge.classList.remove('hidden');
      } else {
        badge.classList.add('hidden');
      }
      openBtn.classList.toggle('hidden', !(state.self && state.self.platform !== 'android'));
    } else {
      const peer = state.peers.find(p => p.deviceId === state.currentRoom);
      title.textContent = peer ? peer.name : '设备';
      dot.classList.remove('hidden');
      dot.classList.toggle('online', !!(peer && peer.online));
      badge.classList.add('hidden');
      openBtn.classList.add('hidden');
    }
  }

  function renderFileCard(m) {
    const f = m.file || {};
    const isSelf = state.self && m.senderId === state.self.deviceId;
    const isDesktop = state.self && state.self.platform !== 'android';
    const pct = f.size > 0 ? Math.min(100, Math.round((f.bytesTransferred || 0) * 100 / f.size)) : 0;
    const speed = f.speedBps > 0 ? ` · ${formatBytes(f.speedBps)}/s` : '';

    let statusLine = formatBytes(f.size);
    let subClass = '';
    let actions = '';
    let progress = '';

    if (f.status === 'transferring') {
      statusLine = `${formatBytes(f.bytesTransferred)} / ${formatBytes(f.size)} (${pct}%)${speed}`;
      progress = `<div class="progress-track"><div class="progress-fill" style="width:${pct}%"></div></div>`;
      actions = `<button class="btn-ghost" data-act="cancel" data-id="${esc(m.id)}">暂停</button>`;
    } else if (m.scope === 'public') {
      if (f.status === 'archived' || f.archivedByDeviceId) {
        statusLine = `${formatBytes(f.size)} · 已存电脑`;
        subClass = 'ok';
      } else if (f.status === 'completed' && f.localPath) {
        statusLine = `${formatBytes(f.size)} · 已下载`;
        subClass = 'ok';
      } else if (f.status === 'paused') {
        statusLine = `${formatBytes(f.bytesTransferred)} / ${formatBytes(f.size)} · 已暂停`;
      } else if (f.status === 'failed') {
        statusLine = `${formatBytes(f.size)} · 传输中断`;
        subClass = 'err';
      }

      if (f.localPath && isDesktop) {
        actions = `<button class="btn-ghost" data-act="open" data-id="${esc(m.id)}">打开目录</button>`;
      } else if (f.localPath && !isSelf) {
        actions = `<button class="btn-ghost" data-act="open" data-id="${esc(m.id)}">打开</button>`;
      } else if (!isSelf && !f.localPath) {
        const label = f.bytesTransferred > 0 ? '继续下载' : '下载';
        actions = `<button class="btn-primary" data-act="download" data-id="${esc(m.id)}">${label}</button>`;
      }
    } else {
      if (isSelf) {
        if (f.status === 'offered') statusLine = `${formatBytes(f.size)} · 等待接受`;
        else if (f.status === 'completed') { statusLine = `${formatBytes(f.size)} · 已送达`; subClass = 'ok'; }
        else if (f.status === 'declined') statusLine = `${formatBytes(f.size)} · 已拒绝`;
        else if (f.status === 'failed') statusLine = `${formatBytes(f.size)} · 中断`; subClass = 'err';
      } else {
        if (f.status === 'offered' || f.status === 'paused' || f.status === 'failed') {
          const acceptLabel = f.bytesTransferred > 0 ? '继续接收' : '接受';
          if (f.status === 'paused') statusLine = `${formatBytes(f.bytesTransferred)} / ${formatBytes(f.size)} · 已暂停`;
          else if (f.status === 'failed') { statusLine = `${formatBytes(f.size)} · 中断，可续传`; subClass = 'err'; }
          actions = `
            <button class="btn-primary" data-act="accept" data-id="${esc(m.id)}">${acceptLabel}</button>
            <button class="btn-ghost" data-act="decline" data-id="${esc(m.id)}">拒绝</button>
          `;
        } else if (f.status === 'completed') {
          statusLine = isDesktop
            ? `${formatBytes(f.size)} · 已保存`
            : `${formatBytes(f.size)} · 已存 Download/LANFlow`;
          subClass = 'ok';
          if (f.localPath) {
            actions = `<button class="btn-ghost" data-act="open" data-id="${esc(m.id)}">${isDesktop ? '打开目录' : '打开'}</button>`;
          }
        } else if (f.status === 'declined') {
          statusLine = `${formatBytes(f.size)} · 已拒绝`;
        }
      }
    }

    const canPreviewImg = isImageName(f.name)
      && (f.size || 0) <= 30 * 1024 * 1024
      && (Boolean(f.localPath) || m.scope === 'public');
    const previewUrl = `/api/preview/${encodeURIComponent(m.id)}`;
    const thumbHtml = canPreviewImg
      ? `<button type="button" class="img-thumb-btn" data-zoom="${esc(previewUrl)}" data-zoom-name="${esc(f.name)}"><img class="img-thumb" loading="lazy" src="${esc(previewUrl)}" alt="${esc(f.name)}" /></button>`
      : '';

    return `
      <div class="file-card" data-msg-id="${esc(m.id)}">
        ${thumbHtml}
        <div class="file-top">
          ${fileIcon(f.name)}
          <div class="file-info">
            <div class="file-name" title="${esc(f.name)}">${esc(f.name)}</div>
            <div class="file-sub ${subClass}">${esc(statusLine)}</div>
          </div>
        </div>
        ${progress}
        ${actions ? `<div class="file-actions">${actions}</div>` : ''}
      </div>
    `;
  }

  function scrollMessagesToBottom() {
    const box = $('messages');
    box.scrollTop = box.scrollHeight;
    $('btn-scroll-bottom').classList.add('hidden');
  }

  function renderMessages(forceScroll) {
    const box = $('messages');
    const nearBottom = (box.scrollHeight - box.scrollTop - box.clientHeight) < 120;

    const list = state.messages
      .filter(m => m.roomId === state.currentRoom)
      .sort((a, b) => a.timestamp - b.timestamp);

    if (list.length === 0) {
      box.innerHTML = '<div class="empty-state">暂无记录</div>';
      $('btn-scroll-bottom').classList.add('hidden');
      return;
    }

    box.innerHTML = list.map(m => {
      const isSelf = state.self && m.senderId === state.self.deviceId;
      const cls = isSelf ? 'self' : 'other';
      const meta = isSelf ? formatTime(m.timestamp) : `${esc(m.senderName)} · ${formatTime(m.timestamp)}`;
      const body = m.kind === 'file'
        ? renderFileCard(m)
        : `<div class="bubble"><span>${linkify(m.text)}</span><button class="copy-btn" data-copy="${esc(m.text)}" title="复制">${ICONS.copy}</button></div>`;
      return `<div class="msg ${cls}"><div class="msg-meta">${meta}</div>${body}</div>`;
    }).join('');

    box.querySelectorAll('.copy-btn').forEach(btn => {
      btn.onclick = () => copyText(btn.dataset.copy);
    });

    box.querySelectorAll('[data-act]').forEach(btn => {
      btn.onclick = () => handleFileAction(btn.dataset.act, btn.dataset.id);
    });

    box.querySelectorAll('[data-zoom]').forEach(btn => {
      btn.onclick = () => openLightbox(btn.dataset.zoom, btn.dataset.zoomName);
    });

    box.querySelectorAll('.img-thumb').forEach(img => {
      img.onload = () => {
        if (forceScroll || nearBottom) scrollMessagesToBottom();
      };
    });

    if (forceScroll || nearBottom) {
      requestAnimationFrame(scrollMessagesToBottom);
    } else {
      $('btn-scroll-bottom').classList.remove('hidden');
    }
  }

  async function copyText(text) {
    try {
      if (window.AndroidBridge && window.AndroidBridge.copyText) {
        window.AndroidBridge.copyText(text);
      } else if (navigator.clipboard) {
        await navigator.clipboard.writeText(text);
      } else {
        const ta = document.createElement('textarea');
        ta.value = text;
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        ta.remove();
      }
      toast('已复制');
    } catch {
      toast('复制失败');
    }
  }

  async function handleFileAction(act, id) {
    try {
      if (act === 'accept') await api('/api/transfer/accept', { messageId: id });
      else if (act === 'decline') await api('/api/transfer/decline', { messageId: id });
      else if (act === 'download') await api('/api/transfer/download', { messageId: id });
      else if (act === 'cancel') await api('/api/transfer/cancel', { messageId: id });
      else if (act === 'open') await api('/api/open-file', { messageId: id });
    } catch (e) {
      toast(e.message || '操作失败');
    }
  }

  function updateSendBtnState() {
    const hasText = $('msg-input').value.trim().length > 0;
    $('btn-send').classList.toggle('ready', hasText);
  }

  async function sendText() {
    const input = $('msg-input');
    const text = input.value.trim();
    if (!text) return;
    input.value = '';
    input.style.height = 'auto';
    updateSendBtnState();
    try {
      await api('/api/send-text', { roomId: state.currentRoom, text });
    } catch (e) {
      toast(e.message || '发送失败');
    }
  }

  async function triggerPickFiles() {
    if (window.AndroidBridge && window.AndroidBridge.pickFiles) {
      window.AndroidBridge.pickFiles(state.currentRoom);
      return;
    }
    try {
      const res = await api('/api/pick-files', { roomId: state.currentRoom });
      if (res && res.fallback) {
        $('file-fallback').click();
      }
    } catch {
      $('file-fallback').click();
    }
  }

  async function uploadBrowserFiles(fileList) {
    for (const file of fileList) {
      try {
        toast(`准备发送 ${file.name}`);
        const url = `/api/send-upload?roomId=${encodeURIComponent(state.currentRoom)}&filename=${encodeURIComponent(file.name)}`;
        const res = await fetch(url, {
          method: 'POST',
          headers: { 'Content-Type': 'application/octet-stream' },
          body: file
        });
        if (!res.ok) throw new Error(await res.text());
      } catch (e) {
        toast(`发送失败: ${e.message}`);
      }
    }
  }

  function upsertMessage(msg) {
    const idx = state.messages.findIndex(m => m.id === msg.id);
    if (idx >= 0) {
      state.messages[idx] = msg;
      return false;
    }
    state.messages.push(msg);
    notifyIncomingMessage(msg);
    return true;
  }

  async function loadInitialState() {
    const data = await api('/api/state');
    state.self = data.self;
    state.peers = data.peers || [];
    state.messages = data.messages || [];
    state.freeDiskBytes = data.freeDiskBytes || 0;
    renderSidebar();
    renderHeader();
    renderMessages(true);
  }

  let sseHadError = false;
  function connectEvents() {
    const es = new EventSource('/api/events');
    es.onopen = () => {
      const selfDot = document.querySelector('.sidebar-foot .dot');
      if (selfDot) selfDot.classList.add('online');
      if (sseHadError) {
        sseHadError = false;
        loadInitialState().catch(() => {});
      }
    };
    es.onmessage = (ev) => {
      try {
        const evt = JSON.parse(ev.data);
        if (evt.type === 'peers') {
          state.peers = evt.peers || [];
          renderSidebar();
          renderHeader();
        } else if (evt.type === 'message') {
          const isNew = upsertMessage(evt.message);
          renderSidebar();
          if (evt.message.roomId === state.currentRoom) {
            const isSelf = state.self && evt.message.senderId === state.self.deviceId;
            renderMessages(isSelf || isNew);
          }
        } else if (evt.type === 'self') {
          state.self = evt.self;
          renderSidebar();
          renderHeader();
        } else if (evt.type === 'sync') {
          loadInitialState();
        } else if (evt.type === 'toast') {
          toast(evt.text);
        }
      } catch {}
    };
    es.onerror = () => {
      sseHadError = true;
      const selfDot = document.querySelector('.sidebar-foot .dot');
      if (selfDot) selfDot.classList.remove('online');
      es.close();
      setTimeout(connectEvents, 2000);
    };
  }

  // Event bindings
  $('btn-close-lightbox').onclick = closeLightbox;
  $('lightbox-stage').onclick = (e) => {
    if (e.target === $('lightbox-stage')) closeLightbox();
  };
  window.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !$('lightbox').classList.contains('hidden')) {
      closeLightbox();
    }
  });
  $('notify-banner').onclick = () => {
    $('notify-banner').classList.add('hidden');
    selectRoom(bannerRoomId);
  };
  $('btn-scroll-bottom').onclick = scrollMessagesToBottom;
  $('messages').addEventListener('scroll', () => {
    const box = $('messages');
    if (box.scrollHeight - box.scrollTop - box.clientHeight < 60) {
      $('btn-scroll-bottom').classList.add('hidden');
    }
  });

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) {
      const isMobile = window.innerWidth <= 680;
      if (!isMobile || state.mobileView === 'chat') {
        state.unread[state.currentRoom] = 0;
        updateDocumentTitle();
        renderSidebar();
      }
    }
  });
  window.addEventListener('pointerdown', () => {
    if (!window.AndroidBridge && 'Notification' in window && Notification.permission === 'default') {
      Notification.requestPermission().catch(() => {});
    }
  }, { once: true });

  $('nav-all').onclick = () => selectRoom('all');
  $('btn-back').onclick = () => {
    state.mobileView = 'list';
    updateMobileMode();
    renderSidebar();
  };
  $('btn-send').onclick = sendText;
  $('btn-file').onclick = triggerPickFiles;
  $('file-fallback').onchange = (e) => {
    if (e.target.files && e.target.files.length) {
      uploadBrowserFiles(e.target.files);
      e.target.value = '';
    }
  };
  $('btn-refresh').onclick = async () => {
    await api('/api/discover', {}).catch(() => {});
    toast('正在发现设备');
  };
  $('btn-open-public').onclick = () => api('/api/open-public-dir', {}).catch(() => {});

  const input = $('msg-input');
  input.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      sendText();
    }
  });
  input.addEventListener('input', () => {
    input.style.height = 'auto';
    input.style.height = Math.min(128, input.scrollHeight) + 'px';
    updateSendBtnState();
  });

  window.addEventListener('paste', (e) => {
    const items = e.clipboardData && e.clipboardData.items;
    if (!items) return;
    const files = [];
    for (const it of items) {
      if (it.kind === 'file') {
        const f = it.getAsFile();
        if (f) files.push(f);
      }
    }
    if (files.length) {
      e.preventDefault();
      uploadBrowserFiles(files);
    }
  });

  let dragDepth = 0;
  window.addEventListener('dragenter', (e) => {
    e.preventDefault();
    dragDepth++;
    $('drop-overlay').classList.remove('hidden');
  });
  window.addEventListener('dragover', (e) => e.preventDefault());
  window.addEventListener('dragleave', () => {
    dragDepth = Math.max(0, dragDepth - 1);
    if (dragDepth === 0) $('drop-overlay').classList.add('hidden');
  });
  window.addEventListener('drop', (e) => {
    e.preventDefault();
    dragDepth = 0;
    $('drop-overlay').classList.add('hidden');
    if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files.length) {
      uploadBrowserFiles(e.dataTransfer.files);
    }
  });

  $('btn-settings').onclick = () => {
    if (!state.self) return;
    $('input-name').value = state.self.name || '';
    const isDesktop = state.self.platform !== 'android';
    $('field-public-dir').classList.toggle('hidden', !isDesktop);
    $('field-archive').classList.toggle('hidden', !isDesktop);
    if (isDesktop) {
      $('input-public-dir').value = state.self.publicDir || '';
      $('input-archive').checked = !!state.self.archiveEnabled;
    }
    $('input-notify-system').checked = state.self.notifySystem !== false;
    $('input-notify-inapp').checked = state.self.notifyInApp !== false;
    $('input-light').checked = document.documentElement.getAttribute('data-theme') === 'light';
    const saveDirHint = isDesktop
      ? `接收目录：${state.self.receivedDir || 'D:\\LANFlow\\Received'}`
      : '保存位置：内部存储/Download/LANFlow';
    $('settings-info').textContent = `${saveDirHint} · 端口 ${state.self.port} · 可用空间 ${formatBytes(state.freeDiskBytes)}`;
    $('settings-modal').classList.remove('hidden');
  };

  $('btn-close-settings').onclick = () => $('settings-modal').classList.add('hidden');
  $('settings-modal').onclick = (e) => {
    if (e.target === $('settings-modal')) $('settings-modal').classList.add('hidden');
  };
  $('input-light').onchange = (e) => {
    applyTheme(e.target.checked ? 'light' : 'dark');
  };
  $('btn-save-settings').onclick = async () => {
    const notifySystem = $('input-notify-system').checked;
    const notifyInApp = $('input-notify-inapp').checked;
    const payload = {
      name: $('input-name').value.trim(),
      notifySystem,
      notifyInApp
    };
    if (state.self && state.self.platform !== 'android') {
      payload.publicDir = $('input-public-dir').value.trim();
      payload.archiveEnabled = $('input-archive').checked;
    }
    if (notifySystem && !window.AndroidBridge && 'Notification' in window && Notification.permission === 'default') {
      Notification.requestPermission().catch(() => {});
    }
    try {
      const updated = await api('/api/settings', payload);
      state.self = updated;
      renderSidebar();
      renderHeader();
      $('settings-modal').classList.add('hidden');
      toast('已保存');
    } catch (e) {
      toast(e.message || '保存失败');
    }
  };

  window.addEventListener('resize', updateMobileMode);
  updateMobileMode();
  loadInitialState().then(connectEvents).catch(() => setTimeout(() => location.reload(), 1500));
})();
