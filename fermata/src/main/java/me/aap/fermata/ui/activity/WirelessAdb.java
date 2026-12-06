package me.aap.fermata.ui.activity;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;

import androidx.annotation.NonNull;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Date;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.android.AdbMdns;
import me.aap.fermata.R;
import me.aap.fermata.util.DisplaySize;
import me.aap.utils.app.App;
import me.aap.utils.log.Log;

/**
 * Built-in wireless debugging client, so the separate Shizuku app is not needed.
 * <p>
 * The app pairs with the phone's own ADB daemon (Developer options - Wireless debugging - Pair
 * device with pairing code). The 6-digit code is typed into a notification, because the
 * pairing dialog in Settings closes when another app comes to the foreground. After pairing,
 * the same APK is reinstalled with Play Store as the installer, so that Android Auto stops
 * hiding the mirror screens. Pairing is remembered: next time only Wireless debugging must
 * be switched on.
 */
public final class WirelessAdb {
	private static final String CHANNEL = "fermata_setup";
	private static final int NOTIF_ID = 7302;
	private static final String KEY_CODE = "code";
	private static final String TMP_APK = "/data/local/tmp/fermata-aa.apk";
	private static final String TMP_LOG = "/data/local/tmp/fermata-aa.log";
	private static final String TMP_SH = "/data/local/tmp/fermata-aa.sh";
	private static AdbMdns pairingMdns;
	private static volatile String pairingHost;
	private static volatile int pairingPort = -1;
	private static volatile boolean busy;
	/** true: sadece ek izinleri ver (tam ekran + izin penceresiz ayna), yeniden kurma. */
	private static volatile boolean grantsOnly;
	/** true: eslesme/baglanti sonrasi sadece hizli dokunma servisini baslat. */
	private static volatile boolean touchOnly;

	private WirelessAdb() {
	}

	/** Called from the permission wizard. */
	static void startGrants(MainActivityDelegate a, Context ctx) {
		if (busy) return;
		grantsOnly = true;
		connectAndRun(a, ctx);
	}

	/** Hizli dokunma servisi icin: eslesmis degilse eslestirme adimlarini gosterir. */
	static void startTouch(MainActivityDelegate a, Context ctx) {
		if (busy) return;
		grantsOnly = false;
		touchOnly = true;
		connectAndRun(a, ctx);
	}

	static void start(MainActivityDelegate a, Context ctx) {
		if (busy) return;
		grantsOnly = false;
		connectAndRun(a, ctx);
	}

	private static void connectAndRun(MainActivityDelegate a, Context ctx) {
		busy = true;
		Context app = ctx.getApplicationContext();
		new Thread(() -> {
			// Already paired and Wireless debugging is on: go straight to the installation.
			boolean connected = false;
			try {
				Manager m = Manager.get(app);
				connected = m.isConnected() || m.autoConnect(app, 4000);
			} catch (Throwable ex) {
				Log.i("Wireless ADB not connected yet: ", ex);
			}
			if (connected) {
				run(app);
			} else {
				busy = false;
				App.get().getHandler().post(() -> showPairingHelp(a, ctx));
			}
		}, "WirelessAdb").start();
	}

	private static void showPairingHelp(MainActivityDelegate a, Context ctx) {
		try {
			new AlertDialog.Builder(ctx)
					.setTitle(R.string.setup_aa_title)
					.setMessage(R.string.adb_pair_help)
					.setCancelable(false)
					.setPositiveButton(R.string.adb_pair_start, (d, w) -> startPairing(a, ctx))
					.setNegativeButton(R.string.setup_not_now, (d, w) -> PermissionSetup.skip(a))
					.show();
		} catch (Exception ex) {
			Log.e(ex, "Failed to show pairing dialog");
		}
	}

	private static void startPairing(MainActivityDelegate a, Context ctx) {
		Context app = ctx.getApplicationContext();
		if ((Build.VERSION.SDK_INT >= 33) && (ctx instanceof Activity) &&
				(ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
						PackageManager.PERMISSION_GRANTED)) {
			((Activity) ctx).requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7303);
		}

