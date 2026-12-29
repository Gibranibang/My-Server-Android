"""Static contract, parity, design-system, and hard-lock verification for Fase 3
(Android Native Gaming-Grade Client: PC -> Android).
"""

from __future__ import annotations

import re
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID_ROOT = Path(__file__).resolve().parents[1]
WORKSPACE_ROOT = ANDROID_ROOT.parent
BACKEND_ROOT = WORKSPACE_ROOT / "MyServer Backend by algitha"
DESKTOP_ROOT = WORKSPACE_ROOT / "My-Server Desktop" / "Beta"

CARGO_TOML = ANDROID_ROOT / "src-tauri" / "Cargo.toml"
LIB_RS = ANDROID_ROOT / "src-tauri" / "src" / "lib.rs"
SCREEN_STREAM_RS = ANDROID_ROOT / "src-tauri" / "src" / "screen_stream.rs"
NATIVE_ACTIVITY_KT = (
    ANDROID_ROOT
    / "android-overlay"
    / "app"
    / "src"
    / "main"
    / "java"
    / "com"
    / "algithaproject"
    / "myserver"
    / "android"
    / "NativeRemoteScreenActivity.kt"
)
MAIN_ACTIVITY_KT = (
    ANDROID_ROOT
    / "android-overlay"
    / "app"
    / "src"
    / "main"
    / "java"
    / "com"
    / "algithaproject"
    / "myserver"
    / "android"
    / "MainActivity.kt"
)
OVERLAY_SH = ANDROID_ROOT / "scripts" / "apply-android-overlay.sh"
UI_JS = ANDROID_ROOT / "ui" / "screen-stream.js"
BACKEND_JS = BACKEND_ROOT / "app" / "static" / "vendor" / "screen-stream.js"
DESKTOP_JS = (
    DESKTOP_ROOT
    / "MyServer Desktop Companion UI"
    / "public"
    / "backend"
    / "static"
    / "vendor"
    / "screen-stream.js"
)


def check_c_like_delimiters(source: str, label: str) -> None:
    """Lexer-aware delimiter checker skipping line/block comments and string/char literals."""
    stack: list[tuple[str, int]] = []
    pairs = {")": "(", "]": "[", "}": "{"}
    i = 0
    n = len(source)
    line = 1
    in_line_comment = False
    block_comment_depth = 0
    in_str = False
    in_triple_str = False
    in_char = False

    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""

        if ch == "\n":
            line += 1
            in_line_comment = False
            i += 1
            continue

        if in_line_comment:
            i += 1
            continue

        if block_comment_depth > 0:
            if ch == "/" and nxt == "*":
                block_comment_depth += 1
                i += 2
            elif ch == "*" and nxt == "/":
                block_comment_depth -= 1
                i += 2
            else:
                i += 1
            continue

        if in_triple_str:
            if source.startswith('"""', i):
                in_triple_str = False
                i += 3
            else:
                i += 1
            continue

        if in_str:
            if ch == "\\" and i + 1 < n:
                if nxt == "\n":
                    line += 1
                i += 2
            elif ch == '"':
                in_str = False
                i += 1
            else:
                i += 1
            continue

        if in_char:
            if ch == "\\" and i + 1 < n:
                i += 2
            elif ch == "'":
                in_char = False
                i += 1
            else:
                i += 1
            continue

        if ch == "/" and nxt == "/":
            in_line_comment = True
            i += 2
            continue
        if ch == "/" and nxt == "*":
            block_comment_depth = 1
            i += 2
            continue
        if source.startswith('"""', i):
            in_triple_str = True
            i += 3
            continue
        if ch == '"':
            in_str = True
            i += 1
            continue
        if ch == "'":
            # In Rust, lifetimes look like `'a` or `'static` rather than `'x'`.
            if label.endswith(".rs") and (i + 2 >= n or source[i + 2] != "'") and nxt != "\\":
                i += 1
                continue
            in_char = True
            i += 1
            continue

        if ch in "([{":
            stack.append((ch, line))
        elif ch in ")]}":
            if not stack:
                raise AssertionError(f"{label}: unexpected closing {ch!r} at line {line}")
            top, top_line = stack.pop()
            if top != pairs[ch]:
                raise AssertionError(
                    f"{label}: mismatched {top!r} (line {top_line}) closed by {ch!r} (line {line})"
                )
        i += 1

    if stack:
        top, top_line = stack[-1]
        raise AssertionError(f"{label}: unclosed {top!r} opened at line {top_line}")


