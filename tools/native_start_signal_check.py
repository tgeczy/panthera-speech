"""Linux native-host check: a cancel signal sent while the host is starting.

Usage: python3 tools/native_start_signal_check.py HOST TREE [VOICE]

SIGUSR1 cancels the utterance being rendered.  The host took the signal over
only once its images were loaded, and until then the signal's default action
applied, which ends the process: a client that cancelled during start-up had
no host left (panthera-speech#45).  So: start it, without the readiness
handshake, signal at a range of moments across start-up, then ask for speech.
The host has to be alive, and has to answer in full -- a cancel from before a
request is not for that request.

Each host runs in an empty directory of its own, which has to stay empty:
serve mode once left a file named NUL wherever it was started (#46).
"""
import os
from pathlib import Path
import signal
import struct
import subprocess
import sys
import tempfile
import time

host, tree = os.path.abspath(sys.argv[1]), Path(sys.argv[2]).resolve()
voice = sys.argv[3] if len(sys.argv) > 3 else "Fred"
#: Milliseconds after the host has been started.  The first lands while the
#: engine and dictionary load; the last after the host is ready.
DELAYS = (3, 5, 8, 12, 20, 35, 60, 120)
ROUNDS = 3


def one(delay):
    with tempfile.TemporaryDirectory() as cwd:
        env = {k: v for k, v in os.environ.items() if k != "TIGER_READY_HANDSHAKE"}
        proc = subprocess.Popen([host, "--serve",
            str(tree / "Speech/Synthesizers/MacinTalk.SpeechSynthesizer/Contents/MacOS/MacinTalk"),
            str(tree / "SpeechDictionary.framework/Versions/A/SpeechDictionary"),
            str(tree / "Speech/Voices")], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, env=env, cwd=cwd)
        try:
            time.sleep(delay / 1000.0)
            proc.send_signal(signal.SIGUSR1)
            v, t = voice.encode("utf-8"), b"Hello there."
            try:
                proc.stdin.write(struct.pack("<IiIIII", 0x54475234, 180, 0, 0, len(v), len(t)) + v + t)
                proc.stdin.flush()
            except BrokenPipeError:
                return "the host was gone before it could be asked (exit %s)" % proc.wait(5)

            def exact(n):
                data = b""
                while len(data) < n:
                    chunk = proc.stdout.read(n - len(data))
                    if not chunk:
                        raise EOFError
                    data += chunk
                return data
            try:
                if struct.unpack("<Ii", exact(8)) != (0x54475253, 0):
                    return "the host refused the request"
                frames = 0
                while True:
                    n, = struct.unpack("<I", exact(4))
                    if not n:
                        break
                    exact(n * 2)
                    frames += n
            except EOFError:
                return "the host ended without answering (exit %s)" % proc.wait(5)
            if frames < 10000:
                return "the cancel from before the request cut it short: %d frames" % frames
            if proc.poll() is not None:
                return "the host ended after answering"
        finally:
            try:
                proc.stdin.close()
            except OSError:
                pass
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        left = os.listdir(cwd)
        if left:
            return "the host left %s in its working directory" % ", ".join(left)
    return None


signal.alarm(120)
failed = 0
for delay in DELAYS:
    for _ in range(ROUNDS):
        why = one(delay)
        if why:
            failed += 1
            print("signal %3d ms after start: %s" % (delay, why))
            break
print("%d of %d start-up moments failed" % (failed, len(DELAYS)))
sys.exit(1 if failed else 0)
