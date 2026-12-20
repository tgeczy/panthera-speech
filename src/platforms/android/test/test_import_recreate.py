"""The settings screen rebuilt while it checks a zip to import, on the attached
phone (panthera-speech#38, and #40's second half).

An import shows "Checking zip" while a worker reads the zip (ZipImport.inspect:
seconds, or minutes for Alex from a cloud source).  A configuration change in
that time -- the screen turned, a keyboard, dark mode, font size -- rebuilds
the screen; the worker then dismissed the destroyed screen's dialog, whose
window was gone: IllegalArgumentException, and the app's process died, the TTS
service with it.  And the rebuilt screen read its intent's import again, so the
same zip was checked -- and, had it held an engine, imported -- twice.

The case: a zip of four engine binaries, 60 MB each, with no version in
them (so the check must read them, and refuses: nothing is ever
imported) pushed to the app's own external files folder, the check started
through the adb route (`am start ... --es import <path>`), dark mode switched
0.1 s in.  Then the app's process must be the one it was, the log must show no
crash, and the rebuilt screen must report the check's outcome exactly once.
Dark mode is put back as it was.

    python test_import_recreate.py [--tries 3] [--confirm]     (ANDROID_SERIAL picks the device)

`--confirm` adds the second half: a plan waiting for its answer survives a
rebuild too (the first fix kept the check across a rebuild and lost the question that
follows it).  A tiny zip the check accepts as a Lion engine is started the
same way; a release build asks "Import engine data?" and waits.  Dark mode is
switched while it waits, and the rebuilt screen must ask again, with the
outcome still found only once.  Nobody answers: the app is stopped, so
nothing is imported -- and the zip is made so that an OK pressed by accident
imports nothing either (see probe_zip).  It runs only against a release build
that has just passed the first half: a debug build imports from adb without
asking.

Works with a debug or a release build.  Adapted from ssi263-speech's test for
the same class (e3d43be).
"""
import argparse
import os
import random
import subprocess
import sys
import tempfile
import time
import zipfile

PKG = "com.pantheraspeech.tts"
ACT = PKG + "/.SettingsActivity"
ADB = os.environ.get("ADB") or "adb"
DEVICE_DIR = "/sdcard/Android/data/%s/files" % PKG


def adb(*args, check=True):
    env = dict(os.environ, MSYS_NO_PATHCONV="1")
    r = subprocess.run([ADB] + list(args), capture_output=True, text=True, errors="replace", env=env)
    if check and r.returncode:
        raise RuntimeError("adb %s: %s" % (" ".join(args), r.stderr.strip()))
    return r.stdout


def pid():
    return adb("shell", "pidof", PKG, check=False).strip()


MACINTALK = "Speech/Synthesizers/MacinTalk.SpeechSynthesizer/Contents/MacOS/MacinTalk"


def big_zip(path, mb=60):
    """A zip the check must actually read, and refuses.  From a file the check
    reads only the central directory and the entries it wants, so a zip of
    small files is checked in milliseconds -- over before any rebuild.  So:
    under each of four generation folders, an "engine" binary of random bytes
    just under the 64 MB the check will read, with no version in it.  The
    check reads all four, cannot tell which generation any of them is, and
    refuses: nothing is ever imported."""
    rng = random.Random(38)
    with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as z:
        for gen in ("tiger", "leopard", "snowleopard", "lion"):
            z.writestr(gen + "/" + MACINTALK, rng.randbytes(mb << 20))


def probe_zip(path):
    """A zip the check accepts and the import cannot use, so that even an OK
    pressed by accident replaces nothing.  Its directory names a Lion engine
    -- which is what the check reads from a file, entry by entry -- while
    each entry's own header, which is what the import reads front to back,
    names it somewhere else: the import finds nothing for its plan and fails
    as incomplete, with the Lion on the phone untouched."""
    import struct
    import zlib
    files = [(MACINTALK, b"test SpeechSynthesis-4.0.74 engine"),
             ("SpeechDictionary.framework/Versions/A/SpeechDictionary", b"dictionary"),
             ("Speech/Voices/Alex.SpeechVoice/Contents/Resources/Alex", b"\0\1\2\3")]
    local, central = bytearray(), bytearray()
    for name, data in files:
        listed, stored = ("lion/" + name).encode(), ("zion/" + name).encode()
        crc, offset = zlib.crc32(data), len(local)
        local += struct.pack("<IHHHHHIIIHH", 0x04034b50, 20, 0, 0, 0, 0x21, crc, len(data), len(data),
                             len(stored), 0) + stored + data
        central += struct.pack("<IHHHHHHIIIHHHHHII", 0x02014b50, 20, 20, 0, 0, 0, 0x21, crc, len(data),
                               len(data), len(listed), 0, 0, 0, 0, 0, offset) + listed
    eocd = struct.pack("<IHHHHIIH", 0x06054b50, 0, 0, len(files), len(files), len(central), len(local), 0)
    with open(path, "wb") as f:
        f.write(local); f.write(central); f.write(eocd)


def debuggable():
    flags = [ln for ln in adb("shell", "dumpsys", "package", PKG).splitlines() if "pkgFlags" in ln or " flags=" in ln]
    return any("DEBUGGABLE" in ln for ln in flags)


