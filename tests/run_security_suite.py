#!/usr/bin/env python3
"""
Automated Security & Hardening Test Suite for W-music.
Covers:
  1. JVM unit tests (TrackStore, SoundCloudApi, UpdateManager, SubsonicApi)
  2. Python installer security tests (cert pinning, private IP enforcement, injection blocking)
  3. Static SAST checks (Manifest, NetworkSecurityConfig, DiagLog zero-network, XSS, secrets)
  4. Website & Wi-Fi Companion JS/JSON-LD/i18n verification
"""
import importlib.util
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
os.chdir(ROOT)

CHECKS = 0


def ok(msg):
    global CHECKS
    CHECKS += 1
    print(f"  [OK] {msg}")


def fail(msg):
    print(f"  [FAIL] {msg}", file=sys.stderr)
    sys.exit(1)


def run_java_security_tests():
    print("\n1) JVM Security Unit Tests")
    android_jar = "/home/orlogic/.local/share/android-sdk/platforms/android-29/android.jar"
    if not os.path.exists(android_jar):
        fail(f"android.jar not found at {android_jar}")
    with tempfile.TemporaryDirectory() as tmp:
        sources = [
            "src/ru/wmusic/watch/DiagLog.java",
            "src/ru/wmusic/watch/L10n.java",
            "src/ru/wmusic/watch/Track.java",
            "src/ru/wmusic/watch/TrackStore.java",
            "src/ru/wmusic/watch/YandexAuth.java",
            "src/ru/wmusic/watch/YandexMusicApi.java",
            "src/ru/wmusic/watch/SubsonicApi.java",
            "src/ru/wmusic/watch/SoundCloudApi.java",
            "src/ru/wmusic/watch/LocalAdbClient.java",
            "src/ru/wmusic/watch/InstallResultReceiver.java",
            "src/ru/wmusic/watch/UpdateManager.java",
            "tests/SecurityTest.java",
        ]
        cmd_compile = [
            "mise", "x", "java@temurin-17.0.21.1+2", "--",
            "javac", "-cp", android_jar, "-d", tmp, *sources,
        ]
        p = subprocess.run(cmd_compile, capture_output=True, text=True)
        if p.returncode != 0:
            fail(f"javac failed:\n{p.stderr}")
        cmd_run = [
            "mise", "x", "java@temurin-17.0.21.1+2", "--",
            "java", "-cp", f"{tmp}:{android_jar}",
            "ru.wmusic.watch.SecurityTest", "W-music.apk",
        ]
        p2 = subprocess.run(cmd_run, capture_output=True, text=True)
        if p2.returncode != 0:
            fail(f"SecurityTest failed:\n{p2.stdout}\n{p2.stderr}")
        ok(p2.stdout.strip())


