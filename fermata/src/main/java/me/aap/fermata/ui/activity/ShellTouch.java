package me.aap.fermata.ui.activity;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import me.aap.utils.log.Log;
import rikka.shizuku.Shizuku;

/**
 * Sends touches with the shell "input" command, through Shizuku if it is running, otherwise
 * through the built-in wireless debugging client (if it was paired before).
 */
public final class ShellTouch {
	private static final ExecutorService exec = Executors.newSingleThreadExecutor();
	private static volatile boolean adbReady;
	private static volatile boolean connecting;
	private static boolean asked;
	private static long lastTry;

	private ShellTouch() {
	}

	private static boolean shizukuRunning() {
		try {
			return Shizuku.pingBinder();
		} catch (Throwable ex) {
			return false;
		}
	}

	private static boolean shizukuReady() {
		try {
			return shizukuRunning() && (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED);
		} catch (Throwable ex) {
			return false;
		}
	}

	/** Non blocking. Returns true if a shell is available now, otherwise tries to get one. */
	public static synchronized boolean prepare(Context ctx) {
		if (shizukuReady()) return true;
		if (shizukuRunning()) {
			if (!asked) {
				asked = true;
				try {
					Shizuku.requestPermission(7304);
				} catch (Throwable ex) {
					Log.e(ex, "Shizuku permission request failed");
				}
			}
			return false;
		}
		if (adbReady) return true;
		long now = System.currentTimeMillis();
		if (connecting || (now - lastTry < 15000)) return false;
		lastTry = now;
		connecting = true;
		Context app = ctx.getApplicationContext();
		new Thread(() -> {
			adbReady = WirelessAdb.connect(app);
			connecting = false;
		}, "ShellTouchConnect").start();
		return false;
	}

	public static void send(Context ctx, String cmd, Consumer<String> result) {
		Context app = ctx.getApplicationContext();
		exec.execute(() -> {
			boolean shizuku = shizukuReady();
			String way = shizuku ? "Shizuku" : "kablosuz ADB";
			try {
				String out = shizuku ? shizukuExec(cmd) : WirelessAdb.exec(app, cmd);
				result.accept(way + ": " + cmd + " -> " + (out.trim().isEmpty() ? "tamam" : out.trim()));
			} catch (Throwable ex) {
				Log.e(ex, "Shell touch failed");
				if (!shizuku) adbReady = false;
				result.accept(way + " HATA: " + ex.getMessage());
			}
		});
	}

	private static String shizukuExec(String cmd) throws Exception {
		Method m = Shizuku.class.getDeclaredMethod("newProcess",
				String[].class, String[].class, String.class);
		m.setAccessible(true);
		Process p = (Process) m.invoke(null, new String[]{"sh", "-c", cmd + " 2>&1"}, null, null);
		try (InputStream in = p.getInputStream()) {
			var out = new java.io.ByteArrayOutputStream();
			byte[] buf = new byte[1024];
			for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
			p.waitFor();
			return out.toString("UTF-8");
		} finally {
			p.destroy();
		}
	}
}
