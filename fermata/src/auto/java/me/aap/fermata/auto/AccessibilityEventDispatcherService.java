package me.aap.fermata.auto;

import static android.accessibilityservice.GestureDescription.getMaxGestureDuration;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.MotionEvent.ACTION_DOWN;
import static android.view.MotionEvent.ACTION_MOVE;
import static android.view.MotionEvent.ACTION_POINTER_DOWN;
import static android.view.MotionEvent.ACTION_POINTER_UP;
import static android.view.MotionEvent.ACTION_UP;
import static android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED;
import static android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
import static android.view.accessibility.AccessibilityEvent.WINDOWS_CHANGE_ADDED;
import static android.view.accessibility.AccessibilityEvent.WINDOWS_CHANGE_REMOVED;
import static android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION;
import static android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.GestureDescription.StrokeDescription;
import android.graphics.Path;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import me.aap.utils.log.Log;

public class AccessibilityEventDispatcherService extends AccessibilityService {
	private static String clickOnButton;
	private static AccessibilityEventDispatcherService instance;
	static volatile String lastGesture = "-";
	static volatile Runnable onResult;
	static volatile int gSent, gDone, gCancel;
	static volatile long lastDoneAt;

	static String stats() {
		long age = (lastDoneAt == 0) ? -1 : (android.os.SystemClock.uptimeMillis() - lastDoneAt) / 1000;
		return "gonderilen=" + gSent + " tamam=" + gDone + " iptal=" + gCancel + " son tamam=" +
				((age < 0) ? "-" : age + "sn once");
	}
	private static String target = "";
	private static String lastPkg = "";
	private static int cancelStreak;
	private final Path touch = new Path();
	private AdSkipper adSkipper;
	private boolean touching;
	private float startX, startY;
	private static final GestureResultCallback CB = new GestureResultCallback() {
		@Override
		public void onCompleted(GestureDescription g) {
			gDone++;
			cancelStreak = 0;
			lastDoneAt = android.os.SystemClock.uptimeMillis();
			report("tamamlandi");
		}

		@Override
		public void onCancelled(GestureDescription g) {
			gCancel++;
			if (++cancelStreak == 3) MirrorDisplay.ev("dokunma 3 kez ust uste IPTAL");
			report("IPTAL edildi");
		}
	};

	private static void report(String result) {
		lastGesture = result + " " + target;
		var r = onResult;
		if (r != null) r.run();
	}

	static boolean isConnected() {
		return instance != null;
	}
	private final Set<Integer> windowIds =
			(VERSION.SDK_INT < VERSION_CODES.TIRAMISU) ? Collections.emptySet() : new HashSet<>();
	private final Path path = new Path();
	private GestureDescription.Builder gb;
	private Pointer[] pointers = new Pointer[]{new Pointer()};

	static int getWindowCount() {
		var ds = instance;
		if (ds == null) return -1;
		int cnt =
				(VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) ? ds.windowIds.size() :
						ds.listWindows().size();
		Log.d("Window count: ", cnt);
		return cnt;
	}

	static void autoClickOnButton(@Nullable String text) {
		if (clickOnButton != null) Log.i("Disabled auto click on button with text: ", clickOnButton);
		if (text != null) Log.i("Enabled auto click on button with text: ", text);
		clickOnButton = text;
	}

	static boolean dispatchBack() {
		var ds = instance;
		return (ds != null) && ds.performGlobalAction(GLOBAL_ACTION_BACK);
	}

	static boolean dispatchScreenshot() {
		var ds = instance;
		return (ds != null) && ds.performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
	}

	static boolean dispatchHome() {
		var ds = instance;
		return (ds != null) && ds.performGlobalAction(GLOBAL_ACTION_HOME);
	}

	static boolean dispatchTap(float x, float y) {
		var ds = instance;
		if ((VERSION.SDK_INT < VERSION_CODES.N) || (ds == null)) return false;
		if ((x < 0f) || (y < 0f)) return true;
		ds.path.reset();
		ds.path.moveTo(x, y);
		var gb = new GestureDescription.Builder().addStroke(new StrokeDescription(ds.path, 0L, 40L));
		boolean ok = ds.dispatchGesture(gb.build(), CB, null);
		lastGesture = ok ? "gonderildi" : "REDDEDILDI";
		return ok;
	}

	static boolean dispatchScale(float x, float y, float diff) {
		var ds = instance;
		if ((VERSION.SDK_INT < VERSION_CODES.O) || (ds == null)) return false;
		if ((x < 0f) || (y < 0f)) return true;
		var path = ds.path;
		var dur = 100L;
		if (diff > 0) {
			path.reset();
			path.moveTo(x, y);
			path.lineTo(x - diff, y);
			ds.addStroke(new StrokeDescription(path, 0L, dur, false));
			path.reset();
			path.moveTo(x + 10, y);
			path.lineTo(x + diff + 10, y);
			ds.addStroke(new StrokeDescription(path, 0L, dur, false));
		} else {
			path.reset();
			path.moveTo(x + diff, y);
			path.lineTo(x, y);
			ds.addStroke(new StrokeDescription(path, 0L, dur, false));
			path.reset();
			path.moveTo(x - diff + 10, y);
			path.lineTo(x + 10, y);
			ds.addStroke(new StrokeDescription(path, 0L, dur, false));
		}
		return ds.dispatch();
	}

