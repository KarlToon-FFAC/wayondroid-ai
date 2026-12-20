"""Offline preflight validator for AgentOS Native P0-B manifest and Guide XML."""

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from xml.parsers import expat

ANDROID_NS = "http://schemas.android.com/apk/res/android"
PACKAGE_NAME = "ai.agentos.nativeprobe"
MIN_SDK = "34"
TARGET_SDK = "36"
MAIN_ACTIVITY_NAMES = frozenset({".MainActivity", f"{PACKAGE_NAME}.MainActivity"})
GUIDE_SERVICE_NAMES = frozenset({".GuideService", f"{PACKAGE_NAME}.GuideService"})
ACCESSIBILITY_PERMISSION = "android.permission.BIND_ACCESSIBILITY_SERVICE"
ACCESSIBILITY_ACTION = "android.accessibilityservice.AccessibilityService"
ACCESSIBILITY_META_NAME = "android.accessibilityservice"
GUIDE_SERVICE_RESOURCE = "@xml/guide_service"

ALLOWED_PERMISSIONS = frozenset({
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.RECORD_AUDIO",
})
ALLOWED_ACTIONS = frozenset({
    "android.intent.action.MAIN",
    ACCESSIBILITY_ACTION,
})
ALLOWED_MANIFEST_CHILDREN = frozenset({
    "uses-sdk",
    "uses-permission",
    "uses-feature",
    "queries",
    "application",
})
FORBIDDEN_ANYWHERE_TAGS = frozenset({
    "receiver",
    "provider",
    "activity-alias",
    "uses-permission-sdk-23",
    "uses-permission-sdk-m",
    "permission",
    "permission-group",
    "permission-tree",
    "instrumentation",
    "original-package",
    "protected-broadcast",
})
ALLOWED_APPLICATION_CHILDREN = frozenset({"activity", "service"})
ALLOWED_MANIFEST_ANDROID_ATTRS = frozenset({
    "versionCode",
    "versionName",
    "compileSdkVersion",
    "compileSdkVersionCodename",
    "installLocation",
})
FORBIDDEN_MANIFEST_ATTRS = frozenset({
    "sharedUserId",
    "sharedUserMaxSdkVersion",
    "coreApp",
    "isolatedSplits",
})
REQUIRED_APPLICATION_ATTRS = {
    "allowBackup": "false",
    "usesCleartextTraffic": "false",
    "debuggable": "false",
    "extractNativeLibs": "true",
}
FALSE_IF_SET_APPLICATION_ATTRS = frozenset({
    "persistent",
    "directBootAware",
    "requestLegacyExternalStorage",
    "testOnly",
    "defaultToDeviceProtectedStorage",
})
FORBIDDEN_APPLICATION_ATTRS = frozenset({
    "manageSpaceActivity",
    "fullBackupContent",
    "dataExtractionRules",
    "networkSecurityConfig",
    "sharedUserId",
    "process",
    "appComponentFactory",
})
ALLOWED_SERVICE_ATTRS = frozenset({
    "name",
    "permission",
    "exported",
    "enabled",
    "directBootAware",
    "persistent",
    "isolatedProcess",
    "stopWithTask",
    "label",
    "icon",
    "description",
})
ALLOWED_ACTIVITY_ATTRS = frozenset({
    "name",
    "exported",
    "enabled",
    "launchMode",
    "windowSoftInputMode",
    "configChanges",
    "label",
    "icon",
    "theme",
    "taskAffinity",
    "excludeFromRecents",
    "noHistory",
    "screenOrientation",
    "directBootAware",
    "persistent",
    "resizeableActivity",
})

