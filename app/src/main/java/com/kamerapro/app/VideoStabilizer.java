package com.kamerapro.app;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.view.Surface;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Stabilizer software: menganalisis gerakan tiap frame (pass 1), menghaluskan
 * jalur gerakan, lalu merender ulang video dengan koreksi (pass 2).
 * Tidak butuh gyroscope maupun dukungan hardware.
 */
public class VideoStabilizer {

    public interface Progress {
        void onProgress(int percent);
    }

    private interface FrameSink {
        void onFrame(int index, long ptsUs, float[] texMatrix) throws Exception;
    }

    private static final float ZOOM = 1.15f;   // crop untuk ruang koreksi
    private static final int SMALL_W = 320;    // lebar frame analisis
    private static final int RANGE = 16;       // gerak maksimal per frame (px kecil)
    private static final int SIGMA = 10;       // kehalusan (frame)

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private EGLConfig eglConfig;

    private int program, aPos, aTex, uTexMatrix, uZoom, uOffset, oesTex;
    private SurfaceTexture st;
    private Surface decSurface;
    private final Object frameLock = new Object();
    private boolean frameAvail = false;

    private MediaCodec enc;
    private Surface encInput;
    private MediaMuxer muxer;
    private boolean muxerStarted = false;
    private int videoTrack = -1, audioTrack = -1;
    private final MediaCodec.BufferInfo binfo = new MediaCodec.BufferInfo();

    private final FloatBuffer vertBuf = fb(new float[]{-1, -1, 1, -1, -1, 1, 1, 1});
    private final FloatBuffer texBuf = fb(new float[]{0, 0, 1, 0, 0, 1, 1, 1});

    private int vidW, vidH, rotation;
    private long durUs;

    // ------------------------------------------------------------------ utama

    public void process(String in, String out, Progress prog) throws Exception {
        int audioIdx = -1;
        MediaFormat audioFmt = null;
        MediaFormat vf = null;

        MediaExtractor probe = new MediaExtractor();
        try {
            probe.setDataSource(in);
            int vi = -1;
            for (int i = 0; i < probe.getTrackCount(); i++) {
                MediaFormat f = probe.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/") && vi < 0) {
                    vi = i;
                    vf = f;
                } else if (mime.startsWith("audio/") && audioIdx < 0) {
                    audioIdx = i;
                    audioFmt = f;
                }
            }
            if (vi < 0 || vf == null) throw new Exception("Track video tidak ditemukan");
        } finally {
            probe.release();
        }

        vidW = vf.getInteger(MediaFormat.KEY_WIDTH);
        vidH = vf.getInteger(MediaFormat.KEY_HEIGHT);

        MediaMetadataRetriever r = new MediaMetadataRetriever();
        long durMs = 0;
        try {
            r.setDataSource(in);
            String rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            String dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            rotation = rot == null ? 0 : Integer.parseInt(rot);
            durMs = dur == null ? 0 : Long.parseLong(dur);
        } finally {
            r.release();
        }
        durUs = Math.max(1, durMs) * 1000L;

        int fps = 30;
        try {
            fps = vf.getInteger(MediaFormat.KEY_FRAME_RATE);
        } catch (Exception e) {
            try {
                fps = Math.round(vf.getFloat(MediaFormat.KEY_FRAME_RATE));
            } catch (Exception ignored) {
            }
        }
        if (fps < 10 || fps > 120) fps = 30;

        long bytes = new File(in).length();
        int bitrate = (int) Math.max(6000000L, Math.min(40000000L, bytes * 8000L / Math.max(1, durMs)));

