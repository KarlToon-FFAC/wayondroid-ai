package ai.agentos.console;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Consumer;

final class SessionHistorySheet {
    private static final int AZURE = 0xff1852c7;
    private static final int NAVY = 0xff101e38;
    private static final int MUTED = 0xff536783;
    private static final int PALE = 0xffeaf1ff;
    private static final int LINE = 0xffdfe9fb;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    private final Activity context;
    private final boolean english;
    private final Consumer<String> select;
    private final Dialog dialog;
    private final LinearLayout sheet;
    private final LinearLayout list;
    private final ScrollView scroll;
    private final Button refresh;
    private final TextView notice;
    private SessionCatalog displayed;
    private boolean controlsEnabled;

    SessionHistorySheet(Activity context, boolean english, Runnable reload, Consumer<String> select, Runnable onDismiss) {
        this.context = context;
        this.english = english;
        this.select = select;
        dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnDismissListener(closed -> onDismiss.run());

        sheet = column();
        GradientDrawable surface = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {0xffedf4ff, Color.WHITE, Color.WHITE});
        int radius = dp(28);
        surface.setCornerRadii(new float[] {radius, radius, radius, radius, 0, 0, 0, 0});
        sheet.setBackground(surface);
        sheet.setPadding(dp(16), dp(14), dp(16), dp(16));
        if (Build.VERSION.SDK_INT >= 28) sheet.setAccessibilityPaneTitle(local("会话列表", "Conversations"));

        LinearLayout header = row();
        TextView heading = text(local("会话列表", "Conversations"), 24, NAVY, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        refresh = button(local("刷新", "Refresh"), PALE, AZURE);
        refresh.setOnClickListener(view -> reload.run());
        LinearLayout.LayoutParams refreshSize = new LinearLayout.LayoutParams(-2, dp(44));
        refreshSize.rightMargin = dp(7);
        header.addView(refresh, refreshSize);
        Button close = button("×", PALE, NAVY);
        close.setTextSize(23);
        close.setContentDescription(local("关闭会话列表", "Close conversation history"));
        close.setOnClickListener(view -> dismiss());
        header.addView(close, new LinearLayout.LayoutParams(dp(44), dp(44)));
        sheet.addView(header, new LinearLayout.LayoutParams(-1, -2));

        notice = text("", 12, MUTED, false);
        notice.setPadding(dp(2), dp(6), dp(2), dp(5));
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.addView(notice, new LinearLayout.LayoutParams(-1, -2));

        scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        list = column();
        list.setPadding(0, dp(6), 0, dp(4));
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
        sheet.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        dialog.setContentView(sheet);
    }

    void show() {
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.30f);
        window.setWindowAnimations(0);
        dialog.show();
        int available = context.getResources().getDisplayMetrics().heightPixels;
        window.setLayout(-1, Math.min(dp(580), available * 3 / 4));
        if (ValueAnimator.areAnimatorsEnabled()) {
            sheet.setTranslationY(dp(24));
            sheet.setAlpha(0);
            sheet.animate().translationY(0).alpha(1).setDuration(200)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    void dismiss() { dialog.dismiss(); }

    void update(SessionCatalog catalog, boolean enabled, String feedback) {
        refresh.setEnabled(enabled);
        if (!notice.getText().toString().equals(feedback)) notice.setText(feedback);
        notice.setVisibility(feedback.isEmpty() ? View.GONE : View.VISIBLE);
        if (catalog.equals(displayed) && enabled == controlsEnabled) return;
        boolean sameSessions = displayed != null && catalog.sessions.equals(displayed.sessions)
                && catalog.current.equals(displayed.current);
        controlsEnabled = enabled;
        displayed = catalog;
        if (sameSessions) {
            for (int index = 0; index < catalog.sessions.size(); index++) {
                View row = list.getChildAt(index);
                if (row != null) row.setEnabled(enabled && !catalog.sessions.get(index).id.equals(catalog.current));
            }
            return;
        }
        int previousOffset = scroll.getScrollY();
        list.removeAllViews();
        if (catalog.sessions.isEmpty()) {
            TextView empty = text(local("没有可显示的会话", "No conversations to show"), 16, MUTED, true);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(46), 0, dp(22));
            list.addView(empty, new LinearLayout.LayoutParams(-1, -2));
        } else {
            for (SessionCatalog.Session session : catalog.sessions) {
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
                params.bottomMargin = dp(8);
                list.addView(sessionRow(session, session.id.equals(catalog.current)), params);
            }
        }
        if (previousOffset > 0) scroll.post(() -> scroll.scrollTo(0, previousOffset));
    }

