package me.aap.fermata.ui.activity;

import static android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES;
import static me.aap.fermata.BuildConfig.AUTO;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

import java.util.HashSet;
import java.util.Set;

import me.aap.fermata.R;
import me.aap.fermata.util.DisplaySize;
import me.aap.utils.app.App;
import me.aap.utils.log.Log;
import rikka.shizuku.Shizuku;

/**
 * First-run permission wizard for the Android Auto build.
 * <p>
 * Every time the app is opened on the phone, the first permission that is still missing is
 * explained in a dialog with a button that opens the right settings page. When the user comes
 * back, the next missing permission is asked, one by one. "Not now" skips a step until the app
 * is restarted.
 * <p>
 * The screen capture permission cannot be granted in advance: Android asks for it each time
 * mirroring starts, and the accessibility service confirms that dialog automatically.
 */
public final class PermissionSetup {
	private static final String ACCESSIBILITY_SERVICE =
			"me.aap.fermata.auto.AccessibilityEventDispatcherService";
	private static final Set<Step> skipped = new HashSet<>();
	private static AlertDialog shown;
	private static Context shownCtx;
	// true: kullanici ayarlardan "Izinleri kontrol et" dedi; adimlar bitince ozet tekrar gosterilir
	private static boolean reviewing;

	private static final String PLAY_STORE = "com.android.vending";
	private static final int SHIZUKU_REQUEST = 7301;

	private enum Step {
		INSTALL(R.string.setup_install_title, R.string.setup_install_text),
		NOTIFICATIONS(R.string.setup_notif_title, R.string.setup_notif_text),
		ANDROID_AUTO(R.string.setup_aa_title, R.string.setup_aa_text),
		FULL_SCREEN(R.string.setup_fs_title, R.string.setup_fs_text),
		TOUCH_SERVICE(R.string.setup_touch_title, R.string.setup_touch_text),
		ACCESSIBILITY(R.string.setup_accessibility_title, R.string.setup_accessibility_text),
		WRITE_SETTINGS(R.string.setup_write_settings_title, R.string.setup_write_settings_text),
		OVERLAY(R.string.setup_overlay_title, R.string.setup_overlay_text),
		BATTERY(R.string.setup_battery_title, R.string.setup_battery_text),
		VOICE(R.string.setup_voice_title, R.string.setup_voice_text);

		final int title;
		final int text;

		Step(int title, int text) {
			this.title = title;
			this.text = text;
		}
	}

	private PermissionSetup() {
	}

	static boolean isShowing(Context ctx) {
		return (shown != null) && (shownCtx == ctx) && shown.isShowing();
	}

