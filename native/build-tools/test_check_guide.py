"""Isolated offline fixture tests for check_guide.py."""

import contextlib
import io
import tempfile
import unittest
from pathlib import Path

import check_guide


VALID_MANIFEST = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="ai.agentos.nativeprobe">
  <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36"/>
  <uses-permission android:name="android.permission.INTERNET"/>
  <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/>
  <uses-permission android:name="android.permission.RECORD_AUDIO"/>
  <application
      android:label="AgentOS Native"
      android:icon="@drawable/ic_native"
      android:allowBackup="false"
      android:usesCleartextTraffic="false"
      android:extractNativeLibs="true"
      android:debuggable="false"
      android:theme="@android:style/Theme.Material.Light.NoActionBar">
    <activity
        android:name=".MainActivity"
        android:exported="true"
        android:launchMode="singleTop"
        android:windowSoftInputMode="adjustResize"
        android:configChanges="orientation|keyboardHidden|screenSize|smallestScreenSize|uiMode">
      <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
      </intent-filter>
    </activity>
    <service
        android:name=".GuideService"
        android:exported="true"
        android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
      <intent-filter>
        <action android:name="android.accessibilityservice.AccessibilityService"/>
      </intent-filter>
      <meta-data
          android:name="android.accessibilityservice"
          android:resource="@xml/guide_service"/>
    </service>
  </application>
</manifest>
"""

VALID_SERVICE_XML = """<?xml version="1.0" encoding="utf-8"?>
<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged|typeWindowsChanged"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:accessibilityFlags="flagReportViewIds|flagRetrieveInteractiveWindows"
    android:canPerformGestures="false"
    android:canRequestFilterKeyEvents="false"
    android:canRequestTouchExplorationMode="false"
    android:canRetrieveWindowContent="true"
    android:canTakeScreenshot="true"
    android:notificationTimeout="100"
    android:description="@string/guide_service_description"/>
