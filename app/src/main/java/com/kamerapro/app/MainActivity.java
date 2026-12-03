package com.kamerapro.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.os.Build;
import android.os.Bundle;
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
import androidx.camera.video.MediaStoreOutputOptions;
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
            if (recording != null) return;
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
            if (recording != null) return;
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
            if (sup[0]) {
                pe.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
                ve.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
            }
            if (sup[1]) {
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

        if (!stab) {
            txtInfo.setText("Stabilizer: MATI");
        } else if (sup[0] && sup[1]) {
            txtInfo.setText("Stabilizer: EIS + OIS aktif");
        } else if (sup[0]) {
            txtInfo.setText("Stabilizer: EIS aktif");
        } else if (sup[1]) {
            txtInfo.setText("Stabilizer: OIS aktif");
        } else {
            txtInfo.setText("Stabilizer hardware tidak didukung HP ini");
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
        if (recording != null) return;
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
        String name = stamp();
        if (mode == 0) {
            takePhoto("IMG_" + name, true);
        } else if (mode == 1) {
            startRecording("VID_" + name, false);
        } else {
            String live = "LIVE_" + name;
            startRecording(live, true);
            handler.postDelayed(() -> takePhoto(live, false), 1000);
            handler.postDelayed(this::stopRecording, 3000);
        }
    }

    private void takePhoto(String name, boolean showToast) {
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
                        if (showToast) toast("Foto tersimpan");
                    }

                    @Override
                    public void onError(@NonNull ImageCaptureException e) {
                        toast("Gagal foto: " + e.getMessage());
                    }
                });
    }

    @SuppressLint("MissingPermission")
    private void startRecording(String name, boolean live) {
        if (videoCapture == null) {
            toast("Video tidak tersedia");
            return;
        }
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= 29) {
            cv.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/KameraPro");
        }
        MediaStoreOutputOptions opts = new MediaStoreOutputOptions.Builder(
                getContentResolver(), MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                .setContentValues(cv).build();

        PendingRecording pr = videoCapture.getOutput().prepareRecording(this, opts);
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            pr = pr.withAudioEnabled();
        }

        recording = pr.start(ContextCompat.getMainExecutor(this), ev -> {
            if (ev instanceof VideoRecordEvent.Finalize) {
                VideoRecordEvent.Finalize fin = (VideoRecordEvent.Finalize) ev;
                recording = null;
                btnShutter.setBackgroundResource(R.drawable.bg_shutter);
                if (fin.hasError()) {
                    toast("Gagal rekam (kode " + fin.getError() + ")");
                } else {
                    toast(live ? "Live Photo tersimpan (foto + klip 3 detik)" : "Video tersimpan");
                }
            }
        });
        btnShutter.setBackgroundResource(R.drawable.bg_shutter_rec);
    }

    private void stopRecording() {
        if (recording != null) {
            recording.stop();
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
