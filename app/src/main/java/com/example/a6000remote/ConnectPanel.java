package com.example.a6000remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import java.util.HashMap;
import java.util.Map;

/** Connection screen on the camera: a large QR on the left and what to do with it on the right. */
public class ConnectPanel extends LinearLayout {
    private final QrView qr;
    private final TextView title;
    private final TextView body;
    private final TextView keys;

    public ConnectPanel(Context context) {
        super(context);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setBackgroundColor(Color.rgb(11, 17, 28));
        setPadding(16, 16, 16, 16);

        qr = new QrView(context);
        addView(qr, new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout col = new LinearLayout(context);
        col.setOrientation(VERTICAL);
        col.setPadding(20, 0, 0, 0);
        title = text(context, 20f, Color.rgb(238, 242, 247), Typeface.DEFAULT_BOLD);
        body = text(context, 16f, Color.rgb(200, 210, 225), Typeface.DEFAULT);
        body.setPadding(0, 12, 0, 12);
        keys = text(context, 14f, Color.rgb(74, 222, 128), Typeface.DEFAULT);
        col.addView(title);
        col.addView(body);
        col.addView(keys);
        addView(col, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }

    private static TextView text(Context c, float size, int color, Typeface tf) {
        TextView v = new TextView(c);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setTypeface(tf);
        return v;
    }

    /** Empty qrText: nothing to scan yet. */
    public void show(String qrText, String titleText, String bodyText, String keysText) {
        qr.setText(qrText);
        title.setText(titleText);
        body.setText(bodyText);
        keys.setText(keysText);
    }

    private static class QrView extends View {
        private final Paint paint = new Paint();
        private String text = "";
        private BitMatrix matrix;

        QrView(Context c) {
            super(c);
        }

        void setText(String t) {
            if (t.equals(text)) return;
            text = t;
            matrix = null;
            if (t.length() > 0) {
                try {
                    Map<EncodeHintType, Object> hints = new HashMap<EncodeHintType, Object>();
                    hints.put(EncodeHintType.MARGIN, 4);
                    matrix = new QRCodeWriter().encode(t, BarcodeFormat.QR_CODE, 0, 0, hints);
                } catch (Throwable e) {
                    Log.w("A6000Remote", "QR: " + e);
                }
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (matrix == null) return;
            // The 640x480 image is stretched to a 16:9 screen, so each pixel is 4/3 as wide as it is tall:
            // modules are drawn taller to look square. Whole pixels keep the edges sharp.
            int n = matrix.getWidth();
            int cellW = Math.max(1, Math.min(getWidth() / n, getHeight() * 3 / 4 / n));
            int cellH = Math.max(1, Math.min(getHeight() / n, Math.round(cellW * 4 / 3f)));
            int x0 = (getWidth() - n * cellW) / 2;
            int y0 = (getHeight() - n * cellH) / 2;
            paint.setColor(Color.WHITE);
            canvas.drawRect(x0, y0, x0 + n * cellW, y0 + n * cellH, paint);
            paint.setColor(Color.BLACK);
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    if (matrix.get(x, y)) {
                        canvas.drawRect(x0 + x * cellW, y0 + y * cellH, x0 + (x + 1) * cellW, y0 + (y + 1) * cellH, paint);
                    }
                }
            }
        }
    }
}
