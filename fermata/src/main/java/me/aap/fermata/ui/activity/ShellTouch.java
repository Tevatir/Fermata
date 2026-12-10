package me.aap.fermata.ui.activity;

import android.content.Context;
import android.content.pm.PackageManager;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import me.aap.utils.app.App;
import me.aap.utils.log.Log;
import rikka.shizuku.Shizuku;

/**
 * Client of {@link TouchServer}. Connects to the running touch service, or starts it through the
 * built-in wireless debugging client (or Shizuku, if it happens to be running).
 */
public final class ShellTouch {
	private static final ExecutorService exec = Executors.newSingleThreadExecutor();
	private static volatile Conn conn;
	private static volatile boolean connecting;
	private static volatile String status = "servis: henuz baglanmadi";
	private static long lastTry;

	private ShellTouch() {
	}

	public static boolean isConnected() {
		return conn != null;
	}

	/** Hizli dokunma servisi ayarlardan acildi mi? Varsayilan kapali: dokunma erisilebilirlikle calisir. */
	public static boolean enabled() {
		return me.aap.fermata.FermataApplication.get().getPreferenceStore()
				.getBooleanPref(MainActivityPrefs.MIRROR_FAST_TOUCH);
	}

	/** Servis dokunmayi reddederse bir sure kullanilmaz; dokunma erisilebilirlige duser. */
	private static volatile long blockedUntil;

