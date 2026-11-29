/*
 * Lampa DL — скачивание торрентов целиком на приставку и просмотр в Lampa.
 * Работает в паре с приложением Lampa DL (сервер на 127.0.0.1:8099).
 *
 *  - Долгое нажатие OK на раздаче → «Скачать на приставку»
 *  - Меню слева → «Загрузки»: прогресс, просмотр, пауза, удаление
 *  - В карточке скачанного фильма появляется кнопка «Скачано»
 *  - После выхода из просмотра — удаление файлов (спросить / сразу / никогда)
 */
(function () {
  'use strict';

  if (window.__lampa_dl) return;
  window.__lampa_dl = true;

  var VIDEO = /\.(mkv|mp4|m4v|avi|mov|ts|m2ts|mts|webm|wmv|mpg|mpeg|vob|flv)$/i;
  var SAMPLE = /(^|[\/._ \-\[(])sample([\/._ \-\])]|$)/i;
  var KEY = 'lampa_dl_items';
  var FIELDS = ['id', 'hashString', 'name', 'percentDone', 'status', 'rateDownload', 'eta',
    'sizeWhenDone', 'files', 'error', 'errorString', 'addedDate', 'downloadedEver', 'rateUpload',
    'peersConnected', 'peersSendingToUs', 'seedsTotal', 'peersTotal'];
  var FIELDS_LIGHT = FIELDS.filter(function (f) { return f !== 'files'; });
  var ICON = '<svg viewBox="0 0 24 24" xmlns="http://www.w3.org/2000/svg"><path fill="currentColor" d="M12 16l-5-5h3V4h4v7h3l-5 5zm-7 2h14v2H5v-2z"/></svg>';

  var session = '';   // X-Transmission-Session-Id
  var watching = null; // что сейчас смотрим (для удаления после просмотра)
  var poller = null;
  var pollBusy = false;
  var lastCtl = 'content';
  var RPC_TIMEOUT = 8000;

  /* ---------------- утилиты ---------------- */

  function setting(name, def) {
    var v = Lampa.Storage.get(name, def);
    return (v === '' || v === undefined || v === null) ? def : v;
  }
  function base() { return String(setting('lampa_dl_url', 'http://127.0.0.1:8099')).replace(/\/+$/, ''); }
  function noty(text) { Lampa.Noty.show(text); }
  function fail(err) {
    noty('Lampa DL: ' + (err && err.message ? err.message : err));
  }

  function mkErr(msg) { return new Error(msg); }

  function ctl() {
    var c = Lampa.Controller.enabled();
    var n = c && c.name;
    if (n && n !== 'select' && n !== 'modal') lastCtl = n;
    return lastCtl;
  }

  function select(params) {
    setTimeout(function () { Lampa.Select.show(params); }, 100);
  }

  function withFiles(t) {
    if (t.files) return Promise.resolve(t);
    return rpc('torrent-get', { fields: FIELDS, ids: [t.id] }).then(function (a) { return a.torrents[0] || t; });
  }

  function addStyle() {
    if (document.getElementById('lampa-dl-style')) return;
    var st = document.createElement('style');
    st.id = 'lampa-dl-style';
    st.textContent =
      '.lampa-dl-btn2{display:inline-block;margin:1em 0.6em 0 0;padding:0.5em 1em;border-radius:0.3em;' +
      'background:rgba(255,255,255,0.1);border:0.15em solid transparent}' +
      '.lampa-dl-btn2.focus{background:#fff;color:#000;border-color:#4caf50}';
    document.head.appendChild(st);
  }

  function loadMap() { try { return JSON.parse(localStorage.getItem(KEY) || '{}') || {}; } catch (e) { return {}; } }
  function saveMap(m) { try { localStorage.setItem(KEY, JSON.stringify(m)); } catch (e) {} }

  function size(b) {
    if (!b) return '0 Б';
    var u = ['Б', 'КБ', 'МБ', 'ГБ', 'ТБ'], i = 0;
    while (b >= 1024 && i < u.length - 1) { b /= 1024; i++; }
    return b.toFixed(i > 1 ? 1 : 0) + ' ' + u[i];
  }
  function eta(s) {
    if (s < 0) return '—';
    var h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60);
    return h ? h + ' ч ' + m + ' мин' : (m ? m + ' мин' : '< 1 мин');
  }
  function isDone(t) { return t.percentDone >= 1; }
  function pct(t) { return Math.floor(t.percentDone * 1000) / 10 + '%'; }

  function statusText(t) {
    var s;
    if (isDone(t)) s = 'Готово · ' + size(t.sizeWhenDone);
    else if (t.status === 0) s = 'Пауза · ' + pct(t) + ' из ' + size(t.sizeWhenDone);
    else if (t.status === 1 || t.status === 2) s = t.sizeWhenDone ? 'Проверка файлов · ' + pct(t) : 'Получение метаданных…';
    else if (t.status === 3) s = 'В очереди · ' + pct(t);
    else s = pct(t) + ' из ' + size(t.sizeWhenDone) + ' · ' + size(t.rateDownload) + '/с · осталось ' + eta(t.eta) +
      ' · сиды ' + (t.peersSendingToUs || 0) + (t.seedsTotal >= 0 ? '/' + t.seedsTotal : '');
    if (t.error) s += ' · ⚠ ' + t.errorString;
    return s;
  }

  function fileUrl(path) {
    return base() + '/files/' + path.split('/').map(encodeURIComponent).join('/');
  }
  function videos(t) {
    var all = (t.files || []).filter(function (f) { return VIDEO.test(f.name); });
    var main = all.filter(function (f) { return !SAMPLE.test(f.name); });
    return (main.length ? main : all).sort(function (a, b) {
      return a.name.localeCompare(b.name, undefined, { numeric: true });
    });
  }

  function pickCard(m) {
    return {
      id: m.id, title: m.title, name: m.name,
      original_title: m.original_title, original_name: m.original_name,
      poster_path: m.poster_path, release_date: m.release_date, first_air_date: m.first_air_date,
      source: m.source || 'tmdb', method: m.name ? 'tv' : 'movie'
    };
  }

  /* ---------------- Transmission RPC ---------------- */

  function rpc(method, args, timeout) {
    var ms = timeout || RPC_TIMEOUT;
    function send() {
      var ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
      var opts = {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Transmission-Session-Id': session },
        body: JSON.stringify({ method: method, arguments: args || {} })
      };
      if (ctrl) opts.signal = ctrl.signal;
      return new Promise(function (resolve, reject) {
        var timer = setTimeout(function () {
          if (ctrl) { try { ctrl.abort(); } catch (e) {} }
          reject(mkErr('приложение Lampa DL не ответило за ' + Math.round(ms / 1000) + ' с (зависло, перегружено или не запущено). Откройте Lampa DL → «Лог»'));
        }, ms);
        fetch(base() + '/rpc', opts).then(function (r) { clearTimeout(timer); resolve(r); }, function (e) {
          clearTimeout(timer);
          reject(mkErr('нет связи с приложением Lampa DL (оно запущено?): ' + (e && e.message ? e.message : e)));
        });
      });
    }
    return send().then(function (r) {
      if (r.status === 409) {
        session = r.headers.get('X-Transmission-Session-Id') || '';
        return send();
      }
      return r;
    }).then(function (r) {
      if (!r.ok) throw mkErr('приложение Lampa DL вернуло HTTP ' + r.status);
      return r.json().catch(function () { throw mkErr('приложение Lampa DL вернуло некорректный ответ'); });
    }).then(function (j) {
      if (j.result !== 'success') throw mkErr('ошибка в приложении Lampa DL: ' + j.result);
      return j.arguments;
    });
  }

  /* ---------------- действия ---------------- */

  var SPACE_MARGIN = 200 * 1024 * 1024;

  function addTorrent(el) {
    var link = el && (el.MagnetUri || el.Link);
    if (!link) return noty('У раздачи нет ссылки для скачивания');
    var act = Lampa.Activity.active();
    var movie = act && (act.movie || act.card) || null;
    var need = parseInt(el.Size || el.size, 10) || 0;

    // даём Lampa закрыть своё меню и вернуть управление списку раздач
    setTimeout(function () {
      var back = ctl();
      ensureSpace(need, back, function () { doAdd(link, movie, el); });
    }, 150);
  }

  function doAdd(link, movie, el) {
    var card = movie ? pickCard(movie) : null;
    var title = (card && (card.title || card.name)) || (el && (el.Title || el.title)) || '';
    rpc('torrent-add', { filename: link, name: title }).then(function (a) {
      var t = a['torrent-added'] || a['torrent-duplicate'];
      var m = loadMap();
      if (!m[t.hashString]) m[t.hashString] = { name: t.name, card: card, added: Date.now(), done: false };
      else if (!m[t.hashString].card && card) m[t.hashString].card = card;
      saveMap(m);
      noty(a['torrent-duplicate'] ? 'Эта раздача уже в загрузках' : 'Загрузка начата: ' + (title || t.name));
      if (!card) noty('Загрузка добавлена без привязки к карточке фильма: карточка не определена');
      refreshCards();
      ensurePoll();
    }).catch(fail);
  }

  function freeSpace(ms) {
    return rpc('session-get', {}, ms).then(function (a) { return a['download-dir-free-space']; });
  }

  /* Хватает ли места под раздачу размером need. Если нет — предлагаем почистить. */
  function ensureSpace(need, back, go) {
    if (!need) return go();
    freeSpace().then(function (free) {
      if (typeof free !== 'number' || need + SPACE_MARGIN <= free) return go();
      cleanup(need, free, back, go);
    }).catch(function () { go(); });
  }

  /*
   * Окно очистки. need > 0 — не хватает места под новую раздачу (go — что делать дальше),
   * need = 0 — ручная очистка из меню «Загрузки».
   */
  function cleanup(need, free, back, go) {
    rpc('torrent-get', { fields: FIELDS_LIGHT }).then(function (a) {
      var ts = a.torrents.slice().sort(function (x, y) {
        return (isDone(y) - isDone(x)) || ((y.downloadedEver || 0) - (x.downloadedEver || 0));
      });
      var items = [];
      ts.forEach(function (t) {
        items.push({
          title: '🗑 ' + t.name,
          subtitle: 'занимает ' + size(t.downloadedEver) + (isDone(t) ? ' · скачано полностью' : ' · не докачано (' + pct(t) + ')'),
          t: t
        });
      });
      if (!ts.length) items.push({ title: 'Удалять нечего: загрузок нет', subtitle: 'Место занято другими файлами на флешке' });
      if (need) {
        items.push({ title: 'Всё равно скачать', subtitle: 'Загрузка встанет на паузу, если место закончится', force: true });
        items.push({ title: 'Отмена', cancel: true });
      }

      select({
        title: need
          ? 'Не хватает места: нужно ' + size(need) + ', свободно ' + size(free)
          : 'Свободно ' + size(free) + '. Что удалить?',
        items: items,
        onBack: function () {
          if (need) Lampa.Controller.toggle(back);
          else showDownloads(back);
        },
        onSelect: function (r) {
          if (r.force) { Lampa.Controller.toggle(back); return go(); }
          if (!r.t) {
            if (need) Lampa.Controller.toggle(back);
            else showDownloads(back);
            return;
          }
          select({
            title: 'Удалить «' + r.t.name + '» (' + size(r.t.downloadedEver) + ')?',
            items: [{ title: 'Да, удалить', yes: true }, { title: 'Нет' }],
            onBack: function () { cleanup(need, free, back, go); },
            onSelect: function (c) {
              if (!c.yes) return cleanup(need, free, back, go);
              removeTorrent(r.t.id, r.t.hashString, function () {
                // файлы удаляются в фоне — даём секунду и пересчитываем
                setTimeout(function () {
                  freeSpace().then(function (f) {
                    if (need && need + SPACE_MARGIN <= f) {
                      Lampa.Controller.toggle(back);
                      noty('Места хватает — начинаю загрузку');
                      go();
                    } else cleanup(need, f, back, go);
                  }).catch(fail);
                }, 1500);
              });
            }
          });
        }
      });
    }).catch(fail);
  }

  function removeTorrent(id, hash, after) {
    rpc('torrent-remove', { ids: [id], 'delete-local-data': true }).then(function () {
      var m = loadMap(); delete m[hash]; saveMap(m);
      noty('Файлы удалены');
      if (after) after();
    }).catch(fail);
  }

  function play(t, index) {
    var info = loadMap()[t.hashString];
    var card = info && info.card;
    var list = videos(t).map(function (f) {
      var item = { title: f.name.split('/').pop(), url: fileUrl(f.name), torrent_hash: t.hashString };
      if (card) { item.card = card; item.movie = card; }
      return item;
    });
    if (!list.length) return noty('В раздаче нет видеофайлов');
    watching = { id: t.id, hash: t.hashString, name: t.name, started: Date.now(), left: false };
    Lampa.Player.play(list[index || 0]);
    if (list.length > 1) Lampa.Player.playlist(list);
  }

  function choose(t, back) {
    withFiles(t).then(function (t) {
      var vids = videos(t);
      if (vids.length <= 1) { Lampa.Controller.toggle(back); return play(t, 0); }
      select({
        title: t.name,
        items: vids.map(function (f, i) { return { title: f.name.split('/').pop(), subtitle: size(f.length), index: i }; }),
        onBack: function () { actions(t, back); },
        onSelect: function (a) { Lampa.Controller.toggle(back); play(t, a.index); }
      });
    }).catch(fail);
  }

  /* ---------------- удаление после просмотра ---------------- */

  function afterWatch() {
    var w = watching;
    if (!w) return;
    watching = null;

    var mode = setting('lampa_dl_delete', 'ask');
    if (mode === 'never') return;
    if (mode === 'always') return removeTorrent(w.id, w.hash);

    var back = ctl();
    select({
      title: 'Удалить «' + w.name + '»?',
      items: [{ title: 'Удалить файлы', del: true }, { title: 'Оставить' }],
      onBack: function () { Lampa.Controller.toggle(back); },
      onSelect: function (a) {
        Lampa.Controller.toggle(back);
        if (a.del) removeTorrent(w.id, w.hash);
      }
    });
  }

  // Встроенный плеер Lampa
  function onPlayerDestroy() {
    if (!watching) return;
    var d = Date.now() - watching.started;
    if (d < 5000) return;                       // похоже на запуск внешнего плеера
    if (d < 60000) { watching = null; return; } // открыли и сразу вышли — не спрашиваем
    setTimeout(afterWatch, 400);
  }

  // Внешний плеер (Android/ExoPlayer, VLC и т.п.): ловим возврат в Lampa
  function onVisibility() {
    if (!watching) return;
    if (document.hidden) { watching.left = true; return; }
    if (!watching.left) return;
    if (Lampa.Player.opened && Lampa.Player.opened()) { watching.left = false; return; }
    if (Date.now() - watching.started < 60000) { watching = null; return; }
    setTimeout(afterWatch, 800);
  }

  /* ---------------- уведомление о завершении ---------------- */

  function ensurePoll() {
    if (!poller) poller = setInterval(poll, 30000);
    poll();
  }

  function poll() {
    var m = loadMap();
    var pending = Object.keys(m).filter(function (h) { return !m[h].done; });
    if (!pending.length) { clearInterval(poller); poller = null; return; }
    if (pollBusy) return;
    pollBusy = true;

    rpc('torrent-get', { fields: ['hashString', 'name', 'percentDone'], ids: pending }).then(function (a) {
      var m2 = loadMap(), found = {};
      a.torrents.forEach(function (t) {
        found[t.hashString] = true;
        if (!m2[t.hashString]) return;
        m2[t.hashString].name = t.name;
        if (t.percentDone >= 1 && !m2[t.hashString].done) {
          m2[t.hashString].done = true;
          noty('Скачано: ' + t.name);
        }
      });
      if (a.torrents.length) pending.forEach(function (h) { if (!found[h]) delete m2[h]; });
      saveMap(m2);
    }).catch(function () {}).then(function () { pollBusy = false; });
  }

  /* ---------------- экраны ---------------- */

  function showDownloads(back) {
    back = back || ctl();
    Promise.all([rpc('torrent-get', { fields: FIELDS_LIGHT }), freeSpace(2000).catch(function () { return null; })]).then(function (res) {
      var a = res[0], free = res[1];
      var ts = a.torrents.sort(function (x, y) { return y.addedDate - x.addedDate; });
      var rows = [{ title: '↻ Обновить', refresh: true }];
      if (ts.length) rows.push({ title: '🧹 Освободить место', subtitle: typeof free === 'number' ? 'Свободно ' + size(free) : '', clean: true, free: free });
      ts.forEach(function (t) { rows.push({ title: t.name, subtitle: statusText(t), t: t }); });
      if (!ts.length) rows.push({ title: 'Загрузок пока нет', subtitle: 'Долгое нажатие OK на раздаче → «Скачать на приставку»' });

      select({
        title: 'Загрузки' + (typeof free === 'number' ? ' · свободно ' + size(free) : ''),
        items: rows,
        onBack: function () { Lampa.Controller.toggle(back); },
        onSelect: function (r) {
          if (r.refresh) showDownloads(back);
          else if (r.clean) cleanup(0, r.free || 0, back, function () {});
          else if (r.t) actions(r.t, back);
          else Lampa.Controller.toggle(back);
        }
      });
    }).catch(function (e) { fail(e); });
  }

  /* Подробности с живым обновлением каждые 2 секунды + управление */
  function details(t, back, from) {
    addStyle();
    var html = $('<div class="lampa-dl-info" style="padding:0.5em 0;line-height:1.6;font-size:1.2em"></div>');
    var nameEl = $('<div style="font-weight:bold;margin-bottom:0.6em;word-break:break-word"></div>');
    var barWrap = $('<div style="height:0.7em;background:rgba(255,255,255,0.15);border-radius:0.35em;overflow:hidden;margin-bottom:0.8em"></div>');
    var bar = $('<div style="height:100%;width:0;background:#4caf50;transition:width 0.5s"></div>');
    var table = $('<div></div>');
    var hint = $('<div style="margin-top:0.6em;color:#ffb74d"></div>');
    var warn = $('<div style="margin-top:0.4em;color:#ef5350"></div>');
    var buttons = $('<div></div>');
    var btnMain = $('<div class="selector lampa-dl-btn2"></div>');
    var btnDel = $('<div class="selector lampa-dl-btn2">🗑 Удалить</div>');
    var btnClose = $('<div class="selector lampa-dl-btn2">Закрыть</div>');
    barWrap.append(bar);
    buttons.append(btnMain).append(btnDel).append(btnClose);
    html.append(nameEl).append(barWrap).append(table).append(hint).append(warn).append(buttons);

    var stalledSince = 0;

    function row(label, value) {
      return '<div style="display:flex;justify-content:space-between;gap:1em"><span style="opacity:0.6">' +
        label + '</span><span style="text-align:right">' + value + '</span></div>';
    }
    function render(x) {
      var done = isDone(x);
      var paused = x.status === 0;
      var st = done ? 'Готово' : paused ? 'Пауза' : (x.status === 1 || x.status === 2) ? (x.sizeWhenDone ? 'Проверка файлов' : 'Получение метаданных') :
        x.status === 3 ? 'В очереди' : 'Загрузка';
      nameEl.text(x.name);
      bar.css({ width: Math.min(100, x.percentDone * 100) + '%', background: done ? '#4caf50' : paused ? '#9e9e9e' : '#2196f3' });
      var rows = [
        row('Состояние', st),
        row('Готово', pct(x) + ' — ' + size(x.downloadedEver) + ' из ' + size(x.sizeWhenDone))
      ];
      if (!done) {
        rows.push(row('Скорость', '↓ ' + size(x.rateDownload) + '/с   ↑ ' + size(x.rateUpload) + '/с'));
        rows.push(row('Осталось', eta(x.eta)));
        rows.push(row('Сиды', (x.peersSendingToUs || 0) + ' подключено' + (x.seedsTotal >= 0 ? ' из ' + x.seedsTotal : '')));
        rows.push(row('Пиры', (x.peersConnected || 0) + ' подключено' + (x.peersTotal >= 0 ? ', личеров в рое ' + x.peersTotal : '')));
      }
      if (x.error) rows.push(row('Ошибка', '⚠ ' + x.errorString));
      table.html(rows.join(''));

      // подсказка, если загрузка «встала»
      var idle = !done && !paused && !x.rateDownload;
      if (idle) { if (!stalledSince) stalledSince = Date.now(); } else stalledSince = 0;
      if (idle && Date.now() - stalledSince > 60000) {
        hint.text(x.peersSendingToUs ? 'Скорость нулевая больше минуты. Можно подождать или удалить и выбрать другую раздачу.'
          : 'Нет подключённых сидов. Если так и останется — удалите и выберите раздачу, где больше сидов.');
      } else hint.text('');

      btnMain.text(done ? '▶ Смотреть' : paused ? '⏵ Продолжить' : '⏸ Пауза');
    }
    render(t);

    var timer = null, inflight = false, fails = 0;
    function update() {
      if (inflight) return;
      inflight = true;
      rpc('torrent-get', { fields: FIELDS_LIGHT, ids: [t.id] }).then(function (a) {
        fails = 0;
        warn.text('');
        if (a.torrents[0]) { t = a.torrents[0]; render(t); }
        else warn.text('⚠ Торрент не найден в приложении (возможно, удалён)');
      }).catch(function (e) {
        fails++;
        if (fails >= 2) warn.text('⚠ ' + (e && e.message ? e.message : e));
      }).then(function () { inflight = false; });
    }
    function stopTimer() { if (timer) clearInterval(timer); timer = null; }

    function leave(next) {
      stopTimer();
      Lampa.Modal.close();
      setTimeout(next, 200);
    }
    function exit() {
      leave(function () {
        if (from === 'card') Lampa.Controller.toggle(back);
        else actions(t, back);
      });
    }

    btnClose.on('hover:enter', exit);

    btnMain.on('hover:enter', function () {
      if (isDone(t)) return leave(function () { choose(t, back); });
      rpc(t.status === 0 ? 'torrent-start' : 'torrent-stop', { ids: [t.id] }).then(update).catch(fail);
    });

    btnDel.on('hover:enter', function () {
      var info = loadMap()[t.hashString];
      leave(function () {
        select({
          title: 'Удалить «' + t.name + '» вместе с файлами?',
          items: [
            { title: 'Да, удалить', subtitle: 'Будет освобождено ' + size(t.downloadedEver), yes: true },
            { title: 'Нет' }
          ],
          onBack: function () { details(t, back, from); },
          onSelect: function (c) {
            if (!c.yes) return details(t, back, from);
            removeTorrent(t.id, t.hashString, function () { afterDelete(info && info.card, back); });
          }
        });
      });
    });

    setTimeout(function () {
      Lampa.Modal.open({ title: 'Загрузка', html: html, size: 'medium', onBack: exit });
      timer = setInterval(update, 2000);
    }, 150);
  }

  /* После удаления — предложить сразу выбрать другую раздачу этого же фильма */
  function afterDelete(card, back) {
    if (!card) { Lampa.Controller.toggle(back); return; }
    select({
      title: 'Удалено. Что дальше?',
      items: [
        { title: '🔎 Выбрать другую раздачу', subtitle: card.title || card.name, find: true },
        { title: 'Готово' }
      ],
      onBack: function () { Lampa.Controller.toggle(back); },
      onSelect: function (a) {
        if (!a.find) return Lampa.Controller.toggle(back);
        openTorrents(card, back);
      }
    });
  }

  function openTorrents(card, back) {
    var title = card.title || card.name || '';
    var orig = card.original_title || card.original_name || '';
    try {
      Lampa.Controller.toggle(back);
      Lampa.Activity.push({
        url: '',
        title: 'Торренты',
        component: 'torrents',
        search: title,
        search_one: title,
        search_two: orig,
        movie: card,
        page: 1
      });
    } catch (e) {
      noty('Откройте карточку фильма и нажмите «Торренты»');
    }
  }

  function actions(t, back) {
    var info = loadMap()[t.hashString];
    var items = [];
    if (isDone(t)) items.push({ title: '▶ Смотреть', play: true });
    items.push({ title: '📊 Подробности', subtitle: statusText(t), info: true });
    if (info && info.card) items.push({ title: 'Открыть карточку', card: true });
    items.push(t.status === 0 ? { title: 'Продолжить загрузку', start: true } : { title: 'Приостановить', stop: true });
    items.push({ title: 'Удалить вместе с файлами', del: true });

    select({
      title: t.name,
      items: items,
      onBack: function () { showDownloads(back); },
      onSelect: function (a) {
        if (a.play) choose(t, back);
        else if (a.info) details(t, back);
        else if (a.card) {
          Lampa.Controller.toggle(back);
          Lampa.Activity.push({ url: '', component: 'full', id: info.card.id, method: info.card.method, card: info.card, source: info.card.source });
        }
        else if (a.start) rpc('torrent-start', { ids: [t.id] }).then(function () { showDownloads(back); }).catch(fail);
        else if (a.stop) rpc('torrent-stop', { ids: [t.id] }).then(function () { showDownloads(back); }).catch(fail);
        else if (a.del) {
          select({
            title: 'Удалить «' + t.name + '» вместе с файлами?',
            items: [{ title: 'Да, удалить', yes: true }, { title: 'Отмена' }],
            onBack: function () { actions(t, back); },
            onSelect: function (c) {
              if (c.yes) removeTorrent(t.id, t.hashString, function () { showDownloads(back); });
              else actions(t, back);
            }
          });
        }
        else showDownloads(back);
      }
    });
  }

  function fromCard(hashes) {
    var back = ctl();
    rpc('torrent-get', { fields: FIELDS_LIGHT, ids: hashes }).then(function (a) {
      var ts = a.torrents;
      if (!ts.length) {
        var m = loadMap(); hashes.forEach(function (h) { delete m[h]; }); saveMap(m);
        return noty('Загрузка не найдена — возможно, её удалили');
      }
      if (ts.length === 1) {
        if (isDone(ts[0])) return choose(ts[0], back);
        return details(ts[0], back, 'card');
      }
      select({
        title: 'Скачанные раздачи',
        items: ts.map(function (t) { return { title: t.name, subtitle: statusText(t), t: t }; }),
        onBack: function () { Lampa.Controller.toggle(back); },
        onSelect: function (r) { actions(r.t, back); }
      });
    }).catch(fail);
  }

  /* ---------------- встраивание в Lampa ---------------- */

  function addSettings() {
    if (!Lampa.SettingsApi) return;
    Lampa.SettingsApi.addComponent({ component: 'lampa_dl', name: 'Загрузки на приставку', icon: ICON });
    Lampa.SettingsApi.addParam({
      component: 'lampa_dl',
      param: { name: 'lampa_dl_url', type: 'input', values: '', default: 'http://127.0.0.1:8099', placeholder: 'http://127.0.0.1:8099' },
      field: { name: 'Адрес сервера', description: 'Сервер приложения Lampa DL. Обычно менять не нужно.' }
    });
    Lampa.SettingsApi.addParam({
      component: 'lampa_dl',
      param: { name: 'lampa_dl_delete', type: 'select', values: { ask: 'Спрашивать', always: 'Удалять сразу', never: 'Не удалять' }, default: 'ask' },
      field: { name: 'После просмотра', description: 'Что делать с файлами, когда вы вышли из плеера (если смотрели дольше минуты)' }
    });
  }

  function addMenu() {
    var item = $('<li class="menu__item selector" data-action="lampa_dl"><div class="menu__ico">' + ICON + '</div><div class="menu__text">Загрузки</div></li>');
    item.on('hover:enter', function () { showDownloads(); });
    $('.menu .menu__list').eq(0).append(item);
  }

  function hookTorrents() {
    Lampa.Listener.follow('torrent', function (e) {
      if (e.type === 'onlong' && e.menu) {
        e.menu.push({
          title: 'Скачать на приставку',
          onSelect: function () { addTorrent(e.element); }
        });
      }
    });
  }

  function registerBtn(btn) {
    try {
      if (Lampa.Controller.collectionAppend) Lampa.Controller.collectionAppend(btn);
      else {
        var c = Lampa.Controller.enabled(), n = c && c.name;
        if (n && n.indexOf('full') === 0) Lampa.Controller.toggle(n);
      }
    } catch (e) {}
  }

  function injectBtn(root, movieId, late) {
    var m = loadMap();
    var hashes = Object.keys(m).filter(function (h) { return m[h].card && m[h].card.id == movieId; });
    if (!hashes.length) return;
    var box = root.find('.full-start-new__buttons');
    if (!box.length) box = root.find('.full-start__buttons');
    if (!box.length || box.find('.lampa-dl-btn').length) return;
    var btn = $('<div class="full-start__button selector lampa-dl-btn">' + ICON + '<span>Загрузка</span></div>');
    btn.on('hover:enter', function () { fromCard(hashes); });
    box.append(btn);
    if (late) registerBtn(btn);
  }

  function refreshCards(tries) {
    tries = tries || 0;
    var act = Lampa.Activity.active && Lampa.Activity.active();
    if (!act || act.component !== 'full' || !act.activity) return;
    var c = Lampa.Controller.enabled(), n = c && c.name;
    if ((!n || n.indexOf('full') !== 0) && tries < 3) {
      return setTimeout(function () { refreshCards(tries + 1); }, 500);
    }
    var movieId = act.card && act.card.id || act.id;
    if (movieId) injectBtn(act.activity.render(), movieId, true);
  }

  function hookCard() {
    Lampa.Listener.follow('full', function (e) {
      if (e.type !== 'complite' || !e.data || !e.data.movie) return;
      injectBtn(e.object.activity.render(), e.data.movie.id, false);
    });
    Lampa.Listener.follow('activity', function (e) {
      if (e.type !== 'start' && e.type !== 'archive') return;
      setTimeout(function () { refreshCards(0); }, 400);
    });
  }

  function start() {
    addSettings();
    addMenu();
    hookTorrents();
    hookCard();
    if (Lampa.Player.listener) Lampa.Player.listener.follow('destroy', onPlayerDestroy);
    document.addEventListener('visibilitychange', onVisibility);
    ensurePoll();
  }

  if (window.appready) start();
  else Lampa.Listener.follow('app', function (e) { if (e.type === 'ready') start(); });
})();
