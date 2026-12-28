package me.aap.fermata.auto;

import static android.content.Context.POWER_SERVICE;
import static android.content.Context.WINDOW_SERVICE;
import static android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK;
import static android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP;
import static android.content.Intent.FLAG_ACTIVITY_NEW_TASK;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
import static android.content.res.Configuration.ORIENTATION_LANDSCAPE;
import static android.os.Build.VERSION.SDK_INT;
import static android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP;
import static android.os.SystemClock.uptimeMillis;
import static android.provider.Settings.System.ACCELEROMETER_ROTATION;
import static android.provider.Settings.System.SCREEN_BRIGHTNESS;
import static android.provider.Settings.System.USER_ROTATION;
import static android.view.Surface.ROTATION_0;
import static android.view.Surface.ROTATION_270;
import static android.view.Surface.ROTATION_90;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD;
import static android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
import static android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
import static android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
import static android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED;
import static android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON;
import static android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
import static android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
import static me.aap.utils.function.ResultConsumer.Cancel.isCancellation;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioManager;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Build.VERSION_CODES;
import android.os.PowerManager;
import android.os.PowerManager.WakeLock;
import android.provider.Settings;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Display;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AppCompatActivity;
import androidx.car.app.SurfaceContainer;
import androidx.media.AudioAttributesCompat;
import androidx.media.AudioFocusRequestCompat;
import androidx.media.AudioManagerCompat;

import java.lang.ref.WeakReference;

import me.aap.fermata.FermataApplication;
import me.aap.fermata.R;
import me.aap.fermata.ui.activity.MainActivityPrefs;
import me.aap.fermata.util.DisplaySize;
import me.aap.fermata.ui.activity.MainActivity;
import me.aap.fermata.ui.activity.MainActivityDelegate;
import me.aap.utils.async.Completed;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.async.Promise;
import me.aap.utils.concurrent.ReschedulableTask;
import me.aap.fermata.ui.activity.ShellTouch;
import me.aap.utils.log.Log;
import me.aap.utils.ui.UiUtils;

public class MirrorDisplay {
	/** Ayar degeri 3: telefonun ekran boyutunu ayna surerken arac ekranina esitle. */
	private static final int MODE_FIT_TO_CAR = 3;
	private static final int OVERLAY_FLAGS =
			FLAG_NOT_FOCUSABLE | FLAG_KEEP_SCREEN_ON | FLAG_DISMISS_KEYGUARD | FLAG_TURN_SCREEN_ON |
					FLAG_SHOW_WHEN_LOCKED | FLAG_NOT_TOUCHABLE | FLAG_WATCH_OUTSIDE_TOUCH |
					android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN |
					android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
	private static WeakReference<MirrorDisplay> ref;
	private final int[] loc = new int[2];
	private final Display defaultDisplay;
	private final float scaleDiff;
	private final AudioFocusRequestCompat audioFocusReq;
	private WakeLock wakeLock;
	private static int accel = -1;
	private int brightness = -1;
	private int refCounter;
	private FutureSupplier<Session> session = Completed.cancelled();
	private SurfaceContainer sc;
	private Overlay overlay;
	private Metrics lMetrics;
	private Metrics pMetrics;
	private float dx;
	private float dy;

