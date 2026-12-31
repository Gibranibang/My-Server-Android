#!/usr/bin/env bash
set -euo pipefail

# Applies custom MyServer Android Kotlin services and safely merges manifest
# permissions/attributes into the Tauri-generated Android project after
# `tauri android init`. Also enables AGP 8+ legacy jniLibs packaging.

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

python3 - "${TARGET_MAIN}/res/mipmap-anydpi-v26" <<'PY'
import sys
from pathlib import Path
import xml.etree.ElementTree as ET

mipmap_dir = Path(sys.argv[1])
ANDROID_NS = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ANDROID_NS)
drawable_attr = f"{{{ANDROID_NS}}}drawable"
mono_ref = "@drawable/ic_launcher_monochrome"

for fname in ("ic_launcher.xml", "ic_launcher_round.xml"):
    fpath = mipmap_dir / fname
    if not fpath.is_file():
        print(f"Skipping missing adaptive icon XML: {fpath}")
        continue
    tree = ET.parse(fpath)
    root = tree.getroot()
    if root.tag != "adaptive-icon":
        print(f"Skipping non-adaptive icon XML ({root.tag}): {fpath}")
        continue
    mono_el = root.find("monochrome")
    if mono_el is None:
        mono_el = ET.SubElement(root, "monochrome")
    mono_el.set(drawable_attr, mono_ref)
    tree.write(fpath, encoding="utf-8", xml_declaration=True)
    print(f"Ensured monochrome layer in {fpath}")
PY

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
    ("android.permission.ACCESS_WIFI_STATE", None),
    ("android.permission.RECEIVE_BOOT_COMPLETED", None),
    ("android.permission.FOREGROUND_SERVICE", None),
    ("android.permission.FOREGROUND_SERVICE_DATA_SYNC", None),
    ("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK", None),
    ("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION", None),
    ("android.permission.FOREGROUND_SERVICE_SPECIAL_USE", None),
    ("android.permission.POST_NOTIFICATIONS", None),
    ("android.permission.SYSTEM_ALERT_WINDOW", None),
    ("android.permission.WRITE_SECURE_SETTINGS", None),
    ("android.permission.WAKE_LOCK", None),
    ("android.permission.VIBRATE", None),
    ("android.permission.HIGH_SAMPLING_RATE_SENSORS", None),
    ("android.permission.RECORD_AUDIO", None),
    ("android.permission.CAMERA", None),
    ("android.permission.READ_MEDIA_IMAGES", None),
    ("android.permission.READ_MEDIA_VIDEO", None),
    ("android.permission.READ_MEDIA_AUDIO", None),
    ("android.permission.ACCESS_MEDIA_LOCATION", None),
    ("android.permission.READ_EXTERNAL_STORAGE", "32"),
    ("android.permission.WRITE_EXTERNAL_STORAGE", "29"),
    ("android.permission.MANAGE_EXTERNAL_STORAGE", None),
    ("android.permission.REQUEST_INSTALL_PACKAGES", None),
]

for perm_name, max_sdk in required_perms:
    if perm_name not in existing_perms:
        el = ET.Element("uses-permission")
        el.set(attr("name"), perm_name)
        if max_sdk:
            el.set(attr("maxSdkVersion"), max_sdk)
        root.insert(0, el)

# Ensure optional camera feature so devices without cameras can still install
existing_features = {
    el.get(attr("name"))
    for el in root.findall("uses-feature")
}
for feat_name in (
    "android.hardware.camera.any",
    "android.hardware.camera.flash",
    "android.hardware.camera.autofocus",
):
    if feat_name not in existing_features:
        feat = ET.Element("uses-feature")
        feat.set(attr("name"), feat_name)
        feat.set(attr("required"), "false")
        root.insert(0, feat)

# Allow listing user-launchable apps for Protected Apps picker on Android 11+
queries_el = root.find("queries")
if queries_el is None:
    queries_el = ET.Element("queries")
    root.insert(0, queries_el)
has_launcher_query = False
has_view_query = False
has_view_content_query = False
for q_intent in queries_el.findall("intent"):
    act_el = q_intent.find("action")
    cat_el = q_intent.find("category")
    data_el = q_intent.find("data")
    act_name_q = act_el.get(attr("name")) if act_el is not None else ""
    if (
        act_name_q == "android.intent.action.MAIN"
        and cat_el is not None
        and cat_el.get(attr("name")) == "android.intent.category.LAUNCHER"
    ):
        has_launcher_query = True
    if act_name_q == "android.intent.action.VIEW":
        if data_el is not None and data_el.get(attr("scheme")) == "content":
            has_view_content_query = True
        else:
            has_view_query = True