    private View sessionRow(SessionCatalog.Session session, boolean current) {
        LinearLayout row = row();
        row.setMinimumHeight(dp(66));
        row.setPadding(dp(12), dp(10), dp(10), dp(10));
        GradientDrawable card = rounded(current ? PALE : Color.WHITE, 16);
        card.setStroke(dp(1), current ? 0xffbcd5ff : LINE);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x301852c7), card, null));

        String title = session.title.isEmpty() ? local("未命名会话", "Untitled conversation") : session.title;
        String date = dateLabel(session.updatedAt);
        LinearLayout details = column();
        details.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView name = text(title, 15, NAVY, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        details.addView(name, new LinearLayout.LayoutParams(-1, -2));
        TextView timestamp = text(date, 12, MUTED, false);
        if (!date.isEmpty()) {
            timestamp.setPadding(0, dp(3), 0, 0);
            details.addView(timestamp);
        }
        row.addView(details, new LinearLayout.LayoutParams(0, -2, 1));

        if (current) {
            TextView selected = text(local("当前", "Current"), 12, AZURE, true);
            selected.setBackground(rounded(Color.WHITE, 12));
            selected.setPadding(dp(8), dp(4), dp(8), dp(4));
            selected.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(selected);
        } else {
            TextView arrow = text("›", 21, AZURE, false);
            arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            arrow.setPadding(dp(8), 0, dp(2), 0);
            row.addView(arrow);
            row.setOnClickListener(view -> select.accept(session.id));
            row.setEnabled(controlsEnabled);
        }
        row.setFocusable(true);
        row.setContentDescription(title + (date.isEmpty() ? "" : " · " + date)
                + (current ? local(" · 当前会话", " · Current conversation") : ""));
        return row;
    }

    private String dateLabel(long milliseconds) {
        if (milliseconds == 0) return "";
        ZonedDateTime time = Instant.ofEpochMilli(milliseconds).atZone(SHANGHAI);
        LocalDate today = LocalDate.now(SHANGHAI);
        if (time.toLocalDate().equals(today)) return local("今天 ", "Today ") + HOUR.format(time);
        if (time.toLocalDate().equals(today.minusDays(1))) return local("昨天 ", "Yesterday ") + HOUR.format(time);
        boolean thisYear = time.getYear() == today.getYear();
        String pattern = english ? (thisYear ? "MMM d, HH:mm" : "MMM d, uuuu HH:mm")
                : (thisYear ? "M月d日 HH:mm" : "uuuu年M月d日 HH:mm");
        return DateTimeFormatter.ofPattern(pattern, english ? Locale.ENGLISH : Locale.SIMPLIFIED_CHINESE).format(time);
    }

    static Drawable icon(int color, int size) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override public void draw(Canvas canvas) {
                Rect bounds = getBounds();
                canvas.save();
                canvas.translate(bounds.left, bounds.top);
                canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
                paint.setColor(color);
                paint.setStrokeWidth(1.7f);
                paint.setStrokeCap(Paint.Cap.ROUND);
                canvas.drawLine(4.5f, 7.5f, 19.5f, 7.5f, paint);
                canvas.drawLine(4.5f, 12, 16.5f, 12, paint);
                canvas.drawLine(4.5f, 16.5f, 13.5f, 16.5f, paint);
                canvas.restore();
            }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
            @Override public int getIntrinsicWidth() { return size; }
            @Override public int getIntrinsicHeight() { return size; }
        };
    }

    private Button button(String value, int background, int foreground) {
        Button button = new Button(context);
        button.setAllCaps(false);
        button.setText(value);
        button.setTextColor(foreground);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setStateListAnimator(null);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x301852c7), rounded(background, 13), null));
        return button;
    }

    private TextView text(String value, int size, int color, boolean strong) {
        TextView text = new TextView(context);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (strong) text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return text;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int dp(int size) { return Math.round(size * context.getResources().getDisplayMetrics().density); }
    private String local(String chinese, String translation) { return english ? translation : chinese; }
}
