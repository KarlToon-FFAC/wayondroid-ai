package ai.agentos.console;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.os.Build;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

final class ScreenAnnotations {
    static final int MAX_REQUEST_BYTES = 32 * 1024;
    private static final int DEFAULT_DURATION_MS = 12000;
    private static final int MAX_DURATION_MS = 120000;
    private static final int MAX_MARKS = 16;
    private static final int MAX_POINTS = 128;
    private static final int MAX_TEXT_POINTS = 120;
    private static final int MAX_SCREEN_COORDINATE = 65535;
    private static final int MAX_RADIUS = 8192;
    private static final int DEFAULT_COLOR = 0xff57a5ff;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private static final Pattern COLOR = Pattern.compile("#[0-9a-fA-F]{6}");
    private final File request;
    private final File claimed;
    private final File response;
    private final WindowManager windows;
    private final AnnotationView surface;
    private boolean attached;
    private long expiresAt;

    ScreenAnnotations(AccessibilityService service) {
        File dir = service.getFilesDir();
        request = new File(dir, "annotation.request");
        claimed = new File(dir, "annotation.inflight");
        response = new File(dir, "annotation.response");
        windows = service.getSystemService(WindowManager.class);
        surface = new AnnotationView(service);
    }

    void poll(boolean blocked) {
        long now = SystemClock.elapsedRealtime();
        if (blocked || (attached && now >= expiresAt)) clear();
        if (!request.renameTo(claimed)) return;
        String id = "";
        boolean success = false;
        try {
            JSONObject json = new JSONObject(readRequest(claimed));
            Object requestID = json.opt("id");
            if (!(requestID instanceof String) || !ID.matcher((String) requestID).matches()) return;
            id = (String) requestID;
            Command command = decode(json);
            if (command.marks.isEmpty()) {
                clear();
                success = true;
            } else if (!blocked) {
                show(command.marks);
                expiresAt = now + command.duration;
                success = true;
            }
        } catch (JSONException | IOException | WindowManager.BadTokenException
                 | WindowManager.InvalidDisplayException | SecurityException ignored) {
            // A failed request leaves the previous visible annotation in place.
        } finally {
            claimed.delete();
            if (!id.isEmpty()) {
                try {
                    String reply = id + (success ? "\nOK\n" : "\nERROR\n");
                    AgentFiles.publish(response, reply.getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // The caller will time out if its private response cannot be written.
                }
            }
        }
    }

    private static String readRequest(File source) throws IOException {
        if (!Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid annotation request");
        }
        byte[] bytes = new byte[MAX_REQUEST_BYTES + 1];
        int count = 0;
        try (InputStream input = Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            while (count < bytes.length) {
                int read = input.read(bytes, count, bytes.length - count);
                if (read < 0) break;
                count += read;
            }
        }
        if (count > MAX_REQUEST_BYTES) throw new IOException("Annotation request is too large");
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, 0, count)).toString();
    }

    static Command decode(JSONObject json) throws JSONException {
        JSONArray items = json.getJSONArray("items");
        if (items.length() > MAX_MARKS) throw new JSONException("Too many annotations");
        int duration = DEFAULT_DURATION_MS;
        if (items.length() != 0 && json.has("duration_ms")) {
            duration = boundedInt(json.get("duration_ms"), 250, MAX_DURATION_MS);
        }
        List<Mark> marks = new ArrayList<>(items.length());
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            int color = DEFAULT_COLOR;
            if (item.has("color")) {
                String hex = item.getString("color");
                if (!COLOR.matcher(hex).matches()) throw new JSONException("Invalid annotation color");
                color = 0xff000000 | Integer.parseInt(hex.substring(1), 16);
            }
            String kind = item.getString("kind");
            switch (kind) {
                case "circle":
                    marks.add(new Mark(kind, color,
                            coordinate(item.get("x")), coordinate(item.get("y")),
                            boundedInt(item.get("radius"), 1, MAX_RADIUS), "", null));
                    break;
                case "text":
                    Object value = item.get("text");
                    if (!(value instanceof String)) throw new JSONException("Invalid annotation text");
                    String text = ((String) value).replaceAll("[\\p{Cc}\\s]+", " ").trim();
                    if (text.isEmpty() || text.codePointCount(0, text.length()) > MAX_TEXT_POINTS) {
                        throw new JSONException("Invalid annotation text");
                    }
                    marks.add(new Mark(kind, color, coordinate(item.get("x")), coordinate(item.get("y")),
                            0, text, null));
                    break;
                case "arrow":
                case "path":
                    JSONArray points = item.getJSONArray("points");
                    int limit = "arrow".equals(kind) ? 2 : MAX_POINTS;
                    if (points.length() < 2 || points.length() > limit) {
                        throw new JSONException("Invalid annotation path length");
                    }
                    float[] coords = new float[points.length() * 2];
                    for (int point = 0; point < points.length(); point++) {
                        JSONArray pair = points.getJSONArray(point);
                        if (pair.length() != 2) throw new JSONException("Invalid annotation point");
                        coords[point * 2] = coordinate(pair.get(0));
                        coords[point * 2 + 1] = coordinate(pair.get(1));
                    }
                    if ("arrow".equals(kind) && coords[0] == coords[2] && coords[1] == coords[3]) {
                        throw new JSONException("An annotation arrow needs distinct points");
                    }
                    marks.add(new Mark(kind, color, 0, 0, 0, "", coords));
                    break;
                default:
                    throw new JSONException("Unknown annotation kind");
            }
        }
        return new Command(duration, marks);
    }

    private static int boundedInt(Object value, int min, int max) throws JSONException {
        if (!(value instanceof Number)) throw new JSONException("Annotation values must be numbers");
        double number = ((Number) value).doubleValue();
        if (number != Math.rint(number) || number < min || number > max) {
            throw new JSONException("Annotation number is out of range");
        }
        return (int) number;
    }

    private static int coordinate(Object value) throws JSONException {
        return boundedInt(value, 0, MAX_SCREEN_COORDINATE);
    }

    private void show(List<Mark> marks) {
        if (!attached) {
            WindowManager.LayoutParams layout = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            layout.gravity = Gravity.TOP | Gravity.LEFT;
            layout.setTitle("AgentOS screen annotations");
            if (Build.VERSION.SDK_INT >= 28) {
                layout.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            if (Build.VERSION.SDK_INT >= 30) layout.setFitInsetsTypes(0);
            windows.addView(surface, layout);
            attached = true;
        }
        surface.setMarks(marks);
    }

    void clear() {
        if (!attached) return;
        attached = false;
        expiresAt = 0;
        surface.setMarks(Collections.emptyList());
        try {
            windows.removeViewImmediate(surface);
        } catch (IllegalArgumentException ignored) {
            // The accessibility window token may have been removed on disconnect.
        }
    }

    static final class Command {
        final int duration;
        final List<Mark> marks;

        Command(int duration, List<Mark> marks) {
            this.duration = duration;
            this.marks = marks;
        }
    }

    static final class Mark {
        final String kind;
        final int color, x, y, radius;
        final String text;
        final float[] points;

        Mark(String kind, int color, int x, int y, int radius, String text, float[] points) {
            this.kind = kind;
            this.color = color;
            this.x = x;
            this.y = y;
            this.radius = radius;
            this.text = text;
            this.points = points;
        }
    }

    private static final class AnnotationView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint letters = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        private final Path path = new Path();
        private final RectF label = new RectF();
        private final int[] origin = new int[2];
        private final float density;
        private List<Mark> marks = Collections.emptyList();

        AnnotationView(AccessibilityService service) {
            super(service);
            density = getResources().getDisplayMetrics().density;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            setFocusable(false);
            setClickable(false);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            letters.setColor(0xfff7f9ff);
            letters.setTextSize(dp(14));
        }

        void setMarks(List<Mark> marks) {
            this.marks = marks;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            getLocationOnScreen(origin);
            canvas.save();
            canvas.translate(-origin[0], -origin[1]);
            for (Mark mark : marks) {
                switch (mark.kind) {
                    case "circle":
                        path.reset();
                        path.addCircle(mark.x, mark.y, mark.radius, Path.Direction.CW);
                        stroke(canvas, mark.color);
                        break;
                    case "text":
                        drawLabel(canvas, mark);
                        break;
                    case "arrow":
                    case "path":
                        drawPath(canvas, mark);
                        break;
                }
            }
            canvas.restore();
        }

        private void drawPath(Canvas canvas, Mark mark) {
            float[] points = mark.points;
            path.reset();
            path.moveTo(points[0], points[1]);
            for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
            if ("arrow".equals(mark.kind)) {
                float dx = points[2] - points[0];
                float dy = points[3] - points[1];
                float length = (float) Math.hypot(dx, dy);
                float head = Math.min(dp(16), length * .45f);
                float x = points[2] - dx / length * head;
                float y = points[3] - dy / length * head;
                float wingX = -dy / length * head * .55f;
                float wingY = dx / length * head * .55f;
                path.moveTo(x + wingX, y + wingY);
                path.lineTo(points[2], points[3]);
                path.lineTo(x - wingX, y - wingY);
            }
            stroke(canvas, mark.color);
        }

        private void stroke(Canvas canvas, int color) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0xe5111828);
            paint.setStrokeWidth(dp(6));
            canvas.drawPath(path, paint);
            paint.setColor(color);
            paint.setStrokeWidth(dp(3));
            canvas.drawPath(path, paint);
        }

        private void drawLabel(Canvas canvas, Mark mark) {
            float gutter = dp(5);
            float padding = dp(9);
            int maxWidth = (int) Math.min(dp(280), getWidth() - 2 * (padding + gutter));
            if (maxWidth < 1) return;
            int textWidth = Math.max(1, Math.min(maxWidth, (int) Math.ceil(letters.measureText(mark.text))));
            StaticLayout text = StaticLayout.Builder.obtain(mark.text, 0, mark.text.length(), letters, textWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setIncludePad(false)
                    .setMaxLines(3)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build();
            float width = textWidth + 2 * padding;
            float height = text.getHeight() + 2 * gutter;
            float x = Math.max(origin[0] + gutter, Math.min(mark.x, origin[0] + getWidth() - width - gutter));
            float y = Math.max(origin[1] + gutter, Math.min(mark.y, origin[1] + getHeight() - height - gutter));
            label.set(x, y, x + width, y + height);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xf0111828);
            canvas.drawRoundRect(label, dp(7), dp(7), paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(mark.color);
            canvas.drawRoundRect(label, dp(7), dp(7), paint);
            canvas.save();
            canvas.translate(x + padding, y + gutter);
            text.draw(canvas);
            canvas.restore();
        }

        private float dp(float value) {
            return value * density;
        }
    }
}
