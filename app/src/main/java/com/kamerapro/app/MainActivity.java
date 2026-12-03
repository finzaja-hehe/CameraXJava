package com.kamerapro.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.Preview;
import androidx.camera.core.ZoomState;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private PreviewView previewView;
    private TextView btnFlash, btnStab, btnGrid, btnTimer, btnFlip;
    private TextView txtInfo, txtCenter;
    private TextView modeFoto, modeVideo, modeLive;
    private Button btnShutter;
    private GridView grid;

    private ProcessCameraProvider provider;
    private Camera camera;
    private ImageCapture imageCapture;
    private VideoCapture<Recorder> videoCapture;
    private Recording recording;

    private int lens = CameraSelector.LENS_FACING_BACK;
    private int mode = 0; // 0 = foto, 1 = video, 2 = live
    private int flashMode = ImageCapture.FLASH_MODE_OFF;
    private boolean stab = true;
    private boolean supEis = false, supOis = false;
    private boolean softStab = false;
    private boolean busy = false;
    private int timerSec = 0;
    private boolean counting = false;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final ActivityResultLauncher<String[]> permLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), res -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED) {
                    startCamera();
                } else {
                    toast("Izin kamera diperlukan");
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        previewView = findViewById(R.id.previewView);
        btnFlash = findViewById(R.id.btnFlash);
        btnStab = findViewById(R.id.btnStab);
        btnGrid = findViewById(R.id.btnGrid);
        btnTimer = findViewById(R.id.btnTimer);
        btnFlip = findViewById(R.id.btnFlip);
        txtInfo = findViewById(R.id.txtInfo);
        txtCenter = findViewById(R.id.txtCenter);
        modeFoto = findViewById(R.id.modeFoto);
        modeVideo = findViewById(R.id.modeVideo);
        modeLive = findViewById(R.id.modeLive);
        btnShutter = findViewById(R.id.btnShutter);

        grid = new GridView(this);
        grid.setVisibility(View.GONE);
        ((FrameLayout) findViewById(R.id.root)).addView(grid, 1,
                new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));

        btnFlash.setOnClickListener(v -> {
            if (flashMode == ImageCapture.FLASH_MODE_OFF) {
                flashMode = ImageCapture.FLASH_MODE_AUTO;
                btnFlash.setText("FLASH AUTO");
            } else if (flashMode == ImageCapture.FLASH_MODE_AUTO) {
                flashMode = ImageCapture.FLASH_MODE_ON;
                btnFlash.setText("FLASH ON");
            } else {
                flashMode = ImageCapture.FLASH_MODE_OFF;
                btnFlash.setText("FLASH OFF");
            }
            applyFlash();
        });

        btnStab.setOnClickListener(v -> {
            if (recording != null || busy) return;
            stab = !stab;
            btnStab.setText(stab ? "STAB ON" : "STAB OFF");
            bindCamera();
        });

        btnGrid.setOnClickListener(v -> {
            boolean show = grid.getVisibility() != View.VISIBLE;
            grid.setVisibility(show ? View.VISIBLE : View.GONE);
            btnGrid.setText(show ? "GRID ON" : "GRID OFF");
        });

        btnTimer.setOnClickListener(v -> {
            timerSec = timerSec == 0 ? 3 : (timerSec == 3 ? 10 : 0);
            btnTimer.setText("TIMER " + timerSec);
        });

        btnFlip.setOnClickListener(v -> {
            if (recording != null || busy) return;
            lens = lens == CameraSelector.LENS_FACING_BACK
                    ? CameraSelector.LENS_FACING_FRONT
                    : CameraSelector.LENS_FACING_BACK;
            bindCamera();
        });

        modeFoto.setOnClickListener(v -> setMode(0));
        modeVideo.setOnClickListener(v -> setMode(1));
        modeLive.setOnClickListener(v -> setMode(2));
        btnShutter.setOnClickListener(v -> onShutter());

        setMode(0);
        setupTouch();

        List<String> need = new ArrayList<>();
        need.add(Manifest.permission.CAMERA);
        need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT <= 28) {
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        permLauncher.launch(need.toArray(new String[0]));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
    }

    // ---------------------------------------------------------------- kamera

    private void startCamera() {
        final ListenableFuture<ProcessCameraProvider> f = ProcessCameraProvider.getInstance(this);
        f.addListener(() -> {
            try {
                provider = f.get();
                bindCamera();
            } catch (Exception e) {
                toast("Gagal membuka kamera: " + e.getMessage());
            }
        }, ContextCompat.getMainExecutor(this));
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void bindCamera() {
        if (provider == null) return;
        provider.unbindAll();

        boolean[] sup = stabSupport(); // [eis, ois]
        supEis = sup[0];
        supOis = sup[1];
        softStab = stab && !supEis;

        Preview.Builder pb = new Preview.Builder();
        ImageCapture.Builder ib = new ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setFlashMode(flashMode);
        Recorder recorder = new Recorder.Builder()
                .setQualitySelector(QualitySelector.fromOrderedList(
                        Arrays.asList(Quality.FHD, Quality.HD, Quality.SD),
                        FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
                .build();
        VideoCapture.Builder<Recorder> vb = new VideoCapture.Builder<>(recorder);

        if (stab) {
            Camera2Interop.Extender<Preview> pe = new Camera2Interop.Extender<>(pb);
            Camera2Interop.Extender<VideoCapture<Recorder>> ve = new Camera2Interop.Extender<>(vb);
            if (supEis) {
                pe.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
                ve.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
            }
            if (supOis) {
                pe.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
                ve.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
            }
        }

        Preview preview = pb.build();
        preview.setSurfaceProvider(previewView.getSurfaceProvider());
        imageCapture = ib.build();
        videoCapture = vb.build();

        CameraSelector selector = new CameraSelector.Builder().requireLensFacing(lens).build();

        try {
            camera = provider.bindToLifecycle(this, selector, preview, imageCapture, videoCapture);
        } catch (Exception e) {
            provider.unbindAll();
            try {
                if (mode == 0) {
                    camera = provider.bindToLifecycle(this, selector, preview, imageCapture);
                    videoCapture = null;
                } else {
                    camera = provider.bindToLifecycle(this, selector, preview, videoCapture);
                    imageCapture = null;
                }
                toast("HP tidak bisa foto + video bersamaan, mode disesuaikan");
            } catch (Exception e2) {
                toast("Kamera tidak bisa dibuka: " + e2.getMessage());
                return;
            }
        }

        applyFlash();
        updateInfo();
    }

    private void updateInfo() {
        if (busy) return;
        if (!stab) {
            txtInfo.setText("Stabilizer: MATI");
        } else if (supEis) {
            txtInfo.setText(supOis ? "Stabilizer: EIS + OIS aktif" : "Stabilizer: EIS aktif");
        } else {
            txtInfo.setText("Stabilizer software aktif (diproses setelah rekam)");
        }
    }

    private boolean[] stabSupport() {
        boolean eis = false, ois = false;
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            int want = lens == CameraSelector.LENS_FACING_BACK
                    ? CameraCharacteristics.LENS_FACING_BACK
                    : CameraCharacteristics.LENS_FACING_FRONT;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != want) continue;

                int[] v = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
                if (v != null) {
                    for (int m : v) {
                        if (m == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) eis = true;
                    }
                }
                int[] o = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
                if (o != null) {
                    for (int m : o) {
                        if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) ois = true;
                    }
                }
                break;
            }
        } catch (Exception ignored) {
        }
        return new boolean[]{eis, ois};
    }

    private void applyFlash() {
        if (imageCapture != null) imageCapture.setFlashMode(flashMode);
        if (camera != null && camera.getCameraInfo().hasFlashUnit()) {
            camera.getCameraControl().enableTorch(mode == 1 && flashMode == ImageCapture.FLASH_MODE_ON);
        }
    }

    // ------------------------------------------------------------------ mode

    private void setMode(int m) {
        if (recording != null || busy) return;
        mode = m;
        modeFoto.setTextColor(m == 0 ? 0xFFFFD54F : 0xFFFFFFFF);
        modeVideo.setTextColor(m == 1 ? 0xFFFFD54F : 0xFFFFFFFF);
        modeLive.setTextColor(m == 2 ? 0xFFFFD54F : 0xFFFFFFFF);
        if (provider != null && (imageCapture == null || videoCapture == null)) {
            bindCamera();
        } else {
            applyFlash();
        }
    }

    // ---------------------------------------------------------------- shutter

    private void onShutter() {
        if (recording != null) {
            stopRecording();
            return;
        }
        if (busy) {
            toast("Masih memproses, tunggu sebentar");
            return;
        }
        if (counting) return;
        if (timerSec > 0) {
            counting = true;
            countdown(timerSec);
        } else {
            doCapture();
        }
    }

    private void countdown(int s) {
        if (s == 0) {
            txtCenter.setText("");
            counting = false;
            doCapture();
            return;
        }
        txtCenter.setText(String.valueOf(s));
        handler.postDelayed(() -> countdown(s - 1), 1000);
    }

    private void doCapture() {
        String stamp = stamp();
        if (mode == 0) {
            takePhoto("IMG_" + stamp);
        } else if (mode == 1) {
            startRecording("VID_" + stamp, false);
        } else {
            if (startRecording("LIVE_" + stamp, true)) {
                toast("Merekam Live Photo, tahan HP 3 detik...");
                handler.postDelayed(this::stopRecording, 3200);
            }
        }
    }

    private void takePhoto(String name) {
        if (imageCapture == null) {
            toast("Foto tidak tersedia");
            return;
        }
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        if (Build.VERSION.SDK_INT >= 29) {
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/KameraPro");
        }
        ImageCapture.Metadata md = new ImageCapture.Metadata();
        md.setReversedHorizontal(lens == CameraSelector.LENS_FACING_FRONT);

        ImageCapture.OutputFileOptions opts = new ImageCapture.OutputFileOptions.Builder(
                getContentResolver(),
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                cv).setMetadata(md).build();

        imageCapture.takePicture(opts, ContextCompat.getMainExecutor(this),
                new ImageCapture.OnImageSavedCallback() {
                    @Override
                    public void onImageSaved(@NonNull ImageCapture.OutputFileResults r) {
                        toast("Foto tersimpan");
                    }

                    @Override
                    public void onError(@NonNull ImageCaptureException e) {
                        toast("Gagal foto: " + e.getMessage());
                    }
                });
    }

    // ------------------------------------------------------------ rekam video

    @SuppressLint("MissingPermission")
    private boolean startRecording(String name, boolean live) {
        if (videoCapture == null) {
            toast("Video tidak tersedia");
            return false;
        }
        final File f = new File(getCacheDir(), name + ".mp4");
        FileOutputOptions opts = new FileOutputOptions.Builder(f).build();

        PendingRecording pr = videoCapture.getOutput().prepareRecording(this, opts);
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            pr = pr.withAudioEnabled();
        }

        final boolean soft = softStab && !live;
        recording = pr.start(ContextCompat.getMainExecutor(this), ev -> {
            if (ev instanceof VideoRecordEvent.Finalize) {
                VideoRecordEvent.Finalize fin = (VideoRecordEvent.Finalize) ev;
                recording = null;
                btnShutter.setBackgroundResource(R.drawable.bg_shutter);
                if (fin.hasError() && (!f.exists() || f.length() == 0)) {
                    toast("Gagal rekam (kode " + fin.getError() + ")");
                    f.delete();
                    return;
                }
                if (live) {
                    finishLive(f, name);
                } else {
                    finishVideo(f, name, soft);
                }
            }
        });
        btnShutter.setBackgroundResource(R.drawable.bg_shutter_rec);
        return true;
    }

    private void stopRecording() {
        if (recording != null) {
            recording.stop();
        }
    }

    private void finishVideo(File raw, String name, boolean soft) {
        busy = true;
        if (soft) txtInfo.setText("Menstabilkan video... 0%");
        new Thread(() -> {
            File result = raw;
            String label = name;
            String note = "Video tersimpan";
            File stabFile = new File(getCacheDir(), name + "_stab.mp4");
            if (soft) {
                try {
                    new VideoStabilizer().process(raw.getAbsolutePath(), stabFile.getAbsolutePath(),
                            p -> runOnUiThread(() -> txtInfo.setText("Menstabilkan video... " + p + "%")));
                    result = stabFile;
                    label = name + "_STAB";
                    note = "Video stabil tersimpan";
                } catch (Throwable t) {
                    note = "Stabilizer gagal (" + t.getClass().getSimpleName() + ": "
                            + t.getMessage() + "), video asli disimpan";
                }
            }
            boolean ok = saveToGallery(result, label, "video/mp4", true);
            raw.delete();
            stabFile.delete();
            final String msg = ok ? note : "Gagal menyimpan video";
            runOnUiThread(() -> {
                busy = false;
                updateInfo();
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            });
        }).start();
    }

    // -------------------------------------------------------------- live photo

    private void finishLive(File raw, String name) {
        busy = true;
        txtInfo.setText("Menyimpan Live Photo...");
        new Thread(() -> {
            String msg;
            File jpg = new File(getCacheDir(), name + ".jpg");
            File mp = new File(getCacheDir(), name + "_mp.jpg");
            try {
                long keyUs = 500000L;
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                r.setDataSource(raw.getAbsolutePath());
                Bitmap frame = r.getFrameAtTime(keyUs, MediaMetadataRetriever.OPTION_CLOSEST);
                r.release();
                if (frame == null) throw new IOException("Frame tidak terbaca");
                Bitmap bmp = frame.copy(Bitmap.Config.ARGB_8888, true);
                frame.recycle();
                drawLiveBadge(bmp);
                try (FileOutputStream fo = new FileOutputStream(jpg)) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, fo);
                }
                bmp.recycle();
                MotionPhoto.build(jpg, raw, keyUs, mp);

                String id = name.replace("LIVE_", "");
                boolean okPhoto = saveToGallery(mp, "MVIMG_" + id, "image/jpeg", false);
                boolean okClip = saveToGallery(raw, "LIVECLIP_" + id, "video/mp4", true);
                if (okPhoto && okClip) {
                    msg = "Live Photo + klip MP4 tersimpan";
                } else if (okPhoto) {
                    msg = "Live Photo tersimpan, klip MP4 gagal";
                } else {
                    msg = "Gagal menyimpan Live Photo";
                }
            } catch (Exception e) {
                msg = "Live Photo gagal: " + e.getMessage();
            }
            raw.delete();
            jpg.delete();
            mp.delete();
            final String m = msg;
            runOnUiThread(() -> {
                busy = false;
                updateInfo();
                Toast.makeText(this, m, Toast.LENGTH_LONG).show();
            });
        }).start();
    }

    private void drawLiveBadge(Bitmap bmp) {
        Canvas c = new Canvas(bmp);
        float u = bmp.getWidth() / 360f;
        float left = 14 * u, top = 14 * u;
        float h = 30 * u, pw = 84 * u;

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0x99000000);
        p.setStyle(Paint.Style.FILL);
        c.drawRoundRect(left, top, left + pw, top + h, h / 2, h / 2, p);

        float cx = left + 16 * u, cy = top + h / 2;
        p.setColor(0xFFFFFFFF);
        c.drawCircle(cx, cy, 3.5f * u, p);

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.6f * u);
        c.drawCircle(cx, cy, 7 * u, p);
        p.setPathEffect(new DashPathEffect(new float[]{2 * u, 2 * u}, 0));
        c.drawCircle(cx, cy, 11 * u, p);
        p.setPathEffect(null);

        p.setStyle(Paint.Style.FILL);
        p.setTextSize(14 * u);
        p.setFakeBoldText(true);
        c.drawText("LIVE", left + 32 * u, cy + 5 * u, p);
    }

    // ------------------------------------------------------------ simpan galeri

    private boolean saveToGallery(File src, String name, String mime, boolean video) {
        try {
            String ext = video ? ".mp4" : ".jpg";
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name + ext);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            if (Build.VERSION.SDK_INT >= 29) {
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        video ? "Movies/KameraPro" : "Pictures/KameraPro");
                cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES), "KameraPro");
                dir.mkdirs();
                cv.put(MediaStore.MediaColumns.DATA, new File(dir, name + ext).getAbsolutePath());
            }
            Uri base = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            Uri uri = getContentResolver().insert(base, cv);
            if (uri == null) return false;
            try (OutputStream os = getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(src)) {
                if (os == null) return false;
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ----------------------------------------------------------- zoom & fokus

    @SuppressLint("ClickableViewAccessibility")
    private void setupTouch() {
        ScaleGestureDetector sd = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        if (camera == null) return true;
                        ZoomState zs = camera.getCameraInfo().getZoomState().getValue();
                        if (zs == null) return true;
                        float r = zs.getZoomRatio() * d.getScaleFactor();
                        r = Math.max(zs.getMinZoomRatio(), Math.min(zs.getMaxZoomRatio(), r));
                        camera.getCameraControl().setZoomRatio(r);
                        return true;
                    }
                });

        GestureDetector gd = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapUp(MotionEvent e) {
                        if (camera != null) {
                            MeteringPoint p = previewView.getMeteringPointFactory()
                                    .createPoint(e.getX(), e.getY());
                            camera.getCameraControl().startFocusAndMetering(
                                    new FocusMeteringAction.Builder(p).build());
                        }
                        return true;
                    }
                });

        previewView.setOnTouchListener((v, ev) -> {
            sd.onTouchEvent(ev);
            gd.onTouchEvent(ev);
            return true;
        });
    }

    // ----------------------------------------------------------------- util

    private String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    static class GridView extends View {
        private final Paint p = new Paint();

        GridView(Context c) {
            super(c);
            p.setColor(0x88FFFFFF);
            p.setStrokeWidth(2f);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            c.drawLine(w / 3, 0, w / 3, h, p);
            c.drawLine(2 * w / 3, 0, 2 * w / 3, h, p);
            c.drawLine(0, h / 3, w, h / 3, p);
            c.drawLine(0, 2 * h / 3, w, 2 * h / 3, p);
        }
    }
}
