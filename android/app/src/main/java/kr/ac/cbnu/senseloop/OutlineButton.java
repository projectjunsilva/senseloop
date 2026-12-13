package kr.ac.cbnu.senseloop;

import android.content.Context;
import android.graphics.Canvas;
import android.util.AttributeSet;
import android.widget.Button;

/** Button with outlined Jua text. Disabled buttons fall back to flat text. */
public class OutlineButton extends Button {
    private final OutlineText outline;

    public OutlineButton(Context context, AttributeSet attrs) {
        this(context, attrs, android.R.attr.buttonStyle);
    }

    public OutlineButton(Context context, AttributeSet attrs, int defStyleAttr) {
        this(context, attrs, defStyleAttr, 0);
    }

    /** For buttons built in code: styleRes is one of the WoodButton styles. */
    public OutlineButton(Context context, int styleRes) {
        this(context, null, 0, styleRes);
    }

    private OutlineButton(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        outline = new OutlineText(this, context, attrs, defStyleRes);
    }

    @Override protected void onDraw(Canvas canvas) {
        outline.draw(canvas, isEnabled(), super::onDraw);
    }

    @Override public void invalidate() {
        if (outline == null || !outline.isDrawing()) super.invalidate();
    }
}
