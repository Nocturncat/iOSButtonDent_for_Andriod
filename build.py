#!/usr/bin/env python3
"""Build three separate SideDent APKs (phone / tablet / watch), no Gradle required.

Usage:
    python build.py                  # build all three APKs
    python build.py --target phone   # build only one target (phone|tablet|watch)

Each target is a distinct applicationId so all three can coexist on one device
and each has its own defaults, accessibility service and Shizuku authorization.
Missing tools (JDK 17, Android SDK 35, Kotlin 2.0.21, Shizuku API) are downloaded
automatically into ~/.android-build (or SIDEDENT_BUILD_HOME) on first run.
"""
import argparse
import glob
import os
import platform
import shutil
import subprocess
import sys
import tarfile
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BUILD = Path(os.environ.get("SIDEDENT_BUILD_HOME") or (Path.home() / ".android-build")).expanduser()
WIN = os.name == "nt"
EXE = ".exe" if WIN else ""

JDK = BUILD / "jdk" / "jdk17"
JAVA = JDK / ("bin/java" + EXE)
JAVAC = JDK / ("bin/javac" + EXE)
KEYTOOL = JDK / ("bin/keytool" + EXE)
SDK = BUILD / "sdk"
ANDROID_JAR = SDK / "platforms" / "android-35" / "android.jar"
BT = SDK / "build-tools" / "35.0.0"
AAPT2 = BT / ("aapt2" + EXE)
ZIPALIGN = BT / ("zipalign" + EXE)
D8_JAR = BT / "lib" / "d8.jar"
APKSIGNER_JAR = BT / "lib" / "apksigner.jar"
KOTLIN = BUILD / "kotlin"
K_JARS = [
    KOTLIN / "kotlin-compiler-embeddable-2.0.21.jar",
    KOTLIN / "kotlin-stdlib-2.0.21.jar",
    KOTLIN / "kotlin-reflect-2.0.21.jar",
    KOTLIN / "kotlin-script-runtime-2.0.21.jar",
    KOTLIN / "trove4j-1.0.20200330.jar",
    KOTLIN / "kotlinx-coroutines-core-jvm-1.8.1.jar",
    KOTLIN / "annotations-24.0.1.jar",
]
KOTLIN_STDLIB = KOTLIN / "kotlin-stdlib-2.0.21.jar"
SHIZUKU = BUILD / "shizuku"
SHIZUKU_JARS = [SHIZUKU / name / "classes.jar" for name in ("api", "provider", "aidl", "shared")]
OUT = ROOT / "out"
KEYSTORE = BUILD / "sidedent.keystore"
KEY_ALIAS = "nocturncat"
CODE_PKG = "com.nocturn.sidedent"

TARGETS = {
    "phone": {
        "pkg": "com.nocturn.sidedent.phone",
        "apk": "SideDent_Phone_2.0.apk",
        "label": "侧键凹陷 · 手机",
        "is_tablet": False,
        "is_watch": False,
        "feature": "",
    },
    "tablet": {
        "pkg": "com.nocturn.sidedent.tablet",
        "apk": "SideDent_Tablet_2.0.apk",
        "label": "侧键凹陷 · 平板",
        "is_tablet": True,
        "is_watch": False,
        "feature": "",
    },
    "watch": {
        "pkg": "com.nocturn.sidedent.watch",
        "apk": "SideDent_Watch_2.0.apk",
        "label": "侧键凹陷 · 手表",
        "is_tablet": False,
        "is_watch": True,
        "feature": '    <uses-feature android:name="android.hardware.type.watch" android:required="true" />\n',
    },
}

MVN = "https://repo1.maven.org/maven2"
KOTLIN_URLS = {
    "kotlin-compiler-embeddable-2.0.21.jar": f"{MVN}/org/jetbrains/kotlin/kotlin-compiler-embeddable/2.0.21/kotlin-compiler-embeddable-2.0.21.jar",
    "kotlin-stdlib-2.0.21.jar": f"{MVN}/org/jetbrains/kotlin/kotlin-stdlib/2.0.21/kotlin-stdlib-2.0.21.jar",
    "kotlin-reflect-2.0.21.jar": f"{MVN}/org/jetbrains/kotlin/kotlin-reflect/2.0.21/kotlin-reflect-2.0.21.jar",
    "kotlin-script-runtime-2.0.21.jar": f"{MVN}/org/jetbrains/kotlin/kotlin-script-runtime/2.0.21/kotlin-script-runtime-2.0.21.jar",
    "trove4j-1.0.20200330.jar": f"{MVN}/org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar",
    "kotlinx-coroutines-core-jvm-1.8.1.jar": f"{MVN}/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.1/kotlinx-coroutines-core-jvm-1.8.1.jar",
    "annotations-24.0.1.jar": f"{MVN}/org/jetbrains/annotations/24.0.1/annotations-24.0.1.jar",
}
SHIZUKU_VER = "13.1.5"


