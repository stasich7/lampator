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
    'sizeWhenDone', 'files', 'error', 'errorString', 'addedDate'];
  var ICON = '<svg viewBox="0 0 24 24" xmlns="http://www.w3.org/2000/svg"><path fill="currentColor" d="M12 16l-5-5h3V4h4v7h3l-5 5zm-7 2h14v2H5v-2z"/></svg>';

  var session = '';   // X-Transmission-Session-Id
  var watching = null; // что сейчас смотрим (для удаления после просмотра)
  var poller = null;

  /* ---------------- утилиты ---------------- */

  function setting(name, def) {
    var v = Lampa.Storage.get(name, def);
    return (v === '' || v === undefined || v === null) ? def : v;
  }
  function base() { return String(setting('lampa_dl_url', 'http://127.0.0.1:8099')).replace(/\/+$/, ''); }
  function noty(text) { Lampa.Noty.show(text); }
  function fail(err) {
    noty('Lampa DL: нет связи с приложением Lampa DL (оно запущено?) — ' + (err && err.message ? err.message : err));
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
    else if (t.status === 1 || t.status === 2) s = 'Проверка файлов · ' + pct(t);
    else if (t.status === 3) s = 'В очереди · ' + pct(t);
    else s = pct(t) + ' из ' + size(t.sizeWhenDone) + ' · ' + size(t.rateDownload) + '/с · осталось ' + eta(t.eta);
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

  function rpc(method, args) {
    function send() {
      return fetch(base() + '/rpc', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Transmission-Session-Id': session },
        body: JSON.stringify({ method: method, arguments: args || {} })
      });
    }
    return send().then(function (r) {
      if (r.status === 409) { // Transmission выдал новый session id — повторяем
        session = r.headers.get('X-Transmission-Session-Id') || '';
        return send();
      }
      return r;
    }).then(function (r) {
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.json();
    }).then(function (j) {
      if (j.result !== 'success') throw new Error(j.result);
      return j.arguments;
    });
  }

  /* ---------------- действия ---------------- */

  function addTorrent(el) {
    var link = el && (el.MagnetUri || el.Link);
    if (!link) return noty('У раздачи нет ссылки для скачивания');
    var act = Lampa.Activity.active();
    var movie = act && (act.movie || act.card) || null;

    rpc('torrent-add', { filename: link }).then(function (a) {
      var t = a['torrent-added'] || a['torrent-duplicate'];
      var m = loadMap();
      m[t.hashString] = { name: t.name, card: movie ? pickCard(movie) : null, added: Date.now(), done: false };
      saveMap(m);
      noty(a['torrent-duplicate'] ? 'Эта раздача уже в загрузках' : 'Загрузка начата: ' + t.name);
      ensurePoll();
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
    var list = videos(t).map(function (f) {
      return { title: f.name.split('/').pop(), url: fileUrl(f.name) };
    });
    if (!list.length) return noty('В раздаче нет видеофайлов');
    watching = { id: t.id, hash: t.hashString, name: t.name, started: Date.now(), left: false };
    Lampa.Player.play(list[index || 0]);
    if (list.length > 1) Lampa.Player.playlist(list);
  }

  function choose(t, back) {
    var vids = videos(t);
    if (vids.length <= 1) { Lampa.Controller.toggle(back); return play(t, 0); }
    Lampa.Select.show({
      title: t.name,
      items: vids.map(function (f, i) { return { title: f.name.split('/').pop(), subtitle: size(f.length), index: i }; }),
      onBack: function () { actions(t, back); },
      onSelect: function (a) { Lampa.Controller.toggle(back); play(t, a.index); }
    });
  }

  /* ---------------- удаление после просмотра ---------------- */

  function afterWatch() {
    var w = watching;
    if (!w) return;
    watching = null;

    var mode = setting('lampa_dl_delete', 'ask');
    if (mode === 'never') return;
    if (mode === 'always') return removeTorrent(w.id, w.hash);

    var back = Lampa.Controller.enabled().name;
    Lampa.Select.show({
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
      pending.forEach(function (h) { if (!found[h]) delete m2[h]; }); // удалили вне Lampa
      saveMap(m2);
    }).catch(function () {});
  }

  /* ---------------- экраны ---------------- */

  function showDownloads(back) {
    back = back || Lampa.Controller.enabled().name;
    rpc('torrent-get', { fields: FIELDS }).then(function (a) {
      var ts = a.torrents.sort(function (x, y) { return y.addedDate - x.addedDate; });
      var rows = [{ title: '↻ Обновить', refresh: true }];
      ts.forEach(function (t) { rows.push({ title: t.name, subtitle: statusText(t), t: t }); });
      if (!ts.length) rows.push({ title: 'Загрузок пока нет', subtitle: 'Долгое нажатие OK на раздаче → «Скачать на приставку»' });

      Lampa.Select.show({
        title: 'Загрузки',
        items: rows,
        onBack: function () { Lampa.Controller.toggle(back); },
        onSelect: function (r) {
          if (r.refresh) showDownloads(back);
          else if (r.t) actions(r.t, back);
          else Lampa.Controller.toggle(back);
        }
      });
    }).catch(function (e) { fail(e); });
  }

  function actions(t, back) {
    var info = loadMap()[t.hashString];
    var items = [];
    if (isDone(t)) items.push({ title: '▶ Смотреть', play: true });
    else items.push({ title: 'Ещё скачивается', subtitle: statusText(t), refresh: true });
    if (info && info.card) items.push({ title: 'Открыть карточку', card: true });
    items.push(t.status === 0 ? { title: 'Продолжить загрузку', start: true } : { title: 'Приостановить', stop: true });
    items.push({ title: 'Удалить вместе с файлами', del: true });

    Lampa.Select.show({
      title: t.name,
      items: items,
      onBack: function () { showDownloads(back); },
      onSelect: function (a) {
        if (a.play) choose(t, back);
        else if (a.card) {
          Lampa.Controller.toggle(back);
          Lampa.Activity.push({ url: '', component: 'full', id: info.card.id, method: info.card.method, card: info.card, source: info.card.source });
        }
        else if (a.start) rpc('torrent-start', { ids: [t.id] }).then(function () { showDownloads(back); }).catch(fail);
        else if (a.stop) rpc('torrent-stop', { ids: [t.id] }).then(function () { showDownloads(back); }).catch(fail);
        else if (a.del) {
          Lampa.Select.show({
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
    var back = Lampa.Controller.enabled().name;
    rpc('torrent-get', { fields: FIELDS, ids: hashes }).then(function (a) {
      var ts = a.torrents;
      if (!ts.length) {
        var m = loadMap(); hashes.forEach(function (h) { delete m[h]; }); saveMap(m);
        return noty('Загрузка не найдена — возможно, её удалили');
      }
      if (ts.length === 1) {
        if (isDone(ts[0])) return choose(ts[0], back);
        return noty(ts[0].name + ': ' + statusText(ts[0]));
      }
      Lampa.Select.show({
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

  function hookCard() {
    Lampa.Listener.follow('full', function (e) {
      if (e.type !== 'complite' || !e.data || !e.data.movie) return;
      var movie = e.data.movie, m = loadMap();
      var hashes = Object.keys(m).filter(function (h) { return m[h].card && m[h].card.id == movie.id; });
      if (!hashes.length) return;

      var root = e.object.activity.render();
      var box = root.find('.full-start-new__buttons');
      if (!box.length) box = root.find('.full-start__buttons');
      if (!box.length || box.find('.lampa-dl-btn').length) return;

      var btn = $('<div class="full-start__button selector lampa-dl-btn">' + ICON + '<span>Скачано</span></div>');
      btn.on('hover:enter', function () { fromCard(hashes); });
      box.append(btn);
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
