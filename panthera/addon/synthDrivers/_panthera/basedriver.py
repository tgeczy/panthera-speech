# -*- coding: utf-8 -*-
"""What all four synthesizers do alike, whichever engine is behind them.

Leopard, Snow Leopard and Lion have been one driver body since Lion arrived
(`pantheradriver.py`); Tiger, the first, kept a body of its own, and about a
quarter of it was this: the same player, the same cancel event, the same
settings, word for word.  A fix to any of it had to be made twice, and the
leaked cancel event was.  `MacSpeechDriver` is the one copy.

**Only what was already the same is here.**  The way text becomes requests and
audio becomes sound is not: Tiger has no joiner, no standby host, no marks
placed at playback, and feeds further ahead of the speakers.  Neither is a
constant that merely shares a name -- `FEED_LEAD` and `COMMAND_RE` differ --
nor the settings list, because Leopard's has five settings Tiger's engine has
nothing behind.  Each driver declares its own.

**This is a real NVDA driver class, not a mixin, and it has to be.**  NVDA
turns `_get_x`/`_set_x` into a property when a class is created, from that
class's own body and never from its bases.  In a plain mixin these accessors
would become nothing at all: no error, a control in the dialog, and no effect.
Inheriting `SynthDriver` is what has them made into properties here, which
every subclass then inherits.

It lives in this folder because NVDA lists any module of `synthDrivers` that
holds a `SynthDriver`, except behind an underscore.
"""
#: `logging.DEBUG`, never `log.DEBUG`.
#:
#: NVDA's own logger takes `DEBUG` into its class body with `from
#: logging import DEBUG`, so the two are the same number -- but the
#: logger inside NVDA's 32-bit bridge host is a plain
#: `logging.getLogger()` with only `debugWarning` bolted onto it, and
#: `log.DEBUG` raises `AttributeError` there.  Measured on a sign-in
#: screen: the driver loaded, every setting and all 24 voices crossed
#: the bridge, and then every single `speak` call raised before it
#: reached the engine.
import logging
import os
import queue

import nvwave
import speech.commands
from logHandler import log
from autoSettingsUtils.utils import StringParameterInfo
from synthDriverHandler import (SynthDriver, VoiceInfo, synthDoneSpeaking,
                                synthIndexReached)

from .constants import (OUT_RATE, PITCH_SEMITONES, RATE_MAX, RATE_MAX_BOOST,
                        RATE_MIN)


class WorkQueue(queue.Queue):
    """The utterances waiting for the worker, and which cancel each came after.

    A cancelled utterance is told from the next one by the cancel count: the
    worker notes the count for the item it holds, and a count that has moved
    means the item was cancelled.  It used to take the item and *then* read
    the count, and a cancel between those two steps counted a line queued
    BEFORE it as one from after it -- the line before was spoken after the
    interruption, in front of what the user had asked for (panthera-speech#51).

    So the two steps are one here.  `_get` runs with the queue's own lock held
    and notes the count as the item leaves; `cancel` counts and empties under
    the same lock.  Either the item left first, and carries the old count, or
    the cancel came first, and the item was emptied out with the rest.

    This is still rule 3: work is discarded by draining, and the count is
    noted when an item is *taken*, never when it is queued.

    `cancels` is the driver's own counter, read through a function because
    the two driver bodies keep it under different names.
    """

    def __init__(self, cancels):
        queue.Queue.__init__(self)
        self._cancels = cancels
        #: The cancel count when the worker last took an item.  Only the
        #: worker takes, so only the worker reads it.
        self.taken = None

    def _get(self):
        self.taken = self._cancels()
        return queue.Queue._get(self)

    def cancel(self, count):
        """Count the cancel, by calling `count`, and empty the queue.

        Never slow: the lock is held by anyone else only for the moment an
        item goes in or comes out.
        """
        with self.mutex:
            count()
            self.queue.clear()

    def giveBack(self, item):
        """Return an item the worker took and will not speak, to the front --
        unless a cancel has come since it was taken, which cancelled it too.
        -> whether it went back."""
        with self.mutex:
            if self._cancels() != self.taken:
                return False
            self.queue.appendleft(item)
            self.not_empty.notify()
            return True