FORBIDDEN_TRUE_SERVICE_XML_ATTRS = frozenset({
    "canPerformGestures",
    "canRequestFilterKeyEvents",
    "canRequestTouchExplorationMode",
    "canRequestEnhancedWebAccessibility",
    "canControlMagnification",
    "canRequestFingerprintGestures",
    "isAccessibilityTool",
})
ALLOWED_BOOL_SERVICE_XML_ATTRS = frozenset({
    "canRetrieveWindowContent",
    "canTakeScreenshot",
})
ALLOWED_INT_SERVICE_XML_ATTRS = frozenset({
    "notificationTimeout",
    "interactiveUiTimeout",
    "nonInteractiveUiTimeout",
})
ALLOWED_TEXT_SERVICE_XML_ATTRS = frozenset({
    "description",
    "summary",
})
ALLOWED_EVENT_TYPES = frozenset({
    "typeWindowStateChanged",
    "typeWindowContentChanged",
    "typeWindowsChanged",
    "typeViewClicked",
    "typeViewFocused",
    "typeViewSelected",
    "typeViewScrolled",
    "typeViewTextChanged",
    "typeViewTextSelectionChanged",
    "typeViewAccessibilityFocused",
    "typeViewAccessibilityFocusCleared",
    "typeAnnouncement",
})
ALLOWED_FEEDBACK_TYPES = frozenset({
    "feedbackGeneric",
    "feedbackSpoken",
    "feedbackVisual",
    "feedbackAudible",
    "feedbackHaptic",
})
ALLOWED_ACCESSIBILITY_FLAGS = frozenset({
    "flagDefault",
    "flagIncludeNotImportantViews",
    "flagReportViewIds",
    "flagRetrieveInteractiveWindows",
})
ALLOWED_SERVICE_XML_ATTRS = (
    FORBIDDEN_TRUE_SERVICE_XML_ATTRS
    | ALLOWED_BOOL_SERVICE_XML_ATTRS
    | ALLOWED_INT_SERVICE_XML_ATTRS
    | ALLOWED_TEXT_SERVICE_XML_ATTRS
    | frozenset({
        "accessibilityEventTypes",
        "accessibilityFeedbackType",
        "accessibilityFlags",
        "packageNames",
        "settingsActivity",
    })
)
ANDROID_PACKAGE_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$")
DIGITS_RE = re.compile(r"^[0-9]+$")


def _android_key(name):
    return f"{{{ANDROID_NS}}}{name}"


def _attr(elem, name):
    return elem.attrib.get(_android_key(name))


def _split_attr_name(key):
    if key.startswith("{"):
        ns, local = key[1:].split("}", 1)
        return ns, local
    return None, key


def _split_tag(tag):
    if tag.startswith("{"):
        ns, local = tag[1:].split("}", 1)
        return ns, local
    return None, tag


def _is_own_component(name):
    if not name or any(ch.isspace() for ch in name):
        return False
    if name.startswith("."):
        return bool(re.fullmatch(r"\.[A-Za-z0-9_.$]+", name))
    prefix = f"{PACKAGE_NAME}."
    return name.startswith(prefix) and bool(re.fullmatch(r"[A-Za-z0-9_.$]+", name[len(prefix):]))


def _parse_xml_strict(text, label):
    """Reject DTD, entity declarations, and processing instructions before parsing."""
    parser = expat.ParserCreate()
    rejections = []

    def reject_doctype(*_args):
        rejections.append(f"{label}: DTD declarations are forbidden")

    def reject_entity(*_args):
        rejections.append(f"{label}: entity declarations are forbidden")

    def reject_pi(*_args):
        rejections.append(f"{label}: processing instructions are forbidden")

    parser.StartDoctypeDeclHandler = reject_doctype
    parser.EntityDeclHandler = reject_entity
    parser.ProcessingInstructionHandler = reject_pi
    try:
        parser.Parse(text.encode("utf-8"), True)
    except expat.ExpatError as error:
        raise ValueError(f"{label}: malformed XML ({error})") from error
    if rejections:
        raise ValueError(rejections[0])
    try:
        return ET.fromstring(text)
    except ET.ParseError as error:
        raise ValueError(f"{label}: malformed XML ({error})") from error


def _check_pipe_flags(raw, allowed, label, errors):
    if not raw or not raw.strip():
        errors.append(f"{label}: must be a non-empty flag list")
        return
    tokens = raw.split("|")
    for token in tokens:
        if token != token.strip() or not token:
            errors.append(f"{label}: malformed flag entry")
            return
        if token not in allowed:
            errors.append(f"{label}: disallowed value {token!r}")


def _check_main_launcher_filter(intent_filter, label, errors):
    if intent_filter.attrib:
        errors.append(f"{label}: intent-filter must not define attributes")
    actions = []
    categories = []
    for child in intent_filter:
        ns, tag = _split_tag(child.tag)
        if ns is not None:
            errors.append(f"{label}: namespaced tag inside intent-filter is forbidden")
            continue
        if list(child):
            errors.append(f"{label}: nested elements inside {tag} are forbidden")
        if tag == "action":
            if set(child.attrib) != {_android_key("name")}:
                errors.append(f"{label}: action must specify only android:name")
            actions.append(_attr(child, "name"))
        elif tag == "category":
            if set(child.attrib) != {_android_key("name")}:
                errors.append(f"{label}: category must specify only android:name")
            categories.append(_attr(child, "name"))
        else:
            errors.append(f"{label}: disallowed intent-filter element <{tag}>")
    if actions != ["android.intent.action.MAIN"] or categories != ["android.intent.category.LAUNCHER"]:
        errors.append(f"{label}: intent-filter must contain only MAIN action and LAUNCHER category")


