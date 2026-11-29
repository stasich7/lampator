package ru.lampadl;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/** Главный экран: статус сервера, адрес плагина и список загрузок с живым прогрессом. */
public class MainActivity extends Activity {

    private TextView status;
    private TextView list;
    private TextView upd;
    private Button updBtn;
    private Updater.Info pending;
    private boolean busy;
    private volatile boolean showLog;
    private Thread renderThread;
    private volatile String renderResult;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private HandlerThread worker;
    private Handler bg;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DownloadService.start(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(32);
        root.setPadding(pad, dp(24), pad, dp(16));
        root.setBackgroundColor(Color.parseColor("#1B1C2B"));

        root.addView(text("Lampa DL", 28, true, Gravity.CENTER));
        status = text("Запуск…", 16, false, Gravity.CENTER);
        root.addView(status);
        root.addView(text("Плагин для Lampa:  http://127.0.0.1:" + HttpServer.PORT + "/lampa-dl.js", 15, false, Gravity.CENTER));
        root.addView(text("Папка: " + TorrentEngine.pickSaveDir(this).getAbsolutePath(), 13, false, Gravity.CENTER));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER);
        Button ok = new Button(this);
        ok.setText("Свернуть");
        ok.setOnClickListener(v -> finish());
        Button stop = new Button(this);
        stop.setText("Остановить сервер");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, DownloadService.class));
            finish();
        });
        updBtn = new Button(this);
        updBtn.setText("Проверить обновление");
        updBtn.setOnClickListener(v -> onUpdateClick());
        Button logBtn = new Button(this);
        logBtn.setText("Лог");
        logBtn.setOnClickListener(v -> {
            showLog = !showLog;
            logBtn.setText(showLog ? "Загрузки" : "Лог");
        });
        buttons.addView(ok);
        buttons.addView(updBtn);
        buttons.addView(logBtn);
        buttons.addView(stop);
        for (Button b : new Button[]{ok, updBtn, logBtn, stop}) styleButton(b);
        root.addView(buttons);
        upd = text("Версия " + Updater.currentName(this), 14, false, Gravity.CENTER);
        root.addView(upd);

        root.addView(text("Загрузки", 20, true, Gravity.START));
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(true);
        list = text("…", 16, false, Gravity.START);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        ok.requestFocus();

        worker = new HandlerThread("lampadl-ui");
        worker.start();
        bg = new Handler(worker.getLooper());
        bg.post(updater);
        checkUpdate();
    }

    private void setUpd(String text, String button) {
        ui.post(() -> {
            upd.setText(text);
            if (button != null) updBtn.setText(button);
        });
    }

    private void onUpdateClick() {
        if (busy) return;
        if (pending == null) checkUpdate();
        else installUpdate(pending);
    }

    private void checkUpdate() {
        if (busy) return;
        busy = true;
        new Thread(() -> {
            try {
                Updater.Info i = Updater.check();
                String cur = Updater.currentName(this);
                if (i.code > Updater.currentCode(this)) {
                    pending = i;
                    setUpd("Доступна версия " + i.name + " (сейчас " + cur + ")", "Установить " + i.name);
                } else {
                    pending = null;
                    setUpd("Версия " + cur + " — актуальная", "Проверить обновление");
                }
            } catch (Exception e) {
                setUpd("Не удалось проверить обновление: " + e.getMessage(), null);
            } finally {
                busy = false;
            }
        }).start();
    }

    private void installUpdate(Updater.Info info) {
        busy = true;
        new Thread(() -> {
            try {
                setUpd("Скачиваю версию " + info.name + "…", null);
                final long[] last = {0};
                java.io.File apk = Updater.download(this, (done, total) -> {
                    long now = System.currentTimeMillis();
                    if (now - last[0] > 500) {
                        last[0] = now;
                        setUpd("Скачиваю " + info.name + ": " + Fmt.size(done) + (total > 0 ? " из " + Fmt.size(total) : ""), null);
                    }
                });
                TorrentEngine e = DownloadService.engine;
                if (e != null) e.saveAllResume();
                setUpd("Подтверди установку в системном окне", null);
                Updater.install(this, apk);
            } catch (Exception e) {
                setUpd("Ошибка обновления: " + e.getMessage(), null);
            } finally {
                busy = false;
            }
        }).start();
    }

    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            final String st;
            final int color;
            if (DownloadService.lastError != null) {
                st = "Ошибка запуска: " + DownloadService.lastError;
                color = Color.parseColor("#FF8080");
            } else if (DownloadService.running) {
                st = "✔ Сервер работает. Загрузки продолжаются и при закрытом окне.";
                color = Color.parseColor("#80E080");
            } else {
                st = "Запуск…";
                color = Color.WHITE;
            }
            final String body = safeRender();
            ui.post(() -> {
                status.setText(st);
                status.setTextColor(color);
                list.setTextSize(TypedValue.COMPLEX_UNIT_SP, showLog ? 12 : 16);
                list.setText(body);
            });
            if (bg != null) bg.postDelayed(this, 2000);
        }
    };

    private String safeRender() {
        if (showLog) return AppLog.tailLines(30);
        if (renderThread != null && renderThread.isAlive()) {
            return "Движок не отвечает: запрос завис. Нажми «Лог» — там дамп потоков.";
        }
        renderResult = null;
        renderThread = new Thread(() -> {
            try {
                renderResult = render();
            } catch (Throwable t) {
                renderResult = "Ошибка: " + t;
                AppLog.error("LampaDL", "render", t);
            }
        }, "lampadl-render");
        renderThread.start();
        try {
            renderThread.join(5000);
        } catch (InterruptedException ignored) {
        }
        String r = renderResult;
        if (r == null) {
            AppLog.warn("LampaDL", "ui render timeout");
            return "Движок не отвечает больше 5 с. Нажми «Лог».";
        }
        return r;
    }

    private String render() {
        TorrentEngine e = DownloadService.engine;
        if (e == null) return "Сервер ещё не запущен";
        try {
            JSONObject r = e.rpc(new JSONObject().put("method", "torrent-get")
                    .put("arguments", new JSONObject().put("fields", new JSONArray().put("hashString"))));
            JSONArray ts = r.getJSONObject("arguments").getJSONArray("torrents");
            if (ts.length() == 0) return "Загрузок пока нет.\nВ Lampa: долгое нажатие OK на раздаче → «Скачать на приставку».";
            StringBuilder sb = new StringBuilder();
            for (int i = ts.length() - 1; i >= 0; i--) {
                JSONObject t = ts.getJSONObject(i);
                double p = t.optDouble("percentDone", 0);
                sb.append("● ").append(t.optString("name")).append('\n');
                sb.append(bar(p)).append(String.format(Locale.US, "  %.1f%%", p * 100))
                        .append("  ").append(Fmt.size(t.optLong("downloadedEver"))).append(" из ")
                        .append(Fmt.size(t.optLong("sizeWhenDone"))).append('\n');
                if (p >= 1) {
                    sb.append("   Готово — можно смотреть в Lampa\n\n");
                    continue;
                }
                int status = t.optInt("status");
                String state = status == 0 ? "Пауза" : status == 2 ? "Проверка / получение данных" : "Загрузка";
                sb.append("   ").append(state)
                        .append(" · ↓ ").append(Fmt.size(t.optLong("rateDownload"))).append("/с")
                        .append(" · осталось ").append(Fmt.eta(t.optLong("eta", -1))).append('\n');
                sb.append("   Сиды: ").append(t.optInt("peersSendingToUs")).append(" (из ").append(num(t.optInt("seedsTotal", -1))).append(")")
                        .append(" · Пиры: ").append(t.optInt("peersConnected")).append(" (из ").append(num(t.optInt("peersTotal", -1))).append(")");
                if (t.optInt("error") != 0) sb.append("\n   ⚠ ").append(t.optString("errorString"));
                sb.append("\n\n");
            }
            return sb.toString();
        } catch (Exception ex) {
            return "Ошибка: " + ex;
        }
    }

    private static String num(int n) {
        return n < 0 ? "?" : String.valueOf(n);
    }

    private static String bar(double p) {
        int n = (int) Math.round(Math.max(0, Math.min(1, p)) * 20);
        StringBuilder b = new StringBuilder("   [");
        for (int i = 0; i < 20; i++) b.append(i < n ? '█' : '░');
        return b.append(']').toString();
    }

    @Override
    protected void onDestroy() {
        if (bg != null) bg.removeCallbacks(updater);
        bg = null;
        if (worker != null) worker.quitSafely();
        super.onDestroy();
    }

    private TextView text(String s, int sp, boolean bold, int gravity) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setGravity(gravity);
        if (bold) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        t.setPadding(0, dp(4), 0, dp(4));
        return t;
    }

    private void styleButton(Button b) {
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(Color.parseColor("#33FFFFFF"));
        normal.setCornerRadius(dp(8));
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(Color.parseColor("#FFD600"));
        focused.setCornerRadius(dp(8));
        focused.setStroke(dp(4), Color.WHITE);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[]{android.R.attr.state_pressed}, focused);
        bg.addState(new int[]{}, normal);
        b.setBackground(bg);
        b.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {android.R.attr.state_pressed}, {}},
                new int[]{Color.BLACK, Color.BLACK, Color.WHITE}));
        b.setStateListAnimator(null);
        b.setFocusable(true);
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(8), dp(4), dp(8), dp(4));
        b.setLayoutParams(lp);
        b.setOnFocusChangeListener((v, has) -> v.animate().scaleX(has ? 1.1f : 1f).scaleY(has ? 1.1f : 1f).setDuration(100).start());
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