"""


class CheckGuideTests(unittest.TestCase):
    def assert_fails(self, manifest=VALID_MANIFEST, service_xml=VALID_SERVICE_XML, needle=None):
        errors = check_guide.validate_texts(manifest, service_xml)
        self.assertTrue(errors, "expected validation failure")
        if needle is not None:
            self.assertTrue(
                any(needle in err for err in errors),
                f"expected error containing {needle!r}, got {errors}",
            )

    def test_valid_p0b_fixtures_pass(self):
        self.assertEqual(check_guide.validate_texts(VALID_MANIFEST, VALID_SERVICE_XML), [])

    def test_valid_variants_pass(self):
        manifest = (
            VALID_MANIFEST
            .replace(
                '  <uses-permission android:name="android.permission.RECORD_AUDIO"/>\n',
                '  <uses-feature android:name="android.hardware.microphone" android:required="false"/>\n'
                '  <queries><intent><action android:name="android.intent.action.MAIN"/>'
                '<category android:name="android.intent.category.LAUNCHER"/></intent></queries>\n',
            )
            .replace('android:name=".GuideService"', 'android:name="ai.agentos.nativeprobe.GuideService"')
            .replace('android:exported="true"\n        android:permission=', 'android:exported="false"\n        android:permission=')
            .replace(
                '    </activity>',
                '    </activity>\n    <activity android:name=".TargetPickerActivity" android:exported="false"/>',
            )
        )
        service_xml = (
            VALID_SERVICE_XML
            .replace('    android:canPerformGestures="false"\n', '')
            .replace('    android:canRequestFilterKeyEvents="false"\n', '')
            .replace('    android:canRequestTouchExplorationMode="false"\n', '')
        )
        self.assertEqual(check_guide.validate_texts(manifest, service_xml), [])

    def test_rejects_disallowed_permissions(self):
        for perm in (
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.WRITE_SECURE_SETTINGS",
        ):
            with self.subTest(perm=perm):
                manifest = VALID_MANIFEST.replace(
                    "<application",
                    f'  <uses-permission android:name="{perm}"/>\n  <application',
                )
                self.assert_fails(manifest=manifest, needle="disallowed permission")

    def test_rejects_duplicate_and_sdk23_permissions(self):
        dup = VALID_MANIFEST.replace(
            "<application",
            '  <uses-permission android:name="android.permission.INTERNET"/>\n  <application',
        )
        self.assert_fails(manifest=dup, needle="duplicate permission")

        sdk23 = VALID_MANIFEST.replace(
            "<application",
            '  <uses-permission-sdk-23 android:name="android.permission.INTERNET"/>\n  <application',
        )
        self.assert_fails(manifest=sdk23, needle="uses-permission-sdk-23")

    def test_rejects_package_sdk_and_shared_uid_violations(self):
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('package="ai.agentos.nativeprobe"', 'package="com.example.other"'),
            needle="package must be",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('package="ai.agentos.nativeprobe"', 'package="ai.agentos.nativeprobe" android:sharedUserId="android.uid.system"'),
            needle="sharedUserId",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:minSdkVersion="34"', 'android:minSdkVersion="33"'),
            needle="minSdkVersion",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:targetSdkVersion="36"', 'android:targetSdkVersion="35"'),
            needle="targetSdkVersion",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('  <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36"/>\n', ''),
            needle="uses-sdk",
        )

    def test_rejects_insecure_application_flags(self):
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:allowBackup="false"', 'android:allowBackup="true"'),
            needle="allowBackup",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('      android:allowBackup="false"\n', ''),
            needle="allowBackup",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:usesCleartextTraffic="false"', 'android:usesCleartextTraffic="true"'),
            needle="usesCleartextTraffic",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:debuggable="false"', 'android:debuggable="true"'),
            needle="debuggable",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:extractNativeLibs="true"', 'android:extractNativeLibs="false"'),
            needle="extractNativeLibs",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:debuggable="false"', 'android:debuggable="false" android:directBootAware="true"'),
            needle="directBootAware",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:debuggable="false"', 'android:debuggable="false" android:persistent="true"'),
            needle="persistent",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:debuggable="false"', 'android:debuggable="false" android:appComponentFactory="x.Factory"'),
            needle="appComponentFactory",
        )

    def test_rejects_boot_receiver_provider_alias_and_extra_queries(self):
        receiver = VALID_MANIFEST.replace(
            "  </application>",
            '    <receiver android:name=".BootReceiver" android:exported="true">'
            '<intent-filter><action android:name="android.intent.action.BOOT_COMPLETED"/></intent-filter>'
            '</receiver>\n  </application>',
        )
        self.assert_fails(manifest=receiver, needle="receiver")
        self.assert_fails(manifest=receiver, needle="BOOT_COMPLETED")

        provider = VALID_MANIFEST.replace(
            "  </application>",
            '    <provider android:name=".DataProvider" android:authorities="x" android:exported="false"/>\n  </application>',
        )
        self.assert_fails(manifest=provider, needle="provider")

        alias = VALID_MANIFEST.replace(
            "  </application>",
            '    <activity-alias android:name=".Alias" android:targetActivity=".MainActivity" android:exported="false"/>\n  </application>',
        )
        self.assert_fails(manifest=alias, needle="activity-alias")

        queries = VALID_MANIFEST.replace(
            "<application",
            '  <queries><package android:name="com.example.secret"/></queries>\n  <application',
        )
        self.assert_fails(manifest=queries, needle="allows only <intent>")

    def test_rejects_exposed_or_extra_activity_intents(self):
        extra_exported = VALID_MANIFEST.replace(
            "  </application>",
            '    <activity android:name=".HelperActivity" android:exported="true"/>\n  </application>',
        )
        self.assert_fails(manifest=extra_exported, needle="exported='false'")

        extra_intent = VALID_MANIFEST.replace(
            "      </intent-filter>\n    </activity>",
            '      </intent-filter>\n      <intent-filter><action android:name="android.intent.action.VIEW"/></intent-filter>\n    </activity>',
        )
        self.assert_fails(manifest=extra_intent, needle="exactly one intent-filter")

    def test_rejects_guide_service_manifest_violations(self):
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:name=".GuideService"', 'android:name=".OtherService"'),
            needle="only .GuideService",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:name=".GuideService"', 'android:name="GuideService"'),
            needle="only .GuideService",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                'android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"',
                'android:permission="android.permission.BIND_INPUT_METHOD"',
            ),
            needle="BIND_ACCESSIBILITY_SERVICE",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                'android:name=".GuideService"\n        android:exported="true"\n',
                'android:name=".GuideService"\n',
            ),
            needle="explicitly set android:exported",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                'android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"',
                'android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE" android:foregroundServiceType="microphone"',
            ),
            needle="foregroundServiceType",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:resource="@xml/guide_service"', 'android:resource="@xml/other_service"'),
            needle="@xml/guide_service",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:resource="@xml/guide_service"', 'android:value="1"'),
            needle="android:resource",
        )
        two_services = VALID_MANIFEST.replace(
            "  </application>",
            '    <service android:name=".SecondService" android:exported="false"/>\n  </application>',
        )
        self.assert_fails(manifest=two_services, needle="exactly one <service>")
        no_service = VALID_MANIFEST.split("    <service")[0] + "  </application>\n</manifest>\n"
        self.assert_fails(manifest=no_service, needle="exactly one <service>")

    def test_rejects_dangerous_service_xml_capabilities(self):
        for attr in (
            "canPerformGestures",
            "canRequestFilterKeyEvents",
            "canRequestTouchExplorationMode",
            "canRequestEnhancedWebAccessibility",
            "canControlMagnification",
            "canRequestFingerprintGestures",
            "isAccessibilityTool",
        ):
            with self.subTest(attr=attr):
                xml = VALID_SERVICE_XML.replace(
                    '    android:description="@string/guide_service_description"/>',
                    f'    android:{attr}="true"\n    android:description="@string/guide_service_description"/>',
                ) if attr not in VALID_SERVICE_XML else VALID_SERVICE_XML.replace(
                    f'android:{attr}="false"',
                    f'android:{attr}="true"',
                )
                self.assert_fails(service_xml=xml, needle=attr)

        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace('android:canPerformGestures="false"', 'android:canPerformGestures="@bool/yes"'),
            needle="canPerformGestures",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace('flagRetrieveInteractiveWindows', 'flagRequestFilterKeyEvents'),
            needle="flagRequestFilterKeyEvents",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace('flagRetrieveInteractiveWindows', 'flagRequestTouchExplorationMode'),
            needle="flagRequestTouchExplorationMode",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace('flagRetrieveInteractiveWindows', 'flagRequestMultiFingerGestures'),
            needle="flagRequestMultiFingerGestures",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace('flagRetrieveInteractiveWindows', '0x20'),
            needle="0x20",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace('typeWindowsChanged', 'typeAllMask'),
            needle="typeAllMask",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace('feedbackGeneric', 'feedbackAllMask'),
            needle="feedbackAllMask",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace(
                'android:description="@string/guide_service_description"/>',
                'android:settingsActivity="com.evil.Settings"/>',
            ),
            needle="settingsActivity",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace(
                'android:description="@string/guide_service_description"/>',
                'canPerformGestures="true"/>',
            ),
            needle="non-android attribute",
        )
        self.assert_fails(
            service_xml=VALID_SERVICE_XML.replace("/>", "><extra/></accessibility-service>"),
            needle="child elements are forbidden",
        )

    def test_rejects_dtd_and_malformed_xml(self):
        dtd = VALID_MANIFEST.replace(
            "<manifest ",
            '<!DOCTYPE manifest [<!ENTITY x "y">]>\n<manifest ',
            1,
        )
        self.assert_fails(manifest=dtd, needle="DTD")
        self.assert_fails(service_xml="<accessibility-service", needle="malformed XML")

    def test_cli_and_res_dir_override_rejection(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            manifest = root / "AndroidManifest.xml"
            res_dir = root / "res"
            xml_dir = res_dir / "xml"
            xml_dir.mkdir(parents=True)
            service_xml = xml_dir / "guide_service.xml"
            manifest.write_text(VALID_MANIFEST, encoding="utf-8")
            service_xml.write_text(VALID_SERVICE_XML, encoding="utf-8")

            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = check_guide.main([
                    "--manifest", str(manifest),
                    "--service-xml", str(service_xml),
                    "--res-dir", str(res_dir),
                ])
            self.assertEqual(code, 0, stderr.getvalue())
            self.assertIn("Guide XML check passed", stdout.getvalue())

            override_dir = res_dir / "xml-v34"
            override_dir.mkdir()
            (override_dir / "guide_service.xml").write_text(
                VALID_SERVICE_XML.replace('android:canPerformGestures="false"', 'android:canPerformGestures="true"'),
                encoding="utf-8",
            )
            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = check_guide.main([
                    "--manifest", str(manifest),
                    "--service-xml", str(service_xml),
                    "--res-dir", str(res_dir),
                ])
            self.assertEqual(code, 1)
            self.assertIn("alternate guide_service override", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
