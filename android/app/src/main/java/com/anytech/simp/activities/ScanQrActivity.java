package com.anytech.simp.activities;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.AttributeSet;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.journeyapps.barcodescanner.CaptureManager;
import com.journeyapps.barcodescanner.DecoratedBarcodeView;
import com.journeyapps.barcodescanner.ViewfinderView;
import com.anytech.simp.R;

/** zxing's CaptureActivity with the SIMP header and a rounded viewfinder. Started through IntentIntegrator. */
public class ScanQrActivity extends AppCompatActivity {

    private CaptureManager capture;
    private DecoratedBarcodeView scanner;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_scan_qr);
        findViewById(R.id.scanQrBackButton).setOnClickListener(view -> finish());

        scanner = findViewById(R.id.zxing_barcode_scanner);
        capture = new CaptureManager(this, scanner);
        capture.initializeFromIntent(getIntent(), savedInstanceState);
        capture.decode();
    }

    @Override
    protected void onResume() {
        super.onResume();
        capture.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        capture.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        capture.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        capture.onSaveInstanceState(outState);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        capture.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    // Volume up and down switch the torch, as in CaptureActivity.
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return scanner.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event);
    }

    /** Dims the camera outside a rounded frame and marks its corners; no laser or result points. */
    public static class Viewfinder extends ViewfinderView {
        private final Paint scrim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint corners = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF frame = new RectF();
        private final RectF oval = new RectF();
        private final float radius, arm;

        public Viewfinder(Context context, AttributeSet attrs) {
            super(context, attrs);
            float dp = context.getResources().getDisplayMetrics().density;
            radius = 24 * dp;
            arm = 40 * dp;
            scrim.setColor(ContextCompat.getColor(context, R.color.scanner_scrim));
            corners.setColor(ContextCompat.getColor(context, R.color.scanner_foreground));
            corners.setStyle(Paint.Style.STROKE);
            corners.setStrokeWidth(3 * dp);
            corners.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        public void onDraw(Canvas canvas) {
            refreshSizes();
            if (framingRect == null) return;
            frame.set(framingRect);

            path.reset();
            path.setFillType(Path.FillType.EVEN_ODD);
            path.addRect(0, 0, getWidth(), getHeight(), Path.Direction.CW);
            path.addRoundRect(frame, radius, radius, Path.Direction.CW);
            canvas.drawPath(path, scrim);

            // The stroke runs just outside the hole, concentric with its corners.
            float inset = corners.getStrokeWidth() / 2;
            frame.inset(-inset, -inset);
            float l = frame.left, t = frame.top, r = frame.right, b = frame.bottom, d = (radius + inset) * 2;
            path.reset();
            path.moveTo(l, t + arm);
            arc(l, t, d, 180);
            path.lineTo(l + arm, t);
            path.moveTo(r - arm, t);
            arc(r - d, t, d, 270);
            path.lineTo(r, t + arm);
            path.moveTo(r, b - arm);
            arc(r - d, b - d, d, 0);
            path.lineTo(r - arm, b);
            path.moveTo(l + arm, b);
            arc(l, b - d, d, 90);
            path.lineTo(l, b - arm);
            canvas.drawPath(path, corners);
        }

        private void arc(float left, float top, float size, float startAngle) {
            oval.set(left, top, left + size, top + size);
            path.arcTo(oval, startAngle, 90);
        }
    }
}
