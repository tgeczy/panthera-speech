"""A cancel sent the moment a request has been written is for that request.

panthera-speech#29.  The host threw away any cancel still pending once it had
switched voice and set rate and pitch -- as left over from the utterance
before -- and on a host that has only just started, the voice switch is the
slow part.  Measured on the old host, for a 37-second paragraph: a cancel 0.2
ms after the request was lost every time on Tiger, Leopard and Lion, and the
whole paragraph was rendered for nobody, holding the worker 300 to 400 ms; by
3 ms it was honoured.  A host that has just started is what follows a
retirement during fast navigation, which is when cancels come quickest.

The stale cancels are now dropped when the request has been read, so one sent
after the request was written always counts.
"""
import importlib
import os
import time

import pytest

TEXT = "The quick brown fox jumps over the lazy dog. " * 12
#: Seconds after the request is flushed.  Measured, ten tries each on Tiger,
#: Leopard and Lion: the old host honoured none at 0.1 or 0.2 ms, this one all.
AFTER = 0.00015


@pytest.fixture(params=[("tigerspeech", "Vicki"), ("leopardspeech", "Alex"),
                        ("lionspeech", "Alex")])
def driver(request):
    name, voice = request.param
    module = importlib.import_module("synthDrivers." + name)
    tree = getattr(module.SynthDriver, "TREE", module)
    if not tree.find_tree() or not os.path.isfile(module.HOST_EXE):
        pytest.skip("no speech tree or no host for %s" % name)
    d = module.SynthDriver()
    if voice not in d.availableVoices:
        voice = "Fred"
    yield d, voice
    d.terminate()


def _render(d, voice, cancelAfter):
    """-> frames a host that has only just started sent back."""
    d._restartHost()
    proc = d._host()
    time.sleep(0.3)                     # started; no voice loaded yet
    flush = proc.stdin.flush

    def flushed():
        flush()
        if cancelAfter is not None:
            end = time.perf_counter() + cancelAfter
            while time.perf_counter() < end:
                pass
            d._signalCancel()
    proc.stdin.flush = flushed
    got = []

    def sink(chunk):
        got.append(len(chunk))
        return True
    try:
        d._render(TEXT, 180, voice, sink=sink)
    finally:
        proc.stdin.flush = flush
    return sum(got) // 2


def test_a_cancel_just_after_the_request_is_not_thrown_away(driver):
    d, voice = driver
    whole = _render(d, voice, None)
    assert whole > 400000
    #: Three of five, not five of five: on a loaded machine the host can take
    #: longer than this to wake and read the request, and a cancel from before
    #: it has read one is rightly dropped.  The old host honoured none.
    honoured = sum(_render(d, voice, AFTER) < whole // 4 for _ in range(5))
    assert honoured >= 3, "%d of 5 cancels were honoured" % honoured


def test_a_cancel_from_before_the_request_still_does_not_reach_it(driver):
    """The other half, which is why the host drops anything at all."""
    d, voice = driver
    whole = _render(d, voice, None)
    d._restartHost()
    d._host()
    time.sleep(0.3)
    d._signalCancel()
    got = []
    # `_render` clears the event itself; go under it, as a client that does
    # not would, to ask the host's half of the question.
    clear, d._clearCancel = d._clearCancel, lambda: None
    try:
        d._render(TEXT, 180, voice, sink=lambda c: got.append(len(c)) or True)
    finally:
        d._clearCancel = clear
    assert sum(got) // 2 == whole


def test_a_cancel_just_before_the_request_is_written_stops_it_being_sent(driver):
    """The driver's half of the same loss, found in review.  Before it writes
    a request the worker clears the cancel event, so that a cancel from
    earlier cannot stop this utterance -- and a cancel that came after the
    worker last looked, while it prepared the text or started a host, was
    cleared with it: the request went out, and the host rendered the whole of
    an utterance the user had already left.  The worker now looks once more
    after the clear, and a cancelled utterance is not sent at all."""
    d, voice = driver
    whole = _render(d, voice, None)
    clear = d._clearCancel

    def clearing():
        d.cancel()                      # the key press lands here
        clear()
    d._clearCancel = clearing
    d._takenFor = d._cancelCount()      # as the worker notes for its item
    got = []
    try:
        d._render(TEXT, 180, voice, sink=lambda c: got.append(len(c)) or True)
    finally:
        d._clearCancel = clear
        d._takenFor = None
    assert not got, "the cancelled utterance was rendered: %d of %d frames" % (
        sum(got) // 2, whole)
    # And nothing is left half done: the next request is answered in full.
    assert _render(d, voice, None) == whole
