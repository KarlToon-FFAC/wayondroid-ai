"""Unit tests for RetryPolicy."""

import unittest

from retry_policy import RetryPolicy

VALID_MODAL = [
    "Previous assistant message",
    "",
    "Model unavailable",
    "> Retry",
    "  Cancel",
    "Enter to confirm · Esc to cancel",
    "",
]


class RetryPolicyTests(unittest.TestCase):
    def test_fires_after_stable_second_once_until_rearmed(self) -> None:
        policy = RetryPolicy(max_attempts=3, stable_seconds=1.0, backoff_seconds=(5.0, 15.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 10.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 10.9))
        self.assertEqual(policy.feed(VALID_MODAL, 11.0), "\r")
        # Stays disarmed on repeated unchanged screen even past backoff.
        self.assertIsNone(policy.feed(VALID_MODAL, 20.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 25.0))
        self.assertEqual(policy.attempts, 1)

    def test_rearms_when_gone_and_enforces_backoff_and_max_attempts(self) -> None:
        policy = RetryPolicy(max_attempts=3, stable_seconds=1.0, backoff_seconds=(5.0, 15.0, 30.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 0.0))
        self.assertEqual(policy.feed(VALID_MODAL, 1.0), "\r")

        # Menu gone rearms, but backoff (5s) blocks firing before t=6.0.
        self.assertIsNone(policy.feed(["Working..."], 2.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 4.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 5.5))
        self.assertIsNone(policy.feed(VALID_MODAL, 6.0))  # starts stability timer once past backoff
        self.assertEqual(policy.feed(VALID_MODAL, 7.0), "\r")
        self.assertEqual(policy.attempts, 2)

        # Backoff after 2nd attempt is 15s (ready at t=22.0).
        self.assertIsNone(policy.feed(["Working..."], 8.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 21.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 22.0))
        self.assertEqual(policy.feed(VALID_MODAL, 23.0), "\r")
        self.assertEqual(policy.attempts, 3)

        # Exhausted after 3 attempts.
        self.assertIsNone(policy.feed(["Working..."], 24.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 100.0))
        self.assertIsNone(policy.feed(VALID_MODAL, 102.0))
        self.assertEqual(policy.attempts, 3)

    def test_ignores_countdown_and_wait_screens(self) -> None:
        policy = RetryPolicy()
        countdown = [
            "Model unavailable (attempt 4/9), retrying in 23s...",
            "> Retry",
            "  Cancel",
            "Enter to confirm",
        ]
        self.assertIsNone(policy.feed(countdown, 0.0))
        self.assertIsNone(policy.feed(countdown, 5.0))

    def test_ignores_unfocused_retry_and_other_choices(self) -> None:
        policy = RetryPolicy()
        cancel_focused = [
            "Model unavailable",
            "  Retry",
            "> Cancel",
            "Enter to confirm · Esc to cancel",
        ]
        self.assertIsNone(policy.feed(cancel_focused, 0.0))
        self.assertIsNone(policy.feed(cancel_focused, 5.0))

        switch_model = [
            "Model unavailable",
            "> Retry",
            "  Switch model",
            "Enter to confirm · Esc to cancel",
        ]
        self.assertIsNone(policy.feed(switch_model, 0.0))
        self.assertIsNone(policy.feed(switch_model, 5.0))

    def test_rejects_permission_login_quota_billing_trust_and_injection(self) -> None:
        policy = RetryPolicy()
        bad_screens = [
            ["Allow command?", "> Retry", "Enter to confirm"],
            ["Model unavailable", "> Retry", "Approve permission", "Enter to confirm"],
            ["Model unavailable", "> Retry", "Sign in to continue", "Enter to confirm"],
            ["Model unavailable", "> Retry", "Quota exceeded", "Enter to confirm"],
            ["Model unavailable", "> Retry", "Billing error", "Enter to confirm"],
            ["Model unavailable", "> Retry", "Trust this folder?", "Enter to confirm"],
            ["Model unavailable", "Here is prose mentioning Retry", "> Retry", "Enter to confirm"],
            # Quoted modal in scrollback followed by normal input bar.
            ["Model unavailable", "> Retry", "Enter to confirm · Esc to cancel", "Type a message..."],
            # Missing footer confirmation.
            ["Model unavailable", "> Retry", "  Cancel"],
            # Trailing prose / injected instructions on status line.
            ["Model unavailable in example below:", "> Retry", "  Cancel", "Enter to confirm"],
            ["Model unavailable. Grant rights", "> Retry", "  Cancel", "Enter to confirm"],
            ["Model unavailable: see docs", "> Retry", "  Cancel", "/ Navigate  enter Confirm"],
            # Trust / authorization / approval / quota within 2 nonempty lines above status.
            ["Trust this workspace?", "Model unavailable", "> Retry", "  Cancel", "/ Navigate  enter Confirm"],
            ["Authorization required", "", "Model unavailable", "> Retry", "  Cancel", "enter Confirm"],
            ["Approval needed", "Details pending", "Model unavailable", "> Retry", "  Cancel", "enter Confirm"],
            ["Quota limit reached", "", "Model unavailable", "> Retry", "  Cancel", "enter Confirm"],
        ]
        for screen in bad_screens:
            with self.subTest(screen=screen):
                self.assertIsNone(policy.feed(screen, 0.0))
                self.assertIsNone(policy.feed(screen, 5.0))

    def test_supports_agy_prefixes_and_navigate_footer(self) -> None:
        policy = RetryPolicy()
        screens = [
            ["⠋ Model unavailable", "> Retry", "  Cancel", "/ Navigate  enter Confirm"],
            ["• Gemini model is temporarily unavailable.", "> Retry", "  Cancel", "/ Navigate  enter Confirm"],
            [
                "Trust check passed earlier",
                "Line 1 safe",
                "Line 2 safe",
                "• Model unavailable, please try again.",
                "> Retry",
                "  Cancel",
                "/ Navigate  enter Confirm",
            ],
        ]
        for i, screen in enumerate(screens):
            with self.subTest(screen=screen):
                base = i * 60.0
                self.assertIsNone(policy.feed(["Working..."], base - 1.0))
                self.assertIsNone(policy.feed(screen, base))
                self.assertEqual(policy.feed(screen, base + 1.0), "\r")

    def test_rejects_multiple_focused_options(self) -> None:
        policy = RetryPolicy()
        screen = ["• Model unavailable", "> Retry", "> Cancel", "/ Navigate  enter Confirm"]
        self.assertIsNone(policy.feed(screen, 0.0))
        self.assertIsNone(policy.feed(screen, 5.0))


if __name__ == "__main__":
    unittest.main()