def _check_queries(queries, errors):
    if queries.attrib:
        errors.append("manifest: <queries> must not define attributes")
    children = list(queries)
    if not children:
        errors.append("manifest: <queries> must not be empty")
    for child in children:
        ns, tag = _split_tag(child.tag)
        if ns is not None or tag != "intent":
            errors.append(f"manifest: <queries> allows only <intent>, found <{tag}>")
            continue
        _check_main_launcher_filter(child, "manifest <queries> <intent>", errors)


def _check_activity(activity, seen_activities, errors):
    for key in activity.attrib:
        ns, local = _split_attr_name(key)
        if ns != ANDROID_NS:
            errors.append(f"activity: disallowed attribute {local!r}")
        elif local not in ALLOWED_ACTIVITY_ATTRS:
            errors.append(f"activity: disallowed android attribute {local!r}")

    name = _attr(activity, "name")
    if not _is_own_component(name):
        errors.append(f"activity: invalid or external name {name!r}")
        return
    normalized = f"{PACKAGE_NAME}{name}" if name.startswith(".") else name
    if normalized in seen_activities:
        errors.append(f"activity: duplicate activity {normalized}")
    seen_activities.add(normalized)

    if _attr(activity, "directBootAware") not in (None, "false"):
        errors.append(f"activity {name}: directBootAware must not be enabled")
    if _attr(activity, "persistent") not in (None, "false"):
        errors.append(f"activity {name}: persistent must not be enabled")

    children = list(activity)
    if name in MAIN_ACTIVITY_NAMES:
        if _attr(activity, "exported") != "true":
            errors.append("MainActivity: android:exported must be 'true'")
        filters = [c for c in children if _split_tag(c.tag) == (None, "intent-filter")]
        if len(filters) != 1 or len(children) != 1:
            errors.append("MainActivity: must contain exactly one intent-filter and no other children")
        if filters:
            _check_main_launcher_filter(filters[0], "MainActivity", errors)
    else:
        if _attr(activity, "exported") != "false":
            errors.append(f"activity {name}: non-main activity must set android:exported='false'")
        if children:
            errors.append(f"activity {name}: non-main activity must not declare intent-filters or child elements")


def _check_service(service, errors):
    for key in service.attrib:
        ns, local = _split_attr_name(key)
        if ns != ANDROID_NS:
            errors.append(f"service: disallowed attribute {local!r}")
        elif local not in ALLOWED_SERVICE_ATTRS:
            errors.append(f"service: disallowed android attribute {local!r}")

    name = _attr(service, "name")
    if name not in GUIDE_SERVICE_NAMES:
        errors.append(f"service: only .GuideService is allowed, found {name!r}")
    if _attr(service, "permission") != ACCESSIBILITY_PERMISSION:
        errors.append(f"service: must require {ACCESSIBILITY_PERMISSION}")
    if _attr(service, "exported") not in ("true", "false"):
        errors.append("service: must explicitly set android:exported to 'true' or 'false'")
    if _attr(service, "enabled") not in (None, "true", "false"):
        errors.append("service: android:enabled must be 'true' or 'false' if set")
    if _attr(service, "stopWithTask") not in (None, "true", "false"):
        errors.append("service: android:stopWithTask must be 'true' or 'false' if set")
    if _attr(service, "directBootAware") not in (None, "false"):
        errors.append("service: directBootAware must not be enabled")
    if _attr(service, "persistent") not in (None, "false"):
        errors.append("service: persistent must not be enabled")
    if _attr(service, "isolatedProcess") not in (None, "false"):
        errors.append("service: isolatedProcess must not be enabled")

    filters = []
    metadata = []
    for child in service:
        ns, tag = _split_tag(child.tag)
        if ns is not None:
            errors.append("service: namespaced child element is forbidden")
        elif tag == "intent-filter":
            filters.append(child)
        elif tag == "meta-data":
            metadata.append(child)
        else:
            errors.append(f"service: disallowed child element <{tag}>")

    if len(filters) != 1:
        errors.append(f"service: expected exactly one intent-filter, found {len(filters)}")
    else:
        intent_filter = filters[0]
        if intent_filter.attrib:
            errors.append("service intent-filter: must not define attributes")
        f_children = list(intent_filter)
        if len(f_children) != 1 or _split_tag(f_children[0].tag) != (None, "action"):
            errors.append("service intent-filter: must contain only the AccessibilityService action")
        else:
            action = f_children[0]
            if list(action):
                errors.append("service intent-filter: action must not contain child elements")
            if set(action.attrib) != {_android_key("name")} or _attr(action, "name") != ACCESSIBILITY_ACTION:
                errors.append(f"service intent-filter: action must be {ACCESSIBILITY_ACTION}")

    if len(metadata) != 1:
        errors.append(f"service: expected exactly one meta-data, found {len(metadata)}")
    else:
        meta = metadata[0]
        if list(meta):
            errors.append("service meta-data: must not contain child elements")
        expected_attrs = {_android_key("name"), _android_key("resource")}
        if set(meta.attrib) != expected_attrs:
            errors.append("service meta-data: must specify only android:name and android:resource")
        if _attr(meta, "name") != ACCESSIBILITY_META_NAME:
            errors.append(f"service meta-data: android:name must be {ACCESSIBILITY_META_NAME}")
        if _attr(meta, "resource") != GUIDE_SERVICE_RESOURCE:
            errors.append(f"service meta-data: android:resource must be {GUIDE_SERVICE_RESOURCE}")


