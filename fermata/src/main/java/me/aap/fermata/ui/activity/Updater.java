package me.aap.fermata.ui.activity;

import static me.aap.fermata.BuildConfig.AUTO;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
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

	private Updater() {
	}

	static void check(MainActivityDelegate a) {
		if (!AUTO || a.isCarActivity() || busy) return;
		long now = System.currentTimeMillis();
		if (now - lastCheck < CHECK_INTERVAL) return;
		lastCheck = now;
		busy = true;
		Context ctx = a.getContext();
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
				if ((url == null) || ver.isEmpty() || ver.equals(BuildConfig.VERSION_NAME)) {
					busy = false;
					return;
				}
				String apkUrl = url;
				App.get().getHandler().post(() -> ask(ctx, ver, apkUrl));
			} catch (Exception ex) {
				Log.d(ex, "Update check failed");
				busy = false;
			}
		}, "UpdateCheck").start();
	}

	private static void ask(Context ctx, String ver, String url) {
		try {
			new AlertDialog.Builder(ctx).setTitle(R.string.update_title)
					.setMessage(ctx.getString(R.string.update_text, ver))
					.setPositiveButton(R.string.update_now, (d, w) -> download(ctx, url))
					.setNegativeButton(R.string.setup_not_now, (d, w) -> busy = false)
					.setCancelable(false).show();
		} catch (Exception ex) {
			Log.e(ex, "Failed to show update dialog");
			busy = false;
		}
	}

	private static void download(Context ctx, String url) {
		if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) &&
				!ctx.getPackageManager().canRequestPackageInstalls()) {
			Toast.makeText(ctx, R.string.setup_aa_allow_install, Toast.LENGTH_LONG).show();
			try {
				ctx.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
						Uri.parse("package:" + ctx.getPackageName())));
			} catch (Exception ex) {
				Log.e(ex);
			}
			busy = false;
			lastCheck = 0; // izin verilip geri donulunce tekrar sor
			return;
		}
		Context app = ctx.getApplicationContext();
		String dlText = ctx.getString(R.string.update_downloading);
		AlertDialog progress = null;
		try {
			progress = new AlertDialog.Builder(ctx).setTitle(R.string.update_title)
					.setMessage(dlText + " %0").setCancelable(false).create();
			progress.show();
		} catch (Exception ex) {
			Log.e(ex, "Failed to show download progress");
			Toast.makeText(ctx, R.string.update_downloading, Toast.LENGTH_LONG).show();
		}
		final AlertDialog dlg = progress;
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
					int last = -1;
					for (int n; (n = in.read(buf)) != -1; ) {
						out.write(buf, 0, n);
						done += n;
						int pct = (total > 0) ? (int) (done * 100 / total) : -1;
						if ((dlg != null) && (pct != last)) {
							last = pct;
							String msg = dlText + ((pct >= 0) ? " %" + pct : " " + (done / 1048576) + " MB");
							App.get().getHandler().post(() -> dlg.setMessage(msg));
						}
					}
				} finally {
					c.disconnect();
				}
				App.get().getHandler().post(() -> {
					busy = false;
					if (dlg != null) dlg.dismiss();
					PermissionSetup.startInstaller(ctx, app, apk);
				});
			} catch (Exception ex) {
				Log.e(ex, "Update download failed");
				busy = false;
				if (dlg != null) App.get().getHandler().post(dlg::dismiss);
				App.get().getHandler().post(() -> Toast.makeText(ctx,
						ctx.getString(R.string.update_failed, String.valueOf(ex.getMessage())),
						Toast.LENGTH_LONG).show());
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
