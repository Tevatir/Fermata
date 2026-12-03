package me.aap.fermata.ui.activity;

import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Small touch service that runs as the shell user (started once through wireless debugging with
 * app_process) and stays alive in the background. The app sends it touch points over a loopback
 * socket, both sides prove that they know the same secret.
 */
public final class TouchServer {
	static final int PORT = 47613;
	static final String NAME = "tevatir_touch";
	private static Object injector;
	private static Method inject;

	private TouchServer() {
	}

	public static void main(String[] args) throws Exception {
		if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
		String secret = args[0];
		String version = args[1];
		initInjector();
		try (ServerSocket server = new ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"))) {
			System.out.println("ready");
			for (; ; ) {
				Socket s = server.accept();
				new Thread(() -> serve(s, secret, version)).start();
			}
		}
	}

	static String sign(String secret, String data) throws Exception {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(secret.getBytes("UTF-8"), "HmacSHA256"));
		return hex(mac.doFinal(data.getBytes("UTF-8")));
	}

	static String random() {
		byte[] b = new byte[32];
		new SecureRandom().nextBytes(b);
		return hex(b);
	}

	static boolean same(String a, String b) {
		return MessageDigest.isEqual(a.getBytes(), b.getBytes());
	}

	private static String hex(byte[] b) {
		StringBuilder sb = new StringBuilder(b.length * 2);
		for (byte v : b) sb.append(Character.forDigit((v >> 4) & 0xf, 16)).append(Character.forDigit(v & 0xf, 16));
		return sb.toString();
	}

	private static void initInjector() throws Exception {
		Class<?> c;
		try {
			// Android 14+
			c = Class.forName("android.hardware.input.InputManagerGlobal");
		} catch (ClassNotFoundException ex) {
			c = Class.forName("android.hardware.input.InputManager");
		}
		injector = c.getDeclaredMethod("getInstance").invoke(null);
		inject = c.getMethod("injectInputEvent", InputEvent.class, int.class);
	}

	private static void serve(Socket s, String secret, String version) {
		long down = 0;
		float x = 0, y = 0;
		try (Socket sock = s;
				 BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream()));
				 PrintWriter out = new PrintWriter(sock.getOutputStream(), true)) {
			sock.setSoTimeout(5000);
			String nonce = random();
			out.println(nonce);
			String line = in.readLine();
			if (line == null) return;
			String[] a = line.split(" ");
			if ((a.length != 2) || !same(a[0], sign(secret, "c" + nonce))) return;
			out.println(sign(secret, "s" + a[1]) + " " + version);
			sock.setSoTimeout(0);

			try {
				while ((line = in.readLine()) != null) {
					a = line.split(" ");
					long now = SystemClock.uptimeMillis();
					x = Float.parseFloat(a[1]);
					y = Float.parseFloat(a[2]);
					int action;
					switch (a[0]) {
						case "d":
							action = MotionEvent.ACTION_DOWN;
							down = now;
							break;
						case "m":
							action = MotionEvent.ACTION_MOVE;
							break;
						case "u":
							action = MotionEvent.ACTION_UP;
							break;
						default:
							action = MotionEvent.ACTION_CANCEL;
					}
					if (down == 0) {
						out.println("ok");
						continue;
					}
					try {
						out.println(send(down, now, action, x, y) ? "ok" : "reddedildi");
					} catch (Exception ex) {
						out.println(String.valueOf((ex.getCause() == null) ? ex : ex.getCause()));
					}
					if ((action == MotionEvent.ACTION_UP) || (action == MotionEvent.ACTION_CANCEL)) down = 0;
				}
			} finally {
				// Never leave a finger "pressed" when the app goes away
				if (down != 0) send(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y);
			}
		} catch (IOException ignore) {
		} catch (Exception ex) {
			ex.printStackTrace();
		}
	}

	private static boolean send(long down, long now, int action, float x, float y) throws Exception {
		MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
		p.id = 0;
		p.toolType = MotionEvent.TOOL_TYPE_FINGER;
		MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
		c.x = x;
		c.y = y;
		c.size = 1f;
		c.pressure = (action == MotionEvent.ACTION_UP) ? 0f : 1f;
		MotionEvent e = MotionEvent.obtain(down, now, action, 1, new MotionEvent.PointerProperties[]{p},
				new MotionEvent.PointerCoords[]{c}, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
		try {
			// 0 = INJECT_INPUT_EVENT_MODE_ASYNC
			return (Boolean) inject.invoke(injector, e, 0);
		} finally {
			e.recycle();
		}
	}
}
