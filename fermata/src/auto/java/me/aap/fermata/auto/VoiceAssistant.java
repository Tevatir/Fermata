package me.aap.fermata.auto;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import me.aap.fermata.ui.activity.MainActivityPrefs;
import me.aap.utils.log.Log;

/**
 * Sesli komut, 1. asama: telefonun mikrofonu ile Turkce dinler, sabit kaliplarla komutu bulur.
 * Yapay zeka yok; anlasilmayan cumle sadece ekranda gosterilir.
 */
final class VoiceAssistant {
	private static final Locale TR = new Locale("tr", "TR");
	private static final String MAPS = "com.google.android.apps.maps";

	// "en yakin hastane", "en yakin benzinlik" -> dogrudan rota
	private static final Pattern NEAREST = Pattern.compile(
			"^(?:en\\s+yak[iı]n)\\s+(.+?)(?:\\s+(?:var\\s+m[ıi]|nerede|nerde|bul|g[öo]ster|git|rota|navigasyon.*))?$");
	// "yakinda balik restorani var mi", "yakindaki kafeler" -> haritada arama
	private static final Pattern NEARBY = Pattern.compile(
			"^(?:buralarda|yak[iı]nlarda|yak[iı]nda(?:ki)?|civarda(?:ki)?)\\s+(.+?)(?:\\s+(?:var\\s+m[ıi]|nerede|nerde|bul|g[öo]ster|neler|hangileri))?$");
	// "Kizilay'a navigasyon baslat", "Ankara icin rota", "navigasyonu ac Kizilay"
	private static final Pattern NAV_AFTER = Pattern.compile(
			"^(?:navigasyon\\p{L}*|rota\\p{L}*|yol\\s+tarifi\\p{L}*)\\s+(?:(?:ba[sş]lat|a[cç]|olu[sş]tur|ver)\\s+)?(.+)$");
	private static final Pattern NAV_BEFORE = Pattern.compile(
			"^(.+?)\\s+(?:i[cç]in\\s+)?(?:navigasyon\\p{L}*|rota\\p{L}*|yol\\s+tarifi\\p{L}*)(?:\\s+(?:ba[sş]lat|a[cç]|olu[sş]tur|ver))?$");
	private static final Pattern GO_TO = Pattern.compile("^(.+?)['’]?\\s*(?:y?[ae]|n[ae])\\s+(?:git|gidelim|gidiyoruz)$");

	// "YouTube ac", "YT Music ac", "WhatsApp baslat"
	private static final Pattern OPEN_APP = Pattern.compile(
			"^(?:(?:lutfen)\\s+)?(.+?)(?:\\s+(?:uygulamasini|uygulamasi))?\\s+(?:ac|acar misin|baslat|calistir)$");

	// "Gmail kapat", "VLC yi kapat"
	private static final Pattern CLOSE_APP = Pattern.compile(
			"^(?:(?:lutfen)\\s+)?(.+?)\\s+(?:kapat|kapa|kapatir misin|kapatin)$");

	/** Adi sesle soylenen uygulamalar: {paket, gorunen ad, taninabilecek soylenisler (bosluksuz)}. */
	private static final String[][] APPS = {
			{"com.google.android.gm", "Gmail", "gmail|cimeyil|gmeyil"},
			{"com.whatsapp", "WhatsApp", "whatsapp|watsap|vatsap|whatsap"},
			{"ru.yandex.yandexnavi", "Yandex", "yandex|yandeks|yandex(?:navi|navigasyon)"},
			{"com.google.android.youtube", "YouTube", "youtube|yutub|yutup"},
			{"com.fusionmedia.investing", "Investing", "investing|investin"},
			{"", "Bundle", "bundle|bandil|bandl"},
			{"com.google.android.apps.messaging", "Mesajlar", "(?:google)?mesajlar|googlemesaj"},
			{"com.shazam.android", "Shazam", "shazam|sazam|sezam"},
			{"org.videolan.vlc", "VLC", "vlc|vielsi|velece"},
			{"com.anthropic.claude", "Claude", "claude|klod|klaud|cloud"},
	};

