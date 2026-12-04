package me.aap.fermata.ui.activity;

import static me.aap.fermata.BuildConfig.AUTO;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import me.aap.fermata.BuildConfig;
import me.aap.fermata.R;
import me.aap.utils.app.App;
import me.aap.utils.log.Log;

/**
 * Uygulama acildiginda GitHub'daki son surumu kontrol eder. Yeni surum varsa sorar, indirir ve
 * sistem yukleyicisiyle eskisinin uzerine kurar (ayarlar korunur).
 */
final class Updater {
	private static final String LATEST =
			"https://api.github.com/repos/Tevatir/Fermata/releases/latest";
	private static final long CHECK_INTERVAL = 60_000L;
	private static long lastCheck;
	private static boolean busy;
	// Bekleyen guncelleme: ayarlara gidip donunce kaybolmasin diye burada tutulur
	private static String version;
	private static String apkUrl;
	private static File downloaded;
	private static boolean downloading;
	private static String progressText;
	private static AlertDialog shown;
	private static Context shownCtx;

	private Updater() {
	}

	static void check(MainActivityDelegate a) {
		if (!AUTO || a.isCarActivity()) return;
		if (apkUrl == null) restore(a.getContext());
		if (apkUrl != null) {
			resume(a);
			return;
		}
		long now = System.currentTimeMillis();
		if (busy || (now - lastCheck < CHECK_INTERVAL)) return;
		lastCheck = now;
		busy = true;
		new Thread(() -> {
			try {
				JSONObject rel = new JSONObject(readText(LATEST));
				String ver = rel.optString("name", rel.optString("tag_name"));
				String url = null;
				JSONArray assets = rel.optJSONArray("assets");
				if (assets != null) {
					for (int i = 0; i < assets.length(); i++) {
						JSONObject as = assets.getJSONObject(i);
						if (as.optString("name").endsWith(".apk")) {
							url = as.optString("browser_download_url");
							break;
						}
					}
				}
				Log.i("Update check: installed=", BuildConfig.VERSION_NAME, " latest=", ver);
				String found = url;
				App.get().getHandler().post(() -> {
					busy = false;
					if ((found == null) || ver.isEmpty() || ver.equals(BuildConfig.VERSION_NAME)) return;
					version = ver;
					apkUrl = found;
					downloaded = null;
					save();
					resume(a);
				});
			} catch (Exception ex) {
				Log.d(ex, "Update check failed");
				busy = false;
			}
		}, "UpdateCheck").start();
	}

	/** Bekleyen guncellemenin o anki adimini (yeniden) gosterir. Ana is parcaciginda cagrilir. */
	static void resume(MainActivityDelegate a) {
		if (apkUrl == null) return;
		Context ctx = a.getContext();
		// Once izin adimlari tek tek tamamlanir
		if (PermissionSetup.isShowing(ctx)) return;
		if ((shown != null) && (shownCtx == ctx) && shown.isShowing()) return;
		close();
		try {
			AlertDialog.Builder b = new AlertDialog.Builder(ctx).setTitle(R.string.update_title)
					.setCancelable(false);
			if (downloading) {
				b.setMessage(progressText);
			} else if (!canInstall(ctx)) {
				b.setMessage(R.string.update_permission)
						.setPositiveButton(R.string.setup_open, (d, w) -> openInstallSettings(ctx))
						.setNegativeButton(R.string.setup_not_now, (d, w) -> forget());
			} else if (downloaded != null) {
				b.setMessage(ctx.getString(R.string.update_ready, version))
						.setPositiveButton(R.string.update_install, (d, w) ->
								PermissionSetup.startInstaller(ctx, ctx.getApplicationContext(), downloaded))
						.setNegativeButton(R.string.setup_not_now, (d, w) -> forget());
			} else {
				b.setMessage(ctx.getString(R.string.update_text, version))
						.setPositiveButton(R.string.update_now, (d, w) -> download(a))
						.setNegativeButton(R.string.setup_not_now, (d, w) -> forget());
			}
			shown = b.show();
			shownCtx = ctx;
		} catch (Exception ex) {
			Log.e(ex, "Failed to show update dialog");
		}
	}

	// Bekleyen guncelleme diske de yazilir: izin verirken Android uygulamayi kapatsa bile
	// yeniden acilista kaldigi yerden devam eder, indirilen dosya tekrar indirilmez.
	private static SharedPreferences store() {
		return App.get().getSharedPreferences("tevatir_update", Context.MODE_PRIVATE);
	}

