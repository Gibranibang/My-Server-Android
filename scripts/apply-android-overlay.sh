#!/usr/bin/env bash
set -euo pipefail

# Applies custom MyServer Android Kotlin services and safely merges manifest
# permissions/attributes into the Tauri-generated Android project after
# `tauri android init`. Also enables AGP 8+ legacy jniLibs packaging so
# libsyncthing.so is extracted into nativeLibraryDir on Android 10+.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="${SCRIPT_DIR}/.."
OVERLAY_JAVA="${ROOT_DIR}/android-overlay/app/src/main/java"
TARGET_MAIN="${ROOT_DIR}/src-tauri/gen/android/app/src/main"
TARGET_MANIFEST="${TARGET_MAIN}/AndroidManifest.xml"
APP_GRADLE="${ROOT_DIR}/src-tauri/gen/android/app/build.gradle.kts"

if [ ! -d "${TARGET_MAIN}" ]; then
  echo "Error: ${TARGET_MAIN} does not exist. Run 'tauri android init' first." >&2
  exit 1
fi

mkdir -p "${TARGET_MAIN}/java"
cp -r "${OVERLAY_JAVA}/." "${TARGET_MAIN}/java/"
if [ -d "${ROOT_DIR}/android-overlay/app/src/main/res" ]; then
  mkdir -p "${TARGET_MAIN}/res"
  cp -r "${ROOT_DIR}/android-overlay/app/src/main/res/." "${TARGET_MAIN}/res/"
fi

python3 - "${TARGET_MANIFEST}" <<'PY'
import sys
import xml.etree.ElementTree as ET

manifest_path = sys.argv[1]
ANDROID_NS = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ANDROID_NS)

tree = ET.parse(manifest_path)
root = tree.getroot()

def attr(name):
    return f"{{{ANDROID_NS}}}{name}"

existing_perms = {
    el.get(attr("name"))
    for el in root.findall("uses-permission")
}

required_perms = [
    ("android.permission.INTERNET", None),
    ("android.permission.ACCESS_NETWORK_STATE", None),
    ("android.permission.FOREGROUND_SERVICE", None),
    ("android.permission.FOREGROUND_SERVICE_DATA_SYNC", None),
    ("android.permission.POST_NOTIFICATIONS", None),
    ("android.permission.WAKE_LOCK", None),
    ("android.permission.VIBRATE", None),
    ("android.permission.READ_MEDIA_IMAGES", None),
    ("android.permission.READ_MEDIA_VIDEO", None),
    ("android.permission.READ_MEDIA_AUDIO", None),
    ("android.permission.READ_EXTERNAL_STORAGE", "32"),
    ("android.permission.WRITE_EXTERNAL_STORAGE", "29"),
    ("android.permission.MANAGE_EXTERNAL_STORAGE", None),
]

for perm_name, max_sdk in required_perms:
    if perm_name not in existing_perms:
        el = ET.Element("uses-permission")
        el.set(attr("name"), perm_name)
        if max_sdk:
            el.set(attr("maxSdkVersion"), max_sdk)
        root.insert(0, el)

app_el = root.find("application")
if app_el is not None:
    app_el.set(attr("usesCleartextTraffic"), "true")
    app_el.set(attr("extractNativeLibs"), "true")
    app_el.set(attr("requestLegacyExternalStorage"), "true")

    existing_services = {
        el.get(attr("name"))
        for el in app_el.findall("service")
    }
    if ".SyncthingService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".SyncthingService")
        svc.set(attr("enabled"), "true")
        svc.set(attr("exported"), "false")
        svc.set(attr("foregroundServiceType"), "dataSync")

    if ".ClipboardSyncService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".ClipboardSyncService")
        svc.set(attr("enabled"), "true")
        svc.set(attr("exported"), "false")
        svc.set(attr("foregroundServiceType"), "dataSync")

    if ".ClipboardAccessibilityService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".ClipboardAccessibilityService")
        svc.set(attr("label"), "MyServer Auto Clipboard")
        svc.set(attr("permission"), "android.permission.BIND_ACCESSIBILITY_SERVICE")
        svc.set(attr("exported"), "false")
        inf = ET.SubElement(svc, "intent-filter")
        a = ET.SubElement(inf, "action")
        a.set(attr("name"), "android.accessibilityservice.AccessibilityService")
        md = ET.SubElement(svc, "meta-data")
        md.set(attr("name"), "android.accessibilityservice")
        md.set(attr("resource"), "@xml/clipboard_accessibility_config")

    if ".ClipboardTileService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".ClipboardTileService")
        svc.set(attr("label"), "Send Clipboard")
        svc.set(attr("icon"), "@android:drawable/stat_notify_sync")
        svc.set(attr("permission"), "android.permission.BIND_QUICK_SETTINGS_TILE")
        svc.set(attr("exported"), "true")
        inf = ET.SubElement(svc, "intent-filter")
        a = ET.SubElement(inf, "action")
        a.set(attr("name"), "android.service.quicksettings.action.QS_TILE")

    existing_acts = {el.get(attr("name")) for el in app_el.findall("activity")}
    if ".ClipboardQuickSendActivity" not in existing_acts:
        act = ET.SubElement(app_el, "activity")
        act.set(attr("name"), ".ClipboardQuickSendActivity")
        act.set(attr("exported"), "false")
        act.set(attr("excludeFromRecents"), "true")
        act.set(attr("theme"), "@android:style/Theme.Translucent.NoTitleBar")

    # Add Android Share Sheet intent filters (ACTION_SEND text/plain & image/*) on MainActivity
    for act in app_el.findall("activity"):
        act_name = act.get(attr("name")) or ""
        if act_name.endswith("MainActivity"):
            has_send = any(
                a.get(attr("name")) == "android.intent.action.SEND"
                for inf in act.findall("intent-filter")
                for a in inf.findall("action")
            )
            if not has_send:
                for mime in ("text/plain", "image/*"):
                    inf = ET.SubElement(act, "intent-filter")
                    inf.set(attr("label"), "Send to MyServer Clipboard")
                    a = ET.SubElement(inf, "action")
                    a.set(attr("name"), "android.intent.action.SEND")
                    c = ET.SubElement(inf, "category")
                    c.set(attr("name"), "android.intent.category.DEFAULT")
                    d = ET.SubElement(inf, "data")
                    d.set(attr("mimeType"), mime)

tree.write(manifest_path, encoding="utf-8", xml_declaration=True)
print(f"Merged MyServer Android manifest attributes into {manifest_path}")
PY

if [ -f "${APP_GRADLE}" ]; then
  sed -i -E 's/targetSdk\s*=\s*3[6-9]/targetSdk = 35/g' "${APP_GRADLE}"
  if ! grep -q "useLegacyPackaging" "${APP_GRADLE}"; then
    cat >> "${APP_GRADLE}" <<'EOF'

android {
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}
EOF
    echo "Enabled jniLibs.useLegacyPackaging = true in ${APP_GRADLE}."
  fi
fi

echo "Applied MyServer Android overlay to ${TARGET_MAIN}."
