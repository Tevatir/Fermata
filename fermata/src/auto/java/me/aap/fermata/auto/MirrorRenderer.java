package me.aap.fermata.auto;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;

import me.aap.utils.log.Log;

/**
 * Telefon goruntusunu (VirtualDisplay) once bir dokuya alir, sonra secilen olcu ile arac
 * ekranina cizer: Normal (orani koru), Ger (tam doldur), Yakinlastir (tam doldur, kenarlari kirp).
 */
final class MirrorRenderer implements SurfaceTexture.OnFrameAvailableListener {
	static final int MODE_FIT = 0;
	static final int MODE_STRETCH = 1;
	static final int MODE_CROP = 2;

	private static final String VS = "attribute vec4 aPos;\n" +
			"attribute vec4 aTex;\n" +
			"uniform mat4 uTexM;\n" +
			"varying vec2 vTex;\n" +
			"void main() {\n" +
			"  gl_Position = aPos;\n" +
			"  vTex = (uTexM * aTex).xy;\n" +
			"}\n";
	private static final String FS = "#extension GL_OES_EGL_image_external : require\n" +
			"precision mediump float;\n" +
			"varying vec2 vTex;\n" +
			"uniform samplerExternalOES sTex;\n" +
			"void main() {\n" +
			"  gl_FragColor = texture2D(sTex, vTex);\n" +
			"}\n";

	private final HandlerThread thread;
	private final Handler handler;
	private final int outW;
	private final int outH;
	private final int srcW;
	private final int srcH;
	final int mode;
	private final float ax;
	private final float ay;
	private final float[] texM = new float[16];
	private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
	private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
	private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
	private SurfaceTexture st;
	private Surface input;
	private int program;
	private int tex;
	private FloatBuffer pos;
	private FloatBuffer uv;
	private volatile boolean released;

	MirrorRenderer(Surface out, int outW, int outH, int srcW, int srcH, int mode) {
		this.outW = outW;
		this.outH = outH;
		this.srcW = srcW;
		this.srcH = srcH;
		this.mode = mode;
		float rx = (float) outW / srcW;
		float ry = (float) outH / srcH;
		if (mode == MODE_STRETCH) {
			ax = ay = 1f;
		} else {
			float r = (mode == MODE_CROP) ? Math.max(rx, ry) : Math.min(rx, ry);
			ax = srcW * r / outW;
			ay = srcH * r / outH;
		}
		thread = new HandlerThread("MirrorGL");
		thread.start();
		handler = new Handler(thread.getLooper());
		var done = new CountDownLatch(1);
		RuntimeException[] err = new RuntimeException[1];
		handler.post(() -> {
			try {
				init(out);
			} catch (RuntimeException ex) {
				err[0] = ex;
			}
			done.countDown();
		});
		try {
			done.await();
		} catch (InterruptedException ex) {
			throw new RuntimeException(ex);
		}
		if (err[0] != null) {
			release();
			throw err[0];
		}
	}

	/** VirtualDisplay bu yuzeye cizer. */
	Surface getInputSurface() {
		return input;
	}

	int getSrcWidth() {
		return srcW;
	}

	int getSrcHeight() {
		return srcH;
	}

	private void init(Surface out) {
		dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
		int[] v = new int[2];
		if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw new RuntimeException("eglInitialize");
		int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
				EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1,
				EGL14.EGL_NONE};
		EGLConfig[] cfg = new EGLConfig[1];
		int[] n = new int[1];
		if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfg, 0, 1, n, 0) || (n[0] == 0)) {
			// Bazi cihazlar RECORDABLE desteklemez
			attrs[8] = EGL14.EGL_NONE;
			if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfg, 0, 1, n, 0) || (n[0] == 0)) {
				throw new RuntimeException("eglChooseConfig");
			}
		}
		ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT,
				new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
		if (ctx == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext");
		eglSurface = EGL14.eglCreateWindowSurface(dpy, cfg[0], out, new int[]{EGL14.EGL_NONE}, 0);
		if (eglSurface == EGL14.EGL_NO_SURFACE) throw new RuntimeException("eglCreateWindowSurface");
		if (!EGL14.eglMakeCurrent(dpy, eglSurface, eglSurface, ctx)) {
			throw new RuntimeException("eglMakeCurrent");
		}

		program = GLES20.glCreateProgram();
		GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VS));
		GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FS));
		GLES20.glLinkProgram(program);
		int[] ok = new int[1];
		GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
		if (ok[0] == 0) throw new RuntimeException("link: " + GLES20.glGetProgramInfoLog(program));

		int[] t = new int[1];
		GLES20.glGenTextures(1, t, 0);
		tex = t[0];
		GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
		GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER,
				GLES20.GL_LINEAR);
		GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER,
				GLES20.GL_LINEAR);
		GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S,
				GLES20.GL_CLAMP_TO_EDGE);
		GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T,
				GLES20.GL_CLAMP_TO_EDGE);

		pos = buf(new float[]{-ax, -ay, ax, -ay, -ax, ay, ax, ay});
		uv = buf(new float[]{0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f});

		st = new SurfaceTexture(tex);
		st.setDefaultBufferSize(srcW, srcH);
		st.setOnFrameAvailableListener(this, handler);
		input = new Surface(st);
		Log.i("MirrorRenderer: src ", srcW, "x", srcH, " -> car ", outW, "x", outH, " scale ", ax,
				",", ay);
	}

	@Override
	public void onFrameAvailable(SurfaceTexture s) {
		if (released) return;
		try {
			st.updateTexImage();
			st.getTransformMatrix(texM);
			GLES20.glViewport(0, 0, outW, outH);
			GLES20.glClearColor(0f, 0f, 0f, 1f);
			GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
			GLES20.glUseProgram(program);
			int aPos = GLES20.glGetAttribLocation(program, "aPos");
			int aTex = GLES20.glGetAttribLocation(program, "aTex");
			GLES20.glEnableVertexAttribArray(aPos);
			GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, pos);
			GLES20.glEnableVertexAttribArray(aTex);
			GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, uv);
			GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexM"), 1, false, texM, 0);
			GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
			GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
			GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
			EGL14.eglSwapBuffers(dpy, eglSurface);
		} catch (Throwable ex) {
			Log.e(ex, "MirrorRenderer draw failed");
		}
	}

	void release() {
		if (released) return;
		released = true;
		handler.post(() -> {
			try {
				if (input != null) input.release();
				if (st != null) st.release();
				if (dpy != EGL14.EGL_NO_DISPLAY) {
					EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
							EGL14.EGL_NO_CONTEXT);
					if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, eglSurface);
					if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
					EGL14.eglReleaseThread();
				}
			} catch (Throwable ex) {
				Log.e(ex, "MirrorRenderer release failed");
			}
			thread.quitSafely();
		});
	}

	private static int shader(int type, String src) {
		int s = GLES20.glCreateShader(type);
		GLES20.glShaderSource(s, src);
		GLES20.glCompileShader(s);
		int[] ok = new int[1];
		GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
		if (ok[0] == 0) throw new RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s));
		return s;
	}

	private static FloatBuffer buf(float[] a) {
		var b = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
		b.put(a).position(0);
		return b;
	}
}