	/** "vlc yi", "yandexi", "youtube'u" gibi ekli soylenisi listedeki uygulamayla esler. */
	@Nullable
	private static String[] knownApp(String spoken) {
		var n = spoken.replaceAll("[\\s'’]", "").replaceFirst("^yt$", "youtube");
		for (var a : APPS) {
			if (n.matches("(?:" + a[2] + ")(?:y?[iu]|ni|nu)?")) return a;
		}
		return null;
	}

	private static String openKnown(Context ctx, String[] app) {
		var li = app[0].isEmpty() ? null : ctx.getPackageManager().getLaunchIntentForPackage(app[0]);
		if (li != null) {
			li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
			try {
				ctx.startActivity(li);
				return app[1] + " aciliyor";
			} catch (Exception err) {
				Log.e(err, "Failed to open ", app[0]);
				me.aap.fermata.util.EventLog.error("uygulama acilamadi", err);
			}
		}
		var res = openApp(ctx, app[1].toLowerCase(Locale.US));
		return (res != null) ? res : app[1] + " telefonda bulunamadi";
	}

	/** Android baska bir uygulamayi zorla kapattirmaz: ana ekrana doner, medya ise once duraklatir. */
	private static String closeApp(Context ctx, String[] app) {
		if (app[1].equals("YouTube") || app[1].equals("VLC")) mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE);
		return EventDispatcher.get().home() ? app[1] + " kapatildi" :
				"Kapatmak icin erisilebilirlik hizmeti acik olmali";
	}

	private static SpeechRecognizer recognizer;

	private VoiceAssistant() {
	}

	/** Dinlemeyi baslatir. status: ekranda gosterilecek kisa mesaj (ana is parcacigi). */
	static void start(@NonNull Context ctx, @NonNull Consumer<String> status) {
		if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
			status.accept("Mikrofon izni yok. Uygulamada Izinleri kontrol et");
			return;
		}
		if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
			status.accept("Konusma tanima yok (Google uygulamasi gerekli)");
			return;
		}
		stop();
		recognizer = SpeechRecognizer.createSpeechRecognizer(ctx);
		recognizer.setRecognitionListener(new RecognitionListener() {
			@Override
			public void onReadyForSpeech(Bundle p) {
				status.accept("Dinliyorum...");
			}

			@Override
			public void onBeginningOfSpeech() {
			}

			@Override
			public void onRmsChanged(float rms) {
			}

			@Override
			public void onBufferReceived(byte[] buffer) {
			}

			@Override
			public void onEndOfSpeech() {
				status.accept("Anliyorum...");
			}

			@Override
			public void onError(int error) {
				Log.w("Speech error ", error);
				me.aap.fermata.util.EventLog.add("sesli komut: ses hatasi " + error, true);
				status.accept(error == SpeechRecognizer.ERROR_NO_MATCH ||
						error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ? "Duyamadim, tekrar dene" :
						"Ses hatasi (" + error + ")");
				stop();
			}

			@Override
			public void onResults(Bundle results) {
				var list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
				stop();
				if ((list == null) || list.isEmpty()) {
					status.accept("Duyamadim, tekrar dene");
					return;
				}
				status.accept(handle(ctx, list));
			}

			@Override
			public void onPartialResults(Bundle p) {
				ArrayList<String> l = p.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
				if ((l != null) && !l.isEmpty()) status.accept("\u201C" + l.get(0) + "\u201D");
			}

			@Override
			public void onEvent(int type, Bundle p) {
			}
		});
		var i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
		i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
		i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR");
		i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
		i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
		recognizer.startListening(i);
	}

	static void stop() {
		var r = recognizer;
		recognizer = null;
		if (r != null) {
			try {
				r.destroy();
			} catch (Exception ignore) {
			}
		}
	}

	/** Tanima sonuclarini (en olasidan baslayarak) dener; kullaniciya gosterilecek metni dondurur. */
	private static String handle(Context ctx, ArrayList<String> heard) {
		for (var h : heard) {
			var text = norm(h);
			var res = run(ctx, text);
			if (res != null) return res;
		}
		return "Anlayamadim: \u201C" + heard.get(0) + "\u201D";
	}

	@Nullable
	private static String run(Context ctx, String t) {
		switch (t) {
			case "muzigi durdur", "muzik durdur", "durdur", "duraklat", "muzigi duraklat" -> {
				mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE);
				return "Muzik durduruldu";
			}
			case "devam et", "devam", "muzigi baslat", "muzik ac", "muzigi ac", "oynat" -> {
				mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY);
				return "Muzik oynatiliyor";
			}
			case "sonraki", "sonraki sarki", "ileri", "sarkiyi gec", "gec" -> {
				mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT);
				return "Sonraki sarki";
			}
			case "onceki", "onceki sarki", "geri sar" -> {
				mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
				return "Onceki sarki";
			}
			default -> {
			}
		}

		// "taniyi ac", "tani kutusunu kapat": ayardaki tani kutusunu acar/kapatir (uygulama acma
		// kaliplarindan once bakilmali)
		boolean dm = t.matches("^tani(?:\\s*yi)?(?:\\s+(?:kutusu(?:nu)?|tusu(?:nu)?))?\\s+(?:ac|goster|kapat|kapa|gizle)$");
		if (dm) {
			boolean on = t.endsWith(" ac") || t.endsWith(" goster");
			MainActivityPrefs.get().applyBooleanPref(MainActivityPrefs.MIRROR_DEBUG, on);
			return on ? "Tani kutusu acildi" : "Tani kutusu kapatildi";
		}

		// "telefonun ana ekranina don", "ana ekrana don" (navigasyon kaliplarindan once bakilmali)
		if (t.matches("^(?:telefon\\p{L}*\\s+)?ana\\s*(?:ekran|sayfa)\\p{L}*(?:\\s+geri)?(?:\\s+(?:don\\p{L}*|git|gec|gel|ac))?$")) {
			return EventDispatcher.get().home() ? "Ana ekran" :
					"Ana ekran icin erisilebilirlik hizmeti acik olmali";
		}

		// Listedeki uygulamalar (navigasyon kaliplarindan once bakilmali)
		var am = OPEN_APP.matcher(t);
		if (am.matches()) {
			var app = knownApp(am.group(1));
			if (app != null) return openKnown(ctx, app);
		}
		am = CLOSE_APP.matcher(t);
		if (am.matches()) {
			var app = knownApp(am.group(1));
			if (app != null) return closeApp(ctx, app);
		}

		// "navigasyonu ac", "haritayi baslat": hedef yok, sadece haritayi ac
		if (t.matches("^(?:navigasyon\\p{L}*|harita\\p{L}*)\\s+(?:ac|baslat)$")) {
			return openApp(ctx, "harita");
		}
		if (t.matches("^(?:ekran\\s+(?:goruntusu|resmi|fotografi)\\s+(?:al|cek)|ekrani\\s+kaydet|screenshot(?:\\s+al)?)$")) {
			return AccessibilityEventDispatcherService.dispatchScreenshot() ?
					"Ekran goruntusu alindi (Galeri)" : "Ekran goruntusu icin erisilebilirlik hizmeti acik olmali";
		}
		var m = NEAREST.matcher(t);
		if (m.matches()) {
			var q = m.group(1).trim();
			// En yakin sonuca dogrudan rota kurar
			return start(ctx, navIntent(q), "En yakin " + q + " icin rota");
		}
		m = NEARBY.matcher(t);
		if (m.matches()) {
			var q = m.group(1).trim();
			return start(ctx, searchIntent(q), "Yakinda: " + q);
		}
		m = NAV_AFTER.matcher(t);
		if (m.matches()) return navigate(ctx, m.group(1));
		m = NAV_BEFORE.matcher(t);
		if (m.matches()) return navigate(ctx, m.group(1));
		m = GO_TO.matcher(t);
		if (m.matches()) return navigate(ctx, m.group(1));
		m = OPEN_APP.matcher(t);
		if (m.matches()) return openApp(ctx, m.group(1).trim());
		return null;
	}

	/** Telefondaki uygulamalar arasinda ada en cok benzeyeni acar ("yt music" -> YouTube Music). */
	@Nullable
	private static String openApp(Context ctx, String spoken) {
		var name = alias(spoken);
		if (name.equals("navigasyon") || name.equals("harita") || name.equals("haritalar") ||
				name.equals("yol tarifi")) {
			return start(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=")), "Harita aciliyor");
		}
		var pm = ctx.getPackageManager();
		var q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
		String bestPkg = null;
		String bestLabel = null;
		int best = 0;
		for (var ri : pm.queryIntentActivities(q, 0)) {
			var label = alias(norm(String.valueOf(ri.loadLabel(pm))));
			int score = label.equals(name) ? 4 : label.startsWith(name) ? 3 :
					(name.length() >= 3 && label.contains(name)) ? 2 :
							(label.length() >= 4 && name.contains(label)) ? 1 : 0;
			// Ayni puanda daha kisa isim (daha tam eslesme) kazanir
			if ((score > best) || ((score == best) && (score > 0) && (label.length() < bestLabel.length()))) {
				best = score;
				bestPkg = ri.activityInfo.packageName;
				bestLabel = label;
			}
		}
		if (bestPkg == null) return null;
		var li = pm.getLaunchIntentForPackage(bestPkg);
		if (li == null) return null;
		li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
		try {
			ctx.startActivity(li);
			return bestLabel + " aciliyor";
		} catch (Exception err) {
			Log.e(err, "Failed to open ", bestPkg);
			me.aap.fermata.util.EventLog.error("uygulama acilamadi", err);
			return "Uygulama acilamadi";
		}
	}

	/** Konusma tanimanin farkli yazdigi adlari esitler: "yt" -> "youtube", "muzik" -> "music". */
	private static String alias(String s) {
		return s.replaceAll("\\byt\\b", "youtube").replace("you tube", "youtube").replace("muzik", "music")
				.replaceAll("\\s+", " ").trim();
	}

	private static String navigate(Context ctx, String dest) {
		var d = cleanPlace(dest);
		return start(ctx, navIntent(d), d + " icin rota");
	}

	/** "kizilay'a" -> "kizilay". Kesme isareti yoksa oldugu gibi birakir. */
	private static String cleanPlace(String p) {
		var s = p.trim();
		return s.replaceAll("['’](?:y?[ae]|n[ae]|d[ae]|dan|den|yi|yı|[iıuü])$", "").trim();
	}

	private static Intent navIntent(String q) {
		return new Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(q)));
	}

	private static Intent searchIntent(String q) {
		return new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(q)));
	}

	private static String start(Context ctx, Intent i, String ok) {
		i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
		try {
			i.setPackage(MAPS);
			ctx.startActivity(i);
		} catch (Exception err) {
			try {
				i.setPackage(null);
				ctx.startActivity(i);
			} catch (Exception err2) {
				Log.e(err2, "Failed to start ", i);
				me.aap.fermata.util.EventLog.error("harita acilamadi", err2);
				return "Harita uygulamasi acilamadi";
			}
		}
		return ok;
	}

	private static void mediaKey(Context ctx, int key) {
		var am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
		am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
		am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
	}

	/** Kucuk harfe cevirir, Turkce harfleri ve noktalamayi sadelestirir (kesme isareti haric). */
	private static String norm(String s) {
		return s.toLowerCase(TR).replace('ı', 'i').replace('ş', 's').replace('ğ', 'g').replace('ü', 'u')
				.replace('ö', 'o').replace('ç', 'c').replaceAll("[.,!?]", "").replaceAll("\\s+", " ").trim();
	}
}