class MacSpeechDriver(SynthDriver):
    """The shared half.  A subclass supplies `__init__`, `cancel`, the worker
    and the feeder, and `_stopEngine`."""

    #: **This set is advisory, not a filter.**  NVDA does not strip commands a
    #: driver leaves out of it -- they arrive at `speak()` regardless and are
    #: dropped there, silently, by falling off the end of the loop.  So a
    #: missing entry here is *two* faults that look like one: callers that do
    #: check it (MathCAT does) decline to send the command, and callers that
    #: do not send it and are ignored.
    #:
    #: `RateCommand` was missing until 0.98.1.  Reported by **Amir**, whose
    #: Typing & Spelling Rate add-on wraps every typed character and every
    #: spelt letter in `[RateCommand(offset=N), ..., RateCommand()]` and had no
    #: effect on any Panthera voice at any setting.  NVDA itself never emits
    #: one -- only SSML and add-ons do -- which is exactly why nothing here had
    #: ever noticed.
    supportedCommands = {speech.commands.IndexCommand,
                         speech.commands.BreakCommand,
                         speech.commands.PitchCommand,
                         speech.commands.RateCommand,
                         speech.commands.VolumeCommand}
    supportedNotifications = {synthIndexReached, synthDoneSpeaking}

    #: The cancel count of the item the worker has in hand, as `WorkQueue`
    #: noted it, or None when the worker holds nothing -- which is also what a
    #: caller outside the worker sees, and means "do not ask".
    _takenFor = None

    # -- plumbing ----------------------------------------------------------
    def _makePlayer(self):
        """Build a WavePlayer across NVDA config generations.

        Each attempt has to be a callable: building the argument dicts up front
        would evaluate every config lookup before the first `try` could catch
        anything.
        """
        import config
        base = dict(channels=1, samplesPerSec=OUT_RATE, bitsPerSample=16)
        try:
            from nvwave import AudioPurpose
            purpose = {"purpose": AudioPurpose.SPEECH}
        except Exception:
            purpose = {}

        def modern():
            return nvwave.WavePlayer(
                outputDevice=config.conf["audio"]["outputDevice"],
                **base, **purpose)

        def legacy():
            return nvwave.WavePlayer(
                outputDevice=config.conf["speech"]["outputDevice"], **base)

        def default():
            return nvwave.WavePlayer(**base, **purpose)

        def bare():
            return nvwave.WavePlayer(1, OUT_RATE, 16)

        last = None
        for attempt in (modern, legacy, default, bare):
            try:
                return attempt()
            except Exception as e:
                last = e
        raise last

    def _wpm(self, adj=0):
        """-> words per minute for the slider position.

        The engine has no ceiling worth speaking of -- asked for 1500 wpm it
        delivers 1598 and stays perfectly stable -- so rate boost simply
        raises the top of the slider rather than doing anything clever.

        `adj` is what NVDA asked for on top of the user's setting, on its own
        0-100 rate scale -- a `RateCommand`, which is how an add-on asks for
        typing or spelling to be read at a different speed.  Clamped rather
        than scaled, exactly like the pitch offset beside it, so an add-on
        asking for +100 gets the top of the slider rather than an error.
        """
        top = RATE_MAX_BOOST if self._rateBoost else RATE_MAX
        rate = min(100, max(0, self._rate + adj))
        return RATE_MIN + int(rate * (top - RATE_MIN) / 100)

    def _pitchOffset(self, adj=0):
        """-> tenths of a semitone away from the voice's own pitch.

        `adj` is what NVDA asked for on top of the user's setting, on its
        own 0-100 scale: a PitchCommand carrying the "capital pitch change
        percentage", which is how a capital letter is meant to be marked.
        The driver used to drop those commands, so that setting did
        nothing at all no matter what it was set to.
        """
        pitch = min(100, max(0, self._pitch + adj))
        return int((pitch - 50) * PITCH_SEMITONES * 10 / 50)

    # -- the cancel event --------------------------------------------------
    def _makeCancelEvent(self):
        """A Windows event the host can watch, named so the child can open it.

        Best effort throughout: every failure here costs responsiveness after
        an interruption and nothing else, so none of it is worth raising over.
        """
        try:
            import ctypes
            k32 = ctypes.windll.kernel32
            name = ("Local\\%s-cancel-%d-%d"
                    % (self.name, os.getpid(), id(self)))
            # Manual reset off, initial state off: the host consumes the signal
            # by waiting on it, and the worker clears any stale one before it
            # sends the next request.
            h = k32.CreateEventW(None, False, False, name)
            if h:
                self._cancelEvent = h
                self._cancelEventName = name
        except Exception as e:
            log.debugWarning("%s: " % self.name + "no cancel event (%s)" % e)

    def _signalCancel(self):
        """Tell the host to give up on what it is rendering.  Never blocks."""
        if not self._cancelEvent:
            return
        try:
            import ctypes
            ctypes.windll.kernel32.SetEvent(self._cancelEvent)
        except Exception:
            pass

    def _clearCancel(self):
        """Drop a stale signal, so a cancel cannot kill the utterance after."""
        if not self._cancelEvent:
            return
        try:
            import ctypes
            ctypes.windll.kernel32.ResetEvent(self._cancelEvent)
        except Exception:
            pass

    def _closeCancelEvent(self):
        """Give the event back, once the worker that uses it has finished.

        A worker that will not finish keeps its handle: one left open costs a
        few bytes, and one closed under it could by then be something else's.
        """
        self._worker.join(timeout=1)
        if self._worker.is_alive():
            log.debugWarning("%s: the worker did not finish" % self.name)
            return
        handle, self._cancelEvent = self._cancelEvent, None
        if not handle:
            return
        try:
            import ctypes
            from ctypes import wintypes
            ctypes.WinDLL("kernel32").CloseHandle(wintypes.HANDLE(handle))
        except Exception:
            pass

    # -- NVDA interface ----------------------------------------------------
    def _incomingText(self, text):
        """-> one piece of NVDA's text, as it goes onto the queue."""
        return text

    def speak(self, speechSequence):
        # What NVDA actually sent, when someone has turned debug logging on.
        #
        # Worth having permanently.  Every reported "it pauses in the middle
        # of a sentence" so far has been about where the sequence was divided
        # or what was in it, and that is invisible from this side without
        # either a log or a guess.
        if log.isEnabledFor(logging.DEBUG):
            shape = []
            for item in speechSequence:
                if isinstance(item, str):
                    shape.append(repr(item[:200]))
                else:
                    shape.append(type(item).__name__)
            log.debug("%s: " % self.name + "sequence %s" % " | ".join(shape))
        items = []
        for item in speechSequence:
            if isinstance(item, str):
                items.append(("text", self._incomingText(item)))
            elif isinstance(item, speech.commands.IndexCommand):
                items.append(("index", item.index))
            elif isinstance(item, speech.commands.BreakCommand):
                # NVDA asking for a pause in so many words.  Dropped silently
                # until now, which meant the one place a pause was *wanted*
                # was the one place it did not happen.
                items.append(("break", item.time))
            elif isinstance(item, speech.commands.PitchCommand):
                # How NVDA marks a capital letter: an offset on its own
                # 0-100 pitch scale, 0 meaning the user's setting again.
                # Dropped until now, so "capital pitch change percentage"
                # did nothing whatever it was set to.
                items.append(("pitch", item.offset))
            elif isinstance(item, speech.commands.VolumeCommand):
                # The third of the same shape.  Nothing has asked for this one
                # yet, but the sibling ROM driver has accepted it since its own
                # sequence work and this one had quietly fallen behind -- which
                # is the drift that left the rate command missing at all.
                items.append(("volume", item.offset))
            elif isinstance(item, speech.commands.RateCommand):
                # The same shape as the pitch command, on the rate slider,
                # and dropped here for the same reason for longer.  NVDA
                # never sends one itself, so only an add-on or SSML ever
                # asks -- which is why this was reported from outside
                # rather than found from inside.
                items.append(("rate", item.offset))
        self._queue.put(items)

    def _cancelCount(self):
        """-> how many cancels there have been.  Each body keeps its own."""
        raise NotImplementedError

    def _countCancel(self):
        """One more cancel.  Called with the work queue's lock held."""
        raise NotImplementedError

    def _discardQueued(self):
        """Count the cancel and empty both queues, keeping a completion
        notice.  The count and the work queue go together; see `WorkQueue`."""
        self._queue.cancel(self._countCancel)
        pendingDone = None
        while True:
            try:
                item = self._audioQueue.get_nowait()
            except queue.Empty:
                break
            if isinstance(item, tuple) and item and item[0] == "done":
                pendingDone = item
        if pendingDone is not None:
            # Do not throw the completion notice away with the audio.
            #
            # NVDA's speech manager resumes on synthDoneSpeaking, and with the
            # feeder paced this item can sit behind seconds of queued audio --
            # so a cancel was far more likely to swallow it than it used to be,
            # and everything queued behind it waited, including the echo of the
            # character being typed.
            self._audioQueue.put(pendingDone)

    def _silencePlayer(self):
        """Stop what is sounding, for `cancel()`.  Never gated, never slow."""
        # Stop under the player lock when it is free, so the stop cannot land
        # inside a feed that is starting the stream -- the race that leaves the
        # next start stalling for a second or more.  Never wait long for it:
        # this is NVDA's main thread, and rule 4 says the player is stopped
        # either way.
        held = self._playerLock.acquire(timeout=0.02)
        try:
            self._player.stop()
        except Exception:
            pass
        finally:
            if held:
                self._playerLock.release()

    def pause(self, switch):
        try:
            self._player.pause(switch)
        except Exception:
            pass

    def _stopEngine(self):
        """End every host process this driver started."""
        raise NotImplementedError

    def terminate(self):
        self._stopped = True
        # NVDA registered `saveSettings` for this instance, and only this takes
        # it away before the object itself goes.  Not `super().terminate()`:
        # that saves first, and when a configuration profile switches
        # synthesizers the new profile is already the active one, so the old
        # one's voice settings would be written into it.
        try:
            self._unregisterConfigSaveAction()
        except Exception:
            log.debugWarning("%s: still registered for the configuration save"
                             % self.name, exc_info=True)
        self.cancel()
        self._queue.put(None)
        self._audioQueue.put(None)
        self._stopEngine()
        try:
            self._player.close()
        except Exception:
            pass
        self._closeCancelEvent()

    # -- settings ----------------------------------------------------------
    def _get_inflection(self):
        return self._inflection

    def _set_inflection(self, value):
        self._inflection = max(0, min(100, int(value)))

    def _get_rateBoost(self):
        return self._rateBoost

    def _set_rateBoost(self, value):
        self._rateBoost = bool(value)

    def _get_volume(self):
        return self._volume

    def _set_volume(self, value):
        self._volume = max(0, min(100, int(value)))

    def _get_acceptCommands(self):
        return self._acceptCommands

    def _set_acceptCommands(self, value):
        self._acceptCommands = bool(value)

    #: How much silence to put where NVDA split the sequence, in milliseconds.
    PAUSE_MS = {"short": 0, "medium": 60, "long": 150}

    def _get_availablePausemodes(self):
        from collections import OrderedDict
        return OrderedDict((
            ("short", StringParameterInfo("short", _("Short"))),
            ("medium", StringParameterInfo("medium", _("Medium"))),
            ("long", StringParameterInfo("long", _("Long"))),
        ))

    def _get_pauseMode(self):
        return self._pauseMode

    def _set_pauseMode(self, value):
        self._pauseMode = value if value in self.PAUSE_MS else "short"

    def _get_pitch(self):
        return self._pitch

    def _set_pitch(self, value):
        self._pitch = max(0, min(100, int(value)))

    def _get_rate(self):
        return self._rate

    def _set_rate(self, value):
        self._rate = max(0, min(100, int(value)))

    def _getAvailableVoices(self):
        """The voice list, under the name NVDA's own base class declares.

        **There are two spellings of this and they are not interchangeable.**
        `_getAvailableVoices` is the extension point -- `SynthDriver` defines
        it and raises `NotImplementedError` -- while `_get_availableVoices` is
        a wrapper around it that caches the result.  Overriding only the
        wrapper works perfectly in NVDA itself, which reads the property, and
        fails through the 32-bit bridge, whose service calls
        `self._synth._getAvailableVoices()` directly and so reaches the base
        class's refusal instead of us.

        Measured on a sign-in screen: the driver loaded, every setting crossed
        the bridge, the voice read back as "Alex", and then this raised
        `NotImplementedError` with nothing else wrong.
        """
        from collections import OrderedDict
        return OrderedDict(
            (bundle, VoiceInfo(bundle, display, "en"))
            for bundle, display, _engine in self._voices)

    def _get_availableVoices(self):
        """Kept, and deliberately not left to the base class's cache.

        NVDA's wrapper remembers the first answer for the life of the driver.
        Nothing here changes the voice list once it is running, so the cache
        would be harmless -- but this is the accessor NVDA has always called,
        and leaving it in place means the desktop path is not touched at all
        by a change made for a screen it never uses.
        """
        return self._getAvailableVoices()

    def _get_voice(self):
        return self._voiceId

    def _set_voice(self, value):
        if any(v[0] == value for v in self._voices):
            self._voiceId = value
