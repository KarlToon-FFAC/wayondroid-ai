package ai.agentos.console;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;

final class WeeklyUsage {
    static final WeeklyUsage EMPTY = new WeeklyUsage(false, 0, 0, 0);

    final boolean available;
    final double usedPercent;
    final long resetsAt;
    final long updatedAt;

    private WeeklyUsage(boolean available, double usedPercent, long resetsAt, long updatedAt) {
        this.available = available;
        this.usedPercent = usedPercent;
        this.resetsAt = resetsAt;
        this.updatedAt = updatedAt;
    }

    static WeeklyUsage read(File file) {
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONObject document = new JSONObject(raw);
            Object used = document.opt("usedPercent");
            if (!(used instanceof Number)) return EMPTY;
            double usedPercent = ((Number) used).doubleValue();
            long resetsAt = document.optLong("resetsAt", 0);
            long updatedAt = document.optLong("updatedAt", 0);
            if (!Double.isFinite(usedPercent) || usedPercent < 0 || resetsAt <= 0) return EMPTY;
            return new WeeklyUsage(true, usedPercent, resetsAt, Math.max(0, updatedAt));
        } catch (FileNotFoundException | NoSuchFileException ignored) {
            return EMPTY;
        } catch (IOException | JSONException ignored) {
            return EMPTY;
        }
    }

    int usedForDisplay() {
        return (int) Math.round(Math.max(0, Math.min(100, usedPercent)));
    }

    int remainingForDisplay() {
        return 100 - usedForDisplay();
    }

    String resetDate(boolean english) {
        Locale locale = english ? Locale.US : Locale.SIMPLIFIED_CHINESE;
        String pattern = english ? "MMM d, HH:mm" : "M月d日 HH:mm";
        SimpleDateFormat format = new SimpleDateFormat(pattern, locale);
        format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return format.format(new Date(resetsAt * 1000L));
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof WeeklyUsage)) return false;
        WeeklyUsage usage = (WeeklyUsage) other;
        return available == usage.available
                && Double.compare(usedPercent, usage.usedPercent) == 0
                && resetsAt == usage.resetsAt
                && updatedAt == usage.updatedAt;
    }

    @Override public int hashCode() {
        return Objects.hash(available, usedPercent, resetsAt, updatedAt);
    }
}
