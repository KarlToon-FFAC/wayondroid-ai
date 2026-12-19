package ai.agentos.systemtouch;

import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.io.File;
import java.lang.reflect.Method;

/** Entry point launched by the guest MCP with its own embedded DEX. */
public final class SystemTouch {
    public static void main(String[] args) {
        try {
            if (args.length != 10) throw new IllegalArgumentException("invalid gesture arguments");
            File cancellation = new File(args[0]);
            int[] points = new int[8];
            for (int i = 0; i < points.length; i++) points[i] = Integer.parseInt(args[i + 1]);
            Gesture gesture = new Gesture(points, Integer.parseInt(args[9]));
            gesture.dispatch(new Gesture.Clock() {
                @Override public long now() { return SystemClock.uptimeMillis(); }
                @Override public void sleep(long millis) { SystemClock.sleep(millis); }
            }, cancellation::exists, new InputSink());
        } catch (Exception failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            System.err.println("Android touchscreen input failed: " + cause);
            System.exit(1);
        }
    }

    private static final class InputSink implements Gesture.Sink {
        private final Object manager;
        private final Method inject;
        private final Method setDisplay;
        private final int waitForResult;
        private final MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[2];
        private final MotionEvent.PointerCoords[] coordinates = new MotionEvent.PointerCoords[2];

        InputSink() throws ReflectiveOperationException {
            // Android 13 framework APIs used by system input. Binder still
            // enforces INJECT_EVENTS in this guest process's existing identity.
            Class<?> managerClass = Class.forName("android.hardware.input.InputManager");
            manager = managerClass.getMethod("getInstance").invoke(null);
            inject = managerClass.getMethod("injectInputEvent", InputEvent.class, int.class);
            waitForResult = managerClass.getField("INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT").getInt(null);
            setDisplay = MotionEvent.class.getMethod("setDisplayId", int.class);
            for (int i = 0; i < 2; i++) {
                properties[i] = new MotionEvent.PointerProperties();
                properties[i].id = i;
                properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                coordinates[i] = new MotionEvent.PointerCoords();
                coordinates[i].size = 1;
            }
        }

        @Override public void send(long downTime, int action, int count,
                                   float x0, float y0, float x1, float y1) throws Exception {
            int masked = action & MotionEvent.ACTION_MASK;
            boolean released = masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL;
            setCoordinates(coordinates[0], x0, y0, released ? 0 : 1);
            setCoordinates(coordinates[1], x1, y1, released || masked == MotionEvent.ACTION_POINTER_UP ? 0 : 1);
            MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, count,
                    properties, coordinates, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            try {
                setDisplay.invoke(event, Display.DEFAULT_DISPLAY);
                if (!(Boolean) inject.invoke(manager, event, waitForResult)) {
                    throw new IllegalStateException("input dispatcher rejected touch event " + masked);
                }
            } finally {
                event.recycle();
            }
        }

        private static void setCoordinates(MotionEvent.PointerCoords target, float x, float y, float pressure) {
            target.x = x;
            target.y = y;
            target.pressure = pressure;
        }
    }
}