        try {
            setupEncoder(bitrate, fps);
            muxer = new MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            muxer.setOrientationHint(rotation);
            if (audioFmt != null) audioTrack = muxer.addTrack(audioFmt);
            setupEgl();
            setupGl();

            // ---------- PASS 1: analisis gerakan ----------
            final int sw = SMALL_W;
            final int sh = Math.max(16, Math.round(SMALL_W * (float) vidH / vidW));
            final int[] fbo = makeFbo(sw, sh);
            final ByteBuffer pix = ByteBuffer.allocateDirect(sw * sh * 4).order(ByteOrder.nativeOrder());
            final byte[] pixArr = new byte[sw * sh * 4];
            final float[] col = new float[sw], row = new float[sh];
            final float[] prevCol = new float[sw], prevRow = new float[sh];
            final List<float[]> motion = new ArrayList<>();
            final Progress pg = prog;

            decodeLoop(in, (idx, pts, m) -> {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
                GLES20.glViewport(0, 0, sw, sh);
                draw(m, 1f, 0f, 0f);
                pix.clear();
                GLES20.glReadPixels(0, 0, sw, sh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pix);
                pix.rewind();
                pix.get(pixArr);

                Arrays.fill(col, 0f);
                Arrays.fill(row, 0f);
                for (int y = 0; y < sh; y++) {
                    for (int x = 0; x < sw; x++) {
                        int o = (y * sw + x) * 4;
                        int lum = ((pixArr[o] & 0xFF) * 77 + (pixArr[o + 1] & 0xFF) * 150
                                + (pixArr[o + 2] & 0xFF) * 29) >> 8;
                        col[x] += lum;
                        row[y] += lum;
                    }
                }
                float mc = 0, mr = 0;
                for (int x = 0; x < sw; x++) {
                    col[x] /= sh;
                    mc += col[x];
                }
                for (int y = 0; y < sh; y++) {
                    row[y] /= sw;
                    mr += row[y];
                }
                mc /= sw;
                mr /= sh;
                for (int x = 0; x < sw; x++) col[x] -= mc;
                for (int y = 0; y < sh; y++) row[y] -= mr;

                float dx = 0f, dy = 0f;
                if (idx > 0) {
                    dx = shift(col, prevCol);
                    dy = shift(row, prevRow);
                }
                motion.add(new float[]{dx, dy});
                System.arraycopy(col, 0, prevCol, 0, sw);
                System.arraycopy(row, 0, prevRow, 0, sh);

                if (pg != null) pg.onProgress((int) Math.min(49, 50L * pts / durUs));
            });
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

            final int n = motion.size();
            if (n == 0) throw new Exception("Tidak ada frame");

            float[] px = new float[n], py = new float[n];
            float ax = 0, ay = 0;
            for (int i = 0; i < n; i++) {
                ax += motion.get(i)[0];
                ay += motion.get(i)[1];
                px[i] = ax;
                py[i] = ay;
            }
            float[] sx = smooth(px, SIGMA);
            float[] sy = smooth(py, SIGMA);
            final float[] ox = new float[n], oy = new float[n];
            float maxOff = 0.5f * (1f - 1f / ZOOM);
            for (int i = 0; i < n; i++) {
                ox[i] = clamp((px[i] - sx[i]) / sw, -maxOff, maxOff);
                oy[i] = clamp((py[i] - sy[i]) / sh, -maxOff, maxOff);
            }

            // ---------- PASS 2: render ulang + encode ----------
            decodeLoop(in, (idx, pts, m) -> {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glViewport(0, 0, vidW, vidH);
                int k = Math.min(idx, n - 1);
                draw(m, ZOOM, ox[k], oy[k]);
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, pts * 1000L);
                EGL14.eglSwapBuffers(eglDisplay, eglSurface);
                drainEncoder(false);
                if (pg != null) pg.onProgress((int) Math.min(99, 50 + 50L * pts / durUs));
            });
            drainEncoder(true);

            // ---------- salin audio ----------
            if (audioIdx >= 0 && muxerStarted) {
                MediaExtractor ae = new MediaExtractor();
                try {
                    ae.setDataSource(in);
                    ae.selectTrack(audioIdx);
                    ByteBuffer buf = ByteBuffer.allocate(512 * 1024);
                    MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
                    while (true) {
                        buf.clear();
                        int sz = ae.readSampleData(buf, 0);
                        if (sz < 0) break;
                        ai.set(0, sz, ae.getSampleTime(), ae.getSampleFlags());
                        muxer.writeSampleData(audioTrack, buf, ai);
                        ae.advance();
                    }
                } finally {
                    ae.release();
                }
            }

