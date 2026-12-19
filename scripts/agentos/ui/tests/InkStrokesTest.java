package ai.agentos.console;

import java.util.Arrays;

public final class InkStrokesTest {
    public static void main(String[] args) {
        circleFollowsRadiusAndOverlaps();
        pathHitsEveryControlPoint();
        arrowWingsMeetExactTip();
        tinyAndLargeMarksAreBounded();
        System.out.println("InkStrokesTest passed");
    }

    private static void circleFollowsRadiusAndOverlaps() {
        float[][] ink = InkStrokes.circle(134, 98, 46, 1.5f);
        check(ink.length == 1, "a circle is a continuous stroke");
        float[] circle = ink[0];
        check(Arrays.deepEquals(ink, InkStrokes.circle(134, 98, 46, 1.5f)),
                "redrawing a circle reuses the same geometry");

        double minRadius = Double.POSITIVE_INFINITY;
        double maxRadius = 0;
        double turned = 0;
        double previousAngle = Math.atan2(circle[1] - 98, circle[0] - 134);
        for (int i = 0; i < circle.length; i += 3) {
            double radius = Math.hypot(circle[i] - 134, circle[i + 1] - 98);
            minRadius = Math.min(minRadius, radius);
            maxRadius = Math.max(maxRadius, radius);
            double angle = Math.atan2(circle[i + 1] - 98, circle[i] - 134);
            double delta = angle - previousAngle;
            turned += Math.atan2(Math.sin(delta), Math.cos(delta));
            previousAngle = angle;
        }
        check(minRadius > 42 && maxRadius < 50 && maxRadius - minRadius > 2,
                "circle varies slightly around the requested radius");
        check(turned > 2 * Math.PI && turned < 2 * Math.PI + .3,
                "circle runs just past one full revolution");
        check(circle[2] < circle[17] && circle[circle.length - 1] < circle[circle.length - 10],
                "circle pen tapers at both ends");
    }

    private static void pathHitsEveryControlPoint() {
        float[] points = {2, 12, 126, 12, 126, 12, 126, 60, 113, 45};
        float[][] ink = InkStrokes.path(points, false, 1);
        check(ink.length == 1, "a path is a continuous stroke");
        float[] shaft = ink[0];
        int corner = findPoint(shaft, 126, 12, 0);
        int secondCorner = findPoint(shaft, 126, 60, corner + 3);
        check(isPoint(shaft, 0, 2, 12) && isPoint(shaft, shaft.length - 3, 113, 45)
                        && corner > 0 && secondCorner > corner,
                "all supplied distinct control points appear in order");
        check(findPoint(shaft, 126, 12, corner + 3) == -1, "repeated corners add no zero-length segment");
        float maxBend = 0;
        for (int i = 3; i < corner; i += 3) {
            maxBend = Math.max(maxBend, Math.abs(shaft[i + 1] - 12));
        }
        check(maxBend > .75f && maxBend < 3, "a long straight segment has a shallow bow");
        check(shaft[2] < shaft[8] && shaft[shaft.length - 1] < shaft[secondCorner + 2],
                "path pressure increases after the start and fades toward the end");
        check(Arrays.deepEquals(ink, InkStrokes.path(points, false, 1)),
                "redrawing a path reuses the same geometry");
        float[][] dot = InkStrokes.path(new float[]{7, 9, 7, 9, 7, 9}, false, 2);
        check(dot.length == 1 && dot[0].length == 3 && isPoint(dot[0], 0, 7, 9),
                "coincident points make a single dot");
    }

    private static void arrowWingsMeetExactTip() {
        float[][] arrow = InkStrokes.path(new float[]{80, 200, 80, 60}, true, 2);
        check(arrow.length == 3, "an arrow has a shaft and two wings");
        check(isPoint(arrow[0], arrow[0].length - 3, 80, 60)
                        && isPoint(arrow[1], 0, 80, 60) && isPoint(arrow[2], 0, 80, 60),
                "shaft and wings meet at the requested arrow tip");
        float[] left = arrow[1];
        float[] right = arrow[2];
        check(left[left.length - 3] > 80 && right[right.length - 3] < 80,
                "the wings extend to opposite sides of the shaft");
        check(left[left.length - 2] > right[right.length - 2] && right[right.length - 2] > 60,
                "the two wings point backward at slightly unequal lengths");
        check(left[8] > left[left.length - 1] && right[8] > right[right.length - 1],
                "the arrow wings taper outward");
    }

    private static void tinyAndLargeMarksAreBounded() {
        float[] longPath = new float[256];
        for (int i = 0; i < longPath.length; i += 2) {
            longPath[i] = i % 4 == 0 ? 0 : 65535;
            longPath[i + 1] = i;
        }
        float[][] path = InkStrokes.path(longPath, false, 1);
        check(path[0].length / 3 <= 127 * 12 + 1, "maximum-length path has a bounded sample count");
        checkValidSamples(path);
        checkValidSamples(InkStrokes.path(new float[]{3, 4, 4, 4}, true, 4));
        checkValidSamples(InkStrokes.circle(0, 0, 1, 4));
        float[][] circle = InkStrokes.circle(65535, 65535, 8192, 1);
        check(circle[0].length / 3 <= 161, "large circle has a bounded sample count");
        checkValidSamples(circle);
    }

    private static void checkValidSamples(float[][] strokes) {
        for (float[] stroke : strokes) {
            check(stroke.length >= 3 && stroke.length % 3 == 0, "sample data contains complete triples");
            for (int i = 0; i < stroke.length; i += 3) {
                check(Float.isFinite(stroke[i]) && Float.isFinite(stroke[i + 1]),
                        "stroke positions are finite");
                check(stroke[i + 2] >= .3f && stroke[i + 2] <= 1.25f, "stroke widths are in pen range");
            }
        }
    }

    private static int findPoint(float[] stroke, float x, float y, int from) {
        for (int i = from; i < stroke.length; i += 3) {
            if (isPoint(stroke, i, x, y)) return i;
        }
        return -1;
    }

    private static boolean isPoint(float[] stroke, int i, float x, float y) {
        return stroke[i] == x && stroke[i + 1] == y;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
