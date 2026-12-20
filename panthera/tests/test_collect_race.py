"""One utterance's audio never lands in the next one's buffer.

panthera-speech#52.  The host's pacer decided a slice still belonged to the
utterance being collected and then collected it, while a new request emptied
the buffer and moved on to the next utterance -- two unguarded steps on two
threads, so a slice judged a moment before the request arrived was written a
moment after it, at the start of the new utterance's audio.

`--collect-race-check` is that race with no engine: one thread hands in slices
numbered for whichever utterance was current when it last looked, the other is
the next request arriving, 300,000 times.  Built without the lock
(TIGER_COLLECT_NO_LOCK) it found old audio in 145,000 to 229,000 of them.
"""
import os
import subprocess

import pytest


def test_a_slice_of_the_last_utterance_is_never_collected_into_the_next():
    from synthDrivers._panthera import pantheraleopard
    host = pantheraleopard.HOST_EXE
    if not os.path.isfile(host):
        pytest.skip("panthera_host.exe not built; run sh build.sh")
    done = subprocess.run([host, "--collect-race-check"], capture_output=True,
                          timeout=120)
    assert done.returncode == 0, done.stderr.decode("utf-8", "replace")