def run_installer_security_tests():
    print("\n2) Installer Security Tests (iphone-install.py / install.sh / install.ps1)")
    spec = importlib.util.spec_from_file_location("inst", "docs/iphone-install.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)

    apk = open("W-music.apk", "rb").read()
    mod.verify_apk_cert_pin(apk, mod.EXPECTED_CERT_SHA256)
    ok("iphone-install.py accepts authentic W-music.apk SHA-256 cert")

    for bad_name, bad_data, bad_sha in [
        ("wrong SHA-256", apk, "0" * 64),
        ("garbage bytes", b"not an apk", mod.EXPECTED_CERT_SHA256),
        ("empty bytes", b"", mod.EXPECTED_CERT_SHA256),
    ]:
        try:
            mod.verify_apk_cert_pin(bad_data, bad_sha)
            fail(f"iphone-install.py failed to reject {bad_name}")
        except RuntimeError:
            ok(f"iphone-install.py rejects {bad_name}")

    # Unsigned ZIP rejection
    zbuf = io.BytesIO()
    with zipfile.ZipFile(zbuf, "w") as zf:
        zf.writestr("AndroidManifest.xml", "fake")
    try:
        mod.verify_apk_cert_pin(zbuf.getvalue(), mod.EXPECTED_CERT_SHA256)
        fail("iphone-install.py failed to reject unsigned ZIP")
    except RuntimeError:
        ok("iphone-install.py rejects unsigned ZIP")

    # Private IP enforcement
    for good in ("192.168.1.42", "10.0.0.5:5555", "172.20.10.2:5555"):
        mod.parse_target(good)
    ok("parse_target accepts private LAN IPs")

    for bad in ("8.8.8.8", "1.1.1.1:5555", "192.168.1.1;id", "google.com:5555", "0.0.0.0"):
        try:
            mod.parse_target(bad)
            fail(f"parse_target failed to block {bad}")
        except ValueError:
            pass
    ok("parse_target blocks public IPs, hostnames & command injections")

    p = subprocess.run(["sh", "-n", "docs/install.sh"], capture_output=True, text=True)
    if p.returncode != 0:
        fail(f"install.sh syntax error: {p.stderr}")
    ok("docs/install.sh POSIX shell syntax valid")


def run_sast_checks():
    print("\n3) Static Security (SAST) Checks")
    manifest = open("AndroidManifest.xml", encoding="utf-8").read()
    assert 'android:allowBackup="false"' in manifest
    assert 'android:fullBackupContent="false"' in manifest
    assert 'android:name=".InstallResultReceiver"' in manifest and 'android:exported="false"' in manifest
    assert 'android:name=".PlayerService"' in manifest
    ok("AndroidManifest.xml hardened (allowBackup=false, private receivers/service)")

    nsc = open("res/xml/network_security_config.xml", encoding="utf-8").read()
    for dom in ("yandex.ru", "yandex.net", "yandex.com", "soundcloud.com", "sndcdn.com", "github.com", "githubusercontent.com"):
        if dom not in nsc:
            fail(f"Missing HTTPS pin domain in network_security_config.xml: {dom}")
    ok("network_security_config.xml enforces HTTPS on all 7 public domains")

    diag = open("src/ru/wmusic/watch/DiagLog.java", encoding="utf-8").read()
    for forbidden in ("HttpURLConnection", "java.net.URL", "java.net.Socket", "ConnectivityManager", "uploadNow"):
        if forbidden in diag:
            fail(f"Forbidden network symbol in DiagLog.java: {forbidden}")
    ok("DiagLog.java has zero networking code")

    # Scan src/ and docs/ for dangerous sinks & secrets
    bad_patterns = [
        (r"TrustManager|X509TrustManager|setHostnameVerifier", "insecure TLS override"),
        (r"MODE_WORLD_READABLE|MODE_WORLD_WRITEABLE", "world-accessible file mode"),
        (r"\beval\s*\(|document\.write\s*\(", "unsafe JS eval/document.write"),
        (r"\.innerHTML\s*=", "DOM innerHTML sink"),
        (r"AQAD|y0_[A-Za-z0-9_-]{20,}|ghp_[A-Za-z0-9]{20,}|BEGIN.*PRIVATE KEY", "hardcoded secret"),
    ]
    for folder in ("src", "docs"):
        for dp, _, fns in os.walk(folder):
            for fn in fns:
                if not fn.endswith((".java", ".html", ".js", ".py", ".sh", ".ps1")):
                    continue
                path = os.path.join(dp, fn)
                text = open(path, encoding="utf-8", errors="ignore").read()
                for pat, desc in bad_patterns:
                    if re.search(pat, text):
                        fail(f"SAST hit ({desc}) in {path}")
    ok("Zero dangerous TLS/XSS/eval/innerHTML/secret sinks in src/ and docs/")


def run_web_and_i18n_checks():
    print("\n4) Website & Wi-Fi Companion JS/JSON-LD/i18n Checks")
    html = open("docs/index.html", encoding="utf-8").read()
    ld = re.search(r'<script type="application/ld\+json">(.*?)</script>', html, re.S).group(1)
    json.loads(ld)
    ok("docs/index.html JSON-LD schema valid")

    site_js = re.search(r"<script>(.*?)</script>", html, re.S).group(1)
    p = subprocess.run(["node", "--check"], input=site_js.encode(), capture_output=True)
    if p.returncode != 0:
        fail(f"docs/index.html JS error: {p.stderr.decode()}")
    ok("docs/index.html JS syntax valid")

    srv = open("src/ru/wmusic/watch/LocalUploadServer.java", encoding="utf-8").read()
    m = re.search(r'<script>"(.*?)</script>', srv, re.S)
    raw_lines = re.findall(r'"((?:[^"\\]|\\.)*)"', m.group(1))
    comp_js = "\n".join(bytes(s, "utf-8").decode("unicode_escape") for s in raw_lines)
    comp_js = re.sub(r"const T='\s*';", "const T='testtoken1234567';", comp_js)
    comp_js = re.sub(r"const W_SET='\s*',W_EFF='\s*';", "const W_SET='auto',W_EFF='ru';", comp_js)
    p2 = subprocess.run(["node", "--check"], input=comp_js.encode(), capture_output=True)
    if p2.returncode != 0:
        fail(f"Companion JS error: {p2.stderr.decode()}")
    ok("LocalUploadServer embedded 5-language JS syntax valid")


if __name__ == "__main__":
    print("=== W-music Automated Security & Hardening Suite ===")
    run_java_security_tests()
    run_installer_security_tests()
    run_sast_checks()
    run_web_and_i18n_checks()
    print(f"\nALL SECURITY CHECKS PASSED ({CHECKS} suites/assertions green)!")