	static boolean dispatchMotionEvent(MotionEvent e) {
		var ds = instance;
		if ((VERSION.SDK_INT < VERSION_CODES.O) || (ds == null)) return false;
		var pointers = ds.pointers;
		var cnt = e.getPointerCount();
		var action = e.getActionMasked();
		if (cnt == 1) return ds.singleTouch(e, action);
		ds.touching = false;
		boolean completePrev;

		if ((cnt > 1) && (action == ACTION_MOVE)) {
			long timeDiff = e.getEventTime() - ds.pointers[0].time;
			if (timeDiff < 30L) {
				if (timeDiff < 0) ds.pointers[0].time = e.getEventTime();
				completePrev = false;
			} else {
				completePrev = true;
			}
		} else {
			completePrev = false;
		}

		if (cnt > pointers.length) {
			ds.pointers = pointers = Arrays.copyOf(pointers, cnt);
			for (int i = 0; i < cnt; i++) {
				if (pointers[i] == null) pointers[i] = new Pointer();
			}
		}

		var downTime = e.getDownTime();
		var eventTime = e.getEventTime();
		int idx;

		if ((action == ACTION_POINTER_DOWN) || (action == ACTION_POINTER_UP)) {
			action = (action == ACTION_POINTER_DOWN) ? ACTION_DOWN : ACTION_UP;
			idx = e.getActionIndex();
			cnt = idx + 1;
		} else {
			idx = 0;
		}
		for (; idx < cnt; idx++) {
			var x = e.getX(idx);
			var y = e.getY(idx);
			if ((x < 0f) || (y < 0f)) continue;
			var p = pointers[idx];
			if (!ds.buildGesture(p, downTime, eventTime, action, x, y, completePrev)) return false;
		}

		return (ds.gb == null) || ds.dispatch();
	}

	static boolean dispatchMotionEvent(long downTime, long eventTime, int action, float x, float y) {
		var ds = instance;
		if ((VERSION.SDK_INT < VERSION_CODES.O) || (ds == null)) return false;
		if ((x < 0f) || (y < 0f)) return true;
		var p = instance.pointers[0];
		return ds.buildGesture(p, downTime, eventTime, action, x, y, false) && ds.dispatch();
	}

	// Tek parmak: dokunus parmak kalkinca tek parca hareket olarak gonderilir (zincirleme yok).
	// Telefon pikseli. Arac sallanirken parmak kayar; kucuk kayma dokunus sayilmali.
	private static final float TAP_SLOP = 70f;
	private static final long LONG_PRESS_MS = 600L;
	private static final long TAP_MS = 60L;
	private boolean moved;

	@RequiresApi(api = VERSION_CODES.O)
	private boolean singleTouch(MotionEvent e, int action) {
		var x = Math.max(0f, e.getX());
		var y = Math.max(0f, e.getY());
		if (action == ACTION_DOWN) {
			touch.reset();
			touch.moveTo(x, y);
			startX = x;
			startY = y;
			touching = true;
			moved = false;
		} else if (!touching) {
			return true;
		} else if (action == ACTION_MOVE) {
			touch.lineTo(x, y);
			if (Math.hypot(x - startX, y - startY) > TAP_SLOP) moved = true;
		} else if (action == ACTION_UP) {
			touching = false;
			long real = e.getEventTime() - e.getDownTime();
			if (!moved) {
				// Parmak titremesi surukleme sanilmasin: tek noktada gonder. Bastirarak yapilan
				// dokunus uzun basma olmasin; yalnizca 600 ms ustu uzun basmadir.
				var tap = new Path();
				tap.moveTo(startX, startY);
				boolean hold = real >= LONG_PRESS_MS;
				var tapDur = hold ? Math.min(real, getMaxGestureDuration()) : TAP_MS;
				target = (hold ? "uzun bas " : "dokun ") + (int) startX + "," + (int) startY;
				addStroke(new StrokeDescription(tap, 0L, tapDur, false));
				return dispatch();
			}
			var dur = Math.max(40L, Math.min(real, getMaxGestureDuration()));
			target = (int) startX + "," + (int) startY + " > " + (int) x + "," + (int) y + " " + dur + "ms";
			addStroke(new StrokeDescription(touch, 0L, dur, false));
			return dispatch();
		} else if (action == MotionEvent.ACTION_CANCEL) {
			touching = false;
		}
		return true;
	}