            if (!muxerStarted) throw new Exception("Encoder tidak menghasilkan video");
            muxer.stop();
            muxerStarted = false;
            if (prog != null) prog.onProgress(100);
        } finally {
            release();
        }
    }

    // ---------------------------------------------------------------- decoder

    private void decodeLoop(String path, FrameSink sink) throws Exception {
        prepareDecoderSurface();
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try {
            ex.setDataSource(path);
            int vi = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vi = i;
                    break;
                }
            }
            if (vi < 0) throw new Exception("Track video tidak ditemukan");
            ex.selectTrack(vi);
            MediaFormat f = ex.getTrackFormat(vi);
            f.setInteger(MediaFormat.KEY_ROTATION, 0);

            dec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
            dec.configure(f, decSurface, null, 0);
            dec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inEos = false, outEos = false;
            int idx = 0;
            float[] m = new float[16];

            while (!outEos) {
                if (!inEos) {
                    int ii = dec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(ii);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inEos = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = dec.dequeueOutputBuffer(info, 10000);
                if (oi >= 0) {
                    boolean render = info.size > 0;
                    dec.releaseOutputBuffer(oi, render);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true;
                    if (render) {
                        awaitFrame();
                        st.updateTexImage();
                        st.getTransformMatrix(m);
                        sink.onFrame(idx++, info.presentationTimeUs, m);
                    }
                }
            }
        } finally {
            if (dec != null) {
                try {
                    dec.stop();
                } catch (Exception ignored) {
                }
                dec.release();
            }
            ex.release();
        }
    }

    private void prepareDecoderSurface() {
        if (decSurface != null) decSurface.release();
        if (st != null) st.release();
        synchronized (frameLock) {
            frameAvail = false;
        }
        st = new SurfaceTexture(oesTex);
        st.setOnFrameAvailableListener(s -> {
            synchronized (frameLock) {
                frameAvail = true;
                frameLock.notifyAll();
            }
        });
        decSurface = new Surface(st);
    }

    private void awaitFrame() throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        synchronized (frameLock) {
            while (!frameAvail) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new Exception("Timeout menunggu frame");
                frameLock.wait(left);
            }
            frameAvail = false;
        }
    }

    // ---------------------------------------------------------------- encoder

    private void setupEncoder(int bitrate, int fps) throws Exception {
        MediaFormat ef = MediaFormat.createVideoFormat("video/avc", vidW, vidH);
        ef.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        ef.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        ef.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        enc = MediaCodec.createEncoderByType("video/avc");
        enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encInput = enc.createInputSurface();
        enc.start();
    }

    private void drainEncoder(boolean eos) {
        if (eos) enc.signalEndOfInputStream();
        int idle = 0;
        while (true) {
            int oi = enc.dequeueOutputBuffer(binfo, eos ? 10000 : 0);
            if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!eos) break;
                if (++idle > 500) break;
            } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoTrack = muxer.addTrack(enc.getOutputFormat());
                muxer.start();
                muxerStarted = true;
            } else if (oi >= 0) {
                idle = 0;
                ByteBuffer b = enc.getOutputBuffer(oi);
                if ((binfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) binfo.size = 0;
                if (binfo.size > 0 && muxerStarted && b != null) {
                    b.position(binfo.offset);
                    b.limit(binfo.offset + binfo.size);
                    muxer.writeSampleData(videoTrack, b, binfo);
                }
                enc.releaseOutputBuffer(oi, false);
                if ((binfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        }
    }

    // -------------------------------------------------------------------- GL

    private void setupEgl() throws Exception {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) throw new Exception("EGL init gagal");
        int[] attribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] num = new int[1];
        EGL14.eglChooseConfig(eglDisplay, attribs, 0, cfgs, 0, 1, num, 0);
        if (num[0] <= 0) throw new Exception("EGL config tidak ada");
        eglConfig = cfgs[0];
        int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        int[] sAttr = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encInput, sAttr, 0);
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new Exception("EGL makeCurrent gagal");
        }
    }

    private void setupGl() {
        String vs = "uniform mat4 uTexMatrix;\n"
                + "uniform float uZoom;\n"
                + "uniform vec2 uOffset;\n"
                + "attribute vec4 aPosition;\n"
                + "attribute vec4 aTexCoord;\n"
                + "varying vec2 vTex;\n"
                + "void main() {\n"
                + "  gl_Position = aPosition;\n"
                + "  vec2 q = (aTexCoord.xy - 0.5) / uZoom + 0.5 + uOffset;\n"
                + "  vTex = (uTexMatrix * vec4(q, 0.0, 1.0)).xy;\n"
                + "}\n";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "varying vec2 vTex;\n"
                + "uniform samplerExternalOES sTex;\n"
                + "void main() { gl_FragColor = texture2D(sTex, vTex); }\n";
        int v = compile(GLES20.GL_VERTEX_SHADER, vs);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, v);
        GLES20.glAttachShader(program, f);
        GLES20.glLinkProgram(program);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Link shader gagal: " + GLES20.glGetProgramInfoLog(program));
        aPos = GLES20.glGetAttribLocation(program, "aPosition");
        aTex = GLES20.glGetAttribLocation(program, "aTexCoord");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uZoom = GLES20.glGetUniformLocation(program, "uZoom");
        uOffset = GLES20.glGetUniformLocation(program, "uOffset");

        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        oesTex = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Compile shader gagal: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private int[] makeFbo(int w, int h) {
        int[] tex = new int[1];
        int[] fbo = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glGenFramebuffers(1, fbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex[0], 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        return new int[]{fbo[0], tex[0]};
    }

    private void draw(float[] texMatrix, float zoom, float ox, float oy) {
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        GLES20.glUniform1f(uZoom, zoom);
        GLES20.glUniform2f(uOffset, ox, oy);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vertBuf);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    // ------------------------------------------------------------ matematika

    /** Mencari pergeseran s sehingga a[x] ~ b[x - s] (konten bergerak +s). */
    private static float shift(float[] a, float[] b) {
        int n = a.length;
        int r = Math.min(RANGE, n / 4);
        float[] c = new float[2 * r + 1];
        int best = 0;
        for (int s = -r; s <= r; s++) {
            float sum = 0;
            for (int x = r; x < n - r; x++) {
                sum += Math.abs(a[x] - b[x - s]);
            }
            c[s + r] = sum;
            if (c[s + r] < c[best]) best = s + r;
        }
        float off = 0f;
        if (best > 0 && best < 2 * r) {
            float d = c[best - 1] - 2f * c[best] + c[best + 1];
            if (d > 1e-6f) off = 0.5f * (c[best - 1] - c[best + 1]) / d;
        }
        return (best - r) + off;
    }

    private static float[] smooth(float[] p, int sigma) {
        int n = p.length;
        int rad = sigma * 3;
        float[] w = new float[2 * rad + 1];
        for (int i = -rad; i <= rad; i++) {
            w[i + rad] = (float) Math.exp(-(i * (double) i) / (2.0 * sigma * sigma));
        }
        float[] s = new float[n];
        for (int i = 0; i < n; i++) {
            float sum = 0, ws = 0;
            for (int k = -rad; k <= rad; k++) {
                int j = i + k;
                if (j < 0 || j >= n) continue;
                sum += p[j] * w[k + rad];
                ws += w[k + rad];
            }
            s[i] = sum / ws;
        }
        return s;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static FloatBuffer fb(float[] a) {
        FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(a);
        b.position(0);
        return b;
    }

    // --------------------------------------------------------------- bersihkan

    private void release() {
        try {
            if (decSurface != null) decSurface.release();
        } catch (Exception ignored) {
        }
        try {
            if (st != null) st.release();
        } catch (Exception ignored) {
        }
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(eglDisplay);
            }
        } catch (Exception ignored) {
        }
        try {
            if (enc != null) {
                enc.stop();
                enc.release();
            }
        } catch (Exception ignored) {
        }
        try {
            if (encInput != null) encInput.release();
        } catch (Exception ignored) {
        }
        try {
            if (muxer != null) {
                if (muxerStarted) muxer.stop();
                muxer.release();
            }
        } catch (Exception ignored) {
        }
    }
}