class TestFase3AndroidNativeClient(unittest.TestCase):
    def test_cargo_dependencies_pure_rust_and_android_jni(self) -> None:
        cargo = CARGO_TOML.read_text(encoding="utf-8")
        self.assertIn('edition = "2021"', cargo)
        self.assertIn('rust-version = "1.77"', cargo)
        self.assertIn('myserver-stream-proto = { path = "crates/myserver-stream-proto" }', cargo)
        self.assertIn('str0m = { version = "0.14", default-features = false, features = ["rust-crypto"] }', cargo)
        self.assertIn('tokio-tungstenite = { version = "0.26"', cargo)
        self.assertIn("rustls-tls-webpki-roots", cargo)
        self.assertIn('[target.\'cfg(target_os = "android")\'.dependencies]', cargo)
        self.assertIn('jni = "0.21"', cargo)
        self.assertNotIn("openssl", cargo.lower())

    def test_rust_screen_stream_and_lib_syntax_and_str0m_014_safety(self) -> None:
        rs = SCREEN_STREAM_RS.read_text(encoding="utf-8")
        lib_rs = LIB_RS.read_text(encoding="utf-8")
        check_c_like_delimiters(rs, "screen_stream.rs")
        check_c_like_delimiters(lib_rs, "lib.rs")

        self.assertIn("mod screen_stream;", lib_rs)
        self.assertIn("screen_stream::init_runtime(", lib_rs)
        self.assertIn("screen_stream_client_status", lib_rs)
        self.assertIn("screen_stream_notify_network_change", lib_rs)

        # str0m 0.14 API safety (avoid 0.15+/0.22+ APIs that break compile)
        self.assertNotIn(".is_keyframe()", rs)
        self.assertNotIn("data.mid()", rs)
        self.assertNotIn("ingress.jitter", rs)
        self.assertIn("data.mid == self.video_mid", rs)
        self.assertIn("data.contiguous", rs)
        self.assertIn("KeyframeRequestKind::Pli", rs)
        self.assertIn("InputPacket::new(seq, InputEvent::ReleaseAll).encode()", rs)
        self.assertIn("MediaRingBuffer", rs)
        self.assertIn("inspect_h264_nal_flags", rs)
        self.assertIn("parse_stun_xor_mapped_addr", rs)
        self.assertIn("SignalingMessage::IceRestart", rs)
        self.assertIn("is_private_or_local_url", rs)
        self.assertIn('"session_ready"', rs)
        self.assertIn('"host_confirm_pending"', rs)

    def test_jni_symbols_match_kotlin_external_methods_exact_1_to_1(self) -> None:
        rs = SCREEN_STREAM_RS.read_text(encoding="utf-8")
        kt = NATIVE_ACTIVITY_KT.read_text(encoding="utf-8")

        kt_methods = set(re.findall(r"external\s+fun\s+([A-Za-z0-9]+)\s*\(", kt))
        self.assertEqual(len(kt_methods), 10, f"Expected 10 JNI external funs, found: {kt_methods}")
        for m in kt_methods:
            self.assertNotIn("_", m, f"JNI method must be strict camelCase without underscores: {m}")

        prefix = "Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_"
        rs_methods = set(re.findall(rf"pub\s+extern\s+\"system\"\s+fn\s+{prefix}([A-Za-z0-9_]+)\s*\(", rs))
        self.assertEqual(kt_methods, rs_methods)

    def test_kotlin_delimiters_design_system_and_listen_together_lock(self) -> None:
        kt = NATIVE_ACTIVITY_KT.read_text(encoding="utf-8")
        main_kt = MAIN_ACTIVITY_KT.read_text(encoding="utf-8")
        check_c_like_delimiters(kt, "NativeRemoteScreenActivity.kt")
        check_c_like_delimiters(main_kt, "MainActivity.kt")

        # My-Server Design System + cutout parity
        for token in (
            "0xFF0D0F10",
            "0xFFA6D957",
            "0xFFF4F6F8",
            "0xFFDC2626",
            "R.font.doto",
            "LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES",
            "WindowInsetsCompat.Type.displayCutout()",
            "WindowInsetsCompat.Type.systemBars()",
            "KEY_LOW_LATENCY",
            "PERFORMANCE_MODE_LOW_LATENCY",
            "FLAG_KEEP_SCREEN_ON",
            "WIFI_MODE_FULL_LOW_LATENCY",
            "MyServer:ScreenStream",
            "releaseAllInputs()",
        ):
            self.assertIn(token, kt, f"Missing required token in NativeRemoteScreenActivity.kt: {token}")

        # Listen Together hard lock: ZERO audio focus requests
        self.assertNotIn("requestAudioFocus", kt)
        # Zero em-dash in UI copy
        self.assertNotIn("\u2014", kt)

        # KeyScancode binary format must match input.rs (3-byte payload: 2B scancode + 1B flags)
        self.assertIn("header(KIND_KEY_SCANCODE, 3)", kt)

        # MainActivity wiring
        self.assertIn("fun openNativeRemoteScreen(configJson: String): Boolean", main_kt)
        self.assertIn("ScreenStreamNativeBridge.notifyNetworkChanged(", main_kt)
        self.assertIn("myserver:native-screen-closed", main_kt)

    def test_apply_android_overlay_syntax_and_idempotent_manifest_merge(self) -> None:
        proc = subprocess.run(["bash", "-n", str(OVERLAY_SH)], capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)

        sh_text = OVERLAY_SH.read_text(encoding="utf-8")
        # Extract manifest-merger python heredoc (second <<'PY' block)
        matches = re.findall(r"<<'PY'\n(.*?)\nPY", sh_text, flags=re.DOTALL)
        self.assertGreaterEqual(len(matches), 2)
        merger_code = matches[1]

        sample_manifest = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.algithaproject.myserver.android">
  <application android:label="MyServer">
    <activity android:name=".MainActivity" android:exported="true" />
  </application>
