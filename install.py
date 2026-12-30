#!/usr/bin/env python3
"""One-command installer for the device-specific SideDentV2 APKs.

Usage:
    python install.py                     # auto-detect device, install matching APK, configure
    python install.py --serial <SERIAL>   # target a specific adb device
    python install.py --target watch      # override device detection (phone|tablet|watch)
    python install.py --apk path.apk      # use an existing APK, skip build
    python install.py --build             # force rebuild of the matching APK before installing
    python install.py --no-shizuku        # accessibility-only (volume / crown keys only)

Requires Python 3.8+ and adb on PATH. Nothing in this script changes AOD / Doze
or any system display setting (except a temporary density tweak while tapping
Shizuku's permission dialog on round watches, restored immediately afterwards).
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent
PKGS = {
    "phone": "com.nocturn.sidedent.phone",
    "tablet": "com.nocturn.sidedent.tablet",
    "watch": "com.nocturn.sidedent.watch",
}
APK_NAMES = {
    "phone": "SideDent_Phone_2.0.apk",
    "tablet": "SideDent_Tablet_2.0.apk",
    "watch": "SideDent_Watch_2.0.apk",
}
SERVICE = "com.nocturn.sidedent.KeyWatchService"
SHIZUKU_PKG = "moe.shizuku.privileged.api"
PERM = "moe.shizuku.manager.permission.API_V23"


def pkg_of(kind):
    return PKGS[kind]


def a11y_of(kind):
    return f"{PKGS[kind]}/{SERVICE}"


def say(msg):
    print(f"[*] {msg}", flush=True)


def fail(msg):
    print(f"[!] {msg}", file=sys.stderr, flush=True)
    raise SystemExit(1)


def find_adb():
    adb = shutil.which("adb")
    if adb:
        return adb
    candidates = []
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(env):
            candidates.append(Path(os.environ[env]) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb"))
    candidates += [
        Path.home() / "AppData" / "Local" / "Android" / "Sdk" / "platform-tools" / "adb.exe",
        Path.home() / "Android" / "Sdk" / "platform-tools" / "adb",
        Path.home() / "Library" / "Android" / "sdk" / "platform-tools" / "adb",
    ]
    for c in candidates:
        if c.exists():
            return str(c)
    fail("adb not found. Install Android platform-tools or add adb to PATH.")


ADB = None


def adb(serial, *args, timeout=60):
    global ADB
    if ADB is None:
        ADB = find_adb()
    cmd = [ADB] + (["-s", serial] if serial else []) + list(args)
    r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                       errors="replace", timeout=timeout)
    return r.returncode, (r.stdout or "").strip(), (r.stderr or "").strip()


def sh(serial, command, timeout=60):
    return adb(serial, "shell", command, timeout=timeout)[1]


def pick_device(explicit):
    if explicit:
        return explicit
    rc, out, _ = adb(None, "devices")
    devices = [line.split()[0] for line in out.splitlines()[1:] if len(line.split()) >= 2 and line.split()[1] == "device"]
    if not devices:
        fail("No connected adb device. Connect via USB or wireless debugging (adb pair / adb connect).")
    if len(devices) > 1:
        fail("Multiple devices found: " + ", ".join(devices) + "\nPass --serial <device>.")
    return devices[0]


def device_kind(serial):
    features = sh(serial, "pm list features")
    if "android.hardware.type.watch" in features:
        return "watch"
    size = sh(serial, "wm size")
    density = sh(serial, "wm density")
    m = re.search(r"(\d+)x(\d+)", size)
    d = re.search(r"(\d+)", density)
    if m and d:
        dp = min(int(m.group(1)), int(m.group(2))) / max(int(d.group(1)), 1)
        if dp >= 600:
            return "tablet"
    return "phone"


def find_apk(explicit, kind):
    if explicit:
        p = Path(explicit).expanduser().resolve()
        if not p.exists():
            fail(f"APK not found: {p}")
        return p
    for d in (ROOT, ROOT.parent, Path.cwd()):
        p = d / APK_NAMES[kind]
        if p.exists():
            return p.resolve()
        # Also accept renamed releases such as SideDent_Phone_2.0.apk
        for alt in sorted(d.glob("SideDent*.apk")):
            if kind.lower() in alt.stem.lower():
                return alt.resolve()
    return None


def find_shizuku_apk():
    for d in (ROOT, ROOT.parent, Path.cwd()):
        p = d / "shizuku_app.apk"
        if p.exists():
            return p.resolve()
    return None


def build_apk(kind):
    build_py = ROOT / "build.py"
    if not build_py.exists():
        fail("Neither an APK nor build.py was found; cannot build.")
    say(f"Building {APK_NAMES[kind]} (first run downloads the toolchain automatically)...")
    r = subprocess.run([sys.executable, str(build_py), "--target", kind], cwd=str(ROOT))
    if r.returncode != 0:
        fail("Build failed. Check the output above.")
    apk = ROOT / APK_NAMES[kind]
    if not apk.exists():
        fail(f"Build did not produce {APK_NAMES[kind]}")
    return apk


def install_apk(serial, apk, kind):
    say(f"Installing {apk.name} on {kind} ({serial})...")
    rc, out, err = adb(serial, "install", "-r", str(apk), timeout=180)
    if rc != 0 or "Success" not in out:
        fail(f"adb install failed: {out} {err}")


def enable_a11y(serial, kind):
    say(f"Enabling accessibility for {pkg_of(kind)}...")
    if kind == "watch":
        sh(serial, f"appops set {pkg_of(kind)} BIND_ACCESSIBILITY_SERVICE allow")
    current = sh(serial, "settings get secure enabled_accessibility_services").strip()
    others = [a11y_of(k) for k in PKGS if k != kind]
    kept = [c for c in current.replace("null", "").split(":")
            if c and not any(c.startswith(o) for o in others)]
    kept.append(a11y_of(kind))
    sh(serial, "settings put secure enabled_accessibility_services ''")
    sh(serial, f"settings put secure enabled_accessibility_services '{':'.join(kept)}'")
    sh(serial, "settings put secure accessibility_enabled 1")


def start_shizuku(serial, pkg):
    if "shizuku_server" in sh(serial, "pidof shizuku_server"):
        say("Shizuku server already running.")
        return True
    if SHIZUKU_PKG not in sh(serial, f"pm list packages {SHIZUKU_PKG}"):
        apk = find_shizuku_apk()
        if apk is None:
            say("Shizuku is not installed and shizuku_app.apk was not found; skipping Shizuku setup.")
            say("Install Shizuku from https://shizuku.rikka.app/download/ then re-run this script.")
            return False
        say("Installing Shizuku...")
        rc, out, _ = adb(serial, "install", "-r", str(apk), timeout=180)
        if rc != 0 or "Success" not in out:
            fail(f"Shizuku install failed: {out}")

    pm = sh(serial, f"pm path {SHIZUKU_PKG}")
    if not pm.startswith("package:"):
        fail("Cannot locate Shizuku APK path")
    base = pm.strip().replace("package:", "").rsplit("/", 1)[0]
    abi = sh(serial, "getprop ro.product.cpu.abi")
    lib = "arm64" if "arm64" in abi else "arm"
    so = f"{base}/lib/{lib}/libshizuku.so"
    out = sh(serial, f"ls {so}")
    if so.split("/")[-1] not in out:
        lib = "arm64" if lib == "arm" else "arm"
        so = f"{base}/lib/{lib}/libshizuku.so"
    say(f"Starting Shizuku server ({lib})...")
    sh(serial, f"timeout 12 {so}", timeout=30)
    time.sleep(1.5)
    if "shizuku_server" not in sh(serial, "pidof shizuku_server"):
        say("Shizuku server did not start from adb shell; start it in the Shizuku app or via wireless debugging.")
        return False
    sh(serial, f"pm grant {pkg} {PERM}")
    return True


def dump_ui(serial):
    sh(serial, "rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml >/dev/null 2>&1")
    xml = sh(serial, "cat /sdcard/ui.xml")
    sh(serial, "rm -f /sdcard/ui.xml")
    return xml


def find_button(xml, labels):
    try:
        root = ET.fromstring(xml)
    except ET.ParseError:
        return None
    for node in root.iter("node"):
        text = (node.attrib.get("text") or "").strip()
        if any(label in text for label in labels) and node.attrib.get("bounds"):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib["bounds"])
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                if x2 > x1 and y2 > y1 and x1 >= 0 and y1 >= 0:
                    return (x1 + x2) // 2, (y1 + y2) // 2
    return None


def auto_grant_shizuku(serial, kind, pkg):
    """Tap the app's 'Authorize Shizuku' button, then 'Always allow' in Shizuku's dialog."""
    labels = ("始终允许", "允许", "Allow", "Always allow")
    density_changed = False
    try:
        sh(serial, f"am start -n {pkg}/.HomeActivity >/dev/null 2>&1")
        time.sleep(1.2)
        xml = dump_ui(serial)
        btn = find_button(xml, ("授权 SHIZUKU", "授权 Shizuku", "Authorize Shizuku"))
        if btn is None:
            # Scroll down to the Shizuku card
            sh(serial, "input swipe 240 400 240 120 300")
            time.sleep(0.5)
            xml = dump_ui(serial)
            btn = find_button(xml, ("授权 SHIZUKU", "授权 Shizuku", "Authorize Shizuku"))
        if btn is None:
            return False

        sh(serial, f"input tap {btn[0]} {btn[1]}")
        time.sleep(1.0)
        xml = dump_ui(serial)
        allow = find_button(xml, labels)
        if allow is None and kind == "watch":
            # On round Wear OS screens Shizuku's dialog buttons are clipped off-screen
            # at density 320; a temporary density reduction brings them back.
            say("Round-screen Shizuku dialog is clipped; temporarily lowering density to tap 'Always allow'...")
            sh(serial, "wm density 160")
            density_changed = True
            time.sleep(0.8)
            sh(serial, "input keyevent 224")
            sh(serial, f"am start -n {pkg}/.HomeActivity >/dev/null 2>&1")
            time.sleep(1.0)
            sh(serial, "input swipe 240 120 240 400 300")  # bring the grant button back into view
            time.sleep(0.5)
            xml = dump_ui(serial)
            btn2 = find_button(xml, ("授权 SHIZUKU", "授权 Shizuku", "Authorize Shizuku"))
            if btn2:
                sh(serial, f"input tap {btn2[0]} {btn2[1]}")
                time.sleep(1.0)
                xml = dump_ui(serial)
                allow = find_button(xml, labels)
        if allow is None:
            return False
        say("Tapping 'Always allow' in Shizuku authorization dialog...")
        sh(serial, f"input tap {allow[0]} {allow[1]}")
        time.sleep(1.5)
        return True
    finally:
        if density_changed:
            sh(serial, "wm density reset")
            time.sleep(0.5)


def verify(serial, kind, use_shizuku):
    say("Verifying...")
    sh(serial, "logcat -c")
    enable_a11y(serial, kind)
    time.sleep(3.5)
    log = sh(serial, "logcat -d | grep -i DentV2")
    a11y_ok = "overlay attached" in log
    power_ok = "shizuku reader bound" in log
    evdev = re.search(r"evdev devices=.*", log)
    print(f"  Accessibility overlay : {'OK' if a11y_ok else 'NOT READY'}")
    if use_shizuku:
        print(f"  Shizuku /dev/input    : {'OK' if power_ok else 'NOT AUTHORIZED OR NOT RUNNING'}")
        if evdev:
            print(f"  {evdev.group(0)}")
    if not a11y_ok:
        print("\n[!] Accessibility did not start. Check: settings get secure enabled_accessibility_services")
    if use_shizuku and not power_ok:
        print("\n[!] Power-key reader not bound. Open the app and tap 'Authorize Shizuku',")
        print("    or start Shizuku via wireless debugging / root, then re-run this script.")
    return a11y_ok and (not use_shizuku or power_ok)


def main():
    ap = argparse.ArgumentParser(description="Install and configure the matching SideDentV2 APK.")
    ap.add_argument("--serial", help="adb device serial (required when multiple devices are connected)")
    ap.add_argument("--target", choices=list(PKGS), help="override device type detection")
    ap.add_argument("--apk", help="path to an existing SideDentV2 APK")
    ap.add_argument("--build", action="store_true", help="force rebuild before installing")
    ap.add_argument("--no-shizuku", action="store_true", help="skip Shizuku (power key) setup")
    ap.add_argument("--skip-grant", action="store_true", help="do not auto-tap the Shizuku permission dialog")
    args = ap.parse_args()

    serial = pick_device(args.serial)
    kind = args.target or device_kind(serial)
    pkg = pkg_of(kind)
    say(f"Detected: {kind.upper()}  [{serial}]  ->  {pkg}")

    apk = None if args.build else find_apk(args.apk, kind)
    if apk is None:
        apk = build_apk(kind)
    install_apk(serial, apk, kind)
    enable_a11y(serial, kind)

    use_shizuku = not args.no_shizuku
    if use_shizuku:
        if start_shizuku(serial, pkg):
            sh(serial, f"pm grant {pkg} {PERM}")
            if not args.skip_grant:
                auto_grant_shizuku(serial, kind, pkg)

    ok = verify(serial, kind, use_shizuku)
    if ok:
        print(f"\n[OK] {apk.name} is ready. Grant battery/background unrestricted in system settings if needed.")
    else:
        fail("Setup incomplete; see the messages above.")


if __name__ == "__main__":
    main()