def validate_manifest_element(root):
    errors = []
    root_ns, root_tag = _split_tag(root.tag)
    if root_ns is not None or root_tag != "manifest":
        return [f"manifest: root element must be <manifest>, found <{root_tag}>"]

    if root.attrib.get("package") != PACKAGE_NAME:
        errors.append(f"manifest: package must be {PACKAGE_NAME}")
    for key in root.attrib:
        ns, local = _split_attr_name(key)
        if local in FORBIDDEN_MANIFEST_ATTRS:
            errors.append(f"manifest: forbidden attribute {local!r}")
        elif ns is None and local == "package":
            continue
        elif ns == ANDROID_NS and local in ALLOWED_MANIFEST_ANDROID_ATTRS:
            continue
        else:
            errors.append(f"manifest: disallowed attribute {local!r}")

    for elem in root.iter():
        ns, tag = _split_tag(elem.tag)
        if ns is not None:
            errors.append(f"manifest: namespaced element <{tag}> is forbidden")
        if tag in FORBIDDEN_ANYWHERE_TAGS:
            errors.append(f"manifest: forbidden element <{tag}>")
        if tag == "action" and _attr(elem, "name") not in ALLOWED_ACTIONS:
            errors.append(f"manifest: disallowed action {_attr(elem, 'name')!r}")
        for key, value in elem.attrib.items():
            _, local = _split_attr_name(key)
            if local in ("sharedUserId", "sharedUserMaxSdkVersion"):
                errors.append(f"manifest: forbidden attribute {local!r} on <{tag}>")
            if local in ("directBootAware", "persistent") and value != "false":
                errors.append(f"manifest: {local} must not be enabled on <{tag}>")

    uses_sdks = []
    permissions = set()
    queries = []
    applications = []

    for child in root:
        ns, tag = _split_tag(child.tag)
        if ns is not None or tag not in ALLOWED_MANIFEST_CHILDREN:
            errors.append(f"manifest: disallowed top-level element <{tag}>")
            continue
        if tag == "uses-sdk":
            uses_sdks.append(child)
        elif tag == "uses-permission":
            if list(child):
                errors.append("manifest: <uses-permission> must not contain child elements")
            if set(child.attrib) != {_android_key("name")}:
                errors.append("manifest: <uses-permission> must specify only android:name")
            perm = _attr(child, "name")
            if perm not in ALLOWED_PERMISSIONS:
                errors.append(f"manifest: disallowed permission {perm!r}")
            elif perm in permissions:
                errors.append(f"manifest: duplicate permission {perm}")
            else:
                permissions.add(perm)
        elif tag == "uses-feature":
            if list(child):
                errors.append("manifest: <uses-feature> must not contain child elements")
            for key in child.attrib:
                attr_ns, local = _split_attr_name(key)
                if attr_ns != ANDROID_NS or local not in ("name", "required"):
                    errors.append(f"manifest: disallowed <uses-feature> attribute {local!r}")
            if _attr(child, "name") != "android.hardware.microphone":
                errors.append(f"manifest: disallowed <uses-feature> {_attr(child, 'name')!r}")
            if _attr(child, "required") not in (None, "true", "false"):
                errors.append("manifest: <uses-feature> android:required must be 'true' or 'false'")
        elif tag == "queries":
            queries.append(child)
        elif tag == "application":
            applications.append(child)

    if len(uses_sdks) != 1:
        errors.append(f"manifest: expected exactly one <uses-sdk>, found {len(uses_sdks)}")
    else:
        sdk = uses_sdks[0]
        if list(sdk):
            errors.append("manifest: <uses-sdk> must not contain child elements")
        expected_sdk_attrs = {_android_key("minSdkVersion"), _android_key("targetSdkVersion")}
        if set(sdk.attrib) != expected_sdk_attrs:
            errors.append("manifest: <uses-sdk> must specify only minSdkVersion and targetSdkVersion")
        if _attr(sdk, "minSdkVersion") != MIN_SDK:
            errors.append(f"manifest: minSdkVersion must be {MIN_SDK}")
        if _attr(sdk, "targetSdkVersion") != TARGET_SDK:
            errors.append(f"manifest: targetSdkVersion must be {TARGET_SDK}")

    if len(queries) > 1:
        errors.append("manifest: at most one <queries> block is allowed")
    elif queries:
        _check_queries(queries[0], errors)

    if len(applications) != 1:
        errors.append(f"manifest: expected exactly one <application>, found {len(applications)}")
        return errors

    app = applications[0]
    for key in app.attrib:
        ns, local = _split_attr_name(key)
        if ns != ANDROID_NS:
            errors.append(f"application: disallowed non-android attribute {local!r}")
        elif local in FORBIDDEN_APPLICATION_ATTRS:
            errors.append(f"application: forbidden attribute {local!r}")
        elif local in FALSE_IF_SET_APPLICATION_ATTRS and app.attrib[key] != "false":
            errors.append(f"application: android:{local} must be 'false' if set")
        elif local == "allowClearUserData" and app.attrib[key] != "true":
            errors.append("application: android:allowClearUserData must not be 'false'")

    for attr_name, expected in REQUIRED_APPLICATION_ATTRS.items():
        if _attr(app, attr_name) != expected:
            errors.append(f"application: android:{attr_name} must be explicitly '{expected}'")

    activities = []
    services = []
    for child in app:
        ns, tag = _split_tag(child.tag)
        if ns is not None or tag not in ALLOWED_APPLICATION_CHILDREN:
            errors.append(f"application: disallowed child element <{tag}>")
        elif tag == "activity":
            activities.append(child)
        elif tag == "service":
            services.append(child)

    seen_activities = set()
    for activity in activities:
        _check_activity(activity, seen_activities, errors)
    if f"{PACKAGE_NAME}.MainActivity" not in seen_activities:
        errors.append("application: missing .MainActivity")

    if len(services) != 1:
        errors.append(f"application: expected exactly one <service>, found {len(services)}")
    else:
        _check_service(services[0], errors)

    return errors


