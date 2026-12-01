package dev.pimg.android;

import android.graphics.SurfaceTexture;
import android.opengl.*;
import android.os.*;
import android.view.Surface;
import java.io.*;
import java.nio.*;
import org.json.*;

/** One OES frame and one EGL encoder surface; all GL calls stay on the processing thread. */
final class VideoGl implements AutoCloseable {
  EGLDisplay display = EGL14.EGL_NO_DISPLAY;
  EGLContext context = EGL14.EGL_NO_CONTEXT;
  EGLSurface window = EGL14.EGL_NO_SURFACE;
  SurfaceTexture texture;
  Surface decoderSurface;
  HandlerThread callbacks;
  int textureId, program;
  final Object frameLock = new Object();
  long available, consumed, generation;
  boolean closed;
  final float[] transform = new float[16];
  final FloatBuffer vertices = buffer(new float[] {-1, -1, 1, -1, -1, 1, 1, 1});
  final FloatBuffer coordinates = buffer(new float[8]);

  VideoGl(Surface output) throws Exception {
    try {
      display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
      int[] versions = new int[2];
      if (display == EGL14.EGL_NO_DISPLAY
          || !EGL14.eglInitialize(display, versions, 0, versions, 1))
        throw new IOException("无法初始化视频图形上下文");
      int[] attributes = {
        EGL14.EGL_RED_SIZE,
        8,
        EGL14.EGL_GREEN_SIZE,
        8,
        EGL14.EGL_BLUE_SIZE,
        8,
        EGL14.EGL_ALPHA_SIZE,
        8,
        EGL14.EGL_RENDERABLE_TYPE,
        EGL14.EGL_OPENGL_ES2_BIT,
        0x3142,
        1,
        EGL14.EGL_NONE
      };
      EGLConfig[] configs = new EGLConfig[1];
      int[] count = new int[1];
      if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] < 1)
        throw new IOException("没有可录制的EGL配置");
      context =
          EGL14.eglCreateContext(
              display,
              configs[0],
              EGL14.EGL_NO_CONTEXT,
              new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE},
              0);
      window =
          EGL14.eglCreateWindowSurface(display, configs[0], output, new int[] {EGL14.EGL_NONE}, 0);
      if (context == EGL14.EGL_NO_CONTEXT
          || window == EGL14.EGL_NO_SURFACE
          || !EGL14.eglMakeCurrent(display, window, window, context))
        throw new IOException("无法连接视频编码图形表面");
      program =
          link(
              "attribute vec4 position;attribute vec4 uv;uniform mat4 transform;varying vec2"
                  + " coord;void main(){gl_Position=position;coord=(transform*uv).xy;}",
              "#extension GL_OES_EGL_image_external : require\n"
                  + "precision mediump float;varying vec2 coord;uniform samplerExternalOES"
                  + " image;void main(){gl_FragColor=texture2D(image,coord);}");
      callbacks = new HandlerThread("Pimg-video-frames");
      callbacks.start();
      glCheck();
    } catch (Exception e) {
      try {
        close();
      } catch (RuntimeException cleanup) {
        e.addSuppressed(cleanup);
      }
      throw e;
    }
  }

  void beginSource() throws IOException {
    closeSource();
    long epoch;
    synchronized (frameLock) {
      generation++;
      epoch = generation;
      available = consumed = 0;
    }
    int[] ids = new int[1];
    GLES20.glGenTextures(1, ids, 0);
    textureId = ids[0];
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
    GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
    GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
    GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
    GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    texture = new SurfaceTexture(textureId);
    decoderSurface = new Surface(texture);
    texture.setOnFrameAvailableListener(
        t -> {
          synchronized (frameLock) {
            if (epoch == generation && !closed) {
              available++;
              frameLock.notifyAll();
            }
          }
        },
        new Handler(callbacks.getLooper()));
    glCheck();
  }

  static FloatBuffer buffer(float[] values) {
    FloatBuffer b =
        ByteBuffer.allocateDirect(values.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    b.put(values).position(0);
    return b;
  }

  static int shader(int type, String source) throws IOException {
    int id = GLES20.glCreateShader(type);
    GLES20.glShaderSource(id, source);
    GLES20.glCompileShader(id);
    int[] result = new int[1];
    GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, result, 0);
    if (result[0] == 0) {
      String error = GLES20.glGetShaderInfoLog(id);
      GLES20.glDeleteShader(id);
      throw new IOException("视频着色器失败：" + error);
    }
    return id;
  }

  static int link(String vertex, String fragment) throws IOException {
    int v = 0, f = 0, p = 0;
    try {
      v = shader(GLES20.GL_VERTEX_SHADER, vertex);
      f = shader(GLES20.GL_FRAGMENT_SHADER, fragment);
      p = GLES20.glCreateProgram();
      GLES20.glAttachShader(p, v);
      GLES20.glAttachShader(p, f);
      GLES20.glLinkProgram(p);
      int[] result = new int[1];
      GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, result, 0);
      if (result[0] == 0) throw new IOException("视频着色器连接失败：" + GLES20.glGetProgramInfoLog(p));
      return p;
    } catch (IOException e) {
      if (p != 0) GLES20.glDeleteProgram(p);
      throw e;
    } finally {
      if (v != 0) GLES20.glDeleteShader(v);
      if (f != 0) GLES20.glDeleteShader(f);
    }
  }

  void receive() throws Exception {
    long end = SystemClock.elapsedRealtime() + 10000;
    synchronized (frameLock) {
      while (available == consumed && !closed) {
        AudioEngine.interrupted();
        long remain = end - SystemClock.elapsedRealtime();
        if (remain <= 0) throw new IOException("视频解码画面10秒未到达，保留原件");
        frameLock.wait(Math.min(100, remain));
      }
      if (closed) throw new InterruptedIOException("视频表面已关闭");
      consumed = available;
    }
    texture.updateTexImage();
    texture.getTransformMatrix(transform);
    glCheck();
  }

  void draw(VideoInfo.Info info, JSONObject clip, int width, int height, long ptsUs)
      throws Exception {
    AudioEngine.interrupted();
    float x = (float) clip.getInt("x") / info.displayWidth(),
        y = (float) clip.getInt("y") / info.displayHeight(),
        w = (float) clip.getInt("width") / info.displayWidth(),
        h = (float) clip.getInt("height") / info.displayHeight();
    float[] oriented = {x, y + h, x + w, y + h, x, y, x + w, y};
    float[] uv = new float[8];
    for (int i = 0; i < 4; i++) {
      float a = oriented[i * 2], b = oriented[i * 2 + 1], rawX, rawY;
      switch (info.rotation()) {
        case 90 -> {
          rawX = b;
          rawY = 1 - a;
        }
        case 180 -> {
          rawX = 1 - a;
          rawY = 1 - b;
        }
        case 270 -> {
          rawX = 1 - b;
          rawY = a;
        }
        default -> {
          rawX = a;
          rawY = b;
        }
      }
      uv[i * 2] = rawX;
      uv[i * 2 + 1] = 1 - rawY;
    }
    coordinates.clear();
    coordinates.put(uv).position(0);
    GLES20.glViewport(0, 0, width, height);
    GLES20.glClearColor(0, 0, 0, 1);
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    double scale =
        Math.min((double) width / clip.getInt("width"), (double) height / clip.getInt("height"));
    int fittedW = Math.max(1, (int) Math.round(clip.getInt("width") * scale)),
        fittedH = Math.max(1, (int) Math.round(clip.getInt("height") * scale));
    GLES20.glViewport((width - fittedW) / 2, (height - fittedH) / 2, fittedW, fittedH);
    GLES20.glUseProgram(program);
    int pos = GLES20.glGetAttribLocation(program, "position"),
        tex = GLES20.glGetAttribLocation(program, "uv");
    GLES20.glEnableVertexAttribArray(pos);
    GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, vertices);
    GLES20.glEnableVertexAttribArray(tex);
    GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, coordinates);
    GLES20.glUniformMatrix4fv(
        GLES20.glGetUniformLocation(program, "transform"), 1, false, transform, 0);
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
    GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "image"), 0);
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    GLES20.glDisableVertexAttribArray(pos);
    GLES20.glDisableVertexAttribArray(tex);
    glCheck();
    if (!EGLExt.eglPresentationTimeANDROID(display, window, Math.multiplyExact(ptsUs, 1000))
        || !EGL14.eglSwapBuffers(display, window)) throw new IOException("视频编码画面提交失败");
  }

  static void glCheck() throws IOException {
    int error = GLES20.glGetError();
    if (error != GLES20.GL_NO_ERROR) throw new IOException("视频图形错误0x" + Integer.toHexString(error));
  }

  static RuntimeException cleanup(RuntimeException failure, Runnable action) {
    try {
      action.run();
    } catch (RuntimeException next) {
      if (failure == null) failure = next;
      else failure.addSuppressed(next);
    }
    return failure;
  }

  void closeSource() {
    SurfaceTexture oldTexture = texture;
    Surface oldSurface = decoderSurface;
    int oldId = textureId;
    texture = null;
    decoderSurface = null;
    textureId = 0;
    RuntimeException failure = null;
    if (oldTexture != null)
      failure = cleanup(failure, () -> oldTexture.setOnFrameAvailableListener(null));
    if (oldSurface != null) failure = cleanup(failure, oldSurface::release);
    if (oldTexture != null) failure = cleanup(failure, oldTexture::release);
    if (oldId != 0)
      failure = cleanup(failure, () -> GLES20.glDeleteTextures(1, new int[] {oldId}, 0));
    if (failure != null) throw failure;
  }

  @Override
  public void close() {
    synchronized (frameLock) {
      closed = true;
      frameLock.notifyAll();
    }
    RuntimeException failure = null;
    if (display != EGL14.EGL_NO_DISPLAY
        && context != EGL14.EGL_NO_CONTEXT
        && window != EGL14.EGL_NO_SURFACE)
      failure = cleanup(failure, () -> EGL14.eglMakeCurrent(display, window, window, context));
    failure = cleanup(failure, this::closeSource);
    if (program != 0) {
      int oldProgram = program;
      program = 0;
      failure = cleanup(failure, () -> GLES20.glDeleteProgram(oldProgram));
    }
    if (display != EGL14.EGL_NO_DISPLAY) {
      failure =
          cleanup(
              failure,
              () ->
                  EGL14.eglMakeCurrent(
                      display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT));
      if (window != EGL14.EGL_NO_SURFACE)
        failure = cleanup(failure, () -> EGL14.eglDestroySurface(display, window));
      if (context != EGL14.EGL_NO_CONTEXT)
        failure = cleanup(failure, () -> EGL14.eglDestroyContext(display, context));
      failure = cleanup(failure, () -> EGL14.eglReleaseThread());
      failure = cleanup(failure, () -> EGL14.eglTerminate(display));
      display = EGL14.EGL_NO_DISPLAY;
      context = EGL14.EGL_NO_CONTEXT;
      window = EGL14.EGL_NO_SURFACE;
    }
    if (callbacks != null) {
      HandlerThread old = callbacks;
      callbacks = null;
      failure = cleanup(failure, old::quitSafely);
      try {
        old.join(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (failure != null) throw failure;
  }
}