if not has_launcher_query:
    q_int = ET.SubElement(queries_el, "intent")
    q_act = ET.SubElement(q_int, "action")
    q_act.set(attr("name"), "android.intent.action.MAIN")
    q_cat = ET.SubElement(q_int, "category")
    q_cat.set(attr("name"), "android.intent.category.LAUNCHER")
if not has_view_query:
    q_view = ET.SubElement(queries_el, "intent")
    q_vact = ET.SubElement(q_view, "action")
    q_vact.set(attr("name"), "android.intent.action.VIEW")
    q_vdata = ET.SubElement(q_view, "data")
    q_vdata.set(attr("mimeType"), "*/*")
if not has_view_content_query:
    q_cview = ET.SubElement(queries_el, "intent")
    q_cvact = ET.SubElement(q_cview, "action")
    q_cvact.set(attr("name"), "android.intent.action.VIEW")
    q_cvdata = ET.SubElement(q_cview, "data")
    q_cvdata.set(attr("scheme"), "content")
    q_cvdata.set(attr("mimeType"), "*/*")

app_el = root.find("application")
if app_el is not None:
    app_el.set(attr("largeHeap"), "true")
    app_el.set(attr("usesCleartextTraffic"), "true")
    app_el.set(attr("extractNativeLibs"), "true")
    app_el.set(attr("requestLegacyExternalStorage"), "true")

    existing_services = {
        el.get(attr("name"))
        for el in app_el.findall("service")
    }
    existing_receivers = {
        el.get(attr("name"))
        for el in app_el.findall("receiver")
    }
    if ".SelfUpdateReceiver" not in existing_receivers:
        rcv = ET.SubElement(app_el, "receiver")
        rcv.set(attr("name"), ".SelfUpdateReceiver")
        rcv.set(attr("exported"), "false")
    if ".ScreenHostBootReceiver" not in existing_receivers:
        rcv = ET.SubElement(app_el, "receiver")
        rcv.set(attr("name"), ".ScreenHostBootReceiver")
        rcv.set(attr("enabled"), "true")
        rcv.set(attr("exported"), "true")
        inf = ET.SubElement(rcv, "intent-filter")
        a1 = ET.SubElement(inf, "action")
        a1.set(attr("name"), "android.intent.action.BOOT_COMPLETED")
        a2 = ET.SubElement(inf, "action")
        a2.set(attr("name"), "android.intent.action.MY_PACKAGE_REPLACED")
    if ".NativeBackupService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".NativeBackupService")
        svc.set(attr("enabled"), "true")
        svc.set(attr("exported"), "false")
        svc.set(attr("foregroundServiceType"), "dataSync")

    if ".NativeBackupJobService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".NativeBackupJobService")
        svc.set(attr("permission"), "android.permission.BIND_JOB_SERVICE")
        svc.set(attr("enabled"), "true")
        svc.set(attr("exported"), "false")

    music_svc = None
    for s_el in app_el.findall("service"):
        if s_el.get(attr("name")) == ".MusicPlaybackService":
            music_svc = s_el
            break
    if music_svc is None:
        music_svc = ET.SubElement(app_el, "service")
        music_svc.set(attr("name"), ".MusicPlaybackService")
    music_svc.set(attr("enabled"), "true")
    music_svc.set(attr("exported"), "false")
    music_svc.set(attr("foregroundServiceType"), "mediaPlayback")

    clip_svc = None
    for s_el in app_el.findall("service"):
        if s_el.get(attr("name")) == ".ClipboardSyncService":
            clip_svc = s_el
            break
    if clip_svc is None:
        clip_svc = ET.SubElement(app_el, "service")
        clip_svc.set(attr("name"), ".ClipboardSyncService")
    clip_svc.set(attr("enabled"), "true")
    clip_svc.set(attr("exported"), "false")
    clip_svc.set(attr("foregroundServiceType"), "specialUse")
    prop_name = "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
    prop_val = "Continuous cross-device clipboard and screenshot synchronization service"
    prop_el = None
    for p_el in clip_svc.findall("property"):
        if p_el.get(attr("name")) == prop_name:
            prop_el = p_el
            break
    if prop_el is None:
        prop_el = ET.SubElement(clip_svc, "property")
        prop_el.set(attr("name"), prop_name)
    prop_el.set(attr("value"), prop_val)

    if ".ClipboardAccessibilityService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".ClipboardAccessibilityService")
        svc.set(attr("label"), "My-Server Auto Clipboard")
        svc.set(attr("permission"), "android.permission.BIND_ACCESSIBILITY_SERVICE")
        svc.set(attr("exported"), "false")
        inf = ET.SubElement(svc, "intent-filter")
        a = ET.SubElement(inf, "action")
        a.set(attr("name"), "android.accessibilityservice.AccessibilityService")
        md = ET.SubElement(svc, "meta-data")
        md.set(attr("name"), "android.accessibilityservice")
        md.set(attr("resource"), "@xml/clipboard_accessibility_config")

    screen_cap_svc = None
    for s_el in app_el.findall("service"):
        if s_el.get(attr("name")) == ".ScreenCaptureService":
            screen_cap_svc = s_el
            break
    if screen_cap_svc is None:
        screen_cap_svc = ET.SubElement(app_el, "service")
        screen_cap_svc.set(attr("name"), ".ScreenCaptureService")
    screen_cap_svc.set(attr("enabled"), "true")
    screen_cap_svc.set(attr("exported"), "false")
    screen_cap_svc.set(attr("foregroundServiceType"), "mediaProjection")

    turbo_host_svc = None
    for s_el in app_el.findall("service"):
        if s_el.get(attr("name")) == ".TurboScreenHostService":
            turbo_host_svc = s_el
            break
    if turbo_host_svc is None:
        turbo_host_svc = ET.SubElement(app_el, "service")
        turbo_host_svc.set(attr("name"), ".TurboScreenHostService")
    turbo_host_svc.set(attr("enabled"), "true")
    turbo_host_svc.set(attr("exported"), "false")
    turbo_host_svc.set(attr("foregroundServiceType"), "specialUse")
    turbo_prop_name = "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
    turbo_prop_val = "Active Shizuku or Root Remote Phone streaming host service"
    turbo_prop_el = None
    for p_el in turbo_host_svc.findall("property"):
        if p_el.get(attr("name")) == turbo_prop_name:
            turbo_prop_el = p_el
            break
    if turbo_prop_el is None:
        turbo_prop_el = ET.SubElement(turbo_host_svc, "property")
        turbo_prop_el.set(attr("name"), turbo_prop_name)
    turbo_prop_el.set(attr("value"), turbo_prop_val)

    if ".ScreenControlAccessibilityService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".ScreenControlAccessibilityService")
        svc.set(attr("label"), "My-Server Remote Control")
        svc.set(attr("permission"), "android.permission.BIND_ACCESSIBILITY_SERVICE")
        svc.set(attr("exported"), "false")
        inf = ET.SubElement(svc, "intent-filter")
        a = ET.SubElement(inf, "action")
        a.set(attr("name"), "android.accessibilityservice.AccessibilityService")
        md = ET.SubElement(svc, "meta-data")
        md.set(attr("name"), "android.accessibilityservice")
        md.set(attr("resource"), "@xml/screen_control_accessibility_config")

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

    if ".ClipboardAccessTileService" not in existing_services:
        svc = ET.SubElement(app_el, "service")
        svc.set(attr("name"), ".ClipboardAccessTileService")
        svc.set(attr("label"), "Clipboard Access")
        svc.set(attr("icon"), "@android:drawable/ic_lock_idle_lock")
        svc.set(attr("permission"), "android.permission.BIND_QUICK_SETTINGS_TILE")
        svc.set(attr("exported"), "true")
        inf = ET.SubElement(svc, "intent-filter")
        a = ET.SubElement(inf, "action")
        a.set(attr("name"), "android.service.quicksettings.action.QS_TILE")

    for act_el in app_el.findall("activity"):
        act_name = act_el.get(attr("name")) or ""
        if act_name.endswith("MainActivity"):
            act_el.set(
                attr("configChanges"),
                "orientation|keyboardHidden|keyboard|screenSize|locale|smallestScreenSize|screenLayout|uiMode",
            )

    existing_acts = {el.get(attr("name")) for el in app_el.findall("activity")}
    if ".ClipboardQuickSendActivity" not in existing_acts:
        act = ET.SubElement(app_el, "activity")
        act.set(attr("name"), ".ClipboardQuickSendActivity")
        act.set(attr("label"), "Send to Clipboard")
        act.set(attr("exported"), "true")
        act.set(attr("taskAffinity"), "")
        act.set(attr("launchMode"), "singleInstance")
        act.set(attr("noHistory"), "true")
        act.set(attr("excludeFromRecents"), "true")
        act.set(attr("windowSoftInputMode"), "stateUnchanged|adjustNothing")
        act.set(attr("theme"), "@android:style/Theme.Translucent.NoTitleBar")
        for mime in ("text/plain", "image/*"):
            inf = ET.SubElement(act, "intent-filter")
            inf.set(attr("label"), "Send to Clipboard")
            a = ET.SubElement(inf, "action")
            a.set(attr("name"), "android.intent.action.SEND")
            c = ET.SubElement(inf, "category")
            c.set(attr("name"), "android.intent.category.DEFAULT")
            d = ET.SubElement(inf, "data")
            d.set(attr("mimeType"), mime)

    if ".ClipboardSilentReadActivity" not in existing_acts:
        act = ET.SubElement(app_el, "activity")
        act.set(attr("name"), ".ClipboardSilentReadActivity")
        act.set(attr("label"), "Read Clipboard")
        act.set(attr("exported"), "false")
        act.set(attr("taskAffinity"), "")
        act.set(attr("launchMode"), "singleInstance")
        act.set(attr("noHistory"), "true")
        act.set(attr("excludeFromRecents"), "true")
        act.set(attr("windowSoftInputMode"), "stateUnchanged|adjustNothing")
        act.set(attr("theme"), "@android:style/Theme.Translucent.NoTitleBar")

    if ".ShareToMyServerActivity" not in existing_acts:
        act = ET.SubElement(app_el, "activity")
        act.set(attr("name"), ".ShareToMyServerActivity")
        act.set(attr("label"), "Share to My-Server")
        act.set(attr("exported"), "true")
        act.set(attr("taskAffinity"), "")
        act.set(attr("excludeFromRecents"), "true")
        act.set(attr("windowSoftInputMode"), "stateHidden|adjustResize")
        act.set(attr("theme"), "@android:style/Theme.Translucent.NoTitleBar")
        for act_name_int in ("android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"):
            inf = ET.SubElement(act, "intent-filter")
            inf.set(attr("label"), "Share to My-Server")
            a = ET.SubElement(inf, "action")
            a.set(attr("name"), act_name_int)
            c = ET.SubElement(inf, "category")
            c.set(attr("name"), "android.intent.category.DEFAULT")
            d = ET.SubElement(inf, "data")
            d.set(attr("mimeType"), "*/*")

    if ".ClipboardProcessTextActivity" not in existing_acts:
        act = ET.SubElement(app_el, "activity")
        act.set(attr("name"), ".ClipboardProcessTextActivity")
        act.set(attr("label"), "Send to My-Server")
        act.set(attr("exported"), "true")
        act.set(attr("enabled"), "true")
        act.set(attr("taskAffinity"), "")
        act.set(attr("launchMode"), "singleInstance")
        act.set(attr("noHistory"), "true")
        act.set(attr("excludeFromRecents"), "true")
        act.set(attr("windowSoftInputMode"), "stateUnchanged|adjustNothing")
        act.set(attr("theme"), "@android:style/Theme.Translucent.NoTitleBar")
        inf = ET.SubElement(act, "intent-filter")
        inf.set(attr("label"), "Send to My-Server")
        a = ET.SubElement(inf, "action")
        a.set(attr("name"), "android.intent.action.PROCESS_TEXT")
        c = ET.SubElement(inf, "category")
        c.set(attr("name"), "android.intent.category.DEFAULT")
        d = ET.SubElement(inf, "data")
        d.set(attr("mimeType"), "text/plain")

    if ".NativeVideoPlayerActivity" not in existing_acts:
        act = ET.SubElement(app_el, "activity")
        act.set(attr("name"), ".NativeVideoPlayerActivity")
        act.set(attr("exported"), "false")
        act.set(attr("supportsPictureInPicture"), "true")
        act.set(attr("resizeableActivity"), "true")
        act.set(
            attr("configChanges"),
            "orientation|keyboardHidden|keyboard|screenSize|smallestScreenSize|screenLayout|uiMode|density",
        )
        act.set(attr("theme"), "@style/Theme.AppCompat.NoActionBar")

    if ".NativeRemoteScreenActivity" not in existing_acts:
        act = ET.SubElement(app_el, "activity")
        act.set(attr("name"), ".NativeRemoteScreenActivity")
        act.set(attr("exported"), "false")
        act.set(attr("resizeableActivity"), "true")
        act.set(attr("screenOrientation"), "sensor")
        act.set(attr("windowSoftInputMode"), "adjustNothing|stateHidden")
        act.set(
            attr("configChanges"),
            "orientation|keyboardHidden|keyboard|screenSize|smallestScreenSize|screenLayout|uiMode|density",
        )
        act.set(attr("theme"), "@style/Theme.AppCompat.NoActionBar")

    fp_auth = "${applicationId}.myserverfileprovider"
    myserver_prov = None
    for el in app_el.findall("provider"):
        if el.get(attr("authorities")) == fp_auth:
            myserver_prov = el
            break
    if myserver_prov is None:
        myserver_prov = ET.SubElement(app_el, "provider")
        myserver_prov.set(attr("authorities"), fp_auth)
    myserver_prov.set(attr("name"), ".MyServerFileProvider")
    myserver_prov.set(attr("exported"), "false")
    myserver_prov.set(attr("grantUriPermissions"), "true")
    fp_md = None
    for md_el in myserver_prov.findall("meta-data"):
        if md_el.get(attr("name")) == "android.support.FILE_PROVIDER_PATHS":
            fp_md = md_el
            break
    if fp_md is None:
        fp_md = ET.SubElement(myserver_prov, "meta-data")
        fp_md.set(attr("name"), "android.support.FILE_PROVIDER_PATHS")
    fp_md.set(attr("resource"), "@xml/myserver_file_paths")

    queries_el = root.find("queries")
    if queries_el is None:
        queries_el = ET.SubElement(root, "queries")
    existing_query_actions = {
        act_el.get(attr("name"))
        for it_el in queries_el.findall("intent")
        for act_el in it_el.findall("action")
    }
    for q_action in ("android.intent.action.VIEW", "android.intent.action.SEND"):
        if q_action not in existing_query_actions:
            qi = ET.SubElement(queries_el, "intent")
            qa = ET.SubElement(qi, "action")
            qa.set(attr("name"), q_action)
            qd = ET.SubElement(qi, "data")
            qd.set(attr("mimeType"), "*/*")
    existing_query_pairs = {
        (act_el.get(attr("name")), data_el.get(attr("mimeType")))
        for it_el in queries_el.findall("intent")
        for act_el in it_el.findall("action")
        for data_el in it_el.findall("data")
    }
    if ("android.intent.action.SEND", "text/plain") not in existing_query_pairs:
        qi = ET.SubElement(queries_el, "intent")
        qa = ET.SubElement(qi, "action")
        qa.set(attr("name"), "android.intent.action.SEND")
        qd = ET.SubElement(qi, "data")
        qd.set(attr("mimeType"), "text/plain")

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
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
EOF
    echo "Enabled jniLibs.useLegacyPackaging and release lint config in ${APP_GRADLE}."
  fi
  if ! grep -q "dev.rikka.shizuku:api" "${APP_GRADLE}"; then
    cat >> "${APP_GRADLE}" <<'EOF'

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
EOF
    echo "Added Shizuku 13.1.5 dependencies to ${APP_GRADLE}."
  fi
  if ! grep -q "androidx.media3:media3-exoplayer" "${APP_GRADLE}"; then
    cat >> "${APP_GRADLE}" <<'EOF'

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-datasource:1.4.1")
    implementation("androidx.media3:media3-extractor:1.4.1")
}
EOF
    echo "Added AndroidX Media3 1.4.1 dependencies to ${APP_GRADLE}."
  fi
  if ! grep -q "androidx.viewpager2:viewpager2" "${APP_GRADLE}"; then
    cat >> "${APP_GRADLE}" <<'EOF'

