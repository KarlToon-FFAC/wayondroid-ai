package ai.agentos.console;

public final class FloatingDockGestureBoundsTest {
    public static void main(String[] args) {
        check(FloatingButtonTouchStateMachine.gestureMayCrossWindow(100, 100, 100, 100, 100, 100, 148, 148),
                "a tap on the window's top left is inside");
        check(!FloatingButtonTouchStateMachine.gestureMayCrossWindow(148, 125, 148, 125, 100, 100, 148, 148),
                "a tap just past the window's right edge is outside");
        check(FloatingButtonTouchStateMachine.gestureMayCrossWindow(200, 120, 50, 120, 100, 100, 148, 148),
                "a swipe that crosses the window must be protected in either direction");
        check(!FloatingButtonTouchStateMachine.gestureMayCrossWindow(50, 148, 200, 148, 100, 100, 148, 148),
                "a swipe outside the window leaves it interactive");
        check(FloatingButtonTouchStateMachine.gestureMayCrossWindow(0, 120, 0, 120, -25, 100, 23, 148),
                "the visible part of a tucked orb still receives touches");
        System.out.println("FloatingDockGestureBoundsTest passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