	/**
	 * WRITE_SECURE_SETTINGS verilmisse kablosuz hata ayiklamayi uygulama kendisi acar.
	 * Telefon agi degistirince Android bunu kapatir; boylece her seferinde elle acmak gerekmez.
	 */
	static boolean enableWirelessDebugging(Context app) {
		try {
			if (app.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) !=
					PackageManager.PERMISSION_GRANTED) return false;
			var cr = app.getContentResolver();
			android.provider.Settings.Global.putInt(cr, "development_settings_enabled", 1);
			android.provider.Settings.Global.putInt(cr, "adb_wifi_enabled", 1);
			return true;
		} catch (Throwable ex) {
			Log.e(ex, "Failed to enable wireless debugging");
			return false;
		}
	}

	/** Servisi simdi baslatmayi dener (engelleyici; ana is parcaciginda cagirma). */
	static void retry(Context app) {
		lastTry = 0;
		connect(app);
	}

	public static String status() {
		return status;
	}

	/** Non blocking. Returns true if the service is connected, otherwise tries to get it. */
	public static synchronized boolean prepare(Context ctx) {
		if (!enabled()) return false;
		if (System.currentTimeMillis() < blockedUntil) return false;
		if (conn != null) return true;
		long now = System.currentTimeMillis();
		if (connecting || (now - lastTry < 5000)) return false;
		lastTry = now;
		connecting = true;
		Context app = ctx.getApplicationContext();
		new Thread(() -> {
			try {
				connect(app);
			} finally {
				connecting = false;
			}
		}, "TouchConnect").start();
		return false;
	}

	/** action: "d", "m", "u" or "c". The result is reported for everything but moves. */
	public static void touch(String action, float x, float y, Consumer<String> result) {
		exec.execute(() -> {
			Conn c = conn;
			if (c == null) return;
			String line = action + " " + (int) x + " " + (int) y;
			try {
				String r = c.send(line);
				if (!r.equals("ok")) blockedUntil = System.currentTimeMillis() + 120000;
				if (!action.equals("m") || !r.equals("ok")) result.accept("servis: " + line + " -> " + r);
			} catch (Exception ex) {
				Log.e(ex, "Touch service lost");
				c.close();
				conn = null;
				status = "servis: baglanti koptu";
				result.accept(status);
			}
		});
	}

	private static void connect(Context app) {
		String secret = secret(app);
		String apk = app.getApplicationInfo().sourceDir;
		String version = String.valueOf(new File(apk).lastModified());
		Conn c = open(secret);
		if ((c != null) && c.version.equals(version)) {
			connected(app, c);
			return;
		}

		String cmd = "pkill -x " + TouchServer.NAME + "; CLASSPATH='" + apk + "' setsid nohup " +
				"app_process /system/bin --nice-name=" + TouchServer.NAME + " " +
				TouchServer.class.getName() + " " + secret + " " + version +
				" < /dev/null > /data/local/tmp/tevatir-touch.log 2>&1 & sleep 1; echo started";
		try {
			if (shizukuReady()) shizukuExec(cmd);
			else if (WirelessAdb.connect(app) || (enableWirelessDebugging(app) && waitAdb(app))) {
				WirelessAdb.exec(app, cmd);
			} else {
				int sec = app.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS);
				int adbWifi = android.provider.Settings.Global.getInt(app.getContentResolver(),
						"adb_wifi_enabled", -1);
				throw new IOException("Kablosuz hata ayiklama baglanamadi (izin=" +
						(sec == PackageManager.PERMISSION_GRANTED) + " adbWifi=" + adbWifi + " hata=" +
						WirelessAdb.lastError + ")");
			}
			if (c != null) c.close();
			c = null;
			for (int i = 0; (c == null) && (i < 20); i++) {
				Thread.sleep(250);
				c = open(secret);
			}
			if (c == null) throw new IOException("servis basladi ama baglanilamadi");
			connected(app, c);
		} catch (Exception ex) {
			Log.e(ex, "Failed to start the touch service");
			// An older service that is still running is better than none
			if (c != null) connected(app, c);
			else status = "servis YOK: " + ex.getMessage();
		}
	}

	private static boolean waitAdb(Context app) {
		for (int i = 0; i < 6; i++) {
			try {
				Thread.sleep(1000);
			} catch (InterruptedException ex) {
				return false;
			}
			if (WirelessAdb.connect(app)) return true;
		}
		return false;
	}

	private static void connected(Context app, Conn c) {
		conn = c;
		status = "servis: bagli";
		App.get().getHandler().post(() ->
				Toast.makeText(app, "Dokunma servisi hazir", Toast.LENGTH_SHORT).show());
	}

	private static Conn open(String secret) {
		Socket s = new Socket();
		try {
			s.connect(new InetSocketAddress("127.0.0.1", TouchServer.PORT), 500);
			s.setSoTimeout(2000);
			s.setTcpNoDelay(true);
			BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
			PrintWriter out = new PrintWriter(s.getOutputStream(), true);
			String nonce = in.readLine();
			String mine = TouchServer.random();
			out.println(TouchServer.sign(secret, "c" + nonce) + " " + mine);
			String line = in.readLine();
			String[] a = (line == null) ? new String[0] : line.split(" ");
			if ((a.length == 2) && TouchServer.same(a[0], TouchServer.sign(secret, "s" + mine))) {
				return new Conn(s, in, out, a[1]);
			}
		} catch (Exception ex) {
			Log.d(ex, "Touch service is not available");
		}
		try {
			s.close();
		} catch (IOException ignore) {
		}
		return null;
	}

	private static String secret(Context app) {
		var prefs = app.getSharedPreferences("touch_service", Context.MODE_PRIVATE);
		String s = prefs.getString("secret", null);
		if (s == null) prefs.edit().putString("secret", s = TouchServer.random()).apply();
		return s;
	}

	private static boolean shizukuReady() {
		try {
			return Shizuku.pingBinder() &&
					(Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED);
		} catch (Throwable ex) {
			return false;
		}
	}

	private static void shizukuExec(String cmd) throws Exception {
		Method m = Shizuku.class.getDeclaredMethod("newProcess",
				String[].class, String[].class, String.class);
		m.setAccessible(true);
		Process p = (Process) m.invoke(null, new String[]{"sh", "-c", cmd}, null, null);
		try (InputStream in = p.getInputStream()) {
			//noinspection StatementWithEmptyBody
			while (in.read() != -1) {
			}
			p.waitFor();
		} finally {
			p.destroy();
		}
	}

	private static final class Conn {
		private final Socket socket;
		private final BufferedReader in;
		private final PrintWriter out;
		final String version;

		Conn(Socket socket, BufferedReader in, PrintWriter out, String version) {
			this.socket = socket;
			this.in = in;
			this.out = out;
			this.version = version;
		}

		String send(String line) throws IOException {
			out.println(line);
			String r = in.readLine();
			if (r == null) throw new IOException("closed");
			return r;
		}

		void close() {
			try {
				socket.close();
			} catch (IOException ignore) {
			}
		}
	}
}
