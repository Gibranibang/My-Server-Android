import os
import re
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID_ROOT = Path("/root/project/My-Server-Android")
BACKEND_ROOT = Path("/root/project/MyServer Backend by algitha")
DESKTOP_ROOT = Path("/root/project/My-Server Desktop/Beta")

OVERLAY_JAVA = ANDROID_ROOT / "android-overlay/app/src/main/java/com/algithaproject/myserver/android"
OVERLAY_RES = ANDROID_ROOT / "android-overlay/app/src/main/res/xml"
RUST_STREAM = ANDROID_ROOT / "src-tauri/src/screen_stream.rs"
APPLY_SCRIPT = ANDROID_ROOT / "scripts/apply-android-overlay.sh"
WORKFLOW_YML = ANDROID_ROOT / ".github/workflows/build-android-apk.yml"

EXPECTED_HOST_JNI = [
    "nativeStartHost",
    "nativeStopHost",
    "nativeDecideHostSession",
    "nativeSetHostPrivacyPaused",
    "nativePushHostVideoFrame",
    "nativePushHostAudioPacket",
    "nativePollHostInputEvent",
    "nativeGetHostStateJson",
]

EXPECTED_SCRCPY_SHA256 = "24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56"


def check_delimiters_balanced(text: str, is_rust: bool = False):
    """Lexer-aware bracket/brace/paren balance checker ignoring strings & comments."""
    stack = []
    pairs = {")": "(", "]": "[", "}": "{"}
    i = 0
    n = len(text)
    in_line_comment = False
    in_block_comment = False
    in_string = False
    string_quote = ""
    in_triple = False

    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""

        if in_line_comment:
            if ch == "\n":
                in_line_comment = False
            i += 1
            continue

        if in_block_comment:
            if ch == "*" and nxt == "/":
                in_block_comment = False
                i += 2
                continue
            i += 1
            continue

        if in_string:
            if in_triple:
                if text[i : i + 3] == '"""':
                    in_string = False
                    in_triple = False
                    i += 3
                    continue
                i += 1
                continue
            if ch == "\\":
                i += 2
                continue
            if ch == string_quote:
                in_string = False
            i += 1
            continue

        if ch == "/" and nxt == "/":
            in_line_comment = True
            i += 2
            continue
        if ch == "/" and nxt == "*":
            in_block_comment = True
            i += 2
            continue
        if not is_rust and text[i : i + 3] == '"""':
            in_string = True
            in_triple = True
            i += 3
            continue
        if ch == '"':
            in_string = True
            string_quote = '"'
            i += 1
            continue
        if ch == "'":
            if is_rust:
                # Rust lifetime like 'static or 'a vs char literal 'x' or '\n'
                if i + 2 < n and text[i + 2] == "'":
                    i += 3
                    continue
                if i + 3 < n and text[i + 1] == "\\" and text[i + 3] == "'":
                    i += 4
                    continue
                i += 1
                continue
            in_string = True
            string_quote = "'"
            i += 1
            continue

        if ch in "([{":
            stack.append(ch)
        elif ch in ")]}":
            if not stack or stack[-1] != pairs[ch]:
                line = text[:i].count("\n") + 1
                raise AssertionError(f"Unmatched '{ch}' at line {line} (stack={stack[-5:]})")
            stack.pop()
        i += 1

    if stack:
        raise AssertionError(f"Unclosed delimiters at EOF: {stack[-10:]}")