	static void check(MainActivityDelegate a) {
		if (!AUTO || a.isCarActivity()) return;
		Context ctx = a.getContext();
		if (isShowing(ctx)) return;

		// Dokunma servisini telefon evdeyken (kablosuz hata ayiklama acikken) hazirla
		ShellTouch.prepare(ctx);
		Step step = nextStep(a, ctx);
		if (step == null) {
			if (reviewing) {
				showSummary(a, ctx);
				return;
			}
			// Izinler tamam: bekleyen guncelleme varsa kaldigi yerden devam et
			Updater.resume(a);
			return;
		}

		try {
			AlertDialog.Builder b = new AlertDialog.Builder(ctx)
					.setTitle("(" + (step.ordinal() + 1) + "/" + Step.values().length + ") " +
							ctx.getString(step.title))
					.setMessage(step.text)
					.setCancelable(false)
					.setPositiveButton(step == Step.VOICE ? R.string.setup_enable :
									step == Step.ANDROID_AUTO ? R.string.setup_aa_button :
									step == Step.TOUCH_SERVICE ? R.string.setup_enable :
									step == Step.FULL_SCREEN ? R.string.setup_enable : R.string.setup_open,
							(d, w) -> perform(a, ctx, step))
					.setNegativeButton(R.string.setup_not_now, (d, w) -> {
						skipped.add(step);
						// Pencere kapandiktan sonra siradaki adima gec
						App.get().getHandler().post(() -> check(a));
					});
			if (step == Step.ACCESSIBILITY) {
				b.setNeutralButton(R.string.setup_restricted, (d, w) ->
						open(ctx, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg(ctx))));
			}
			shown = b.show();
			shownCtx = ctx;
		} catch (Exception ex) {
			Log.e(ex, "Failed to show permission setup dialog");
		}
	}

	/** Ayarlar > "Izinleri kontrol et": butun izinlerin durumunu gosterir, eksikleri ister. */
	public static void review(MainActivityDelegate a) {
		if (!AUTO || a.isCarActivity()) return;
		skipped.clear();
		reviewing = true;
		showSummary(a, a.getContext());
	}

	private static void showSummary(MainActivityDelegate a, Context ctx) {
		if (isShowing(ctx)) return;
		StringBuilder msg = new StringBuilder();
		boolean missing = false;
		for (Step s : Step.values()) {
			boolean ok = isDone(a, ctx, s);
			if (!ok) missing = true;
			msg.append(ok ? "\u2705  " : "\u274C  ").append(ctx.getString(s.title)).append('\n');
		}
		msg.append('\n').append(ctx.getString(missing ? R.string.setup_missing : R.string.setup_all_ok));

		try {
			AlertDialog.Builder b = new AlertDialog.Builder(ctx).setTitle(R.string.setup_check)
					.setMessage(msg).setCancelable(false);
			if (missing) {
				b.setPositiveButton(R.string.setup_grant_missing, (d, w) -> {
					reviewing = true;
					skipped.clear();
					App.get().getHandler().post(() -> check(a));
				});
				b.setNegativeButton(R.string.setup_close, (d, w) -> endReview(a));
			} else {
				b.setPositiveButton(android.R.string.ok, (d, w) -> endReview(a));
			}
			// Ozet acikken sihirbaz araya girmesin; secim yapilana kadar bekler
			reviewing = false;
			shown = b.show();
			shownCtx = ctx;
		} catch (Exception ex) {
			Log.e(ex, "Failed to show permission summary");
		}
	}

	private static void endReview(MainActivityDelegate a) {
		reviewing = false;
		// Kapatinca eksikler hemen tekrar sorulmasin
		for (Step s : Step.values()) {
			if (!isDone(a, a.getContext(), s)) skipped.add(s);
		}
		App.get().getHandler().post(() -> Updater.resume(a));
	}

	private static Step nextStep(MainActivityDelegate a, Context ctx) {
		for (Step s : Step.values()) {
			// Hizli dokunma servisi her acilista sorulmaz; sadece "Izinleri kontrol et" icinde
			if ((s == Step.TOUCH_SERVICE) && !reviewing) continue;
			if (!skipped.contains(s) && !isDone(a, ctx, s)) return s;
		}
		return null;
	}

	private static boolean isDone(MainActivityDelegate a, Context ctx, Step s) {
		switch (s) {
			case INSTALL:
				return (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) ||
						ctx.getPackageManager().canRequestPackageInstalls();
			case NOTIFICATIONS:
				return (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) ||
						granted(ctx, Manifest.permission.POST_NOTIFICATIONS);
			case ANDROID_AUTO:
				return isInstalledByPlayStore(ctx);
			case FULL_SCREEN:
				return DisplaySize.canForce(ctx);
			case TOUCH_SERVICE:
				return ShellTouch.isConnected();
			case ACCESSIBILITY:
				return isAccessibilityEnabled(ctx);
			case WRITE_SETTINGS:
				return Settings.System.canWrite(ctx);
			case OVERLAY:
				return Settings.canDrawOverlays(ctx);
			case BATTERY:
				PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
				return (pm == null) || pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
			case VOICE:
				return a.getPrefs().getVoiceControlEnabledPref() &&
						granted(ctx, Manifest.permission.RECORD_AUDIO);
			default:
				return true;
		}
	}

	private static void perform(MainActivityDelegate a, Context ctx, Step s) {
		switch (s) {
			case INSTALL:
				open(ctx, new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg(ctx)));
				break;
			case NOTIFICATIONS:
				request(a, ctx, Manifest.permission.POST_NOTIFICATIONS,
						new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
								.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName()));
				break;
			case ANDROID_AUTO:
				reinstallAsPlayStore(a, ctx);
				break;
			case FULL_SCREEN:
				WirelessAdb.startGrants(a, ctx);
				break;
			case TOUCH_SERVICE:
				Toast.makeText(ctx, R.string.setup_touch_working, Toast.LENGTH_SHORT).show();
				Context app = ctx.getApplicationContext();
				new Thread(() -> {
					ShellTouch.enableWirelessDebugging(app);
					ShellTouch.retry(app);
					App.get().getHandler().post(() -> {
						if (!ShellTouch.isConnected()) {
							// Otomatik olmadi: Gelistirici seceneklerini ac
							Toast.makeText(ctx, R.string.setup_touch_manual, Toast.LENGTH_LONG).show();
							open(ctx, new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
						}
						check(a);
					});
				}, "TouchSetup").start();
				break;
			case ACCESSIBILITY:
				open(ctx, new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
				break;
			case WRITE_SETTINGS:
				open(ctx, new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkg(ctx)));
				break;
			case OVERLAY:
				open(ctx, new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg(ctx)));
				break;
			case BATTERY:
				if (!open(ctx, new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg(ctx)))) {
					open(ctx, new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
				}
				break;
			case VOICE:
				if (!a.getPrefs().getVoiceControlEnabledPref()) {
					// Enabling the preference triggers the microphone permission request.
					a.getPrefs().applyBooleanPref(MainActivityPrefs.VOICE_CONTROl_ENABLED, true);
					App.get().getHandler().post(() -> check(a));
				} else {
					request(a, ctx, Manifest.permission.RECORD_AUDIO,
							new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg(ctx)));
				}
				break;
		}
	}

	private static boolean granted(Context ctx, String perm) {
		return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
	}

	/** Izin penceresini acar; Android artik sormuyorsa ilgili ayar sayfasina goturur. */
	private static void request(MainActivityDelegate a, Context ctx, String perm, Intent settings) {
		a.getAppActivity().checkPermissions(perm).onCompletion((r, err) ->
				App.get().getHandler().post(() -> {
					if (granted(ctx, perm)) check(a);
					else open(ctx, settings);
				}));
	}

	private static boolean open(Context ctx, Intent i) {
		try {
			ctx.startActivity(i);
			return true;
		} catch (Exception ex) {
			Log.e(ex, "Failed to open settings: ", i);
			return false;
		}
	}

	private static Uri pkg(Context ctx) {
		return Uri.parse("package:" + ctx.getPackageName());
	}

	private static boolean isAccessibilityEnabled(Context ctx) {
		var cn = new ComponentName(ctx.getPackageName(), ACCESSIBILITY_SERVICE);
		var enabled = Settings.Secure.getString(ctx.getContentResolver(), ENABLED_ACCESSIBILITY_SERVICES);
		if (enabled == null) return false;
		for (var c : enabled.split(":")) {
			var n = ComponentName.unflattenFromString(c);
			if (cn.equals(n)) return true;
		}
		return false;
	}

	/**
	 * Android Auto hides projection apps (the mirror screens) that were not installed from
	 * Google Play. Shizuku lets us reinstall this same APK with Play Store as the installer.
	 */
	private static boolean isInstalledByPlayStore(Context ctx) {
		try {
			PackageManager pm = ctx.getPackageManager();
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
				var info = pm.getInstallSourceInfo(ctx.getPackageName());
				// Android Auto also checks who started the installation: the shell (adb) is rejected
				String initiating = info.getInitiatingPackageName();
				return PLAY_STORE.equals(info.getInstallingPackageName()) &&
						!"com.android.shell".equals(initiating);
			}
			return PLAY_STORE.equals(pm.getInstallerPackageName(ctx.getPackageName()));
		} catch (Exception ex) {
			Log.e(ex, "Failed to get installer package");
			return true;
		}
	}

	/**
	 * Opens the system installer for this same APK with Play Store as the installer package, the
	 * way KingInstaller does it. The user only confirms the update; settings are kept.
	 */
	private static void reinstallAsPlayStore(MainActivityDelegate a, Context ctx) {
		PackageManager pm = ctx.getPackageManager();
		if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) && !pm.canRequestPackageInstalls()) {
			Toast.makeText(ctx, R.string.setup_aa_allow_install, Toast.LENGTH_LONG).show();
			open(ctx, new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg(ctx)));
			return;
		}
		Context app = ctx.getApplicationContext();
		Toast.makeText(ctx, R.string.setup_aa_working, Toast.LENGTH_SHORT).show();
		new Thread(() -> {
			try {
				java.io.File dir = new java.io.File(app.getCacheDir(), "updates");
				//noinspection ResultOfMethodCallIgnored
				dir.mkdirs();
				java.io.File apk = new java.io.File(dir, "tevatir-aa.apk");
				try (var in = new java.io.FileInputStream(app.getApplicationInfo().sourceDir);
						 var out = new java.io.FileOutputStream(apk)) {
					byte[] buf = new byte[65536];
					for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
				}
				App.get().getHandler().post(() -> startInstaller(ctx, app, apk));
			} catch (Exception ex) {
				Log.e(ex, "Failed to copy APK");
				App.get().getHandler().post(() -> Toast.makeText(ctx,
						ctx.getString(R.string.setup_aa_failed, String.valueOf(ex.getMessage())),
						Toast.LENGTH_LONG).show());
			}
		}, "SelfReinstall").start();
	}

	@SuppressWarnings("deprecation")
	static void startInstaller(Context ctx, Context app, java.io.File apk) {
		try {
			Uri uri = androidx.core.content.FileProvider.getUriForFile(app,
					app.getPackageName() + ".FileProvider", apk);
			Intent i = new Intent(Intent.ACTION_INSTALL_PACKAGE)
					.setDataAndType(uri, "application/vnd.android.package-archive")
					.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
					.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
					.putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, PLAY_STORE)
					.putExtra("installerPackageName", PLAY_STORE)
					.putExtra("android.intent.extra.INSTALL_REASON", 1);
			for (var ri : ctx.getPackageManager().queryIntentActivities(i, 0)) {
				try {
					app.grantUriPermission(ri.activityInfo.packageName, uri,
							Intent.FLAG_GRANT_READ_URI_PERMISSION);
				} catch (Exception ignore) {
				}
			}
			ctx.startActivity(i);
		} catch (Exception ex) {
			Log.e(ex, "Failed to start the installer");
			Toast.makeText(ctx, ctx.getString(R.string.setup_aa_failed, String.valueOf(ex.getMessage())),
					Toast.LENGTH_LONG).show();
		}
	}

	private static void registerWithShizuku(MainActivityDelegate a, Context ctx) {
		boolean running;
		try {
			running = Shizuku.pingBinder();
		} catch (Throwable ex) {
			running = false;
		}
		if (!running) {
			// No Shizuku app: use the built-in wireless debugging client
			WirelessAdb.start(a, ctx);
			return;
		}
		if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
			reinstall(a, ctx);
			return;
		}
		Shizuku.addRequestPermissionResultListener(new Shizuku.OnRequestPermissionResultListener() {
			@Override
			public void onRequestPermissionResult(int requestCode, int grantResult) {
				if (requestCode != SHIZUKU_REQUEST) return;
				Shizuku.removeRequestPermissionResultListener(this);
				App.get().getHandler().post(() -> {
					if (grantResult == PackageManager.PERMISSION_GRANTED) reinstall(a, ctx);
					else check(a);
				});
			}
		});
		Shizuku.requestPermission(SHIZUKU_REQUEST);
	}

	private static void reinstall(MainActivityDelegate a, Context ctx) {
		Toast.makeText(ctx, R.string.setup_aa_working, Toast.LENGTH_LONG).show();
		String src = ctx.getApplicationInfo().sourceDir;
		String tmp = "/data/local/tmp/fermata-aa.apk";
		String cmd = "cp '" + src + "' " + tmp + " && chmod 644 " + tmp +
				" && pm install -r -i " + PLAY_STORE + " --user 0 " + tmp +
				"; r=$?; rm -f " + tmp + "; exit $r";
		new Thread(() -> {
			StringBuilder out = new StringBuilder();
			int code;
			try {
				// The process runs as shell. On success Android restarts this app, so the
				// lines below are only reached when the installation failed.
				Method m = Shizuku.class.getDeclaredMethod("newProcess",
						String[].class, String[].class, String.class);
				m.setAccessible(true);
				Process p = (Process) m.invoke(null, new String[]{"sh", "-c", cmd}, null, null);
				try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
						 BufferedReader e = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
					for (String l; (l = r.readLine()) != null; ) out.append(l).append('\n');
					for (String l; (l = e.readLine()) != null; ) out.append(l).append('\n');
				}
				code = p.waitFor();
			} catch (Throwable ex) {
				Log.e(ex, "Shizuku reinstall failed");
				out.append(ex);
				code = -1;
			}
			Log.i("Shizuku reinstall exit ", code, ": ", out);
			String result = out.toString().trim();
			boolean ok = (code == 0) && result.contains("Success");
			App.get().getHandler().post(() -> {
				if (ok) {
					Toast.makeText(ctx, R.string.setup_aa_done, Toast.LENGTH_LONG).show();
					check(a);
				} else {
					try {
						new AlertDialog.Builder(ctx).setTitle(R.string.setup_aa_title)
								.setMessage(ctx.getString(R.string.setup_aa_failed, result))
								.setPositiveButton(android.R.string.ok, (d, w) -> {
									skipped.add(Step.ANDROID_AUTO);
									check(a);
								}).show();
					} catch (Exception ex) {
						Log.e(ex);
					}
				}
			});
		}, "ShizukuReinstall").start();
	}

	static void skip(MainActivityDelegate a) {
		skipped.add(Step.ANDROID_AUTO);
		check(a);
	}

	private static void message(MainActivityDelegate a, Context ctx, int text) {
		try {
			shownCtx = ctx;
			shown = new AlertDialog.Builder(ctx).setTitle(R.string.setup_aa_title).setMessage(text)
					.setCancelable(false)
					.setPositiveButton(android.R.string.ok, (d, w) -> check(a))
					.setNegativeButton(R.string.setup_not_now, (d, w) -> {
						skipped.add(Step.ANDROID_AUTO);
						check(a);
					}).show();
		} catch (Exception ex) {
			Log.e(ex);
		}
	}
}