		notify(app, app.getString(R.string.adb_searching), false);
		startPairingDiscovery(app);

		Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
				.putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
				.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
		try {
			ctx.startActivity(i);
		} catch (Exception ex) {
			// Developer options are not enabled yet
			try {
				new AlertDialog.Builder(ctx).setTitle(R.string.setup_aa_title)
						.setMessage(R.string.adb_dev_options)
						.setPositiveButton(android.R.string.ok, (d, w) -> {
							try {
								ctx.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
							} catch (Exception ignore) {
							}
						}).show();
			} catch (Exception ignore) {
			}
		}
	}

	private static synchronized void startPairingDiscovery(Context app) {
		if (pairingMdns != null) pairingMdns.stop();
		pairingMdns = new AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING, (InetAddress host, int port) -> {
			if ((host == null) || (port <= 0)) return;
			pairingHost = host.getHostAddress();
			if (port == pairingPort) return;
			pairingPort = port;
			Log.i("Pairing service found: ", pairingHost, ":", port);
			notify(app, app.getString(R.string.adb_enter_code), true);
		});
		pairingMdns.start();
	}

	private static synchronized void stopPairingDiscovery() {
		if (pairingMdns != null) {
			pairingMdns.stop();
			pairingMdns = null;
		}
	}

	/** Receives the pairing code typed into the notification. */
	public static final class CodeReceiver extends BroadcastReceiver {
		@Override
		public void onReceive(Context ctx, Intent intent) {
			Bundle input = RemoteInput.getResultsFromIntent(intent);
			CharSequence cs = (input == null) ? null : input.getCharSequence(KEY_CODE);
			String code = (cs == null) ? "" : cs.toString().replaceAll("\\D", "");
			Context app = ctx.getApplicationContext();
			if (code.isEmpty() || (pairingPort <= 0)) {
				WirelessAdb.notify(app, app.getString(R.string.adb_enter_code), true);
				return;
			}
			WirelessAdb.notify(app, app.getString(R.string.adb_pairing), false);
			PendingResult pr = goAsync();
			new Thread(() -> {
				try {
					pairAndInstall(app, code);
				} finally {
					pr.finish();
				}
			}, "WirelessAdbPair").start();
		}
	}

	private static void pairAndInstall(Context app, String code) {
		try {
			Manager m = Manager.get(app);
			String host = (pairingHost == null) ? "127.0.0.1" : pairingHost;
			if (!m.pair(host, pairingPort, code)) throw new IllegalStateException("pair() = false");
		} catch (Throwable ex) {
			Log.e(ex, "Pairing failed");
			notify(app, app.getString(R.string.adb_pair_failed), true);
			return;
		}
		stopPairingDiscovery();
		notify(app, app.getString(R.string.adb_connecting), false);
		try {
			Manager m = Manager.get(app);
			if (!m.isConnected() && !m.autoConnect(app, 15000)) {
				throw new IllegalStateException("autoConnect() = false");
			}
		} catch (Throwable ex) {
			Log.e(ex, "Connection failed");
			notify(app, app.getString(R.string.adb_connect_failed, String.valueOf(ex.getMessage())), false);
			return;
		}
		run(app);
	}

	/** Connects to an already paired wireless debugging daemon. Blocking. */
	static boolean connect(Context app) {
		try {
			Manager m = Manager.get(app);
			boolean ok = m.isConnected() || m.autoConnect(app, 4000);
			if (!ok) lastError = "autoConnect=false";
			return ok;
		} catch (Throwable ex) {
			Log.i("Wireless ADB not connected: ", ex);
			lastError = ex.toString();
			return false;
		}
	}

	static volatile String lastError = "";

	static String exec(Context app, String cmd) throws Exception {
		return shell(Manager.get(app), cmd + " 2>&1", 10);
	}

	private static void run(Context app) {
		if (touchOnly) {
			touchOnly = false;
			busy = false;
			new Thread(() -> {
				ShellTouch.retry(app);
				notify(app, ShellTouch.isConnected() ? "Dokunma servisi hazir" : ShellTouch.status(), false);
			}, "TouchStart").start();
			return;
		}
		if (grantsOnly) grant(app);
		else install(app);
	}

	/** Shell komutlari: tam ekran icin WRITE_SECURE_SETTINGS, her seferinde izin sormasin diye PROJECT_MEDIA. */
	static String grantCommands(Context app) {
		String pkg = app.getPackageName();
		return "pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS; " +
				"appops set " + pkg + " PROJECT_MEDIA allow; ";
	}

	private static void grant(Context app) {
		busy = true;
		notify(app, app.getString(R.string.setup_fs_working), false);
		String out;
		try {
			out = shell(Manager.get(app), grantCommands(app) + "echo Bitti", 20);
		} catch (Throwable ex) {
			Log.e(ex, "Grant via wireless debugging failed");
			out = String.valueOf(ex);
		}
		busy = false;
		grantsOnly = false;
		Log.i("Wireless ADB grant result: ", out);
		boolean ok = DisplaySize.canForce(app);
		notify(app, ok ? app.getString(R.string.setup_fs_done) :
				app.getString(R.string.setup_aa_failed, out.trim()), false);
	}

	private static void install(Context app) {
		busy = true;
		notify(app, app.getString(R.string.setup_aa_working), false);
		String src = app.getApplicationInfo().sourceDir;
		// The script runs detached (own session, no terminal), because Android stops this app
		// when it is replaced. Play Protect verification of adb installs is switched off only
		// for this installation and restored afterwards.
		String script = "L=" + TMP_LOG + "\n" +
				"echo 'Adim 1/2: dosya hazirlaniyor' > $L\n" +
				"cp '" + src + "' " + TMP_APK + " && chmod 644 " + TMP_APK +
				" || { echo 'Error: kopyalanamadi' >> $L; exit 1; }\n" +
				grantCommands(app) + "\n" +
				"V=$(settings get global verifier_verify_adb_installs)\n" +
				"settings put global verifier_verify_adb_installs 0\n" +
				"echo 'Adim 2/2: kuruluyor' >> $L\n" +
				"pm install -r -i com.android.vending --user 0 " + TMP_APK + " >> $L 2>&1\n" +
				"if [ \"$V\" = null ]; then settings delete global verifier_verify_adb_installs; " +
				"else settings put global verifier_verify_adb_installs \"$V\"; fi\n" +
				"rm -f " + TMP_APK + "\n" +
				"echo 'Bitti' >> $L\n";
		String b64 = android.util.Base64.encodeToString(script.getBytes(), android.util.Base64.NO_WRAP);
		String result = "";
		try {
			Manager m = Manager.get(app);
			shell(m, "echo " + b64 + " | base64 -d > " + TMP_SH + " && rm -f " + TMP_LOG, 20);
			String out = shell(m, "setsid sh " + TMP_SH + " < /dev/null > /dev/null 2>&1 & echo started", 20);
			if (!out.contains("started")) throw new IllegalStateException(out);
			String last = "";
			for (int i = 0; i < 180; i++) {
				Thread.sleep(1000);
				result = shell(m, "cat " + TMP_LOG + " 2>/dev/null", 10);
				String[] lines = result.trim().split("\n");
				String line = lines[lines.length - 1].trim();
				if (!line.isEmpty() && !line.equals(last)) {
					last = line;
					notify(app, app.getString(R.string.setup_aa_working) + "\n" + line, false);
				}
				if (result.contains("Success") || result.contains("Failure") ||
						result.contains("Error") || result.contains("Bitti")) break;
			}
		} catch (Throwable ex) {
			Log.e(ex, "Installation via wireless debugging failed");
			result = result + "\n" + ex;
		}
		busy = false;
		Log.i("Wireless ADB install result: ", result);
		// Normally this process is stopped by the installation before reaching this point.
		if (result.contains("Success")) {
			notify(app, app.getString(R.string.setup_aa_done), false);
		} else {
			notify(app, app.getString(R.string.setup_aa_failed, result.trim()), false);
		}
	}

	/** Runs a command over the adb "exec" service (no terminal) with a time limit. */
	private static String shell(AbsAdbConnectionManager m, String cmd, int timeoutSec) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		Exception[] err = new Exception[1];
		Thread t = new Thread(() -> {
			try (AdbStream s = m.openStream("exec:" + cmd); InputStream in = s.openInputStream()) {
				byte[] buf = new byte[4096];
				for (int n; (n = in.read(buf)) != -1; ) {
					synchronized (out) {
						out.write(buf, 0, n);
					}
				}
			} catch (java.io.IOException ex) {
				// libadb reports the end of a finished command as "Stream closed".
				if (!String.valueOf(ex.getMessage()).startsWith("Stream closed")) err[0] = ex;
			} catch (Exception ex) {
				err[0] = ex;
			}
		}, "WirelessAdbExec");
		t.start();
		t.join(timeoutSec * 1000L);
		if (err[0] != null) throw err[0];
		synchronized (out) {
			String r = out.toString("UTF-8");
			if (t.isAlive() && r.isEmpty()) throw new IllegalStateException("Zaman asimi: " + cmd);
			return r;
		}
	}

	private static void notify(Context app, String text, boolean askCode) {
		NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
		if (nm == null) return;
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			nm.createNotificationChannel(new NotificationChannel(CHANNEL,
					app.getString(R.string.setup_aa_title), NotificationManager.IMPORTANCE_HIGH));
		}
		Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ?
				new Notification.Builder(app, CHANNEL) : new Notification.Builder(app);
		b.setSmallIcon(R.drawable.notification)
				.setContentTitle(app.getString(R.string.setup_aa_title))
				.setContentText(text)
				.setStyle(new Notification.BigTextStyle().bigText(text))
				.setOnlyAlertOnce(!askCode)
				.setAutoCancel(false);
		if (askCode) {
			RemoteInput ri = new RemoteInput.Builder(KEY_CODE)
					.setLabel(app.getString(R.string.adb_code_hint)).build();
			int flags = PendingIntent.FLAG_UPDATE_CURRENT |
					((Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ? PendingIntent.FLAG_MUTABLE : 0);
			PendingIntent pi = PendingIntent.getBroadcast(app, 0,
					new Intent(app, CodeReceiver.class).setPackage(app.getPackageName()), flags);
			b.addAction(new Notification.Action.Builder(null, app.getString(R.string.adb_code_hint), pi)
					.addRemoteInput(ri).build());
		}
		try {
			nm.notify(NOTIF_ID, b.build());
		} catch (SecurityException ex) {
			Log.e(ex, "Notification permission missing");
		}
	}

	/** ADB key pair, stored in the app's private files directory. */
	private static final class Manager extends AbsAdbConnectionManager {
		private static Manager instance;
		private final PrivateKey key;
		private final Certificate cert;

		static synchronized Manager get(Context app) throws Exception {
			if (instance == null) instance = new Manager(app);
			return instance;
		}

		private Manager(Context app) throws Exception {
			setApi(Build.VERSION.SDK_INT);
			File dir = new File(app.getFilesDir(), "adb");
			File keyFile = new File(dir, "private.key");
			File certFile = new File(dir, "cert.der");
			PrivateKey k = null;
			Certificate c = null;
			if (keyFile.isFile() && certFile.isFile()) {
				try {
					k = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(read(keyFile)));
					try (InputStream in = new FileInputStream(certFile)) {
						c = CertificateFactory.getInstance("X.509").generateCertificate(in);
					}
				} catch (Exception ex) {
					Log.e(ex, "Failed to load ADB keys, generating new ones");
					k = null;
					c = null;
				}
			}
			if ((k == null) || (c == null)) {
				KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
				g.initialize(2048);
				KeyPair kp = g.generateKeyPair();
				X500Name name = new X500Name("CN=Fermata Auto");
				Date from = new Date(System.currentTimeMillis() - 86400000L);
				Date to = new Date(System.currentTimeMillis() + 100L * 365 * 86400000L);
				X509v3CertificateBuilder cb = new JcaX509v3CertificateBuilder(name,
						BigInteger.valueOf(System.currentTimeMillis()), from, to, name, kp.getPublic());
				ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(kp.getPrivate());
				k = kp.getPrivate();
				c = new JcaX509CertificateConverter().getCertificate(cb.build(signer));
				//noinspection ResultOfMethodCallIgnored
				dir.mkdirs();
				write(keyFile, k.getEncoded());
				write(certFile, c.getEncoded());
			}
			key = k;
			cert = c;
		}

		@NonNull
		@Override
		protected PrivateKey getPrivateKey() {
			return key;
		}

		@NonNull
		@Override
		protected Certificate getCertificate() {
			return cert;
		}

		@NonNull
		@Override
		protected String getDeviceName() {
			return "FermataAuto";
		}

		private static byte[] read(File f) throws Exception {
			try (InputStream in = new FileInputStream(f)) {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				byte[] buf = new byte[4096];
				for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
				return out.toByteArray();
			}
		}

		private static void write(File f, byte[] data) throws Exception {
			try (OutputStream out = new FileOutputStream(f)) {
				out.write(data);
			}
		}
	}
}