dependencies {
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
}
EOF
    echo "Added AndroidX ViewPager2 1.1.0 and ExifInterface 1.3.7 dependencies to ${APP_GRADLE}."
  fi
  if ! grep -q "play-services-mlkit-document-scanner" "${APP_GRADLE}"; then
    cat >> "${APP_GRADLE}" <<'EOF'

dependencies {
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
}
EOF
    echo "Added Google ML Kit Document Scanner 16.0.0 dependency to ${APP_GRADLE}."
  fi
fi

APP_PROGUARD="${ROOT_DIR}/src-tauri/gen/android/app/proguard-rules.pro"
if [ -d "$(dirname "${APP_PROGUARD}")" ]; then
  if [ ! -f "${APP_PROGUARD}" ] || ! grep -q "com.google.mlkit" "${APP_PROGUARD}"; then
    cat >> "${APP_PROGUARD}" <<'EOF'

# Google ML Kit Document Scanner & Play Services dynamic IPC keep rules (prevent R8 stripping in release APKs)
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**
-keep class com.google.android.gms.internal.mlkit_** { *; }
-dontwarn com.google.android.gms.internal.mlkit_**
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator CREATOR;
}
EOF
    echo "Added ML Kit R8/ProGuard keep rules to ${APP_PROGUARD}."
  fi
fi

echo "Applied MyServer Android overlay to ${TARGET_MAIN}."