def validate_service_xml_element(root):
    errors = []
    root_ns, root_tag = _split_tag(root.tag)
    if root_ns is not None or root_tag != "accessibility-service":
        return [f"guide_service: root element must be <accessibility-service>, found <{root_tag}>"]
    if list(root):
        errors.append("guide_service: child elements are forbidden")

    for key, value in root.attrib.items():
        ns, local = _split_attr_name(key)
        if ns != ANDROID_NS:
            errors.append(f"guide_service: disallowed non-android attribute {local!r}")
            continue
        if local not in ALLOWED_SERVICE_XML_ATTRS:
            errors.append(f"guide_service: disallowed android attribute {local!r}")
            continue
        if local in FORBIDDEN_TRUE_SERVICE_XML_ATTRS:
            if value != "false":
                errors.append(f"guide_service: android:{local} must be absent or 'false'")
        elif local in ALLOWED_BOOL_SERVICE_XML_ATTRS:
            if value not in ("true", "false"):
                errors.append(f"guide_service: android:{local} must be 'true' or 'false'")
        elif local in ALLOWED_INT_SERVICE_XML_ATTRS:
            if not DIGITS_RE.match(value):
                errors.append(f"guide_service: android:{local} must be a non-negative integer")
        elif local in ALLOWED_TEXT_SERVICE_XML_ATTRS:
            if not value or not value.strip():
                errors.append(f"guide_service: android:{local} must not be empty")
        elif local == "accessibilityEventTypes":
            _check_pipe_flags(value, ALLOWED_EVENT_TYPES, "guide_service: accessibilityEventTypes", errors)
        elif local == "accessibilityFeedbackType":
            _check_pipe_flags(value, ALLOWED_FEEDBACK_TYPES, "guide_service: accessibilityFeedbackType", errors)
        elif local == "accessibilityFlags":
            _check_pipe_flags(value, ALLOWED_ACCESSIBILITY_FLAGS, "guide_service: accessibilityFlags", errors)
        elif local == "settingsActivity":
            if not _is_own_component(value):
                errors.append("guide_service: settingsActivity must target this package")
        elif local == "packageNames":
            entries = [part.strip() for part in value.split(",")]
            if not value.strip() or any(not ANDROID_PACKAGE_RE.match(part) for part in entries):
                errors.append("guide_service: packageNames must be valid comma-separated package names")

    return errors


