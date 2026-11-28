package ru.lampadl;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Экран-подсказка: статус сервиса и адрес плагина. */
public class MainActivity extends Activity {

    private TextView status;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DownloadService.start(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        int pad = dp(48);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.parseColor("#1B1C2B"));

        root.addView(text("Lampa DL", 34, true));
        status = text("Запуск…", 20, false);
        root.addView(status);
        root.addView(text("Адрес плагина для Lampa (Настройки → Расширения → Добавить плагин):", 18, false));
        root.addView(text("http://127.0.0.1:" + HttpServer.PORT + "/lampa-dl.js", 26, true));
        root.addView(text("Папка загрузок:\n" + TorrentEngine.pickSaveDir(this).getAbsolutePath(), 16, false));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER);
        Button ok = new Button(this);
        ok.setText("Готово");
        ok.setOnClickListener(v -> finish());
        Button stop = new Button(this);
        stop.setText("Остановить сервер");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, DownloadService.class));
            finish();
        });
        buttons.addView(ok);
        buttons.addView(stop);
        root.addView(buttons);
        setContentView(root);
        ok.requestFocus();

        handler.post(updater);
    }

    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            if (DownloadService.lastError != null) {
                status.setText("Ошибка запуска: " + DownloadService.lastError);
                status.setTextColor(Color.parseColor("#FF8080"));
            } else if (DownloadService.running) {
                status.setText("✔ Сервер работает. Это окно можно закрыть.");
                status.setTextColor(Color.parseColor("#80E080"));
            }
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(updater);
        super.onDestroy();
    }

    private TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setPadding(0, dp(8), 0, dp(8));
        return t;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
