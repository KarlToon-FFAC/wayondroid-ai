package ai.agentos.console;

/** Samples pen strokes in screen coordinates, with a width multiplier at every point. */
final class InkStrokes {
    private static final float TAU = (float) (2 * Math.PI);
    private static final int MAX_SEGMENT_STEPS = 12;

    private InkStrokes() {}

    // Each stroke stores consecutive x, y, width multiplier triples. Normal width is 3 dp.
    static float[][] circle(float x, float y, float radius, float density) {
        float overlap = Math.min(.28f, 7 * density / radius);
        float sweep = TAU + overlap;
        int steps = Math.max(32, Math.min(160, (int) Math.ceil(radius * sweep / (5 * density))));
        float irregularity = Math.min(2.8f * density, radius * .075f);
        float[] stroke = new float[(steps + 1) * 3];
        for (int i = 0; i <= steps; i++) {
            float t = (float) i / steps;
            float turned = sweep * t;
            float angle = -1.14f + turned;
            float wobble = .52f * sin(2 * angle + .8f) + .30f * sin(3 * angle - .4f)
                    + .18f * sin(5 * angle + 1.3f);
            // Let the pen drift outward as it crosses the beginning of the loop.
            float lift = smoothStep((turned - TAU + overlap) / (2 * overlap));
            float r = radius + irregularity * (wobble + .60f * lift);
            put(stroke, i, x + r * (float) Math.cos(angle), y + r * sin(angle),
                    pressure(turned * radius, sweep * radius, density));
        }
        return new float[][]{stroke};
    }

    static float[][] path(float[] xy, boolean arrow, float density) {
        int segments = xy.length / 2 - 1;
        float[] lengths = new float[segments];
        int[] steps = new int[segments];
        float totalLength = 0;
        int samples = 1;
        int lastSegment = -1;
        for (int i = 0; i < segments; i++) {
            int j = i * 2;
            float length = (float) Math.hypot(xy[j + 2] - xy[j], xy[j + 3] - xy[j + 1]);
            if (length == 0) continue;
            lengths[i] = length;
            steps[i] = Math.max(3, Math.min(MAX_SEGMENT_STEPS, (int) Math.ceil(length / (7 * density))));
            samples += steps[i];
            totalLength += length;
            lastSegment = i;
        }
        if (lastSegment < 0) return new float[][]{{xy[0], xy[1], .86f}};

        float[] shaft = new float[samples * 3];
        put(shaft, 0, xy[0], xy[1], pressure(0, totalLength, density));
        int sample = 1;
        float distance = 0;
        int drawnSegments = 0;
        for (int i = 0; i <= lastSegment; i++) {
            float length = lengths[i];
            if (length == 0) continue;
            int j = 2 * i;
            float x = xy[j];
            float y = xy[j + 1];
            float dx = xy[j + 2] - x;
            float dy = xy[j + 3] - y;
            float phase = .65f + drawnSegments++ * 1.46f;
            float bow = Math.min(length * .055f, 2.6f * density)
                    * (.84f * sin(phase) + .26f * sin(2.4f * phase));
            for (int k = 1; k < steps[i]; k++) {
                // Closer samples at each end keep the pressure taper visible on long strokes.
                float t = .5f * (1 - (float) Math.cos(Math.PI * k / steps[i]));
                float offset = bend(t, bow, phase);
                put(shaft, sample++, x + dx * t - dy * offset / length,
                        y + dy * t + dx * offset / length,
                        pressure(distance + length * t, totalLength, density));
            }
            distance += length;
            put(shaft, sample++, xy[j + 2], xy[j + 3], pressure(distance, totalLength, density));
        }
        if (!arrow) return new float[][]{shaft};

        int end = 2 * lastSegment + 2;
        float x = xy[end];
        float y = xy[end + 1];
        float length = lengths[lastSegment];
        float alongX = (x - xy[end - 2]) / length;
        float alongY = (y - xy[end - 1]) / length;
        float head = Math.min(17 * density, length * .42f);
        return new float[][]{shaft,
                wing(x, y, -alongX * head - alongY * head * .59f,
                        -alongY * head + alongX * head * .59f, density),
                wing(x, y, -alongX * head * .86f + alongY * head * .51f,
                        -alongY * head * .86f - alongX * head * .51f, density)};
    }

    private static float[] wing(float x, float y, float dx, float dy, float density) {
        int steps = 6;
        float[] stroke = new float[(steps + 1) * 3];
        float length = (float) Math.hypot(dx, dy);
        float bow = Math.min(length * .08f, .85f * density);
        put(stroke, 0, x, y, .73f);
        for (int i = 1; i < steps; i++) {
            float t = (float) i / steps;
            float offset = bend(t, bow, .7f);
            float width = .73f + .29f * sin((float) Math.PI * t) - .22f * t;
            put(stroke, i, x + dx * t - dy * offset / length, y + dy * t + dx * offset / length, width);
        }
        put(stroke, steps, x + dx, y + dy, .51f);
        return stroke;
    }

    private static float bend(float t, float bow, float phase) {
        return bow * 4 * t * (1 - t) * (.84f + .16f * sin(TAU * t + phase));
    }

    private static float pressure(float distance, float length, float density) {
        float t = distance / length;
        float width = 1.01f + .12f * sin(TAU * t - .8f) + .065f * sin(2.4f * TAU * t + .6f);
        float start = smoothStep(distance / Math.min(11 * density, length * .24f));
        float end = smoothStep((length - distance) / Math.min(15 * density, length * .28f));
        return width * (.57f + .43f * start) * (.47f + .53f * end);
    }

    private static float smoothStep(float t) {
        t = Math.max(0, Math.min(1, t));
        return t * t * (3 - 2 * t);
    }

    private static float sin(float angle) {
        return (float) Math.sin(angle);
    }

    private static void put(float[] stroke, int point, float x, float y, float width) {
        int i = point * 3;
        stroke[i] = x;
        stroke[i + 1] = y;
        stroke[i + 2] = width;
    }
}
