package me.aap.fermata.auto;

import static android.os.SystemClock.uptimeMillis;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Rect;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;

import me.aap.fermata.FermataApplication;
import me.aap.fermata.ui.activity.MainActivityPrefs;
import me.aap.fermata.util.EventLog;
import me.aap.utils.log.Log;

/**
 * Ayna acikken YouTube / YouTube Music reklamlarinda sesi kapatir ve "Reklami gec" dugmesine
 * basar. Yalnizca ekranda gorunen uygulama penceresi okunabilir.
 */
final class AdSkipper {
	private static final String YT = "com.google.android.youtube";
	private static final String YTM = "com.google.android.apps.youtube.music";
	private static final String[] SKIP_IDS = {"skip_ad_button", "modern_skip_ad_button"};
	private static final String[] AD_IDS = {"ad_progress_text"};
	private static final String[] SKIP_TEXTS = {"Reklamı geç", "Reklamı atla", "Reklamı Geç",
			"Reklamı Atla", "Skip ad", "Skip Ad"};
	private static final long INTERVAL = 400;
	private final AccessibilityService service;
	private final Handler handler = new Handler(Looper.getMainLooper());
	private final Runnable check = this::check;
	private boolean scheduled;
	private boolean muted;
	private int volume;
	private int misses;
	private int clicks;
	private long lastClick;

	AdSkipper(AccessibilityService service) {
		this.service = service;
	}

	void onEvent(CharSequence pkg) {
		if (scheduled || (pkg == null)) return;
		var p = pkg.toString();
		if (!YT.equals(p) && !YTM.equals(p)) return;
		if (!enabled()) return;
		scheduled = true;
		handler.postDelayed(check, INTERVAL);
	}

	void stop() {
		handler.removeCallbacks(check);
		scheduled = false;
		clicks = 0;
		unmute();
	}

	private static boolean enabled() {
		var app = FermataApplication.get();
		return app.isMirroringMode() &&
				app.getPreferenceStore().getBooleanPref(MainActivityPrefs.MIRROR_SKIP_ADS);
	}

	private void check() {
		scheduled = false;
		if (!enabled()) {
			stop();
			return;
		}
		try {
			boolean ad = false;
			for (var w : service.getWindows()) {
				var root = w.getRoot();
				if (root == null) continue;
				var pkg = String.valueOf(root.getPackageName());
				if (!YT.equals(pkg) && !YTM.equals(pkg)) continue;
				var skip = findSkip(root, pkg);
				if (skip != null) {
					ad = true;
					mute();
					click(skip);
				} else if (findId(root, pkg, AD_IDS) != null) {
					ad = true;
					mute();
				}
			}
			if (ad) {
				misses = 0;
			} else {
				clicks = 0;
				// Reklam arasi gecislerde ses bir an acilip kapanmasin
				if (muted && (++misses >= 3)) unmute();
			}
		} catch (Exception err) {
			Log.e(err, "Ad check failed");
			unmute();
			return;
		}
		// Ses kapaliyken olay gelmese de izlemeye devam et
		if (muted) {
			scheduled = true;
			handler.postDelayed(check, INTERVAL);
		}
	}

	private AccessibilityNodeInfo findSkip(AccessibilityNodeInfo root, String pkg) {
		var n = findId(root, pkg, SKIP_IDS);
		if (n != null) return n;
		for (var text : SKIP_TEXTS) {
			for (var node : root.findAccessibilityNodeInfosByText(text)) {
				var t = (node.getText() != null) ? node.getText() : node.getContentDescription();
				// Uzun metinler video basligi olabilir: yalnizca kisa dugme yazisi
				if ((t != null) && (t.length() <= 20) && node.isVisibleToUser()) return node;
			}
		}
		return null;
	}

	private static AccessibilityNodeInfo findId(AccessibilityNodeInfo root, String pkg, String[] ids) {
		for (var id : ids) {
			for (var node : root.findAccessibilityNodeInfosByViewId(pkg + ":id/" + id)) {
				if (node.isVisibleToUser()) return node;
			}
		}
		return null;
	}

	private void click(AccessibilityNodeInfo node) {
		long now = uptimeMillis();
		if (now - lastClick < 1000) return;
		lastClick = now;
		var n = node;
		while ((n != null) && !n.isClickable()) n = n.getParent();
		// Ilk deneme: dugmeye dogrudan bas. Dugme duruyorsa ekrandaki yerine dokun.
		if ((clicks++ == 0) && (n != null) && n.isEnabled() &&
				n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
			EventLog.add("reklam: gec dugmesine basildi", false);
			return;
		}
		var r = new Rect();
		node.getBoundsInScreen(r);
		if (r.isEmpty()) return;
		// Bu dokunus elle dokunma sayilmasin (parlaklik / ekran boyutu degismesin)
		MirrorDisplay.lastCarInput = now;
		AccessibilityEventDispatcherService.dispatchTap(r.exactCenterX(), r.exactCenterY());
		EventLog.add("reklam: gec dugmesine dokunuldu", false);
	}

	private void mute() {
		if (muted) return;
		var am = (AudioManager) service.getSystemService(Context.AUDIO_SERVICE);
		// Kullanici zaten sessize aldiysa sonradan acma
		if ((am == null) || am.isStreamMute(AudioManager.STREAM_MUSIC)) return;
		// Android Auto'da "sessize al" arac sesini etkilemeyebiliyor: ses seviyesini de sifirla
		volume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
		am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
		am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
		muted = true;
		misses = 0;
		EventLog.add("reklam: ses kapatildi (seviye " + volume + " -> " +
				am.getStreamVolume(AudioManager.STREAM_MUSIC) + ", sabit=" + am.isVolumeFixed() + ")", false);
	}

	private void unmute() {
		if (!muted) return;
		muted = false;
		var am = (AudioManager) service.getSystemService(Context.AUDIO_SERVICE);
		if (am != null) {
			am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
			if (volume > 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0);
		}
		EventLog.add("reklam: ses acildi", false);
	}
}
