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
  <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW"/>
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE"/>
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE"/>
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
    <service
        android:name=".DesktopService"
        android:label="@string/app_name"
        android:enabled="true"
        android:exported="false"
        android:foregroundServiceType="specialUse|microphone">
      <property
          android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
          android:value="Visible user-controlled floating chat overlay started manually from the app."/>
    </service>
  </application>
</manifest>
"""

VALID_BADGING = """package: name='ai.agentos.nativeprobe' versionCode='10042' versionName='0.2.0-p0b+deadbeef1234' platformBuildVersionName='16' platformBuildVersionCode='36' compileSdkVersion='36' compileSdkVersionCodename='16'
sdkVersion:'34'
targetSdkVersion:'36'
uses-permission: name='android.permission.INTERNET'
uses-permission: name='android.permission.ACCESS_NETWORK_STATE'
uses-permission: name='android.permission.RECORD_AUDIO'
uses-permission: name='android.permission.SYSTEM_ALERT_WINDOW'
uses-permission: name='android.permission.FOREGROUND_SERVICE'
uses-permission: name='android.permission.FOREGROUND_SERVICE_SPECIAL_USE'
uses-permission: name='android.permission.FOREGROUND_SERVICE_MICROPHONE'
uses-implied-feature: name='android.hardware.microphone' reason='requested android.permission.RECORD_AUDIO permission'
"""

VALID_XMLTREE = """N: android=http://schemas.android.com/apk/res/android (line=1)
  E: manifest (line=1)
    A: http://schemas.android.com/apk/res/android:versionCode(0x0101021b)=10042
    A: http://schemas.android.com/apk/res/android:versionName(0x0101021c)="0.2.0-p0b+deadbeef1234" (Raw: "0.2.0-p0b+deadbeef1234")
    A: http://schemas.android.com/apk/res/android:compileSdkVersion(0x01010572)=36
    A: http://schemas.android.com/apk/res/android:compileSdkVersionCodename(0x01010573)="16" (Raw: "16")
    A: package="ai.agentos.nativeprobe" (Raw: "ai.agentos.nativeprobe")
    A: platformBuildVersionCode=36
    A: platformBuildVersionName=16
      E: uses-sdk (line=2)
        A: http://schemas.android.com/apk/res/android:minSdkVersion(0x0101020c)=(type 0x10)0x22
        A: http://schemas.android.com/apk/res/android:targetSdkVersion(0x01010270)=(type 0x10)0x24
      E: uses-permission (line=3)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.INTERNET" (Raw: "android.permission.INTERNET")
      E: uses-permission (line=4)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.ACCESS_NETWORK_STATE" (Raw: "android.permission.ACCESS_NETWORK_STATE")
      E: uses-permission (line=5)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.RECORD_AUDIO" (Raw: "android.permission.RECORD_AUDIO")
      E: uses-permission (line=6)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.SYSTEM_ALERT_WINDOW" (Raw: "android.permission.SYSTEM_ALERT_WINDOW")
      E: uses-permission (line=7)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.FOREGROUND_SERVICE" (Raw: "android.permission.FOREGROUND_SERVICE")
      E: uses-permission (line=8)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" (Raw: "android.permission.FOREGROUND_SERVICE_SPECIAL_USE")
      E: uses-permission (line=9)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.FOREGROUND_SERVICE_MICROPHONE" (Raw: "android.permission.FOREGROUND_SERVICE_MICROPHONE")
      E: queries (line=10)
        E: intent (line=11)
          E: action (line=12)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.intent.action.MAIN" (Raw: "android.intent.action.MAIN")
          E: category (line=13)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.intent.category.LAUNCHER" (Raw: "android.intent.category.LAUNCHER")
      E: application (line=16)
        A: http://schemas.android.com/apk/res/android:theme(0x01010000)=@0x01030241
        A: http://schemas.android.com/apk/res/android:label(0x01010001)=@0x7f050000
        A: http://schemas.android.com/apk/res/android:icon(0x01010002)=@0x7f020000
        A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)=(type 0x12)0x0
        A: http://schemas.android.com/apk/res/android:allowBackup(0x01010280)=(type 0x12)0x0
        A: http://schemas.android.com/apk/res/android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff
        A: http://schemas.android.com/apk/res/android:usesCleartextTraffic(0x010104ec)=(type 0x12)0x0
        E: activity (line=19)
          A: http://schemas.android.com/apk/res/android:name(0x01010003)=".MainActivity" (Raw: ".MainActivity")
          A: http://schemas.android.com/apk/res/android:exported(0x01010010)=(type 0x12)0xffffffff
          A: http://schemas.android.com/apk/res/android:launchMode(0x0101001d)=1
          A: http://schemas.android.com/apk/res/android:configChanges(0x0101001f)=(type 0x11)0x40000fb0
          A: http://schemas.android.com/apk/res/android:windowSoftInputMode(0x0101022b)=(type 0x11)0x10
          E: intent-filter (line=21)
            E: action (line=22)
              A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.intent.action.MAIN" (Raw: "android.intent.action.MAIN")
            E: category (line=23)
              A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.intent.category.LAUNCHER" (Raw: "android.intent.category.LAUNCHER")
        E: service (line=26)
          A: http://schemas.android.com/apk/res/android:label(0x01010001)=@0x7f050001
          A: http://schemas.android.com/apk/res/android:name(0x01010003)=".GuideService" (Raw: ".GuideService")
          A: http://schemas.android.com/apk/res/android:permission(0x01010006)="android.permission.BIND_ACCESSIBILITY_SERVICE" (Raw: "android.permission.BIND_ACCESSIBILITY_SERVICE")
          A: http://schemas.android.com/apk/res/android:exported(0x01010010)=(type 0x12)0xffffffff
          E: intent-filter (line=30)
            E: action (line=31)
              A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.accessibilityservice.AccessibilityService" (Raw: "android.accessibilityservice.AccessibilityService")
          E: meta-data (line=33)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.accessibilityservice" (Raw: "android.accessibilityservice")
            A: http://schemas.android.com/apk/res/android:resource(0x01010025)=@0x7f070000
        E: service (line=36)
          A: http://schemas.android.com/apk/res/android:label(0x01010001)=@0x7f050000
          A: http://schemas.android.com/apk/res/android:name(0x01010003)=".DesktopService" (Raw: ".DesktopService")
          A: http://schemas.android.com/apk/res/android:enabled(0x0101000e)=(type 0x12)0xffffffff
          A: http://schemas.android.com/apk/res/android:exported(0x01010010)=(type 0x12)0x0
          A: http://schemas.android.com/apk/res/android:foregroundServiceType(0x01010599)=(type 0x11)0x40000080
          E: property (line=41)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" (Raw: "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE")
            A: http://schemas.android.com/apk/res/android:value(0x01010024)="Visible user-controlled floating chat overlay started manually from the app." (Raw: "Visible user-controlled floating chat overlay started manually from the app.")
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
            .replace('android:name=".DesktopService"', 'android:name="ai.agentos.nativeprobe.DesktopService"')
            .replace('android:foregroundServiceType="specialUse|microphone"', 'android:foregroundServiceType="microphone|specialUse"')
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

    def test_repo_manifest_and_guide_xml_pass(self):
        native_dir = Path(__file__).resolve().parent.parent
        errors = check_guide.validate_files(
            native_dir / "app" / "AndroidManifest.xml",
            native_dir / "app" / "res" / "xml" / "guide_service.xml",
            native_dir / "app" / "res",
        )
        self.assertEqual(errors, [])

    def test_rejects_disallowed_permissions(self):
        for perm in (
            "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
            "android.permission.FOREGROUND_SERVICE_CAMERA",
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            "android.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED",
            "android.permission.SYSTEM_OVERLAY_WINDOW",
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

    def test_rejects_missing_required_permissions(self):
        for perm in (
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
        ):
            with self.subTest(perm=perm):
                manifest = VALID_MANIFEST.replace(
                    f'  <uses-permission android:name="{perm}"/>\n',
                    "",
                )
                self.assert_fails(manifest=manifest, needle=f"missing required permission {perm}")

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
            needle="only .GuideService and .DesktopService",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:name=".GuideService"', 'android:name="GuideService"'),
            needle="only .GuideService and .DesktopService",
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
            manifest=VALID_MANIFEST.replace(
                '      <meta-data\n          android:name="android.accessibilityservice"\n          android:resource="@xml/guide_service"/>',
                '      <meta-data\n          android:name="android.accessibilityservice"\n          android:resource="@xml/guide_service"/>\n'
                '      <property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Visible user-controlled overlay"/>',
            ),
            needle="disallowed child element <property>",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:resource="@xml/guide_service"', 'android:resource="@xml/other_service"'),
            needle="@xml/guide_service",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('android:resource="@xml/guide_service"', 'android:value="1"'),
            needle="android:resource",
        )
        extra_service = VALID_MANIFEST.replace(
            "  </application>",
            '    <service android:name=".SecondService" android:exported="false"/>\n  </application>',
        )
        self.assert_fails(manifest=extra_service, needle="only .GuideService and .DesktopService")
        no_guide = (
            VALID_MANIFEST.split("    <service\n        android:name=\".GuideService\"")[0]
            + "    <service\n        android:name=\".DesktopService\""
            + VALID_MANIFEST.split("    <service\n        android:name=\".DesktopService\"")[1]
        )
        self.assert_fails(manifest=no_guide, needle="expected exactly one .GuideService")

    def test_rejects_desktop_service_manifest_violations(self):
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                '        android:name=".DesktopService"\n        android:label="@string/app_name"\n        android:enabled="true"\n        android:exported="false"',
                '        android:name=".DesktopService"\n        android:label="@string/app_name"\n        android:enabled="true"\n        android:exported="true"',
            ),
            needle="android:exported must be explicitly 'false'",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                '        android:enabled="true"\n        android:exported="false"',
                '        android:enabled="false"\n        android:exported="false"',
            ),
            needle="android:enabled must be explicitly 'true'",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace('        android:enabled="true"\n', ""),
            needle="android:enabled must be explicitly 'true'",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                'android:foregroundServiceType="specialUse|microphone"',
                'android:foregroundServiceType="specialUse|microphone" android:permission="android.permission.SYSTEM_ALERT_WINDOW"',
            ),
            needle="disallowed android attribute 'permission'",
        )
        for bad_type in (
            "specialUse",
            "microphone",
            "specialUse|camera",
            "specialUse|microphone|mediaProjection",
            "specialUse|specialUse|microphone",
            "specialUse | microphone",
            "0x40000080",
            "",
        ):
            with self.subTest(fgs_type=bad_type):
                manifest = VALID_MANIFEST.replace(
                    'android:foregroundServiceType="specialUse|microphone"',
                    f'android:foregroundServiceType="{bad_type}"',
                )
                self.assert_fails(manifest=manifest, needle="foregroundServiceType")
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                'android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"',
                'android:name="android.app.OTHER_PROP"',
            ),
            needle="PROPERTY_SPECIAL_USE_FGS_SUBTYPE",
        )
        for bad_value in ("", "   ", "short", "@string/app_name"):
            with self.subTest(prop_value=bad_value):
                manifest = VALID_MANIFEST.replace(
                    'android:value="Visible user-controlled floating chat overlay started manually from the app."',
                    f'android:value="{bad_value}"',
                )
                self.assert_fails(manifest=manifest, needle="non-empty explanation")
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                'android:value="Visible user-controlled floating chat overlay started manually from the app."',
                'android:resource="@string/app_name"',
            ),
            needle="only android:name and android:value",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                '      <property\n          android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"\n          android:value="Visible user-controlled floating chat overlay started manually from the app."/>\n',
                "",
            ),
            needle="expected exactly one <property>",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                "    </service>\n  </application>",
                '      <property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Duplicate overlay explanation."/>\n    </service>\n  </application>',
            ),
            needle="expected exactly one <property>",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                "    </service>\n  </application>",
                '      <intent-filter><action android:name="android.intent.action.BOOT_COMPLETED"/></intent-filter>\n    </service>\n  </application>',
            ),
            needle="disallowed child element <intent-filter>",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                'android:foregroundServiceType="specialUse|microphone"',
                'android:foregroundServiceType="specialUse|microphone" android:directBootAware="true"',
            ),
            needle="directBootAware",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.replace(
                'android:foregroundServiceType="specialUse|microphone"',
                'android:foregroundServiceType="specialUse|microphone" android:isolatedProcess="true"',
            ),
            needle="isolatedProcess",
        )
        self.assert_fails(
            manifest=VALID_MANIFEST.split("    <service\n        android:name=\".DesktopService\"")[0]
            + "  </application>\n</manifest>\n",
            needle="expected exactly one .DesktopService",
        )
        dup_desktop = VALID_MANIFEST.replace(
            "  </application>",
            '    <service android:name="ai.agentos.nativeprobe.DesktopService" android:enabled="true" android:exported="false" android:foregroundServiceType="specialUse|microphone">'
            '<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Duplicate visible user-controlled overlay."/>'
            '</service>\n  </application>',
        )
        self.assert_fails(manifest=dup_desktop, needle="expected exactly one .DesktopService")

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

    def test_packaged_badging_and_xmltree_checks(self):
        self.assertEqual(check_guide.validate_packaged_texts(VALID_BADGING, VALID_XMLTREE), [])

        utf8_xmltree = VALID_XMLTREE.replace(
            "Visible user-controlled floating chat overlay started manually from the app.",
            "手动开启的用户可见悬浮对话浮层，仅在主动操作后使用麦克风",
        )
        self.assertEqual(check_guide.validate_packaged_texts(VALID_BADGING, utf8_xmltree), [])

        missing_perm = VALID_BADGING.replace(
            "uses-permission: name='android.permission.FOREGROUND_SERVICE_SPECIAL_USE'\n",
            "",
        )
        self.assertTrue(any("missing required permission" in e for e in check_guide.validate_badging_text(missing_perm)))

        extra_perm = VALID_BADGING + "uses-permission: name='android.permission.POST_NOTIFICATIONS'\n"
        self.assertTrue(any("disallowed permission" in e for e in check_guide.validate_badging_text(extra_perm)))

        sdk23_perm = VALID_BADGING + "uses-permission-sdk-23: name='android.permission.INTERNET'\n"
        self.assertTrue(any("disallowed permission entry" in e for e in check_guide.validate_badging_text(sdk23_perm)))

        dup_perm = VALID_BADGING + "uses-permission: name='android.permission.SYSTEM_ALERT_WINDOW'\n"
        self.assertTrue(any("duplicate permission" in e for e in check_guide.validate_badging_text(dup_perm)))

        max_sdk_perm = VALID_BADGING.replace(
            "uses-permission: name='android.permission.RECORD_AUDIO'",
            "uses-permission: name='android.permission.RECORD_AUDIO' maxSdkVersion='35'",
        )
        self.assertTrue(any("disallowed permission entry" in e for e in check_guide.validate_badging_text(max_sdk_perm)))

        for bad_mask in ("0x80", "0x40000000", "0x40000081", "0x0"):
            with self.subTest(bad_mask=bad_mask):
                tree = VALID_XMLTREE.replace("(type 0x11)0x40000080", f"(type 0x11){bad_mask}")
                self.assertTrue(any("bitmask must be" in e for e in check_guide.validate_xmltree_text(tree)))

        exported_desktop = VALID_XMLTREE.replace(
            'A: http://schemas.android.com/apk/res/android:name(0x01010003)=".DesktopService" (Raw: ".DesktopService")\n'
            '          A: http://schemas.android.com/apk/res/android:enabled(0x0101000e)=(type 0x12)0xffffffff\n'
            '          A: http://schemas.android.com/apk/res/android:exported(0x01010010)=(type 0x12)0x0',
            'A: http://schemas.android.com/apk/res/android:name(0x01010003)=".DesktopService" (Raw: ".DesktopService")\n'
            '          A: http://schemas.android.com/apk/res/android:enabled(0x0101000e)=(type 0x12)0xffffffff\n'
            '          A: http://schemas.android.com/apk/res/android:exported(0x01010010)=(type 0x12)0xffffffff',
        )
        self.assertTrue(any("android:exported must be explicitly 'false'" in e for e in check_guide.validate_xmltree_text(exported_desktop)))

        disabled_desktop = VALID_XMLTREE.replace(
            'A: http://schemas.android.com/apk/res/android:enabled(0x0101000e)=(type 0x12)0xffffffff',
            'A: http://schemas.android.com/apk/res/android:enabled(0x0101000e)=(type 0x12)0x0',
        )
        self.assertTrue(any("android:enabled must be explicitly 'true'" in e for e in check_guide.validate_xmltree_text(disabled_desktop)))

        ref_subtype = VALID_XMLTREE.replace(
            '"Visible user-controlled floating chat overlay started manually from the app." (Raw: "Visible user-controlled floating chat overlay started manually from the app.")',
            "@0x7f050002",
        )
        self.assertTrue(any("non-empty explanation" in e for e in check_guide.validate_xmltree_text(ref_subtype)))

        boot_receiver = VALID_XMLTREE + (
            '        E: receiver (line=50)\n'
            '          A: http://schemas.android.com/apk/res/android:name(0x01010003)=".BootReceiver" (Raw: ".BootReceiver")\n'
        )
        self.assertTrue(any("forbidden element <receiver>" in e for e in check_guide.validate_xmltree_text(boot_receiver)))

        guide_fgs = VALID_XMLTREE.replace(
            'A: http://schemas.android.com/apk/res/android:permission(0x01010006)="android.permission.BIND_ACCESSIBILITY_SERVICE" (Raw: "android.permission.BIND_ACCESSIBILITY_SERVICE")',
            'A: http://schemas.android.com/apk/res/android:permission(0x01010006)="android.permission.BIND_ACCESSIBILITY_SERVICE" (Raw: "android.permission.BIND_ACCESSIBILITY_SERVICE")\n'
            '          A: http://schemas.android.com/apk/res/android:foregroundServiceType(0x01010599)=(type 0x11)0x80',
        )
        self.assertTrue(any("GuideService: disallowed android attribute 'foregroundServiceType'" in e for e in check_guide.validate_xmltree_text(guide_fgs)))

    def test_cli_packaged_mode(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            badging = root / "badging.txt"
            xmltree = root / "manifest.txt"
            badging.write_text(VALID_BADGING, encoding="utf-8")
            xmltree.write_text(VALID_XMLTREE, encoding="utf-8")

            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = check_guide.main(["--badging", str(badging), "--xmltree", str(xmltree)])
            self.assertEqual(code, 0, stderr.getvalue())
            self.assertIn("Packaged manifest check passed", stdout.getvalue())

            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = check_guide.main(["--badging", str(badging)])
            self.assertEqual(code, 1)
            self.assertIn("must be supplied together", stderr.getvalue())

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