def windows():
    """How many windows the settings screen has: one, or two with a dialog up.
    Read from the window manager, so it says the same of any build."""
    out = adb("shell", "dumpsys", "window", "windows", check=False)
    return sum(1 for ln in out.splitlines() if "Window{" in ln and ACT.replace("/.", "/" + PKG + ".") in ln and "mSurface" not in ln)


def confirm_survives(tmp, night):
    """-> True when the question was asked again after the rebuild, with the
    outcome found once.  The app is stopped before anybody can answer."""
    local = os.path.join(tmp, "probe.zip")
    probe_zip(local)
    remote = DEVICE_DIR + "/probe.zip"
    adb("push", local, remote)
    try:
        adb("shell", "am", "force-stop", PKG)
        adb("logcat", "-c")
        adb("shell", "am", "start", "-W", "-n", ACT, "--es", "import", remote)
        before = pid()
        time.sleep(2.0)
        first = adb("logcat", "-d", "-v", "brief")
        up = windows()
        print("     before the rebuild the screen has %d window(s)" % up)
        asked_first = sum(1 for ln in first.splitlines() if "PantheraImport" in ln and "asking about" in ln)
        if asked_first != 1:
            print("FAIL the question was asked %d time(s) before the rebuild; stopping the app" % asked_first)
            for ln in first.splitlines():
                if "PantheraImport" in ln:
                    print("     " + ln[:190])
            return False
        adb("shell", "cmd", "uimode", "night", "no" if night == "yes" else "yes")
        time.sleep(4.0)
        after = pid()
        log = adb("logcat", "-d", "-v", "brief")
        crashed = "not attached to window manager" in log or "FATAL EXCEPTION" in log
        asked = sum(1 for ln in log.splitlines() if "PantheraImport" in ln and "asking about" in ln)
        still = windows()
        print("     after the rebuild the screen has %d window(s)" % still)
        told = sum(1 for ln in log.splitlines() if "PantheraImport" in ln and "plan for" in ln)
        # Two windows is the screen and a dialog on it: the question is
        # there to be answered, before the rebuild and after it.
        ok = (bool(before) and after == before and not crashed and asked == 2 and told == 1
              and up == 2 and still == 2)
        print("%-4s the question: process %s -> %s, %s, asked %d time(s), the outcome found %d time(s)" % (
            "ok" if ok else "FAIL", before or "-", after or "(gone)",
            "a crash in the log" if crashed else "no crash in the log", asked, told))
        return ok
    finally:
        adb("shell", "am", "force-stop", PKG, check=False)      # nobody answers: nothing is imported
        adb("shell", "cmd", "uimode", "night", night, check=False)
        adb("shell", "rm", "-f", remote, check=False)
        os.remove(local)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--tries", type=int, default=3)
    ap.add_argument("--confirm", action="store_true")
    a = ap.parse_args()
    tmp = tempfile.mkdtemp(prefix="panthera_recreate_")
    local = os.path.join(tmp, "no-engine.zip")
    big_zip(local)
    adb("shell", "mkdir", "-p", DEVICE_DIR)
    remote = DEVICE_DIR + "/no-engine.zip"
    adb("push", local, remote)
    night = adb("shell", "cmd", "uimode", "night").strip().split(":")[-1].strip()      # "no" or "yes"
    bad = 0
    try:
        for k in range(a.tries):
            adb("shell", "am", "force-stop", PKG)
            adb("logcat", "-c")
            adb("shell", "am", "start", "-W", "-n", ACT, "--es", "import", remote)
            before = pid()
            time.sleep(0.1)
            adb("shell", "cmd", "uimode", "night", "no" if night == "yes" else "yes")    # the screen rebuilt
            time.sleep(8.0)
            after = pid()
            log = adb("logcat", "-d", "-v", "brief")
            crashed = "not attached to window manager" in log or "FATAL EXCEPTION" in log
            told = sum(1 for ln in log.splitlines() if "PantheraImport" in ln and "plan for" in ln)
            ok = bool(before) and after == before and not crashed and told == 1
            print("%-4s try %d: process %s -> %s, %s, the outcome reported %d time(s)" % (
                "ok" if ok else "FAIL", k + 1, before or "-", after or "(gone)",
                "a crash in the log" if crashed else "no crash in the log", told))
            bad += not ok
            if not ok:
                for ln in log.splitlines():
                    if "AndroidRuntime" in ln or "PantheraImport" in ln:
                        print("     " + ln[:190])
            adb("shell", "cmd", "uimode", "night", night)
            time.sleep(1.0)
        if a.confirm:
            if bad:
                print("skip the question: the first half failed")
            elif debuggable():
                print("skip the question: a debug build imports from adb without asking")
            else:
                bad += not confirm_survives(tmp, night)
    finally:
        adb("shell", "cmd", "uimode", "night", night, check=False)
        adb("shell", "rm", "-f", remote, check=False)
        os.remove(local)
        os.rmdir(tmp)
    print("import recreate: %s" % ("%d FAILED" % bad if bad else "all ok"))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
