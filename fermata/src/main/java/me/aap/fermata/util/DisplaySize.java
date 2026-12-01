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
			var wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
			Display d = wm.getDefaultDisplay();
			var size = new Point();
			d.getRealSize(size);
			int rot = d.getRotation();
			boolean rotated = (rot == Surface.ROTATION_90) || (rot == Surface.ROTATION_270);
			int nw = rotated ? size.y : size.x;
			int nh = rotated ? size.x : size.y;
			boolean naturalPortrait = nw <= nh;
			boolean carLand = carW >= carH;
			// Telefon yatay/dikey cevrildiginde mantiksal boyut arac ekranina esit olsun
			int fw, fh;
			if (naturalPortrait == !carLand) {
				fw = carW;
				fh = carH;
			} else {
				fw = carH;
				fh = carW;
			}
			int dpi = Math.max(120, Math.min(640, carDpi));
			Object iwm = iwm();
			call(iwm, "setForcedDisplaySize", new Class<?>[]{int.class, int.class, int.class},
					Display.DEFAULT_DISPLAY, fw, fh);
			setDensity(iwm, dpi);
			prefs(ctx).edit().putBoolean(KEY_FORCED, true).apply();
			Log.i("Display size forced: ", fw, "x", fh, " dpi ", dpi);
			return true;
		} catch (Throwable err) {
			Log.e(err, "Failed to force display size");
			return false;
		}
	}

	/** Ayna kapaninca: ekrani telefonun kendi ayarlarina dondur. */
	public static void restore(Context ctx) {
		if (!prefs(ctx).getBoolean(KEY_FORCED, false)) return;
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
}
