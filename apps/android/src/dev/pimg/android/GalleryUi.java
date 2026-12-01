package dev.pimg.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;

final class GalleryUi {
  static final int PAPER = 0xfff7f9f8, INK = 0xff1b2927, MUTED = 0xff536762, TEAL = 0xff156d60;
  static final int DARK = 0xff151b1a, LIGHT = 0xfff3f7f6, MINT = 0xffb5dfd2;

  static int dp(Context context, int value) {
    return Math.round(context.getResources().getDisplayMetrics().density * value);
  }

  static Button textButton(Context context, String text, int color, Runnable action) {
    Button button = new Button(context, null, android.R.attr.borderlessButtonStyle);
    button.setText(text);
    button.setAllCaps(false);
    button.setSingleLine();
    button.setEllipsize(TextUtils.TruncateAt.END);
    button.setTextSize(14);
    button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    button.setTextColor(color);
    button.setMinWidth(0);
    button.setMinimumWidth(0);
    button.setMinHeight(dp(context, 48));
    button.setMinimumHeight(dp(context, 48));
    button.setPadding(dp(context, 10), 0, dp(context, 10), 0);
    button.setOnClickListener(v -> action.run());
    return button;
  }

  static void chip(Button button, int fill, int radius) {
    GradientDrawable background = new GradientDrawable();
    background.setColor(fill);
    background.setCornerRadius(dp(button.getContext(), radius));
    button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3388afa6), background, null));
  }

  static ImageButton icon(LinearLayout parent, int drawable, String label, int color) {
    Context context = parent.getContext();
    ImageButton button = new ImageButton(context);
    TypedValue background = new TypedValue();
    context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, background, true);
    button.setBackgroundResource(background.resourceId);
    button.setImageResource(drawable);
    button.setImageTintList(new ColorStateList(
        new int[][] {new int[] {-android.R.attr.state_enabled}, new int[0]},
        new int[] {(color & 0x00ffffff) | 0x55000000, color}));
    button.setContentDescription(label);
    button.setTooltipText(label);
    int size = dp(context, 48);
    parent.addView(button, new LinearLayout.LayoutParams(size, size));
    return button;
  }
}
