package kr.ac.cbnu.senseloop;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.widget.TextView;

/**
 * Draws game-style text: a dark drop shadow, a dark outline, then the fill.
 * TextView only draws one colour per pass, so the view draws itself three times and
 * swaps the paint colour between passes. Invalidation is held while the colour swaps.
 */
final class OutlineText {
    private final TextView view;
    private int outlineColor = 0xFF2B1A10;
    private float outlineWidth;
    private float drop;
    private boolean drawing;

    OutlineText(TextView view, Context context, AttributeSet attrs, int defStyleRes) {
        this.view = view;
        TypedArray values = context.obtainStyledAttributes(attrs, R.styleable.OutlineText, 0, defStyleRes);
        outlineColor = values.getColor(R.styleable.OutlineText_outlineColor, outlineColor);
        outlineWidth = values.getDimension(R.styleable.OutlineText_outlineWidth, 0f);
        drop = values.getDimension(R.styleable.OutlineText_outlineDrop, 0f);
        values.recycle();
    }

    /** True while a pass swaps colours; the host view skips invalidate() then. */
    boolean isDrawing() {
        return drawing;
    }

    /** Disabled buttons use flat text, as in the design's grey button. */
    void draw(Canvas canvas, boolean outlined, Pass superDraw) {
        if (!outlined || outlineWidth <= 0f) {
            superDraw.run(canvas);
            return;
        }
        ColorStateList fill = view.getTextColors();
        Paint paint = view.getPaint();
        Paint.Style style = paint.getStyle();
        float stroke = paint.getStrokeWidth();
        Paint.Join join = paint.getStrokeJoin();
        drawing = true;
        try {
            view.setTextColor(outlineColor);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStyle(Paint.Style.FILL_AND_STROKE);
            paint.setStrokeWidth(outlineWidth * 2f);
            if (drop > 0f) {
                canvas.save();
                canvas.translate(0f, drop);
                superDraw.run(canvas);
                canvas.restore();
            }
            superDraw.run(canvas);
            paint.setStyle(Paint.Style.FILL);
            paint.setStrokeWidth(0f);
            view.setTextColor(fill);
            superDraw.run(canvas);
        } finally {
            paint.setStyle(style);
            paint.setStrokeWidth(stroke);
            paint.setStrokeJoin(join);
            view.setTextColor(fill);
            drawing = false;
        }
    }

    interface Pass {
        void run(Canvas canvas);
    }
}
