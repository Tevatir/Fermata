package me.aap.fermata.util;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.os.Build;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import me.aap.utils.log.Log;

/**
 * Ayna sirasinda telefonun ekran cozunurlugunu ve yogunlugunu gecici olarak arac ekranina
 * esitler ("adb shell wm size / wm density" gibi). Boylece uygulamalar arac ekranini tamamen
 * doldurur. WRITE_SECURE_SETTINGS izni gerekir (bir kez kablosuz hata ayiklama ile verilir).
 * Ayna kapaninca veya uygulama yeniden acildiginda eski haline dondurulur.
 */
public final class DisplaySize {
	private static final String PREFS = "display_size";
	private static final String KEY_FORCED = "forced";
	private static boolean exempted;

	private DisplaySize() {
	}

	public static boolean canForce(Context ctx) {
		return ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
				PackageManager.PERMISSION_GRANTED;
	}

	/**
	 * @param carW arac ekrani genisligi (piksel)
	 * @param carH arac ekrani yuksekligi (piksel)
	 * @param carDpi arac ekrani yogunlugu
	 * @return true ise boyut degistirildi
	 */
	public static boolean apply(Context ctx, int carW, int carH, int carDpi) {
		if (!canForce(ctx) || (carW <= 0) || (carH <= 0)) return false;
		try {
			// Ekran dondurmeye guvenme (Fold'da dik kaliyor): boyutu dogrudan arac ekranininki yap,
			// ekran 0 derecede (dondurulmeden) kullanilir. Bkz. MirrorDisplay.fitToCar
			int fw = carW;
			int fh = carH;
			int dpi = Math.max(120, Math.min(640, carDpi));
			Object iwm = iwm();
			call(iwm, "setForcedDisplaySize", new Class<?>[]{int.class, int.class, int.class},
					Display.DEFAULT_DISPLAY, fw, fh);
			setDensity(iwm, dpi);
			prefs(ctx).edit().putBoolean(KEY_FORCED, true).apply();
			// Dik calismak isteyen uygulamalar ekrani dondurmesin
			ignoreOrientationRequest(ctx, true);
			Log.i("Display size forced: ", fw, "x", fh, " dpi ", dpi);
			return true;
		} catch (Throwable err) {
			Log.e(err, "Failed to force display size");
			return false;
		}
	}

	/** Ekran boyutu su an arac ekranina esitlenmis mi? */
	public static boolean isForced(Context ctx) {
		return prefs(ctx).getBoolean(KEY_FORCED, false);
	}

	/** Son "uygulamalarin yon istegini yoksay" denemesinin sonucu (tani kutusunda gosterilir). */
	public static volatile String orientationResult = "yok";

	/**
	 * Uygulamalarin dik/yatay yon isteklerini yoksayar (wm set-ignore-orientation-request).
	 * Boylece dik isteyen uygulama acilinca ekran dik konuma gecmez. Desteklenmiyorsa sessizce atlanir.
	 */
	public static void ignoreOrientationRequest(Context ctx, boolean ignore) {
		if (!canForce(ctx)) {
			orientationResult = "izin yok";
			return;
		}
		try {
			call(iwm(), "setIgnoreOrientationRequest", new Class<?>[]{int.class, boolean.class},
					Display.DEFAULT_DISPLAY, ignore);
			orientationResult = ignore ? "acik" : "kapali";
		} catch (Throwable err) {
			Log.e(err, "setIgnoreOrientationRequest failed");
			orientationResult = "hata: " + err;
		}
	}

	/** Ayna kapaninca: ekrani telefonun kendi ayarlarina dondur. */
	public static void restore(Context ctx) {
		if (!prefs(ctx).getBoolean(KEY_FORCED, false)) return;
		ignoreOrientationRequest(ctx, false);
		try {
			Object iwm = iwm();
			call(iwm, "clearForcedDisplaySize", new Class<?>[]{int.class}, Display.DEFAULT_DISPLAY);
			clearDensity(iwm);
			Log.i("Display size restored");
		} catch (Throwable err) {
			Log.e(err, "Failed to restore display size");
		}
		prefs(ctx).edit().putBoolean(KEY_FORCED, false).apply();
	}

	private static void setDensity(Object iwm, int dpi) throws Exception {
		try {
			call(iwm, "setForcedDisplayDensityForUser",
					new Class<?>[]{int.class, int.class, int.class}, Display.DEFAULT_DISPLAY, dpi,
					userId());
		} catch (NoSuchMethodException ex) {
			call(iwm, "setForcedDisplayDensity", new Class<?>[]{int.class, int.class},
					Display.DEFAULT_DISPLAY, dpi);
		}
	}

	private static void clearDensity(Object iwm) throws Exception {
		try {
			call(iwm, "clearForcedDisplayDensityForUser", new Class<?>[]{int.class, int.class},
					Display.DEFAULT_DISPLAY, userId());
		} catch (NoSuchMethodException ex) {
			call(iwm, "clearForcedDisplayDensity", new Class<?>[]{int.class}, Display.DEFAULT_DISPLAY);
		}
	}

	private static int userId() {
		return android.os.Process.myUid() / 100000;
	}

	private static Object iwm() throws Exception {
		if (!exempted && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)) {
			try {
				HiddenApiBypass.addHiddenApiExemptions("L");
			} catch (Throwable err) {
				Log.e(err, "HiddenApiBypass failed");
			}
			exempted = true;
		}
		return Class.forName("android.view.WindowManagerGlobal")
				.getMethod("getWindowManagerService").invoke(null);
	}

	private static void call(Object o, String name, Class<?>[] types, Object... args)
			throws Exception {
		var m = o.getClass().getMethod(name, types);
		try {
			m.invoke(o, args);
		} catch (java.lang.reflect.InvocationTargetException ex) {
			Throwable c = ex.getCause();
			if (c instanceof Exception) throw (Exception) c;
			throw ex;
		}
	}

	private static SharedPreferences prefs(Context ctx) {
		return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
	}

	/** Karartmadan once asil parlakligi kalici kaydeder; surec olse bile geri verilebilir. */
	public static void saveBrightness(android.content.Context ctx) {
		try {
			var p = ctx.getSharedPreferences("mirror_dim", android.content.Context.MODE_PRIVATE);
			if (p.contains("br")) return; // zaten kayitli: karartilmis degeri asil sanma
			var cr = ctx.getContentResolver();
			int br = android.provider.Settings.System.getInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, -1);
			int mode = android.provider.Settings.System.getInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, -1);
			p.edit().putInt("br", (br > 1) ? br : 150).putInt("mode", mode).commit();
		} catch (Exception ignored) {
		}
	}

	public static void restoreBrightness(android.content.Context ctx) {
		try {
			var p = ctx.getSharedPreferences("mirror_dim", android.content.Context.MODE_PRIVATE);
			if (!p.contains("br")) return;
			var cr = ctx.getContentResolver();
			android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, p.getInt("br", 150));
			int mode = p.getInt("mode", -1);
			if (mode != -1) android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, mode);
			p.edit().clear().commit();
		} catch (Exception ignored) {
		}
	}
}
