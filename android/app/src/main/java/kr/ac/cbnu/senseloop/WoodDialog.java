package kr.ac.cbnu.senseloop;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Outline;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Game-style dialog: a cream panel with a wood title bar and up to two buttons.
 * Only the parts that are set are shown. This replaces AlertDialog on player screens.
 */
final class WoodDialog {
    enum Tone { BLUE, CREAM, RED }

    private final Activity activity;
    private final Dialog dialog;
    private final View root;
    private int buttonCount;

    private WoodDialog(Activity activity) {
        this.activity = activity;
        dialog = new Dialog(activity, R.style.Theme_SenseLoop_WoodDialog);
        root = LayoutInflater.from(activity).inflate(R.layout.dialog_wood, null, false);
        dialog.setContentView(root);
        View titleBar = root.findViewById(R.id.dialogTitleBar);
        float radius = 13f * activity.getResources().getDisplayMetrics().density;
        // Round only the top corners, so the bar follows the panel's inner edge.
        titleBar.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight() + Math.round(radius), radius);
            }
        });
        titleBar.setClipToOutline(true);
        root.findViewById(R.id.dialogClose).setOnClickListener(v -> dialog.dismiss());
    }

    static WoodDialog with(Activity activity) {
        return new WoodDialog(activity);
    }

    WoodDialog title(String title) {
        ((TextView) root.findViewById(R.id.dialogTitle)).setText(title);
        return this;
    }

    /** Artwork inside a grade tile. Large art is used for a monster's own card. */
    WoodDialog art(int drawable, int tileBackground, boolean large, String description) {
        FrameLayout frame = root.findViewById(R.id.dialogArt);
        ViewGroup.LayoutParams params = frame.getLayoutParams();
        params.width = params.height = dp(large ? 150 : 96);
        frame.setLayoutParams(params);
        frame.setBackgroundResource(tileBackground);
        ImageView image = root.findViewById(R.id.dialogArtImage);
        image.setImageResource(drawable);
        if (description != null) {
            image.setContentDescription(description);
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        }
        frame.setVisibility(View.VISIBLE);
        return this;
    }

    WoodDialog name(String name) {
        return text(R.id.dialogName, name);
    }

    /** Stars and the grade's label, as on the reward screen. */
    WoodDialog grade(int stars, String label) {
        LinearLayout row = root.findViewById(R.id.dialogStars);
        row.removeAllViews();
        for (int index = 0; index < 3; index++) {
            ImageView star = new ImageView(activity);
            star.setImageResource(index < stars ? R.drawable.ic_star_on : R.drawable.ic_star_off);
            star.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(22), dp(22));
            params.setMarginEnd(dp(2));
            row.addView(star, params);
        }
        ((TextView) root.findViewById(R.id.dialogGradeText)).setText(label);
        root.findViewById(R.id.dialogGrade).setVisibility(View.VISIBLE);
        return this;
    }

    /** One label and value in a dark pit, such as how many are owned. */
    WoodDialog info(String label, String value) {
        ((TextView) root.findViewById(R.id.dialogInfoLabel)).setText(label);
        ((TextView) root.findViewById(R.id.dialogInfoValue)).setText(value);
        root.findViewById(R.id.dialogInfo).setVisibility(View.VISIBLE);
        return this;
    }

    WoodDialog message(String message) {
        return text(R.id.dialogMessage, message);
    }

    WoodDialog note(String note) {
        return text(R.id.dialogNote, note);
    }

    /** Adds a button from left to right. A null action only closes the dialog. */
    WoodDialog button(String label, Tone tone, Runnable action) {
        int style = tone == Tone.RED ? R.style.WoodButton_Red
                : tone == Tone.CREAM ? R.style.WoodButton_Cream : R.style.WoodButton;
        OutlineButton button = new OutlineButton(activity, style);
        button.setText(label);
        button.setOnClickListener(v -> {
            dialog.dismiss();
            if (action != null) action.run();
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(54), 1f);
        if (buttonCount > 0) params.setMarginStart(dp(10));
        ((LinearLayout) root.findViewById(R.id.dialogButtons)).addView(button, params);
        buttonCount++;
        return this;
    }

    /** Use a scrollable stack for a list of locations at the same map point. */
    WoodDialog choice(String label, Runnable select) {
        LinearLayout buttons = root.findViewById(R.id.dialogButtons);
        buttons.setOrientation(LinearLayout.VERTICAL);
        OutlineButton choice = new OutlineButton(activity, R.style.WoodButton_CreamSmall);
        choice.setText(label);
        choice.setMinHeight(dp(52));
        choice.setOnClickListener(v -> {
            dialog.dismiss();
            select.run();
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (buttonCount > 0) params.topMargin = dp(6);
        buttons.addView(choice, params);
        buttonCount++;
        return this;
    }

    void dismiss() {
        dialog.dismiss();
    }

    WoodDialog onDismiss(Runnable action) {
        dialog.setOnDismissListener(ignored -> action.run());
        return this;
    }

    /** Changes the message while the dialog is open, as the cooldown notice does. */
    void setMessage(String message) {
        text(R.id.dialogMessage, message);
    }

    boolean isShowing() {
        return dialog.isShowing();
    }

    WoodDialog show() {
        if (buttonCount == 0) root.findViewById(R.id.dialogButtons).setVisibility(View.GONE);
        if (!activity.isFinishing() && !activity.isDestroyed()) dialog.show();
        return this;
    }

    private WoodDialog text(int id, String value) {
        TextView view = root.findViewById(id);
        view.setText(value);
        view.setVisibility(value == null || value.isEmpty() ? View.GONE : View.VISIBLE);
        return this;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