def check_res_dir(res_dir, service_xml):
    errors = []
    res_path = Path(res_dir)
    if not res_path.is_dir():
        return [f"res dir missing: {res_path}"]
    expected = Path(service_xml).resolve()
    matches = []
    for entry in sorted(res_path.iterdir()):
        if not entry.is_dir():
            continue
        if entry.name == "xml" or entry.name.startswith("xml-"):
            for candidate in sorted(entry.iterdir()):
                if candidate.is_file() and candidate.stem == "guide_service":
                    matches.append(candidate.resolve())
    if expected not in matches or expected.parent.name != "xml" or expected.name != "guide_service.xml":
        errors.append("res dir: missing res/xml/guide_service.xml")
    extras = [path for path in matches if path != expected]
    for path in extras:
        errors.append(f"res dir: alternate guide_service override is forbidden ({path.parent.name}/{path.name})")
    return errors


def validate_texts(manifest_text, service_xml_text):
    errors = []
    try:
        manifest_root = _parse_xml_strict(manifest_text, "AndroidManifest.xml")
    except ValueError as error:
        errors.append(str(error))
    else:
        errors.extend(validate_manifest_element(manifest_root))
    try:
        service_root = _parse_xml_strict(service_xml_text, "guide_service.xml")
    except ValueError as error:
        errors.append(str(error))
    else:
        errors.extend(validate_service_xml_element(service_root))
    return errors


def validate_files(manifest_path, service_xml_path, res_dir=None):
    errors = []
    try:
        manifest_text = Path(manifest_path).read_text(encoding="utf-8")
    except OSError as error:
        manifest_text = None
        errors.append(f"AndroidManifest.xml unreadable ({error.strerror or error})")
    try:
        service_xml_text = Path(service_xml_path).read_text(encoding="utf-8")
    except OSError as error:
        service_xml_text = None
        errors.append(f"guide_service.xml unreadable ({error.strerror or error})")
    if manifest_text is not None:
        try:
            errors.extend(validate_manifest_element(_parse_xml_strict(manifest_text, "AndroidManifest.xml")))
        except ValueError as error:
            errors.append(str(error))
    if service_xml_text is not None:
        try:
            errors.extend(validate_service_xml_element(_parse_xml_strict(service_xml_text, "guide_service.xml")))
        except ValueError as error:
            errors.append(str(error))
    if res_dir is not None:
        errors.extend(check_res_dir(res_dir, service_xml_path))
    return errors


def main(argv=None):
    native_dir = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--manifest",
        type=Path,
        default=native_dir / "app" / "AndroidManifest.xml",
        help="Path to AndroidManifest.xml",
    )
    parser.add_argument(
        "--service-xml",
        type=Path,
        default=native_dir / "app" / "res" / "xml" / "guide_service.xml",
        help="Path to res/xml/guide_service.xml",
    )
    parser.add_argument(
        "--res-dir",
        type=Path,
        default=None,
        help="Optional Android res directory to reject alternate guide_service overrides",
    )
    args = parser.parse_args(argv)
    errors = validate_files(args.manifest, args.service_xml, args.res_dir)
    if errors:
        for error in errors:
            print(f"ERROR: {error}", file=sys.stderr)
        return 1
    print(f"Guide XML check passed: {PACKAGE_NAME} (.GuideService, {GUIDE_SERVICE_RESOURCE})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