def run(cmd, **kw):
    print("+", " ".join(str(c) for c in cmd), flush=True)
    r = subprocess.run([str(c) for c in cmd], capture_output=True, text=True,
                       encoding="utf-8", errors="replace", **kw)
    if r.returncode != 0:
        print((r.stdout or "")[-6000:])
        print((r.stderr or "")[-6000:], file=sys.stderr)
        raise SystemExit(f"FAILED ({r.returncode}): {cmd[0]}")
    if (r.stdout or "").strip():
        print(r.stdout.strip()[-2000:])
    return r


def cp(paths):
    return os.pathsep.join(str(p) for p in paths)


def download(url, dest):
    dest = Path(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.exists() and dest.stat().st_size > 0:
        return dest
    print(f"Downloading {url}", flush=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    req = urllib.request.Request(url, headers={"User-Agent": "SideDentV2-build/1.0"})
    with urllib.request.urlopen(req, timeout=180) as resp, open(tmp, "wb") as f:
        shutil.copyfileobj(resp, f)
    tmp.replace(dest)
    return dest


def unzip(src, dst, member=None):
    dst = Path(dst)
    dst.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(src) as z:
        if member:
            out = dst / member
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_bytes(z.read(member))
        else:
            z.extractall(dst)


def untar(src, dst):
    dst = Path(dst)
    dst.mkdir(parents=True, exist_ok=True)
    with tarfile.open(src) as t:
        t.extractall(dst)


def ensure_toolchain():
    global JDK, JAVA, JAVAC, KEYTOOL
    # Portable fallback for JDK on this machine
    if not JAVA.exists():
        alt = Path(r"C:\Users\Nocturncat\.android-build\jdk\jdk17.0.21_1")
        if (alt / ("bin/java" + EXE)).exists():
            JDK = alt
            JAVA = JDK / ("bin/java" + EXE)
            JAVAC = JDK / ("bin/javac" + EXE)
            KEYTOOL = JDK / ("bin/keytool" + EXE)

    # 1. JDK 17 (Eclipse Temurin)
    if not JAVA.exists():
        os_name, arch = {"Windows": "windows", "Darwin": "mac", "Linux": "linux"}[platform.system()], \
            {"x86_64": "x64", "AMD64": "x64", "aarch64": "aarch64", "arm64": "aarch64"}.get(platform.machine(), "x64")
        ext = "zip" if WIN else "tar.gz"
        url = f"https://api.adoptium.net/v3/binary/latest/17/ga/{os_name}/{arch}/jdk/hotspot/normal/eclipse"
        arc = download(url, BUILD / "downloads" / f"jdk17.{ext}")
        staging = BUILD / "jdk" / "_tmp"
        if staging.exists():
            shutil.rmtree(staging)
        (unzip if WIN else untar)(arc, staging)
        found = next(iter(staging.glob("jdk-17*")), None)
        if found is None:
            raise SystemExit("JDK archive did not contain jdk-17*")
        target = BUILD / "jdk" / "jdk17"
        if target.exists():
            shutil.rmtree(target)
        found.rename(target)
        shutil.rmtree(staging)

    # 2. Android SDK platform 35 + build-tools 35.0.0
    if not (ANDROID_JAR.exists() and AAPT2.exists() and ZIPALIGN.exists() and D8_JAR.exists() and APKSIGNER_JAR.exists()):
        os_name = {"Windows": "win", "Darwin": "mac", "Linux": "linux"}[platform.system()]
        url = f"https://dl.google.com/android/repository/commandlinetools-{os_name}-11076708_latest.zip"
        arc = download(url, BUILD / "downloads" / "cmdline-tools.zip")
        cmt = SDK / "cmdline-tools" / "latest"
        if not (cmt / ("bin/sdkmanager" + EXE)).exists():
            unzip(arc, SDK / "cmdline-tools" / "_tmp")
            inner = SDK / "cmdline-tools" / "_tmp" / "cmdline-tools"
            if cmt.exists():
                shutil.rmtree(cmt)
            inner.rename(cmt)
            shutil.rmtree(SDK / "cmdline-tools" / "_tmp")
        sdkmanager = cmt / "bin" / ("sdkmanager" + EXE)
        env = os.environ.copy()
        env["JAVA_HOME"] = str(JDK)
        env["ANDROID_HOME"] = str(SDK)
        subprocess.run([str(sdkmanager), "--sdk_root=" + str(SDK), "platforms;android-35", "build-tools;35.0.0"],
                       input="y\n" * 40, text=True, env=env, check=True)

    # 3. Kotlin compiler & stdlib
    KOTLIN.mkdir(parents=True, exist_ok=True)
    for name, url in KOTLIN_URLS.items():
        download(url, KOTLIN / name)

    # 4. Shizuku API AARs -> classes.jar
    for name in ("api", "provider", "aidl", "shared"):
        target = SHIZUKU / name / "classes.jar"
        if not target.exists():
            url = f"{MVN}/dev/rikka/shizuku/{name}/{SHIZUKU_VER}/{name}-{SHIZUKU_VER}.aar"
            arc = download(url, BUILD / "downloads" / f"shizuku-{name}.aar")
            unzip(arc, target.parent, "classes.jar")


def ensure_keystore():
    """Create a dedicated signing identity carrying the author's name."""
    if KEYSTORE.exists():
        return
    KEYSTORE.parent.mkdir(parents=True, exist_ok=True)
    run([KEYTOOL, "-genkeypair", "-keystore", KEYSTORE,
         "-storepass", "android", "-keypass", "android",
         "-alias", KEY_ALIAS, "-keyalg", "RSA", "-keysize", "2048",
         "-validity", "10000",
         "-dname", "CN=Nocturncat, OU=SideDent, O=Nocturncat, C=CN",
         "-storetype", "PKCS12"])


def extract_shizuku_classes():
    shizuku_classes = OUT / "shizuku_classes"
    shizuku_classes.mkdir(parents=True, exist_ok=True)
    for jar in SHIZUKU_JARS:
        with zipfile.ZipFile(jar, "r") as z:
            for name in z.namelist():
                if name.endswith(".class"):
                    target = shizuku_classes / name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(z.read(name))
    return shizuku_classes


def render_manifest(spec):
    xml = (ROOT / "AndroidManifest.xml").read_text(encoding="utf-8")
    pkg = spec["pkg"]
    xml = xml.replace('package="com.nocturn.sidedent"', f'package="{pkg}"')
    # Component classes stay in the shared code package; qualify them explicitly
    # because ".KeyWatchService" would otherwise resolve under the new applicationId.
    for comp in (".HomeActivity", ".KeyWatchService", ".BootReceiver"):
        xml = xml.replace(f'android:name="{comp}"',
                          f'android:name="com.nocturn.sidedent.{comp[1:]}"')
    xml = xml.replace('android:label="@string/app_name"', f'android:label="{spec["label"]}"')
    xml = xml.replace('android:label="@string/a11y_label"', f'android:label="{spec["label"]}"')
    xml = xml.replace("com.nocturn.sidedent.ACTION_WAKE", f"{pkg}.ACTION_WAKE")
    xml = xml.replace('android:authorities="com.nocturn.sidedent.shizuku"',
                      f'android:authorities="{pkg}.shizuku"')
    if spec["feature"]:
        xml = xml.replace('    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35" />\n',
                          '    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35" />\n'
                          + spec["feature"])
    return xml


def render_target_kt(name, spec):
    return f"""package {CODE_PKG}

/** Generated by build.py for the {name} APK; do not edit. */
object BuildTarget {{
    const val TARGET = "{name}"
    const val PACKAGE = "{spec['pkg']}"
    const val A11Y = "{spec['pkg']}/{CODE_PKG}.KeyWatchService"
    const val IS_TABLET = {'true' if spec['is_tablet'] else 'false'}
    const val IS_WATCH = {'true' if spec['is_watch'] else 'false'}
}}
"""


def build_one(name, spec, flats, shizuku_classes):
    print(f"\n=== Building {name}: {spec['apk']} ({spec['pkg']}) ===", flush=True)
    t = OUT / name
    for sub in ("classes", "gen", "dex"):
        d = t / sub
        if d.exists():
            shutil.rmtree(d)
        d.mkdir(parents=True, exist_ok=True)
    manifest = t / "AndroidManifest.xml"
    manifest.write_text(render_manifest(spec), encoding="utf-8")
    target_kt = t / "BuildTarget.kt"
    target_kt.write_text(render_target_kt(name, spec), encoding="utf-8")

    # R.java is generated under CODE_PKG so the shared Kotlin sources compile unchanged.
    run([AAPT2, "link", "-o", t / "resources.apk",
         "-I", ANDROID_JAR,
         "--manifest", manifest,
         "--java", t / "gen",
         "--custom-package", CODE_PKG,
         "--auto-add-overlay", *flats])
    r_java = next(iter((t / "gen").rglob("R.java")), None)
    if r_java is None:
        raise SystemExit(f"R.java not generated for {name}")

    run([JAVAC, "-encoding", "UTF-8", "-source", "17", "-target", "17",
         "-cp", cp([ANDROID_JAR]), "-d", t / "classes", r_java])

    kt_files = sorted(str(p) for p in (ROOT / "src").rglob("*.kt")) + [str(target_kt)]
    compile_cp = cp([ANDROID_JAR, t / "classes", *SHIZUKU_JARS, KOTLIN_STDLIB])
    run([JAVA, "-cp", cp(K_JARS), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
         "-jvm-target", "17", "-no-stdlib", "-cp", compile_cp,
         "-d", t / "classes", *kt_files])

    # Extract Shizuku classes as individual .class files: passing the AAR jar
    # alongside other inputs can make D8 treat it as classpath-only, leaving
    # rikka.shizuku.* out of the dex and causing NoClassDefFoundError at runtime.
    class_files = sorted(str(p) for p in (t / "classes").rglob("*.class"))
    class_files += sorted(str(p) for p in shizuku_classes.rglob("*.class"))
    run([JAVA, "-cp", D8_JAR, "com.android.tools.r8.D8",
         "--min-api", "26", "--lib", ANDROID_JAR,
         "--output", t / "dex",
         *class_files, KOTLIN_STDLIB,
         KOTLIN / "annotations-24.0.1.jar"])
    dex_files = sorted((t / "dex").glob("classes*.dex"))
    if not dex_files:
        raise SystemExit(f"No dex produced for {name}")

    unsigned = t / "unsigned.apk"
    with zipfile.ZipFile(t / "resources.apk", "r") as base, \
            zipfile.ZipFile(unsigned, "w", zipfile.ZIP_DEFLATED) as out:
        for item in base.infolist():
            out.writestr(item, base.read(item.filename))
        for dex in dex_files:
            out.write(dex, dex.name)

    aligned = t / "aligned.apk"
    run([ZIPALIGN, "-p", "-f", "4", unsigned, aligned])

    final = ROOT / spec["apk"]
    run([JAVA, "-cp", APKSIGNER_JAR, "com.android.apksigner.ApkSignerTool", "sign",
         "--ks", KEYSTORE, "--ks-key-alias", KEY_ALIAS,
         "--ks-pass", "pass:android", "--key-pass", "pass:android",
         "--v1-signing-enabled", "true", "--v2-signing-enabled", "true",
         "--v3-signing-enabled", "true",
         "--out", final, aligned])
    print(f"BUILD OK: {final} ({final.stat().st_size} bytes)")


def main():
    ap = argparse.ArgumentParser(description="Build separate SideDent APKs for phone / tablet / watch.")
    ap.add_argument("--target", default="all",
                    help="target to build: phone, tablet, watch, comma-separated, or all (default: all)")
    args = ap.parse_args()
    if args.target == "all":
        selected = list(TARGETS)
    else:
        selected = [s.strip() for s in args.target.split(",") if s.strip()]
        for s in selected:
            if s not in TARGETS:
                raise SystemExit(f"Unknown target '{s}'. Choose from: {', '.join(TARGETS)}")

    ensure_toolchain()
    for p in [JAVA, JAVAC, KEYTOOL, ANDROID_JAR, AAPT2, ZIPALIGN, D8_JAR, APKSIGNER_JAR,
              *SHIZUKU_JARS, *K_JARS]:
        if not p.exists():
            raise SystemExit(f"Missing tool: {p}")

    (OUT / "compiled").mkdir(parents=True, exist_ok=True)
    run([AAPT2, "compile", "--dir", ROOT / "res", "-o", OUT / "compiled"])
    flats = sorted(glob.glob(str(OUT / "compiled" / "**" / "*.flat"), recursive=True))
    if not flats:
        raise SystemExit("No compiled resources")
    shizuku_classes = extract_shizuku_classes()
    ensure_keystore()

    for name in selected:
        build_one(name, TARGETS[name], flats, shizuku_classes)


if __name__ == "__main__":
    main()