	private static void save() {
		store().edit().putString("version", version).putString("url", apkUrl)
				.putString("file", (downloaded == null) ? null : downloaded.getAbsolutePath())
				.putLong("size", (downloaded == null) ? 0 : downloaded.length()).apply();
	}

	private static void restore(Context ctx) {
		SharedPreferences p = store();
		String ver = p.getString("version", null);
		String url = p.getString("url", null);
		if ((ver == null) || (url == null)) return;
		if (ver.equals(BuildConfig.VERSION_NAME)) {
			// Guncelleme kurulmus
			p.edit().clear().apply();
			return;
		}
		version = ver;
		apkUrl = url;
		String path = p.getString("file", null);
		if (path != null) {
			File f = new File(path);
			if (f.isFile() && (f.length() == p.getLong("size", -1))) downloaded = f;
		}
	}

	private static void forget() {
		store().edit().clear().apply();
		apkUrl = null;
		downloaded = null;
		shown = null;
	}

	private static void close() {
		try {
			if (shown != null) shown.dismiss();
		} catch (Exception ex) {
			Log.d(ex);
		}
		shown = null;
	}

	private static boolean canInstall(Context ctx) {
		return (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) ||
				ctx.getPackageManager().canRequestPackageInstalls();
	}

	private static void openInstallSettings(Context ctx) {
		try {
			ctx.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
					Uri.parse("package:" + ctx.getPackageName())));
		} catch (Exception ex) {
			Log.e(ex);
		}
	}

	private static void download(MainActivityDelegate a) {
		if (downloading) return;
		Context ctx = a.getContext();
		Context app = ctx.getApplicationContext();
		String dlText = ctx.getString(R.string.update_downloading);
		String url = apkUrl;
		downloading = true;
		progressText = dlText + " %0";
		shown = null;
		// Dugmeye basinca pencere kapanir; ilerleme penceresini sonraki turda ac
		App.get().getHandler().post(() -> resume(a));
		new Thread(() -> {
			try {
				File dir = new File(app.getCacheDir(), "updates");
				//noinspection ResultOfMethodCallIgnored
				dir.mkdirs();
				File apk = new File(dir, "tevatir-update.apk");
				HttpURLConnection c = open(url);
				try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(apk)) {
					byte[] buf = new byte[65536];
					long total = c.getContentLengthLong(), done = 0;
					String last = "";
					for (int n; (n = in.read(buf)) != -1; ) {
						out.write(buf, 0, n);
						done += n;
						String msg = dlText + ((total > 0) ? " %" + (done * 100 / total) :
								" " + (done / 1048576) + " MB");
						if (!msg.equals(last)) {
							last = msg;
							App.get().getHandler().post(() -> {
								progressText = msg;
								if (downloading && (shown != null)) shown.setMessage(msg);
							});
						}
					}
				} finally {
					c.disconnect();
				}
				App.get().getHandler().post(() -> {
					downloading = false;
					downloaded = apk;
					save();
					close();
					// Yukleyici kapatilirsa uygulamaya donunce "Kur" penceresi tekrar cikar
					PermissionSetup.startInstaller(ctx, app, apk);
				});
			} catch (Exception ex) {
				Log.e(ex, "Update download failed");
				App.get().getHandler().post(() -> {
					downloading = false;
					close();
					forget();
					lastCheck = 0;
					Toast.makeText(app, app.getString(R.string.update_failed, String.valueOf(ex.getMessage())),
							Toast.LENGTH_LONG).show();
				});
			}
		}, "UpdateDownload").start();
	}

	private static HttpURLConnection open(String url) throws Exception {
		// GitHub indirmeleri baska bir alan adina yonlendirir; yonlendirmeleri elle izle.
		for (int i = 0; i < 5; i++) {
			HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
			c.setInstanceFollowRedirects(false);
			c.setConnectTimeout(15000);
			c.setReadTimeout(30000);
			c.setRequestProperty("User-Agent", "Tevatir-Updater");
			c.setRequestProperty("Accept", "application/vnd.github+json, */*");
			int code = c.getResponseCode();
			if ((code >= 300) && (code < 400)) {
				url = c.getHeaderField("Location");
				c.disconnect();
				continue;
			}
			if (code != 200) {
				c.disconnect();
				throw new java.io.IOException("HTTP " + code);
			}
			return c;
		}
		throw new java.io.IOException("Too many redirects");
	}

	private static String readText(String url) throws Exception {
		HttpURLConnection c = open(url);
		try (InputStream in = c.getInputStream()) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buf = new byte[8192];
			for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
			return out.toString("UTF-8");
		} finally {
			c.disconnect();
		}
	}
}
