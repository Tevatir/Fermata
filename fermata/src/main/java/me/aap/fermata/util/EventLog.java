package me.aap.fermata.util;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import me.aap.utils.log.Log;

/**
 * Kalici olay/hata kaydi: her gun icin bir dosya, son {@link #DAYS} gun saklanir.
 * Satir bicimi: "SS:dd:ss I mesaj" (bilgi) veya "SS:dd:ss E mesaj" (hata).
 */
public final class EventLog {
	private static final int DAYS = 4;
	/** Bir gunluk dosya bu boyutu asarsa ".1" olarak ayrilir (yalniz bir onceki parca tutulur). */
	private static final long MAX_SIZE = 256 * 1024;
	private static final ExecutorService exec = Executors.newSingleThreadExecutor();
	private static volatile File dir;

	private EventLog() {
	}

	public static void init(Context ctx) {
		if (dir != null) return;
		var d = new File(ctx.getFilesDir(), "eventlog");
		//noinspection ResultOfMethodCallIgnored
		d.mkdirs();
		dir = d;
		exec.execute(EventLog::prune);
		add("uygulama basladi", false);

		var prev = Thread.getDefaultUncaughtExceptionHandler();
		Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
			// Surec kapanmadan once hemen yaz
			write("COKME: " + trace(ex), true);
			if (prev != null) prev.uncaughtException(t, ex);
		});

		try {
			lastExit(ctx);
			screenAndCalls(ctx);
		} catch (Throwable ex) {
			Log.e(ex, "Event log setup failed");
		}
	}

	public static void add(String msg, boolean error) {
		if (dir == null) return;
		var time = new Date();
		exec.execute(() -> write(time, msg, error));
	}

	public static void error(String msg, Throwable ex) {
		add((ex == null) ? msg : msg + ": " + trace(ex), true);
	}

	/** Tum kayit, en yeni satir en ustte; gun basliklari "== tarih" satiridir. */
	public static List<String> read() {
		var out = new ArrayList<String>();
		var files = files();
		for (int i = files.length - 1; i >= 0; i--) {
			var lines = new ArrayList<String>();
			try (var in = new BufferedReader(
					new InputStreamReader(new FileInputStream(files[i]), StandardCharsets.UTF_8))) {
				for (String l = in.readLine(); l != null; l = in.readLine()) lines.add(l);
			} catch (IOException ex) {
				Log.e(ex, "Failed to read ", files[i]);
			}
			var day = files[i].getName().substring(0, 10);
			var title = "== " + day;
			if (!out.contains(title)) out.add(title);
			for (int j = lines.size() - 1; j >= 0; j--) out.add(lines.get(j));
		}
		return out;
	}

	public static void clear() {
		exec.execute(() -> {
			for (var f : files()) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		});
	}

	/** Eskiden yeniye sirali: ayni gunun ".1" parcasi asil dosyadan once gelir. */
	private static File[] files() {
		var d = dir;
		var files = (d == null) ? null : d.listFiles();
		if (files == null) return new File[0];
		Arrays.sort(files, (a, b) -> {
			var x = a.getName();
			var y = b.getName();
			int c = x.substring(0, 10).compareTo(y.substring(0, 10));
			return (c != 0) ? c : y.length() - x.length();
		});
		return files;
	}

	private static void prune() {
		var oldest = day(new Date(System.currentTimeMillis() - (DAYS - 1) * 86400000L));
		for (var f : files()) {
			if (f.getName().substring(0, 10).compareTo(oldest) < 0) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		}
	}

	private static String day(Date d) {
		return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(d);
	}

	private static void write(String msg, boolean error) {
		write(new Date(), msg, error);
	}

	private static synchronized void write(Date time, String msg, boolean error) {
		var d = dir;
		if (d == null) return;
		var f = new File(d, day(time) + ".txt");
		if (!f.exists()) prune();
		else if (f.length() > MAX_SIZE) {
			//noinspection ResultOfMethodCallIgnored
			f.renameTo(new File(d, day(time) + ".1.txt"));
		}
		try (Writer w = new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8)) {
			w.write(new SimpleDateFormat("HH:mm:ss", Locale.US).format(time) + (error ? " E " : " I ") +
					msg.replace('\n', ' ') + '\n');
		} catch (IOException ex) {
			Log.e(ex, "Failed to write event log");
		}
	}

	private static String trace(Throwable ex) {
		var s = new StringWriter();
		ex.printStackTrace(new PrintWriter(s));
		var t = s.toString().replace("\n\t", " | ").replace('\n', ' ');
		return (t.length() > 1500) ? t.substring(0, 1500) : t;
	}

	/** Onceki kapanisin nedeni (cokme, donma, bellek yetersizligi). */
	private static void lastExit(Context ctx) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
		var am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
		var list = am.getHistoricalProcessExitReasons(null, 0, 1);
		if (list.isEmpty()) return;
		var e = list.get(0);
		var reason = switch (e.getReason()) {
			case ApplicationExitInfo.REASON_ANR -> "dondu (yanit vermiyor)";
			case ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "coktu";
			case ApplicationExitInfo.REASON_LOW_MEMORY -> "bellek yetersiz, sistem kapatti";
			default -> null;
		};
		if (reason == null) return;
		var prefs = ctx.getSharedPreferences("event_log", Context.MODE_PRIVATE);
		if (prefs.getLong("exit", 0) == e.getTimestamp()) return;
		prefs.edit().putLong("exit", e.getTimestamp()).apply();
		var when = new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(new Date(e.getTimestamp()));
		add("onceki kapanis (" + when + "): " + reason + " " + e.getDescription(), true);
	}

	/** Ekran acik/kapali ve telefon gorusmesi: siyah ekranin neyin ardindan geldigini gosterir. */
	private static void screenAndCalls(Context ctx) {
		var f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
		f.addAction(Intent.ACTION_SCREEN_ON);
		ctx.registerReceiver(new BroadcastReceiver() {
			@Override
			public void onReceive(Context c, Intent i) {
				add(Intent.ACTION_SCREEN_OFF.equals(i.getAction()) ? "telefon ekrani kapandi" :
						"telefon ekrani acildi", false);
			}
		}, f);
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
		var am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
		am.addOnModeChangedListener(exec, mode -> add(switch (mode) {
			case AudioManager.MODE_NORMAL -> "ses: normal (gorusme yok)";
			case AudioManager.MODE_RINGTONE -> "ses: telefon caliyor";
			case AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION -> "ses: gorusme basladi";
			default -> "ses modu " + mode;
		}, false));
	}
}