class TestScreenStreamFase4(unittest.TestCase):
    def test_files_exist_and_balanced(self):
        kt_files = [
            OVERLAY_JAVA / "ScreenControlAccessibilityService.kt",
            OVERLAY_JAVA / "ScreenCaptureService.kt",
            OVERLAY_JAVA / "ScrcpyShizukuHost.kt",
            OVERLAY_JAVA / "MainActivity.kt",
        ]
        for path in kt_files:
            self.assertTrue(path.is_file(), f"Missing {path}")
            check_delimiters_balanced(path.read_text(encoding="utf-8"), is_rust=False)

        self.assertTrue(RUST_STREAM.is_file())
        check_delimiters_balanced(RUST_STREAM.read_text(encoding="utf-8"), is_rust=True)

        a11y_xml = OVERLAY_RES / "screen_control_accessibility_config.xml"
        self.assertTrue(a11y_xml.is_file(), f"Missing {a11y_xml}")
        xml_text = a11y_xml.read_text(encoding="utf-8")
        self.assertIn('canPerformGestures="true"', xml_text)
        self.assertIn('canRetrieveWindowContent="true"', xml_text)

        capture_kt = (OVERLAY_JAVA / "ScreenCaptureService.kt").read_text(encoding="utf-8")
        self.assertIn("dispatchKeyScancode", capture_kt)
        self.assertIn("dispatchTextInput", capture_kt)

    def test_jni_host_bridge_exact_match(self):
        kt_text = (OVERLAY_JAVA / "ScreenCaptureService.kt").read_text(encoding="utf-8")
        rs_text = RUST_STREAM.read_text(encoding="utf-8")

        kt_methods = re.findall(r"external\s+fun\s+(\w+)\s*\(", kt_text)
        self.assertEqual(sorted(kt_methods), sorted(EXPECTED_HOST_JNI))

        for m in EXPECTED_HOST_JNI:
            self.assertNotIn("_", m, f"JNI method must be camelCase: {m}")
            sym = f"Java_com_algithaproject_myserver_android_ScreenStreamHostBridge_{m}"
            self.assertIn(f"pub extern \"system\" fn {sym}", rs_text, f"Missing Rust JNI export: {sym}")

    def test_zero_audio_focus_hijack(self):
        for name in ("ScreenCaptureService.kt", "ScrcpyShizukuHost.kt"):
            src = (OVERLAY_JAVA / name).read_text(encoding="utf-8")
            self.assertNotIn("requestAudioFocus", src, f"{name} must never call requestAudioFocus")

    def test_scrcpy_sha256_pinned_consistently(self):
        scrcpy_kt = (OVERLAY_JAVA / "ScrcpyShizukuHost.kt").read_text(encoding="utf-8")
        yml = WORKFLOW_YML.read_text(encoding="utf-8")
        self.assertIn(EXPECTED_SCRCPY_SHA256, scrcpy_kt)
        self.assertIn(EXPECTED_SCRCPY_SHA256, yml)
        self.assertIn("scrcpy-server-v5.2", yml)
        self.assertIn("sha256sum -c -", yml)

    def test_apply_overlay_script_syntax_and_idempotent_manifest(self):
        proc = subprocess.run(["bash", "-n", str(APPLY_SCRIPT)], capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)

        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            # Mirror minimal repo structure to execute apply-android-overlay.sh cleanly
            (tmp / "scripts").mkdir(parents=True)
            shutil.copy2(APPLY_SCRIPT, tmp / "scripts/apply-android-overlay.sh")
            shutil.copytree(ANDROID_ROOT / "android-overlay", tmp / "android-overlay")
            target_main = tmp / "src-tauri/gen/android/app/src/main"
            target_main.mkdir(parents=True)
            (target_main / "AndroidManifest.xml").write_text(
                '<?xml version="1.0" encoding="utf-8"?>'
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
                '<application android:label="MyServer" />'
                "</manifest>",
                encoding="utf-8",
            )
            for _ in range(2):
                res = subprocess.run(
                    ["bash", str(tmp / "scripts/apply-android-overlay.sh")],
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(res.returncode, 0, res.stderr + res.stdout)

            tree = ET.parse(target_main / "AndroidManifest.xml")
            root = tree.getroot()
            ns = "{http://schemas.android.com/apk/res/android}"
            perms = {el.get(f"{ns}name") for el in root.findall("uses-permission")}
            self.assertIn("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION", perms)

            app = root.find("application")
            svcs = {el.get(f"{ns}name"): el for el in app.findall("service")}
            self.assertIn(".ScreenCaptureService", svcs)
            self.assertEqual(svcs[".ScreenCaptureService"].get(f"{ns}foregroundServiceType"), "mediaProjection")
            self.assertIn(".ScreenControlAccessibilityService", svcs)
            self.assertIn(".ClipboardAccessibilityService", svcs)
            self.assertEqual(
                len([el for el in app.findall("service") if el.get(f"{ns}name") == ".ScreenCaptureService"]),
                1,
            )
            self.assertEqual(
                len([el for el in app.findall("service") if el.get(f"{ns}name") == ".ScreenControlAccessibilityService"]),
                1,
            )

    def test_copywriting_and_js_webrtc_fixes(self):
        forbidden = ("mirror hp", "mirroring hp", "sunshine", "moonlight", "easytier")
        ui_files = [
            BACKEND_ROOT / "app/static/vendor/screen-stream.js",
            BACKEND_ROOT / "app/static/vendor/screen-stream.css",
            ANDROID_ROOT / "ui/screen-stream.js",
            ANDROID_ROOT / "ui/screen-stream.css",
            DESKTOP_ROOT / "MyServer Desktop Companion UI/src/companion/views/ScreenStreamView.tsx",
            DESKTOP_ROOT / "MyServer Desktop Companion UI/src/companion/Companion.tsx",
        ]
        for path in ui_files:
            low = path.read_text(encoding="utf-8").lower()
            for word in forbidden:
                self.assertNotIn(word, low, f"Forbidden term '{word}' found in {path}")

        js = (BACKEND_ROOT / "app/static/vendor/screen-stream.js").read_text(encoding="utf-8")
        for needle in (
            "myserver_auth_token",
            "pc.onicecandidate",
            "pc.createOffer",
            "type: 'sdp_offer'",
            "msg.type === 'session_ready'",
            "msg.type === 'host_confirm_pending'",
            "msg.type === 'host_decision'",
            "type: 'session_kick'",
            "targetEl.id === 'selSsMonitor'",
            "targetEl.id === 'selSsQuality'",
            "ssAndroidHostSlot",
            "decideScreenHostSession",
            "Remote Phone",
        ):
            self.assertIn(needle, js, f"Missing expected fix '{needle}' in screen-stream.js")


if __name__ == "__main__":
    unittest.main()
