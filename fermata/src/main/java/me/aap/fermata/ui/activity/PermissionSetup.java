package me.aap.fermata.ui.activity;

import static android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES;
import static me.aap.fermata.BuildConfig.AUTO;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;

import java.util.HashSet;
import java.util.Set;

import me.aap.fermata.R;
import me.aap.utils.app.App;
import me.aap.utils.log.Log;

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
final class PermissionSetup {
	private static final String ACCESSIBILITY_SERVICE =
			"me.aap.fermata.auto.AccessibilityEventDispatcherService";
	private static final Set<Step> skipped = new HashSet<>();
	private static AlertDialog shown;

	private enum Step {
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

	static void check(MainActivityDelegate a) {
		if (!AUTO || a.isCarActivity()) return;
		if ((shown != null) && shown.isShowing()) return;

		Context ctx = a.getContext();
		Step step = nextStep(a, ctx);
		if (step == null) return;

		try {
			AlertDialog.Builder b = new AlertDialog.Builder(ctx)
					.setTitle(step.title)
					.setMessage(step.text)
					.setCancelable(false)
					.setPositiveButton(step == Step.VOICE ? R.string.setup_enable : R.string.setup_open,
							(d, w) -> perform(a, ctx, step))
					.setNegativeButton(R.string.setup_not_now, (d, w) -> {
						skipped.add(step);
						check(a);
					});
			if (step == Step.ACCESSIBILITY) {
				b.setNeutralButton(R.string.setup_restricted, (d, w) ->
						open(ctx, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg(ctx))));
			}
			shown = b.show();
		} catch (Exception ex) {
			Log.e(ex, "Failed to show permission setup dialog");
		}
	}

	private static Step nextStep(MainActivityDelegate a, Context ctx) {
		for (Step s : Step.values()) {
			if (!skipped.contains(s) && !isDone(a, ctx, s)) return s;
		}
		return null;
	}

	private static boolean isDone(MainActivityDelegate a, Context ctx, Step s) {
		switch (s) {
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
				return a.getPrefs().getVoiceControlEnabledPref();
			default:
				return true;
		}
	}

	private static void perform(MainActivityDelegate a, Context ctx, Step s) {
		switch (s) {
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
				// Enabling the preference triggers the microphone permission request.
				a.getPrefs().applyBooleanPref(MainActivityPrefs.VOICE_CONTROl_ENABLED, true);
				App.get().getHandler().post(() -> check(a));
				break;
		}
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
}