	@RequiresApi(api = VERSION_CODES.O)
	private boolean buildGesture(Pointer p, long downTime, long eventTime, int action, float x,
															 float y, boolean completePrev) {
		switch (action) {
			case ACTION_DOWN -> {
				p.x = x;
				p.y = y;
				p.time = eventTime;
				path.reset();
				path.moveTo(x, y);
				var dur = Math.max(1L, Math.min(eventTime - downTime, getMaxGestureDuration()));
				p.sd = new StrokeDescription(path, 0L, dur, true);
				addStroke(p.sd);
			}
			case ACTION_UP, MotionEvent.ACTION_CANCEL -> {
				// Iptal de bir UP gibi kapatilmali; yoksa telefon parmagin hala basili oldugunu sanir.
				if (p.sd == null) return true;
				path.reset();
				path.moveTo(x, y);
				var dur = Math.max(1L, Math.min(eventTime - p.time, getMaxGestureDuration()));
				var sd = p.sd.continueStroke(path, 0L, dur, false);
				p.sd = null;
				addStroke(sd);
			}
			case ACTION_MOVE -> {
				path.reset();
				path.moveTo(p.x, p.y);
				path.lineTo(x, y);
				var dur = Math.max(1L, Math.min(eventTime - p.time, getMaxGestureDuration()));
				p.x = x;
				p.y = y;
				p.time = eventTime;
				StrokeDescription sd;
				if (p.sd == null) {
					p.sd = sd = new StrokeDescription(path, 0L, dur, true);
				} else if (completePrev) {
					sd = p.sd.continueStroke(path, 0L, dur, false);
					p.sd = null;
				} else {
					p.sd = sd = p.sd.continueStroke(path, 0L, dur, true);
				}
				addStroke(sd);
			}
			default -> {
				Log.d("Unable to dispatch event with action ", action);
				return false;
			}
		}
		return true;
	}

	@RequiresApi(api = VERSION_CODES.N)
	private void addStroke(StrokeDescription sd) {
		if (gb == null) gb = new GestureDescription.Builder();
		gb.addStroke(sd);
	}

	@RequiresApi(api = VERSION_CODES.N)
	private boolean dispatch() {
		var g = gb.build();
		gb = null;
		boolean ok = dispatchGesture(g, CB, null);
		gSent++;
		lastGesture = (ok ? "gonderildi, sonuc bekleniyor " : "REDDEDILDI ") + target;
		return ok;
	}

	@Override
	public void onCreate() {
		super.onCreate();
		instance = this;
		me.aap.fermata.util.EventLog.add("erisilebilirlik hizmeti baglandi", false);
		if (VERSION.SDK_INT < VERSION_CODES.TIRAMISU) return;
		windowIds.clear();
		windowIds.addAll(listWindows());
	}

	@Override
	public void onDestroy() {
		super.onDestroy();
		instance = null;
		if (adSkipper != null) adSkipper.stop();
		me.aap.fermata.util.EventLog.add("erisilebilirlik hizmeti KAPANDI", true);
	}

	@Override
	public void onAccessibilityEvent(AccessibilityEvent event) {
		if (adSkipper == null) adSkipper = new AdSkipper(this);
		adSkipper.onEvent(event.getPackageName());
		var type = event.getEventType();
		if ((VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) && (type == TYPE_WINDOWS_CHANGED)) {
			if (event.getDisplayId() != DEFAULT_DISPLAY) return;
			var change = event.getWindowChanges();
			if (change == WINDOWS_CHANGE_ADDED) windowIds.add(event.getWindowId());
			else if (change == WINDOWS_CHANGE_REMOVED) windowIds.remove(event.getWindowId());
			return;
		}
		if (type != TYPE_WINDOW_STATE_CHANGED) return;
		if (event.getDisplayId() == DEFAULT_DISPLAY) {
			var pkg = String.valueOf(event.getPackageName());
			var cls = String.valueOf(event.getClassName());
			cls = cls.substring(cls.lastIndexOf('.') + 1);
			if (!pkg.equals(lastPkg)) {
				lastPkg = pkg;
				MirrorDisplay.ev("on plan: " + pkg.substring(pkg.lastIndexOf('.', pkg.lastIndexOf('.') - 1) + 1) + "/" + cls);
			}
		}
		if (clickOnButton == null) return;
		Log.i("Event received: ", event);
		var root = getRootInActiveWindow();
		if (root == null) return;
		Log.i("Finding button by text: ", clickOnButton);
		var btn = root.findAccessibilityNodeInfosByText(clickOnButton);
		if (btn.isEmpty()) {
			Log.i("Button not found. Trying to find by id: android:id/button1.");
			btn = root.findAccessibilityNodeInfosByViewId("android:id/button1");
			if (btn.isEmpty()) {
				Log.i("Button not found.");
				return;
			}
		}
		Log.i("Button '", btn.get(0).getText(), "' found. Performing click.");
		btn.get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK);
	}


	@Override
	public void onInterrupt() {
	}

	private List<Integer> listWindows() {
		var windows = getWindows();
		var ids = new ArrayList<Integer>(windows.size());
		for (var w : getWindows()) {
			if ((VERSION.SDK_INT >= VERSION_CODES.R) && (w.getDisplayId() != DEFAULT_DISPLAY)) continue;
			var type = w.getType();
			if ((type == TYPE_APPLICATION) || (type == TYPE_INPUT_METHOD)) ids.add(w.getId());
		}
		return ids;
	}

	private static final class Pointer {
		float x;
		float y;
		long time;
		StrokeDescription sd;
	}
}
