package kr.ac.cbnu.senseloop;

import android.content.Context;
import android.graphics.Canvas;
import android.util.AttributeSet;
import android.widget.TextView;

/** TextView with the wood UI's dark outline and drop shadow. */
public class OutlineTextView extends TextView {
    private final OutlineText outline;

    public OutlineTextView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public OutlineTextView(Context context, AttributeSet attrs, int defStyleAttr) {
        this(context, attrs, defStyleAttr, 0);
    }

    /** For views built in code: styleRes is one of the WoodTitle styles. */
    public OutlineTextView(Context context, int styleRes) {
        this(context, null, 0, styleRes);
    }

    private OutlineTextView(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        outline = new OutlineText(this, context, attrs, defStyleRes);
    }

    @Override protected void onDraw(Canvas canvas) {
        outline.draw(canvas, true, super::onDraw);
    }

    @Override public void invalidate() {
        if (outline == null || !outline.isDrawing()) super.invalidate();
    }
}