	private MirrorDisplay() {
		var ctx = FermataApplication.get();
		var vm = (WindowManager) ctx.getSystemService(WINDOW_SERVICE);
		defaultDisplay = vm.getDefaultDisplay();
		var size = new Point();
		defaultDisplay.getRealSize(size);
		scaleDiff = Math.max(UiUtils.toPx(ctx, 20), Math.min(size.x, size.y) / 20f);
		audioFocusReq =
				new AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN).setAudioAttributes(
								new AudioAttributesCompat.Builder().setUsage(AudioAttributesCompat.USAGE_MEDIA)
										.setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC).build())
						.setWillPauseWhenDucked(false).setOnAudioFocusChangeListener(focusChange -> {}).build();
	}

	public static MirrorDisplay get() {
		MirrorDisplay md;
		if ((ref == null) || ((md = ref.get()) == null)) {
			ref = new WeakReference<>(md = new MirrorDisplay());
		}
		md.refCounter++;
		return md;
	}

	public static void close() {
		MirrorDisplay md;
		if ((ref == null) || ((md = ref.get()) == null)) return;
		var sc = md.sc;
		md.cleanUp();
		if (sc != null) drawMsg(sc, R.string.app_name);
	}

	public void release() {
		if (--refCounter == 0) cleanUp();
	}

	/**
	 * Arama vb. sonrasi arac ekrani geri gelince: telefon ekranini uyandir ve goruntuyu yeniden bagla.
	 * Yuzey hic yok edilmemis olsa bile (ayna durmus, ekran sonmus) calisir.
	 */
	public void recover(@NonNull SurfaceContainer carSc) {
		var app = FermataApplication.get();
		ev("kurtarma: yuzey=" + (this.sc != null) + " oturum=" + session.isDoneNotFailed());
		try {
			// Arama sirasinda ekran sonmus olabilir: uyandir (kilit ekrani ustunde de goruntu gelsin)
			if (wakeLock != null) {
				wakeLock.release();
				wakeLock = null;
			}
			if (this.sc == null) {
				setSurface(carSc);
				return;
			}
			if (!session.isDoneNotFailed()) {
				createSession();
				return;
			}
			this.sc = carSc;
			lMetrics = pMetrics = null;
			session.getOrThrow().setSurface(carSc);
			started();
		} catch (Throwable err) {
			Log.e(err, "Failed to recover mirror");
			me.aap.fermata.util.EventLog.error("ayna kurtarilamadi", err);
			noSession();
			createSession();
		}
	}

	/** Uzun kesintiden (arama vb.) sonra: oturumu bastan kurar, goruntu akisi koptuysa yeniden baslar. */
	public void recoverHard(@NonNull SurfaceContainer carSc) {
		ev("tam kurtarma");
		try {
			noSession();
			this.sc = carSc;
			lMetrics = pMetrics = null;
			createSession();
		} catch (Throwable err) {
			Log.e(err, "Failed to hard recover mirror");
			me.aap.fermata.util.EventLog.error("ayna tam kurtarilamadi", err);
		}
	}

	public void setSurface(@NonNull SurfaceContainer sc) {
		var oldSc = this.sc;
		if (oldSc == sc) return;
		this.sc = sc;
		ShellTouch.prepare(FermataApplication.get());
		lMetrics = pMetrics = null;
		if (session.isDoneNotFailed()) {
			try {
				this.session.getOrThrow().setSurface(sc);
				started();
			} catch (Throwable err) {
				Log.d(err);
				noSession();
				createSession();
			}
		} else {
			createSession();
		}
		if (oldSc != null) drawMsg(oldSc, R.string.app_name);
	}

	private me.aap.utils.pref.PreferenceStore.Listener scaleListener;

	static int mirrorMode() {
		return FermataApplication.get().getPreferenceStore().getIntPref(MainActivityPrefs.MIRROR_SCALE);
	}

	/** Cizici (OpenGL) modlarinda yuzeye Canvas ile yazilamaz: yuzey CPU'ya baglanir ve EGL kurulamaz. */
	static boolean glMode() {
		int m = mirrorMode();
		return (m == MirrorRenderer.MODE_STRETCH) || (m == MirrorRenderer.MODE_CROP);
	}

	/** Ekran yansitma olcusu ayari degisince aynayi kapatmadan uygula. */
	private void listenScale(FermataApplication app) {
		if (scaleListener != null) return;
		scaleListener = (store, prefs) -> {
			if (prefs.contains(MainActivityPrefs.MIRROR_DEBUG)) dbg(lastMsg);
			if (prefs.contains(MainActivityPrefs.MIRROR_DENSITY) && (mirrorMode() == MODE_FIT_TO_CAR)) {
				app.getHandler().post(() -> fitToCar(app));
				return;
			}
			if (!prefs.contains(MainActivityPrefs.MIRROR_SCALE)) return;
			app.getHandler().post(() -> {
				var c = this.sc;
				if (c == null) return;
				try {
					if (mirrorMode() == MODE_FIT_TO_CAR) fitToCar(app);
					else DisplaySize.restore(app);
					lMetrics = pMetrics = null;
					app.getHandler().postDelayed(() -> lMetrics = pMetrics = null, 1500);
					if (session.isDoneNotFailed()) session.getOrThrow().setSurface(c);
				} catch (Throwable err) {
					Log.e(err, "Failed to apply mirror scale");
					me.aap.fermata.util.EventLog.error("ekran olcusu uygulanamadi", err);
				}
			});
		};
		MainActivityPrefs.get().addBroadcastListener(scaleListener);
	}

	public void releaseSurface(@NonNull SurfaceContainer sc) {
		var oldSc = this.sc;
		ev("yuzey birakildi (kayitli=" + (oldSc != null) + ")");
		if (oldSc != sc) return;
		this.sc = null;
		lMetrics = pMetrics = null;
		if (session.isDoneNotFailed()) {
			var ses = session.getOrThrow();
			ses.vd.setSurface(null);
			if (ses.renderer != null) ses.renderer.release();
		}
		pause(FermataApplication.get());
		drawMsg(oldSc, R.string.app_name);
	}

	/** Aynadan baska ekrana gecildi: parlaklik, yon ve ekran kilidini geri ver. */
	private void pause(FermataApplication app) {
		removeOverlay(app);
		if (wakeLock != null) {
			wakeLock.release();
			wakeLock = null;
		}
		restoreBrightness(app);
		restoreAccelRotation(app);
	}

	private void removeOverlay(FermataApplication app) {
		if (overlay == null) return;
		overlay.dimAndRotate.cancel();
		try {
			var wm = (WindowManager) app.getSystemService(WINDOW_SERVICE);
			wm.removeView(overlay);
		} catch (Exception err) {
			Log.e(err, "Failed to remove overlay");
		}
		overlay = null;
	}

	/** Arac ekranindan gelen son dokunmanin zamani: telefona enjekte edilen dokunuslar parlakligi geri getirmesin. */
	static volatile long lastCarInput;

	public void tap(float x, float y) {
		lastCarInput = uptimeMillis();
		var d = translate(x, y);
		if (d == null) {
			dbg("Dokunma geldi (" + (int) x + "," + (int) y + ") ama eslenemedi: oturum=" +
					session.isDoneNotFailed() + " yuzey=" + (sc != null));
			return;
		}
		// Tam Ekran yolunda dokunma buraya gelir: mavi cubuk dugmeleri burada da calissin
		int b = navHit(d);
		if (b != 0) {
			scheduleCollapse();
			if (b == 1) d.back();
			else if (b == 2) d.home();
			else if (b == 4) startVoice();
			else FermataApplication.get().getHandler().post(() -> {
				var o = overlay;
				if (o != null) o.menuTap();
			});
			return;
		}
		if ((d.getActivity() == null) && ShellTouch.prepare(FermataApplication.get())) {
			ShellTouch.touch("d", dx, dy, this::dbg);
			ShellTouch.touch("u", dx, dy, this::dbg);
			return;
		}
		boolean ok = d.tap(dx, dy);
		dbg("Dokunma " + (int) x + "," + (int) y + " -> " + (int) dx + "," + (int) dy + " yol=" +
				d.getClass().getSimpleName() + " pencere=" +
				AccessibilityEventDispatcherService.getWindowCount() + " sonuc=" + ok);
		FermataApplication.get().getHandler().postDelayed(() -> dbg(lastMsg), 500);
	}

	/** Gecici tani: ekranin ust kosesinde kalici durum kutusu (arac ekraninda da gorunur). */
	private int nClick;
	private int nScroll;
	private int nMotion;
	volatile String src = "?";
	private String lastMsg = "";

	void evt(boolean click) {
		if (click) nClick++;
		else nScroll++;
		dbg(lastMsg);
	}

	void evtMotion() {
		AccessibilityEventDispatcherService.onResult = () -> dbg(lastMsg);
		nMotion++;
		dbg(lastMsg);
	}

	private static final java.util.ArrayDeque<String> events = new java.util.ArrayDeque<>();

	/** Olay kaydi: tani kutusunda son olaylar gorunur (arama sonrasi siyah ekran icin). */
	static void ev(String s) {
		if (!s.startsWith("cubuk ")) {
			me.aap.fermata.util.EventLog.add(s, s.contains("DURDU") || s.contains("IPTAL"));
		}
		synchronized (events) {
			events.addLast(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) +
					" " + s);
			while (events.size() > 8) events.removeFirst();
		}
		var r = ref;
		var m = (r == null) ? null : r.get();
		if (m != null) m.dbg(m.lastMsg);
	}

	private static String evText() {
		synchronized (events) {
			return "\n" + String.join("\n", events);
		}
	}

	void dbg(String msg) {
		lastMsg = msg;
		var app = FermataApplication.get();
		app.getHandler().post(() -> {
			var o = overlay;
			if (o == null) return;
			boolean show = app.getPreferenceStore().getBooleanPref(MainActivityPrefs.MIRROR_DEBUG);
			o.dbgView.setVisibility(show ? android.view.View.VISIBLE : android.view.View.GONE);
			if (!show) return;
			o.dbgView.setText("kaynak=" + src + "\ntikla=" + nClick + " kaydir=" + nScroll +
			" dokunus=" + nMotion + " erisilebilirlik=" +
					(AccessibilityEventDispatcherService.isConnected() ? "bagli" : "YOK") + "\n" + lastMsg +
					"\nson hareket: " + AccessibilityEventDispatcherService.lastGesture + "\n" + AccessibilityEventDispatcherService.stats() + "\n" + scaleInfo() + evText());
		});
	}

	public void scale(float x, float y, boolean zoomIn) {
		lastCarInput = uptimeMillis();
		var d = translate(x, y);
		Log.d(d);
		if (d != null) d.scale(dx, dy, zoomIn ? scaleDiff : -scaleDiff);
	}

	private long downTime;

	private boolean shellActive;

	/** Tek parmagi arka plandaki dokunma servisine aninda iletir. Servis yoksa false. */
	private boolean shellTouch(int action) {
		if (action == MotionEvent.ACTION_DOWN) {
			shellActive = ShellTouch.prepare(FermataApplication.get());
			if (!shellActive) dbg(ShellTouch.status());
		}
		if (!shellActive) return false;
		var a = (action == MotionEvent.ACTION_DOWN) ? "d" : (action == MotionEvent.ACTION_MOVE) ? "m" :
				(action == MotionEvent.ACTION_UP) ? "u" : "c";
		ShellTouch.touch(a, dx, dy, this::dbg);
		if ((action == MotionEvent.ACTION_UP) || (action == MotionEvent.ACTION_CANCEL)) {
			shellActive = false;
		}
		return true;
	}

	private int navPressed;
	private float dragDownX, dragDownY;
	private boolean dragMoved;

	private String scaleInfo() {
		var c = sc;
		int mode = FermataApplication.get().getPreferenceStore().getIntPref(MainActivityPrefs.MIRROR_SCALE);
		String r = "?";
		if (session.isDoneNotFailed()) {
			var rr = session.getOrThrow().renderer;
			r = (rr == null) ? "dogrudan" + (Session.rendererError.isEmpty() ? "" :
					" HATA: " + Session.rendererError) : "ara " + rr.getSrcWidth() + "x" + rr.getSrcHeight() +
					" mod" + rr.mode;
		}
		var rs = new Point();
		((WindowManager) FermataApplication.get().getSystemService(WINDOW_SERVICE)).getDefaultDisplay()
				.getRealSize(rs);
		return "telefon ekrani=" + rs.x + "x" + rs.y + " hizli dokunma=" +
				(ShellTouch.enabled() ? "acik" : "kapali") + "\nolcu ayari=" + mode + " arac=" + ((c == null) ? "?" : c.getWidth() + "x" + c.getHeight()) +
				" " + r;
	}

	/** 1: Geri, 2: Ana ekran, 0: dugme degil. dx/dy (telefon koordinati) ile eslenir. */
	private int navHit(EventDispatcher d) {
		var o = overlay;
		if (o == null) return 0;
		float px = screenX(d), py = screenY(d);
		return hit(o.backBtn, px, py) ? 1 : hit(o.homeBtn, px, py) ? 2 : hit(o.dragBtn, px, py) ? 3 :
				hit(o.voiceBtn, px, py) ? 4 : 0;
	}

	private float screenX(EventDispatcher d) {
		var a = d.getActivity();
		if (a == null) return dx;
		a.getWindow().getDecorView().getLocationOnScreen(loc);
		return dx + loc[0];
	}

	private float screenY(EventDispatcher d) {
		var a = d.getActivity();
		if (a == null) return dy;
		a.getWindow().getDecorView().getLocationOnScreen(loc);
		return dy + loc[1];
	}

	/** Dugmeler son dokunustan 3 sn sonra gizlenir, sadece uc cizgi kalir. */
	private void scheduleCollapse() {
		FermataApplication.get().getHandler().post(() -> {
			var o = overlay;
			if (o != null) o.scheduleCollapse();
		});
	}

	/** Mikrofon dugmesi: telefonun mikrofonuyla Turkce komut dinler (VoiceAssistant). */
	private void startVoice() {
		var h = FermataApplication.get().getHandler();
		h.post(() -> {
			var o = overlay;
			if (o == null) return;
			VoiceAssistant.start(o.getContext(), o::voiceStatus);
		});
	}

	private static boolean hit(android.view.View v, float x, float y) {
		// Gizlenen dugme eski olcusunu korur: gorunurlugu de kontrol et
		if ((v == null) || (v.getVisibility() != android.view.View.VISIBLE) || (v.getWidth() == 0))
			return false;
		var l = new int[2];
		v.getLocationOnScreen(l);
		// Parmak payi: dugmenin etrafinda 12 px
		return (x >= l[0] - 12) && (x <= l[0] + v.getWidth() + 12) && (y >= l[1] - 12) &&
				(y <= l[1] + v.getHeight() + 12);
	}

	public boolean motionEvent(MotionEvent e) {
		lastCarInput = uptimeMillis();
		if (e.getActionMasked() == MotionEvent.ACTION_DOWN) evtMotion();
		EventDispatcher d;
		var action = e.getAction();
		if (action == MotionEvent.ACTION_DOWN) downTime = uptimeMillis();
		var cnt = e.getPointerCount();
		if (cnt == 1) {
			d = translate(e.getX(), e.getY());
			if (d == null) return false;
			if (action == MotionEvent.ACTION_DOWN) {
				navPressed = navHit(d);
				if (navPressed != 0) scheduleCollapse();
				if (navPressed == 3) {
					dragDownX = screenX(d);
					dragDownY = screenY(d);
					dragMoved = false;
				}
			}
			if (navPressed == 3) {
				// Surukleme tutamagi: Geri/Ana ekran cubugunu parmakla tasi
				var o = overlay;
				float mx = screenX(d), my = screenY(d);
				if (!dragMoved && (action == MotionEvent.ACTION_MOVE) &&
						(Math.hypot(mx - dragDownX, my - dragDownY) > 40)) dragMoved = true;
				if ((o != null) && dragMoved && (action == MotionEvent.ACTION_MOVE)) {
					float px = mx, py = my;
					FermataApplication.get().getHandler().post(() -> {
						// Ekran koordinatini katman koordinatina cevir
						var ol = new int[2];
						o.getLocationOnScreen(ol);
						o.placeBar((int) (px - ol[0] - o.dragBtn.getWidth() / 2f),
								(int) (py - ol[1] - o.bar.getHeight() / 2f));
					});
				} else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
					navPressed = 0;
					// Tek dokunus: kucukse dugmeleri acar, aciksa cubugu en ust ortaya getirir.
					// Surukleme: cubuk oldugu yerde kalir.
					if ((o != null) && !dragMoved && (action == MotionEvent.ACTION_UP)) {
						FermataApplication.get().getHandler().post(o::menuTap);
					}
					scheduleCollapse();
				}
				return true;
			}
			if (navPressed != 0) {
				if (action == MotionEvent.ACTION_UP) {
					int b = navPressed;
					scheduleCollapse();
					navPressed = 0;
					if (navHit(d) == b) {
						if (b == 1) d.back();
						else if (b == 4) startVoice();
						else d.home();
					}
				} else if (action == MotionEvent.ACTION_CANCEL) {
					navPressed = 0;
				}
				return true;
			}
			if ((d.getActivity() == null) && shellTouch(e.getActionMasked())) return true;
			e = MotionEvent.obtain(downTime, uptimeMillis(), e.getAction(), dx, dy, 0);
			e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
		} else {
			d = dispatcher();
			var a = d.getActivity();
			var m = metrics(a);
			if (m == null) return false;
			if (a != null) a.getWindow().getDecorView().getLocationOnScreen(loc);
			var props = new MotionEvent.PointerProperties[cnt];
			var coords = new MotionEvent.PointerCoords[cnt];
			for (int i = 0; i < cnt; i++) {
				props[i] = new MotionEvent.PointerProperties();
				e.getPointerProperties(i, props[i]);
				var c = coords[i] = new MotionEvent.PointerCoords();
				e.getPointerCoords(i, c);
				if (a != null) {
					c.x = (c.x - m.x) * m.sx - loc[0];
					c.y = (c.y - m.y) * m.sy - loc[1];
				} else {
					c.x = (c.x - m.x) * m.sx;
					c.y = (c.y - m.y) * m.sy;
				}
			}
			e = MotionEvent.obtain(downTime, uptimeMillis(), action, cnt, props, coords,
					e.getMetaState(),
					e.getButtonState(), e.getXPrecision(), e.getYPrecision(), e.getDeviceId(),
					e.getEdgeFlags(), InputDevice.SOURCE_TOUCHSCREEN, e.getFlags());
		}
		return d.motionEvent(e);
	}

	public boolean motionEvent(long downTime, long eventTime, int action, float x, float y) {
		lastCarInput = uptimeMillis();
		var d = translate(x, y);
		return (d != null) && d.motionEvent(downTime, eventTime, action, dx, dy);
	}

	public static void disableAccelRotation() {
		var app = FermataApplication.get();
		app.getHandler().postDelayed(() -> disableAccelRotation(app), 3000);
	}

	private static void disableAccelRotation(Context ctx) {
		var a = EventDispatcher.get().getActivity();
		var land = FermataApplication.get().isMirroringLandscape();
		// Boyut arac ekranina esitlenmisse 0 derece zaten dogru yondur; 90 derece ekrani dik yapar
		boolean forced = DisplaySize.isForced(ctx);
		if (a != null) {
			a.setRequestedOrientation(forced ? ActivityInfo.SCREEN_ORIENTATION_NOSENSOR :
					land ? SCREEN_ORIENTATION_SENSOR_LANDSCAPE : SCREEN_ORIENTATION_SENSOR_PORTRAIT);
		}

		try {
			var cr = ctx.getContentResolver();
			if (accel == -1) {
				var v = Settings.System.getInt(cr, ACCELEROMETER_ROTATION, -1);
				if (v != -1) accel = v;
			}
			Settings.System.putInt(cr, ACCELEROMETER_ROTATION, 0);
			Settings.System.putInt(cr, USER_ROTATION, (land && !forced) ? ROTATION_90 : ROTATION_0);
		} catch (Exception err) {
			Log.e(err);
		}
	}

	private static void restoreAccelRotation(Context ctx) {
		var a = EventDispatcher.get().getActivity();
		if (a != null) a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR);
		if (accel == -1) return;
		try {
			Settings.System.putInt(ctx.getContentResolver(), ACCELEROMETER_ROTATION, accel);
		} catch (Exception err) {
			Log.e(err);
		}
		accel = -1;
	}

	private int brightnessMode = -1;

	private void dimScreen(Context ctx) {
		DisplaySize.saveBrightness(ctx);
		try {
			var cr = ctx.getContentResolver();
			if (brightnessMode == -1) {
				brightnessMode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, -1);
			}
			// Otomatik parlaklik (Samsung) elle verilen degeri ezer; ayna sirasinda kapat
			Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
					Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
		} catch (Exception err) {
			Log.e(err, "Failed to change SCREEN_BRIGHTNESS_MODE");
		}
		if (brightness == -1) {
			var br = Settings.System.getInt(ctx.getContentResolver(), SCREEN_BRIGHTNESS, -1);
			brightness = (br > 0) ? br : 200;
		}
		setBrightness(ctx, 1);
		if (!Build.MANUFACTURER.equalsIgnoreCase("Xiaomi")) setBrightness(ctx, 0);
	}

	private void restoreBrightness(Context ctx) {
		DisplaySize.restoreBrightness(ctx);
		if (brightness > 0) setBrightness(ctx, brightness);
		brightness = -1; // bir sonraki karartmada guncel degeri tekrar oku
		if (brightnessMode != -1) {
			try {
				Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE,
						brightnessMode);
			} catch (Exception err) {
				Log.e(err);
			}
			brightnessMode = -1;
		}
	}

	@Override
	protected void finalize() {
		if ((ref == null) || (ref.get() == null) || (ref.get() == this)) {
			cleanUp();
		}
	}

	private void started() {
		if (sc == null) return;
		ev("ayna basladi");
		var app = FermataApplication.get();
		var mode = sc.getWidth() > sc.getHeight() ? 1 : 2;

		listenScale(app);
		listenRotation(app);
		dbg(lastMsg);
		boolean resumed = app.isMirroringMode();
		dimScreen(app);
		disableAccelRotation(app);
		fitToCar(app);

		var pmg = (PowerManager) app.getSystemService(POWER_SERVICE);
		if ((pmg != null) && (wakeLock == null)) {
			//noinspection deprecation
			wakeLock = pmg.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP,
					"Fermata:ScreenLock");
			if (wakeLock != null) wakeLock.acquire(24 * 3600000);
		}

		if ((overlay == null) && (SDK_INT >= VERSION_CODES.O)) {
			try {
				var wm = (WindowManager) app.getSystemService(WINDOW_SERVICE);
				var lp =
						new WindowManager.LayoutParams(MATCH_PARENT, MATCH_PARENT, TYPE_APPLICATION_OVERLAY,
								OVERLAY_FLAGS, PixelFormat.TRANSPARENT);
				// Android 12+: dokunulmaz katman %80'den opak ise altindaki uygulamaya dokunmalar engellenir
				lp.alpha = 0.8f;
				// Durum cubugu/kamera centigi altinda kalmasin: katman ekranin en ustunden baslasin
				if (SDK_INT >= VERSION_CODES.P) lp.layoutInDisplayCutoutMode =
						WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
				// Android 11+: sistem katmani durum cubugu payi kadar asagidan baslatmasin
				if (SDK_INT >= VERSION_CODES.R) {
					lp.setFitInsetsTypes(0);
					lp.layoutInDisplayCutoutMode =
							WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
				}
				// Tum uygulamalarin ustundeki katman: telefonu arac ekraninin yonunde tut
				// (uygulama dik istese bile arac goruntusu dikey/yatay degismesin)
				lp.screenOrientation = (sc.getWidth() > sc.getHeight()) ?
						SCREEN_ORIENTATION_SENSOR_LANDSCAPE : SCREEN_ORIENTATION_SENSOR_PORTRAIT;
				var overlay = new Overlay(app);
				wm.addView(overlay, lp);
				this.overlay = overlay;
				dbg(lastMsg);
			} catch (Exception err) {
				Log.e(err, "Failed to add overlay");
				me.aap.fermata.util.EventLog.error("mavi cubuk katmani eklenemedi", err);
			}
		}

		if (resumed) {
			app.setMirroringMode(mode);
			return;
		}

		try {
			app.startService(new Intent(app, XposedEventDispatcherService.class));
		} catch (Exception err) {
			Log.e(err, "Failed to start XposedEventDispatcherService");
		}

		var amgr = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
		if (amgr != null) AudioManagerCompat.requestAudioFocus(amgr, audioFocusReq);
		setMirroringMode(app, mode);
	}

	/** Telefon ekranini arac ekraninin olcusune getir, boylece goruntu tum ekrani kaplar. */
	private void fitToCar(FermataApplication app) {
		if ((mirrorMode() != MODE_FIT_TO_CAR) || phoneInUse) return;
		var sc = this.sc;
		if (sc == null) return;
		int step = app.getPreferenceStore().getIntPref(MainActivityPrefs.MIRROR_DENSITY);
		float[] mult = {1f, 1.25f, 1.5f, 1.75f, 2f};
		int dpi = Math.round(sc.getDpi() * mult[Math.max(0, Math.min(step, mult.length - 1))]);
		if (DisplaySize.apply(app, sc.getWidth(), sc.getHeight(), dpi)) {
			ev("arac boyutuna uyduruldu " + sc.getWidth() + "x" + sc.getHeight());
			// Boyut zaten arac ekrani seklinde: dondurme olmasin
			try {
				var cr = app.getContentResolver();
				Settings.System.putInt(cr, ACCELEROMETER_ROTATION, 0);
				Settings.System.putInt(cr, USER_ROTATION, ROTATION_0);
			} catch (Exception err) {
				Log.e(err);
			}
			var a = EventDispatcher.get().getActivity();
			if (a != null) a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_NOSENSOR);
			lMetrics = pMetrics = null;
			// Boyut degisimi biraz surer; dokunma olceklerini sonra yeniden hesapla
			app.getHandler().postDelayed(() -> lMetrics = pMetrics = null, 1000);
			app.getHandler().postDelayed(() -> lMetrics = pMetrics = null, 3000);
		}
	}

	private long lastTouchLog;

	/** Tani: telefona gelen her dokunma ve o andaki durum (saniyede en fazla bir satir). */
	private void logPhoneTouch(MotionEvent event) {
		long now = uptimeMillis();
		if (now - lastTouchLog < 1000) return;
		lastTouchLog = now;
		var size = new Point();
		defaultDisplay.getRealSize(size);
		long car = now - lastCarInput;
		ev("telefon dokunmasi: tur=" + event.getToolType(0) + " arac=" +
				((car < 60000) ? car + "ms" : "yok") + " mod=" + mirrorMode() + " zorlu=" +
				DisplaySize.isForced(FermataApplication.get()) + " kullanimda=" + phoneInUse +
				" ekran=" + size.x + "x" + size.y);
	}

	/** Telefon arac boyutundan cikarildiysa 5 sn bosta geri donulur; yoksa 30 sn sonra karartilir. */
	private long idleDelay() {
		return phoneInUse ? 5000 : 30000;
	}

	/** Telefon elde kullaniliyor: ekran gecici olarak telefonun kendi boyutunda. */
	private boolean phoneInUse;

	/**
	 * "Arac ekranina uydur" modunda boyut zorlanmisken telefona dokunmalar ise yaramiyor:
	 * telefona elle dokununca boyutu geri ver.
	 */
	private void phoneTouched() {
		var app = FermataApplication.get();
		if (phoneInUse || (mirrorMode() != MODE_FIT_TO_CAR) || !DisplaySize.isForced(app)) return;
		ev("telefon kullaniliyor: normal boyut");
		phoneInUse = true;
		DisplaySize.restore(app);
		sizeChanged(app);
	}

	/** Telefona bir sure dokunulmadi: arac boyutuna geri don. */
	private void phoneIdle() {
		if (!phoneInUse) return;
		ev("telefon bosta: arac boyutu");
		phoneInUse = false;
		var app = FermataApplication.get();
		fitToCar(app);
		sizeChanged(app);
	}

	/** Ekran boyutu degisti: dokunma olceklerini ve goruntu akisini yenile. */
	private void sizeChanged(FermataApplication app) {
		lMetrics = pMetrics = null;
		app.getHandler().postDelayed(() -> lMetrics = pMetrics = null, 1000);
		app.getHandler().postDelayed(() -> lMetrics = pMetrics = null, 3000);
		var c = sc;
		if ((c == null) || !session.isDoneNotFailed()) return;
		try {
			session.getOrThrow().setSurface(c);
		} catch (Throwable err) {
			Log.e(err, "Failed to apply display size");
			me.aap.fermata.util.EventLog.error("ekran olcusu uygulanamadi", err);
		}
	}

	private android.hardware.display.DisplayManager.DisplayListener rotationListener;
	private long lastRotFix;

	/** Ekran dik konuma gecerse (uygulama acilinca vb.) yonu hemen arac ekranina gore geri al. */
	private void listenRotation(FermataApplication app) {
		if (rotationListener != null) return;
		var dm = (android.hardware.display.DisplayManager) app.getSystemService(Context.DISPLAY_SERVICE);
		if (dm == null) return;
		rotationListener = new android.hardware.display.DisplayManager.DisplayListener() {
			@Override
			public void onDisplayAdded(int id) {
			}

			@Override
			public void onDisplayRemoved(int id) {
			}

			@Override
			public void onDisplayChanged(int id) {
				if (id != android.view.Display.DEFAULT_DISPLAY) return;
				var c = sc;
				if ((c == null) || phoneInUse) return;
				var size = new Point();
				var wm = (WindowManager) app.getSystemService(WINDOW_SERVICE);
				wm.getDefaultDisplay().getRealSize(size);
				boolean wantLand = c.getWidth() >= c.getHeight();
				if ((size.x >= size.y) == wantLand) return;
				long now = uptimeMillis();
				if (now - lastRotFix < 700) return;
				lastRotFix = now;
				try {
					if (mirrorMode() == MODE_FIT_TO_CAR) {
						Settings.System.putInt(app.getContentResolver(), USER_ROTATION, ROTATION_0);
					} else {
						disableAccelRotation(app);
					}
				} catch (Throwable err) {
					Log.e(err, "Failed to restore rotation");
				}
			}
		};
		dm.registerDisplayListener(rotationListener, app.getHandler());
	}

	private void cleanUp() {
		var app0 = FermataApplication.get();
		if (rotationListener != null) {
			var dm = (android.hardware.display.DisplayManager) app0.getSystemService(Context.DISPLAY_SERVICE);
			if (dm != null) dm.unregisterDisplayListener(rotationListener);
			rotationListener = null;
		}
		DisplaySize.ignoreOrientationRequest(app0, false);
		phoneInUse = false;
		noSession();
		sc = null;
		lMetrics = pMetrics = null;
		var app = FermataApplication.get();
		removeOverlay(app);
		if (wakeLock != null) {
			wakeLock.release();
			wakeLock = null;
		}
		setMirroringMode(app, 0);
		if (scaleListener != null) {
			MainActivityPrefs.get().removeBroadcastListener(scaleListener);
			scaleListener = null;
		}
		DisplaySize.restore(app);
		restoreBrightness(app);
		restoreAccelRotation(app);
		ProjectionService.stop();

		try {
			app.stopService(new Intent(app, XposedEventDispatcherService.class));
		} catch (Exception err) {
			Log.d(err, "Failed to stop XposedEventDispatcherService");
		}

		var amgr = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
		if (amgr != null) AudioManagerCompat.abandonAudioFocusRequest(amgr, audioFocusReq);
	}

	private void noSession() {
		if (session.isDoneNotFailed()) session.getOrThrow().close();
		else session.cancel();
		session = Completed.cancelled();
	}

	private void createSession() {
		ev("oturum kuruluyor");
		if (!session.isDone()) return;
		var p = new Promise<Session>();
		session = p;
		createSession(p);
		p.onSuccess(s -> {
			Log.i("Session created: ", s);
			session = Completed.completed(s);
			started();
		});
		FermataApplication.get().getHandler().schedule(() -> {
			if (!session.isDone()) drawMsg(R.string.unlock_phone_and_grant);
		}, 500);
	}

	private void createSession(Promise<Session> p) {
		if (session != p) return;
		if (sc == null) noSession();
		if (p.isDone()) return;
		ProjectionService.start().onCompletion((mp, err) -> {
			if (session != p) return;
			if (sc == null) noSession();
			if (p.isDone()) return;
			if (err != null) {
				if (isCancellation(err)) {
					drawMsg(R.string.screen_capture_rejected);
					me.aap.fermata.util.EventLog.error("ekran yakalama izni reddedildi", null);
					cleanUp();
					return;
				}
				Log.e(err, "Failed to create media projection");
				me.aap.fermata.util.EventLog.error("ekran yakalama baslatilamadi", err);
				retryCreateSession(p);
			} else if (mp == null) {
				Log.e("Failed to create media projection");
				me.aap.fermata.util.EventLog.error("ekran yakalama bos dondu", null);
				retryCreateSession(p);
			} else {
				try {
					p.complete(new Session(mp, this));
				} catch (Exception ex) {
					Log.e(ex, "Failed to create media projection");
					me.aap.fermata.util.EventLog.error("sanal ekran kurulamadi", ex);
					retryCreateSession(p);
				}
			}
		});
	}

	private void retryCreateSession(Promise<Session> p) {
		FermataApplication.get().getHandler().schedule(() -> {
			if (p.isDone()) return;
			Log.i("Retrying to create media projection");
			createSession(p);
		}, 3000);
	}

	private void drawMsg(@StringRes int msg) {
		if (sc != null) drawMsg(sc, msg);
	}

	private static void drawMsg(SurfaceContainer sc, @StringRes int msg) {
		if (glMode()) return;
		try {
			var surface = sc.getSurface();
			if (surface == null) return;
			var c = surface.lockCanvas(null);
			var w = sc.getWidth();
			var h = sc.getHeight();
			TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
			paint.setColor(Color.WHITE);
			paint.setTypeface(Typeface.DEFAULT);
			paint.setElegantTextHeight(true);
			paint.setTextAlign(Paint.Align.CENTER);
			paint.setTextSize(h / 10f);
			var text = FermataApplication.get().getString(msg);
			var sl = StaticLayout.Builder.obtain(text, 0, text.length(), paint, w).setMaxLines(5)
					.setEllipsize(TextUtils.TruncateAt.END).setIncludePad(true).build();
			c.drawColor(Color.BLACK);
			c.translate(w / 2f, h / 2f - sl.getHeight() / 2f);
			sl.draw(c);
			surface.unlockCanvasAndPost(c);
		} catch (Exception err) {
			Log.d(err, "Failed to draw message on surface");
		}
	}

	private EventDispatcher dispatcher() {
		var d = EventDispatcher.get();
		Log.d(d);
		return d;
	}

	@Nullable
	private EventDispatcher translate(float x, float y) {
		var d = dispatcher();
		var a = d.getActivity();
		var m = metrics(a);
		if (m == null) return null;
		if (a != null) {
			a.getWindow().getDecorView().getLocationOnScreen(loc);
			dx = (x - m.x) * m.sx - loc[0];
			dy = (y - m.y) * m.sy - loc[1];
		} else {
			dx = (x - m.x) * m.sx;
			dy = (y - m.y) * m.sy;
		}
		return d;
	}

	@Nullable
	@SuppressLint("SwitchIntDef")
	private Metrics metrics(@Nullable AppCompatActivity a) {
		if (sc == null) return null;
		boolean landscape;
		if (a != null) {
			landscape = a.getResources().getConfiguration().orientation == ORIENTATION_LANDSCAPE;
		} else {
			landscape = switch (defaultDisplay.getRotation()) {
				case ROTATION_90, ROTATION_270 -> true;
				default -> false;
			};
		}
		var m = landscape ? lMetrics : pMetrics;
		if (m == null) {
			if (!session.isDoneNotFailed()) return null;
			final Point size = new Point();
			defaultDisplay.getRealSize(size);
			var r = session.getOrThrow().renderer;
			if (r == null) {
				m = new Metrics(size.x, size.y, sc.getWidth(), sc.getHeight());
			} else {
				// arac -> ara goruntu (secilen olcu) -> telefon (orani koruyarak)
				float sw = sc.getWidth(), sh = sc.getHeight();
				float srcW = r.getSrcWidth(), srcH = r.getSrcHeight();
				float rx = sw / srcW, ry = sh / srcH;
				if (r.mode != MirrorRenderer.MODE_STRETCH) {
					rx = ry = (r.mode == MirrorRenderer.MODE_CROP) ? Math.max(rx, ry) : Math.min(rx, ry);
				}
				float ox = (sw - srcW * rx) / 2f, oy = (sh - srcH * ry) / 2f;
				var m0 = new Metrics(size.x, size.y, srcW, srcH);
				m = new Metrics(m0.x * rx + ox, m0.y * ry + oy, m0.sx / rx, m0.sy / ry, true);
			}
			if (landscape) lMetrics = m;
			else pMetrics = m;
		}
		return m;
	}

	private void setMirroringMode(FermataApplication app, int mode) {
		app.setMirroringMode(mode);
		var intent = new Intent(app, MainActivity.class);
		intent.setAction(MainActivityDelegate.INTENT_ACTION_FINISH);
		intent.setFlags(FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP);
		app.startActivity(intent);

		intent = new Intent(app, LauncherActivity.class);
		intent.setFlags(FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TASK);
		if (mode == 0) intent.setAction(MainActivityDelegate.INTENT_ACTION_FINISH);
		app.startActivity(intent);
	}

	private static void setBrightness(Context ctx, int br) {
		try {
			Settings.System.putInt(ctx.getContentResolver(), SCREEN_BRIGHTNESS, br);
		} catch (SecurityException ex) {
			Log.e(ex, "Failed to change SCREEN_BRIGHTNESS");
		}
	}

	private static final class Session extends MediaProjection.Callback {
		final MediaProjection mp;
		final VirtualDisplay vd;
		final WeakReference<MirrorDisplay> mdRef;
		/** null: Normal (dogrudan arac yuzeyine). Degilse Ger/Yakinlastir icin ara cizici. */
		MirrorRenderer renderer;

		Session(MediaProjection mp, MirrorDisplay md) {
			this.mp = mp;
			this.mdRef = new WeakReference<>(md);
			var sc = md.sc;
			var app = FermataApplication.get();
			var name = app.getString(R.string.mirror_service_name);
			mp.registerCallback(this, app.getHandler());
			renderer = createRenderer(sc);
			if (renderer == null) {
				vd = mp.createVirtualDisplay(name, sc.getWidth(), sc.getHeight(), sc.getDpi(),
						DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY, sc.getSurface(), null, null);
			} else {
				vd = mp.createVirtualDisplay(name, renderer.getSrcWidth(), renderer.getSrcHeight(),
						sc.getDpi(), DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
						renderer.getInputSurface(), null, null);
			}
			if (vd == null) throw new RuntimeException("Failed to create VirtualDisplay");
			Log.i("VirtualDisplay created");
		}

		@Override
		public void onStop() {
			close();
			var md = mdRef.get();
			if (md == null) return;
			Log.i("Media projection stopped");
			ev("projeksiyon DURDU");
			md.cleanUp();
		}

		void close() {
			mp.unregisterCallback(this);
			vd.release();
			mp.stop();
			if (renderer != null) renderer.release();
		}

		/** Arac yuzeyi degisti: Normal'de dogrudan, digerlerinde yeni ara cizici ile. */
		void setSurface(SurfaceContainer sc) {
			// Olcu ayari her seferinde yeniden okunur: ayar degisince ayna kapatilmadan uygulanir
			// Once eski cizici ve yuzey baglantisi birakilir: ayni yuzeye iki uretici baglanamaz,
			// aksi halde yeni cizici olusturulamaz ve "dogrudan" moda dusulur.
			var old = renderer;
			renderer = null;
			vd.setSurface(null);
			if (old != null) old.release();
			var nr = createRenderer(sc);
			if (nr == null) {
				vd.setSurface(sc.getSurface());
				vd.resize(sc.getWidth(), sc.getHeight(), sc.getDpi());
			} else {
				vd.setSurface(nr.getInputSurface());
				vd.resize(nr.getSrcWidth(), nr.getSrcHeight(), sc.getDpi());
			}
			renderer = nr;
		}

		static volatile String rendererError = "";

		@Nullable
		private static MirrorRenderer createRenderer(SurfaceContainer sc) {
			var app = FermataApplication.get();
			int mode = app.getPreferenceStore().getIntPref(MainActivityPrefs.MIRROR_SCALE);
			if ((mode != MirrorRenderer.MODE_STRETCH) && (mode != MirrorRenderer.MODE_CROP)) return null;
			// Ara goruntu: telefon ekraninin orani, arac ekraninin yonunde
			var wm = (WindowManager) app.getSystemService(WINDOW_SERVICE);
			var size = new Point();
			wm.getDefaultDisplay().getRealSize(size);
			int big = Math.max(size.x, size.y), small = Math.min(size.x, size.y);
			float k = Math.min(1f, 1920f / big);
			big = Math.round(big * k) & ~1;
			small = Math.round(small * k) & ~1;
			boolean land = sc.getWidth() >= sc.getHeight();
			try {
				return new MirrorRenderer(sc.getSurface(), sc.getWidth(), sc.getHeight(),
						land ? big : small, land ? small : big, mode);
			} catch (Exception ex) {
				Log.e(ex, "MirrorRenderer failed, using normal mode");
				me.aap.fermata.util.EventLog.error("goruntu olcekleyici hatasi", ex);
				rendererError = ex.toString();
				return null;
			}
		}
	}

	private static final class Metrics {
		final float x;
		final float y;
		final float sx;
		final float sy;

		Metrics(float x, float y, float sx, float sy, boolean raw) {
			this.x = x;
			this.y = y;
			this.sx = sx;
			this.sy = sy;
		}

		Metrics(float dw, float dh, float sw, float sh) {
			var scale = dw / sw;
			var scaleH = dh / scale;
			if (scaleH <= sh) {
				x = 0f;
				y = (sh - scaleH) / 2f;
				assert y >= 0f;
			} else {
				scale = dh / sh;
				y = 0f;
				x = (sw - (dw / scale)) / 2;
				assert x >= 0f;
			}
			this.sx = this.sy = scale;
		}
	}

	private final class Overlay extends FrameLayout {
		final ReschedulableTask dimAndRotate = new ReschedulableTask() {
			@Override
			protected void perform() {
				var ctx = getContext();
				phoneIdle();
				dimScreen(ctx);
				disableAccelRotation(ctx);
			}
		};

		final android.widget.TextView dbgView;
		android.widget.TextView backBtn;
		android.widget.TextView homeBtn;
		android.widget.TextView dragBtn;
		android.widget.TextView voiceBtn;
		android.widget.TextView voiceMsg;
		android.widget.LinearLayout bar;
		FrameLayout.LayoutParams barLp;

		public Overlay(@NonNull Context context) {
			super(context);
			dbgView = new android.widget.TextView(context);
			dbgView.setTextColor(Color.WHITE);
			dbgView.setBackgroundColor(0xCC000000);
			dbgView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 28f);
			dbgView.setPadding(16, 10, 16, 10);
			dbgView.setText("tani kutusu");
			addView(dbgView, new FrameLayout.LayoutParams(
					android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
					android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
					android.view.Gravity.BOTTOM | android.view.Gravity.START));

			// Her zaman gorunen Geri / Ana ekran dugmeleri (dokunma MirrorDisplay.navHit ile yakalanir)
			float d = context.getResources().getDisplayMetrics().density;
			bar = new android.widget.LinearLayout(context);
			bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
			dragBtn = navButton(context, "\u2630", d);
			bar.addView(dragBtn);
			backBtn = navButton(context, "\u25C0  Geri", d);
			homeBtn = navButton(context, "\u2302  Ana ekran", d);
			voiceBtn = navButton(context, "\uD83C\uDFA4  Sesli komut", d);
			var lp = new android.widget.LinearLayout.LayoutParams(
					android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
					android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
			lp.leftMargin = (int) (6 * d);
			bar.addView(backBtn, lp);
			var lp2 = new android.widget.LinearLayout.LayoutParams(lp);
			bar.addView(homeBtn, lp2);
			bar.addView(voiceBtn, new android.widget.LinearLayout.LayoutParams(lp));
			voiceMsg = new android.widget.TextView(context);
			voiceMsg.setTextColor(Color.WHITE);
			voiceMsg.setTextSize(14f);
			voiceMsg.setTypeface(Typeface.DEFAULT_BOLD);
			voiceMsg.setBackgroundColor(0xCC000000);
			voiceMsg.setPadding((int) (14 * d), (int) (8 * d), (int) (14 * d), (int) (8 * d));
			voiceMsg.setVisibility(android.view.View.GONE);
			addView(voiceMsg, new FrameLayout.LayoutParams(
					android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
					android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
					android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL));
			barLp = new FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
					android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
					android.view.Gravity.TOP | android.view.Gravity.START);
			barLp.setMargins(-10000, 0, 0, 0); // ilk yerlesimde onSizeChanged ayarlar
			addView(bar, barLp);
		}

		/** Sesli komut durumunu ekranin altinda gosterir; birkac saniye sonra gizler. */
		void voiceStatus(String msg) {
			voiceMsg.setText(msg);
			voiceMsg.setVisibility(android.view.View.VISIBLE);
			voiceMsg.removeCallbacks(hideVoice);
			voiceMsg.postDelayed(hideVoice, 6000);
		}

		private final Runnable hideVoice = () -> voiceMsg.setVisibility(android.view.View.GONE);

		/** Kayitli konum (ekran orani) varsa oraya, yoksa sag uste yerlestir. */
		@Override
		protected void onSizeChanged(int w, int h, int ow, int oh) {
			super.onSizeChanged(w, h, ow, oh);
			if ((w == 0) || (h == 0)) return;
			bar.measure(android.view.View.MeasureSpec.UNSPECIFIED, android.view.View.MeasureSpec.UNSPECIFIED);
			float d = getResources().getDisplayMetrics().density;
			// Her acilista en ust ortada baslar; gerekirse asagi/yana surukle, tek dokunusla geri gelir
			setCollapsed(false);
			topCenter();
			scheduleCollapse();
		}

		private final Runnable collapse = () -> setCollapsed(true);
		private boolean collapsed;
		private boolean centered = true;
		private int barX;

		void scheduleCollapse() {
			removeCallbacks(collapse);
			postDelayed(collapse, 3000);
		}

		void menuTap() {
			if (collapsed) setCollapsed(false);
			else topCenter();
		}

		private void setCollapsed(boolean c) {
			collapsed = c;
			int v = c ? android.view.View.GONE : android.view.View.VISIBLE;
			backBtn.setVisibility(v);
			homeBtn.setVisibility(v);
			voiceBtn.setVisibility(v);
			if (getWidth() == 0) return;
			if (centered) topCenter();
			else position(barX, barLp.topMargin);
		}

		void topCenter() {
			centered = true;
			int w = getWidth();
			if (w == 0) return;
			bar.measure(android.view.View.MeasureSpec.UNSPECIFIED, android.view.View.MeasureSpec.UNSPECIFIED);
			position((w - bar.getMeasuredWidth()) / 2, 0);
			// Eksi ust bosluk verme: katmanin disina tasan cubuk kirpilir ve gorunmez olur
			postDelayed(this::logBar, 1000);
		}

		private void logBar() {
			if (bar.getWidth() == 0) return;
			int[] l = new int[2];
			bar.getLocationOnScreen(l);
			ev("cubuk y=" + l[1] + " x=" + l[0] + " kat=" + getWidth() + "x" + getHeight());
		}

		/** Surukleme: cubuk artik ortaya sabit degil. */
		void placeBar(int x, int y) {
			centered = false;
			barX = x;
			position(x, y);
		}

		private void position(int x, int y) {
			int w = getWidth(), h = getHeight();
			bar.measure(android.view.View.MeasureSpec.UNSPECIFIED, android.view.View.MeasureSpec.UNSPECIFIED);
			int bw = bar.getMeasuredWidth(), bh = bar.getMeasuredHeight();
			barLp.leftMargin = Math.max(0, Math.min(x, Math.max(0, w - bw)));
			barLp.topMargin = Math.max(0, Math.min(y, Math.max(0, h - bh)));
			bar.setLayoutParams(barLp);
		}

		void saveBar() {
			int w = getWidth(), h = getHeight();
			if ((w == 0) || (h == 0)) return;
			try {
				getContext().getSharedPreferences("mirror_nav", Context.MODE_PRIVATE).edit()
						.putFloat("fx", (float) barLp.leftMargin / w)
						.putFloat("fy", (float) barLp.topMargin / h).apply();
			} catch (Exception ignore) {
			}
		}

		private static android.widget.TextView navButton(Context ctx, String text, float d) {
			var t = new android.widget.TextView(ctx);
			t.setText(text);
			t.setTextColor(Color.WHITE);
			t.setTextSize(10f);
			t.setTypeface(Typeface.DEFAULT_BOLD);
			t.setGravity(android.view.Gravity.CENTER);
			t.setPadding((int) (9 * d), (int) (4 * d), (int) (9 * d), (int) (4 * d));
			var bg = new android.graphics.drawable.GradientDrawable();
			bg.setColor(0xEE000000);
			bg.setCornerRadius(14 * d);
			bg.setStroke((int) (2 * d), Color.WHITE);
			t.setBackground(bg);
			return t;
		}

		@SuppressLint("ClickableViewAccessibility")
		@Override
		public boolean onTouchEvent(MotionEvent event) {
			logPhoneTouch(event);
			if (event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) return false;
			// Arac ekranindan gelen dokunmanin telefondaki yansimasi: ekran aydinlanmasin, ama
			// karartma ve yon sabitleme gorevi yine yenilensin
			if (uptimeMillis() - lastCarInput < 1500) {
				dimAndRotate.schedule(idleDelay());
				return false;
			}
			Log.d("Temporary restoring brightness and rotation due to event ", event);
			var ctx = getContext();
			restoreBrightness(ctx);
			restoreAccelRotation(ctx);
			phoneTouched();
			dimAndRotate.schedule(idleDelay());
			return false;
		}
	}
}