</manifest>
"""
        with tempfile.TemporaryDirectory() as tmp:
            mpath = Path(tmp) / "AndroidManifest.xml"
            mpath.write_text(sample_manifest, encoding="utf-8")
            for _ in range(2):
                res = subprocess.run(
                    ["python3", "-", str(mpath)],
                    input=merger_code,
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(res.returncode, 0, res.stderr)

            tree = ET.parse(mpath)
            root = tree.getroot()
            ns = "{http://schemas.android.com/apk/res/android}"
            app = root.find("application")
            self.assertIsNotNone(app)
            acts = [
                el for el in app.findall("activity")
                if el.get(f"{ns}name") == ".NativeRemoteScreenActivity"
            ]
            self.assertEqual(len(acts), 1, "Expected exactly 1 .NativeRemoteScreenActivity (idempotent)")
            act = acts[0]
            self.assertEqual(act.get(f"{ns}exported"), "false")
            self.assertEqual(act.get(f"{ns}resizeableActivity"), "true")
            self.assertEqual(act.get(f"{ns}screenOrientation"), "sensor")
            self.assertEqual(act.get(f"{ns}windowSoftInputMode"), "adjustNothing|stateHidden")

    def test_3way_ui_parity_and_forbidden_terms_isolation(self) -> None:
        js_android = UI_JS.read_bytes()
        js_backend = BACKEND_JS.read_bytes()
        js_desktop = DESKTOP_JS.read_bytes()
        self.assertEqual(js_android, js_backend)
        self.assertEqual(js_android, js_desktop)

        text_blobs = {
            "screen_stream.rs": SCREEN_STREAM_RS.read_text(encoding="utf-8"),
            "NativeRemoteScreenActivity.kt": NATIVE_ACTIVITY_KT.read_text(encoding="utf-8"),
            "screen-stream.js": js_android.decode("utf-8"),
        }
        for name, txt in text_blobs.items():
            lower = txt.lower()
            for banned in ("sunshine", "moonlight", "easytier"):
                self.assertNotIn(banned, lower, f"Forbidden term {banned!r} found in {name}")

        # Verify JS hook launches NativeRemoteScreenActivity for PC hosts only
        js_text = text_blobs["screen-stream.js"]
        self.assertIn("openNativeRemoteScreen", js_text)
        self.assertIn("myserver:native-screen-closed", js_text)
        self.assertIn("!isAndroidHost", js_text)


if __name__ == "__main__":
    unittest.main()
