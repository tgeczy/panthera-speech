# -*- coding: utf-8 -*-
"""The worker that renders, the joiner that decides what an utterance is, and
the feeder that pays out audio to the player.

Split out of `pantheradriver.py` unchanged.  Three threads' worth of rules,
and nearly every one of them was learned by breaking it:

* the render loop is never blocked on playback, because `feed()` blocks for as
  long as the audio lasts and NVDA paces what it sends on `synthDoneSpeaking`;
* rendered audio never waits in a holding area to be discarded -- 367 of 435
  utterances thrown away in one measured session, heard as words cut in half;
* work is discarded by draining, never by stamping, because a generation
  counter compared at render time once froze a driver silent for 194
  consecutive utterances, and permanently silent is far worse than
  occasionally stale.

The joiner is here rather than with the text helpers on purpose.  Where a
sentence *ends* is a question about a string and lives in `text`; whether to
hold one and wait for the next is a question about time, a queue and a worker,
and it can only be answered here.

A plain mixin: nothing in it is a settings accessor, so NVDA's metaclass has
no opinion about where it lives.
"""
#: `logging.DEBUG`, never `log.DEBUG`.
#:
#: NVDA's own logger takes `DEBUG` into its class body with `from logging
#: import DEBUG`, so the two are the same number -- but the logger inside
#: NVDA's 32-bit bridge host is a plain `logging.getLogger()` with only
#: `debugWarning` bolted onto it, and `log.DEBUG` raises `AttributeError`
#: there.  Measured on a sign-in screen: the driver loaded, every setting and
#: all 24 voices crossed the bridge, and then every `speak` call raised on its
#: first line, which the user hears as silence.
import logging
import queue
import time

from logHandler import log
from synthDriverHandler import synthDoneSpeaking, synthIndexReached

from .audio import SENTENCE_PAUSE_FACTOR, _silence, _sliceAudio
from .constants import FEED_LEAD, FEED_SLICE, OUT_RATE
from .marker_pipeline import MarkerPipelineMixin
from .text import (INPUT_MODE_CAPTURE_RE, SPLIT_MIN, _joinFragments,
                   _sentenceEnds, _splitUtterance)

#: How long to hold a finished sentence hoping the next one arrives.  Only ever
#: waited once speech is already flowing, so it delays the start of nothing --
#: and by then the next line is usually queued already, making the wait zero.
JOIN_WAIT = 0.35

#: And how much text has to be in hand before the hold is allowed at all.
#:
#: **A full stop is not enough to call something a line of a document**, which
#: is what the hold assumed.  Reported by ear: "Browse...  button  Alt+  b"
#: arrived a third of a second late, and so did "Home. 3 of 2724" and
#: "Notifications. 24 of 1870", while "12345" was instant.  That reads as a
#: punctuation bug in the engine and is nothing of the sort -- every one of
#: those announcements ends a sentence as far as `_sentenceEnds` is concerned,
#: so every one of them was held for `JOIN_WAIT` waiting for a next sentence
#: that was never coming.  Measured: 359.5 ms against 0.1 ms.
#:
#: A control's name with a trailing "..." is a user interface convention, not
#: prose, and "Home. 3 of 2724" is a list position.  Neither is a sentence
#: anybody wants a breath after, and the hold buys nothing on either -- a
#: breath needs a boundary *inside* one utterance, and two fragments this
#: short do not make one worth waiting for.
#:
#: 60 is `SPLIT_MIN`, which already draws this line for the other direction:
#: below it, text is "a word, a control type, a state" and is never split.
#: The same number for the same reason.
JOIN_MIN_CHARS = SPLIT_MIN
#: And never hold more than this, however the text is punctuated: a page with
#: no full stop in it must not accumulate until the reader notices.
JOIN_MAX_CHARS = 800
#: The cap while an input mode is carried, replacing both prose bounds: a
#: tune's prosodic "." and "!" phonemes count as sentence ends, so the
#: two-sentence rule split a song into verse-sized utterances and the engine
#: gave every verse an utterance-final pitch fall -- the last note of each
#: chunk drooped (panthera-speech#11).  Whole-buffer rendering is the only
#: reference ever validated against a real Mac, so mid-song the joiner holds
#: until the song ends, the mode closes, or this cap.  Bounded because an
#: unbounded hold is memory and pathology exposure for zero benefit: a song
#: longer than this joins in eight-kilobyte movements and takes one fall per
#: movement instead of one per verse.
TUNE_JOIN_MAX_CHARS = 8000


class SpeechPipelineMixin(MarkerPipelineMixin):
    """Rendering, joining and feeding, on their own threads."""

    #: When the last interruption happened, for the one measurement a listener
    #: can actually confirm by ear.  A class attribute so no driver `__init__`
    #: needs to know this mixin keeps state.
    _cancelledAt = 0.0

    # -- threads -----------------------------------------------------------
    def _run(self):
        """Render each utterance and hand it on.

        Reconcile the settings here rather than taking them as queued events:
        `cancel()` drains this queue, and NVDA cancels between changing a
        setting and speaking the confirmation of it, so a queued voice change
        would be eaten and the confirmation spoken in the old voice.

        **The epoch check is why an utterance is not spoken after it was
        cancelled.** `cancel()` empties both queues, but it cannot reach the
        one utterance already being rendered, and that render blocks: Alex
        takes about 185 ms for a file name, against 15 to 40 for Fred. Arrowing
        down a list faster than that, every item you hear is the previous one,
        which sounds like the synthesizer reading the same thing over and over.

        The stamp is taken **as** the item is dequeued (`WorkQueue`), not
        when it was
        queued. That distinction matters: an earlier attempt stamped at queue
        time and compared at render time, so a cancel arriving anywhere in that
        window made an item stale, and it reached a state where every item was
        stale and the synthesizer never spoke again. Here an item is dropped
        only if a cancel arrived during its own render -- so once the cancels
        stop, the very next item is spoken.
        """
        while not self._stopped:
            item = self._queue.get()
            if item is None:
                break
            #: The count as the item left the queue, not as it stands now:
            #: a cancel can land between those two (panthera-speech#51).
            epoch = self._takenFor = self._queue.taken
            pending = []
            trailing = []
            #: Every index this utterance owes NVDA, in order, and the ones
            #: already reported -- see `_putIndex`.
            self._owed = []
            self._reported = set()
            self._owe(item)
            try:
                self._runOne(item, epoch, pending, trailing)
            except Exception:
                #: **One utterance may fail; the reader may not**
                #: (panthera-speech#28).  Anything raised here used to end
                #: this thread, and nothing restarted it: every later
                #: utterance queued into nothing, no index or done was
                #: reported, and NVDA was silent until the synthesizer was
                #: reloaded.  A 4,500-digit token was enough.
                #:
                #: Then every index still owed, once and in order.  Which
                #: function held it when the failure came -- the joiner, a
                #: flush, the marked render -- does not matter, and each of
                #: them had its own way to lose one.  As marks, so none can
                #: overtake an earlier mark still waiting for its audio.
                log.error("Panthera: an utterance could not be spoken; "
                          "the next one will be", exc_info=True)
                for index in self._owed:
                    if index not in self._reported:
                        self._putIndex("mark", index)
            for index in pending + trailing:    # nothing left to speak
                if index not in self._reported:
                    self._putIndex("index", index)
            del pending[:]
            del trailing[:]
            # A render may return after cancel(). Keep its identity: setting
            # a shared boolean here made the replacement wait JOIN_WAIT,
            # even though cancel() had just cleared that boolean.
            self._lastSpeechEpoch = epoch
            self._takenFor = None
            self._audioQueue.put(("done", None, None))

    def _runOne(self, item, epoch, pending, trailing):
        """One utterance of `_run`: everything between taking it from the
        queue and reporting what is left of it."""
        #: Read before `_join`, which strips the indexes it reports early:
        #: an index is the continuous-reading signal, and this item being
        #: part of a continuous read is what earns it the restored
        #: sentence pause below.
        #:
        #: The second half is the joiner's own lesson, re-learned here by
        #: ear: **an index alone does not mean a document.**  A list item
        #: reached by first letter can carry one too, and giving it a
        #: trailing sentence pause read as first-letter navigation
        #: growing a 0.4 s gap.  A say-all chunk ends at a full stop and
        #: has a sentence's length -- `speakWithoutPauses` flushes at the
        #: last full stop it can find -- so a short or unpunctuated thing
        #: carrying an index is an announcement, and announcements end
        #: the way they always have.
        _chunkText = _joinFragments(
            [v for k, v in item if k == "text"])
        continuous = (any(k == "index" for k, _ in item)
                      and _sentenceEnds(_chunkText) >= 1
                      and len(_chunkText) >= JOIN_MIN_CHARS)
        item = self._join(item, epoch)
        self._owe(item)                 # the joiner may have taken in more
        marked = (not self._joinSentences and self._streaming
                  and getattr(self, "_markerStreaming", False)
                  and not self._acceptCommands and self._inputMode is None)
        wpm, voice = self._wpm(), self._voiceId
        #: What NVDA has asked us to add to the user's pitch for the
        #: text that follows -- how "capital pitch change percentage"
        #: is expressed.  0 means the user's own setting.
        adj = 0
        #: The same again, on the volume slider.
        vol = 0
        run = []
        #: `pending` and `trailing`, owned by `_run`: indexes seen since the
        #: last flush.
        #:
        #: **An index must not force a split.**  NVDA puts one at the
        #: *start* of every line during say-all -- the `lineReached`
        #: callback -- and it has already decided those lines belong
        #: together: sayAll speaks through `speakWithoutPauses`, which
        #: buffers lines until one of them contains a natural pause.
        #: Splitting at the index undid that decision and handed the engine
        #: a fragment ending in nothing, which it reads as a sentence
        #: ending.
        #:
        #: With word wrap on that is heard as a full stop in the middle of
        #: a sentence -- "narrowing. budgets", "hits. and kills" -- at
        #: exactly the wrapped line boundaries.
        #:
        #: Two lists rather than one, because an index that arrives
        #: *after* text is a different thing from one that arrives before
        #: it.  Before any text, it is where say-all puts its line
        #: marker.  After text, it is a callback somebody placed at a
        #: point in the speech -- NVDA's own spelling-error sound and
        #: indentation tones, or an add-on's earcon -- and if a break or
        #: the end of the sequence follows, its place in the audio is
        #: known exactly: the end of the words before it.  `_flush`
        #: decides what the distinction is worth; with breathing on it
        #: is worth nothing, and both lists go ahead of the audio as they
        #: always have.  Text arriving after a trailing index makes it an
        #: interior one, whose position nothing here can know, so it
        #: rejoins the head.
        for kind, value in item:
            if self._stopped or self._epoch != epoch:
                break
            if marked:
                if kind in ("text", "index", "break"):
                    run.append((kind, value))
                    continue
                self._flushMarked(run, wpm, voice, adj, epoch, vol)
            if kind == "text":
                if trailing:
                    pending.extend(trailing)
                    del trailing[:]
                run.append(value)
                continue
            if kind == "index":
                (trailing if run else pending).append(value)
                continue
            self._flush(run, wpm, voice, adj, epoch, pending, vol,
                        trailing)
            if self._stopped or self._epoch != epoch:
                break
            if kind == "break":
                self._audioQueue.put(("audio", _silence(value), epoch))
            elif kind == "pitch":
                adj = value
            elif kind == "volume":
                vol = value
            elif kind == "rate":
                # After the flush above, never before it: the text already
                # collected was asked for at the old rate, and applying a
                # change backwards over it is how "the first word comes out
                # at the wrong speed" happens.
                wpm = self._wpm(value)
        if not self._stopped and self._epoch == epoch:
            if marked:
                self._flushMarked(run, wpm, voice, adj, epoch, vol)
            else:
                self._flush(run, wpm, voice, adj, epoch, pending, vol,
                            trailing)
            if (continuous and self._inputMode is None
                    and not self._stopped and self._epoch == epoch):
                #: **The engine's own sentence pause, restored between
                #: chunks.**  Inside one utterance the engine composes
                #: about half a second between sentences at 180 wpm; a
                #: chunk ends with zero trailing frames, so during
                #: continuous reading every chunk boundary slammed shut
                #: (panthera-speech#10).  The length is the engine's own,
                #: measured -- `SENTENCE_PAUSE_FACTOR / wpm`, one law for
                #: every voice and generation -- scaled by the same gap
                #: setting that governs announcement parts, so "Short"
                #: is audibly short and "Long" is the engine exactly.
                #:
                #: Never while an input mode is being carried:
                #: `_inputMode` here is the mode in force *after* this
                #: utterance rendered, so mid-song a chunk boundary is a
                #: bar line, not a paragraph -- a tune's prosodic "." and
                #: "!" phonemes count as sentence ends, and the reported
                #: song gained a half-second rest per verse the day the
                #: pause shipped.  The chunk that closes the song with
                #: `[[inpt TEXT]]` leaves the mode None and pauses like
                #: the prose it returns to.
                pause = _silence(
                    SENTENCE_PAUSE_FACTOR / max(1, wpm)
                    * self.PAUSE_SCALE.get(self._pauseMode, 1.0))
                if pause:
                    self._audioQueue.put(("audio", pause, epoch))

    #: Set per utterance by `_run`; None outside one (a test calling `_flush`
    #: by itself), when nothing needs keeping.
    _owed = None
    _reported = None

    def _owe(self, items):
        """Note the indexes in `items` as owed by this utterance."""
        if self._owed is not None:
            for kind, value in items:
                if kind == "index" and value not in self._owed:
                    self._owed.append(value)

    def _putIndex(self, kind, index):
        """Report one index, as an immediate "index" or a "mark" held until
        its audio has played.  **Every index goes through here**, so `_run`
        knows which were reported when an utterance fails, and reports the
        rest exactly once (panthera-speech#28)."""
        self._audioQueue.put((kind, index, None))
        if self._reported is not None:
            self._reported.add(index)

    def _reportIndexes(self, items):
        """Report the indexes in `items` now, and hand back everything else.

        **They cannot wait for the text.** Reading continuously, NVDA asks for
        the next line from `lineReached`, and `lineReached` is this
        notification -- so holding an index while holding its sentence means
        the next sentence never arrives and the reader simply stops. `_flush`
        already reports indexes ahead of their audio for the same reason; this
        moves them earlier still, by however long the sentence is held.

        The cost is the one this feature has: the cursor leads what is being
        spoken by up to one extra sentence.
        """
        rest = []
        for kind, value in items:
            if kind == "index":
                self._putIndex("index", value)
            else:
                rest.append((kind, value))
        return rest

    def _modeAfter(self, text):
        """-> the input mode in force at the end of `text`, or None.

        The same scan `_render` runs, asked earlier: entering with the mode
        the previous utterance left open, the last switch in `text` decides,
        and a piece with no switch stays in the carried mode.  Mirrors
        `_render`'s gates exactly -- with commands off nothing switches, and
        a generation whose input modes are stripped never carries one.
        """
        #: getattr because the setting only exists once NVDA has loaded the
        #: config for this synth; before that, commands are off.
        if (not getattr(self, "_acceptCommands", False)
                or self.INPUT_MODES_WORK is False):
            return None
        mode = self._inputMode
        for m in INPUT_MODE_CAPTURE_RE.finditer(text):
            mode = None if m.group(1).upper() == "TEXT" else m.group(1).upper()
        return mode

    def _join(self, item, epoch):
        """Group finished sentences so the engine has a boundary to breathe at.

        Alex breathes at a sentence boundary **inside** one utterance and
        nowhere else: measured, 1 sentence gives 0 breaths, 2 give 1, 3 give 2,
        6 give 5.  Reading continuously NVDA hands over one finished sentence
        at a time -- `speechWithoutPauses` flushes at the last full stop it can
        find -- so there is never a boundary inside what we are given, and
        nothing ever breathes.  Holding one sentence until the next arrives is
        the whole fix; the engine does the rest by itself.

        Bounded three ways, because an unbounded hold is a synthesizer that
        stops talking: two sentences is enough, `JOIN_MAX_CHARS` covers text
        with no full stop in it, and `JOIN_WAIT` covers the end of a document,
        where no next line is coming at all.  NVDA never tells a driver that an
        utterance was the last one -- it splits sequences at
        `EndUtteranceCommand` before we see them -- so the timeout is not a
        safety net, it is the mechanism for the final sentence.
        """
        #: Breathing is a comfort setting; keeping a song in one utterance is
        #: correctness (panthera-speech#11).  Turning the joiner off must not
        #: bring the verse-final pitch falls back, so a chunk in or entering
        #: a carried mode joins regardless of the setting.
        if not self._joinSentences and self._modeAfter(
                _joinFragments([v for k, v in item if k == "text"])) is None:
            return item
        #: Indexed text can continue a say-all run, but navigation speech can
        #: carry indexes too. The epoch and prose checks below keep the first
        #: announcement after an interruption from waiting for another line.
        if not any(kind == "index" for kind, _ in item):
            return item
        #: A break, a pitch change or a rate change divides the utterance where
        #: it stands, so joining across one would promise a boundary that is
        #: not there -- or, for a rate change, would speak the next utterance at
        #: the speed this one asked for.
        if any(kind in ("break", "pitch", "rate", "volume")
               for kind, _ in item):
            return item

        items = self._reportIndexes(item)
        text = _joinFragments([v for k, v in items if k == "text"])
        #: Mid-song, the prose bounds are the bug: a tune's prosodic "." and
        #: "!" phonemes count as sentence ends, so the two-sentence rule cut
        #: a song into verse-sized utterances and every verse-final note took
        #: the engine's utterance-final pitch fall (panthera-speech#11).
        #: While a mode is carried -- entering, or switched on by this very
        #: chunk -- the joiner holds the whole song, bounded only by
        #: TUNE_JOIN_MAX_CHARS, and an `[[inpt TEXT]]` in a joined chunk
        #: hands the loop back to the prose rules.
        carried = self._modeAfter(text) is not None
        while (not self._stopped and self._epoch == epoch
               and (len(text) < TUNE_JOIN_MAX_CHARS if carried else
                    (_sentenceEnds(text) < 2 and len(text) < JOIN_MAX_CHARS))):
            #: Two conditions before this is allowed to *block*, and between
            #: them they leave every latency that matters exactly as it was:
            #:
            #: - not the first utterance after a cancel, so starting to read is
            #:   as immediate as it ever was;
            #: - and there is a finished sentence in hand, and enough of
            #:   it.  NVDA hands over text that ends at a full stop, so
            #:   something arriving without one is not a line of a document --
            #:   it is an announcement that happens to carry an index, and
            #:   holding it is heard as the synthesizer lagging.  A *short*
            #:   thing carrying a full stop is an announcement too, which is
            #:   the half of this that had to be reported by ear.
            #:
            #: Either way it still absorbs whatever is *already* queued, which
            #: while reading continuously is usually the next line in any case.
            #: Three conditions, and the third was learned the expensive
            #: way -- see JOIN_MIN_CHARS.  A short announcement carrying a
            #: full stop is still an announcement.
            #:
            #: Mid-song, having a verse in hand is what earns the wait: note
            #: syntax carries no sentence end and no minimum length, and the
            #: indexes have already been reported, which is what asks NVDA
            #: for the next verse.
            block = (self._lastSpeechEpoch == epoch
                     and (carried or (_sentenceEnds(text) >= 1
                                      and len(text) >= JOIN_MIN_CHARS)))
            try:
                nxt = self._queue.get(timeout=JOIN_WAIT if block else 0)
            except queue.Empty:
                break
            if nxt is None:
                #: terminate().  Put it back for the loop that owns it.
                self._queue.put(None)
                break
            if self._stopped or self._epoch != epoch:
                #: A cancel arrived during the wait.  If `nxt` was queued
                #: *after* it, it belongs to the run that follows: absorbing
                #: it into this stale item is how the first utterance after
                #: a mid-song cancel used to vanish.  Hand it back, to the
                #: front, for the fresh epoch.
                #:
                #: If it was taken *before* the cancel, the cancel was for it
                #: as well, and putting it back spoke it after the
                #: interruption (panthera-speech#51).  `giveBack` knows which,
                #: by the count the queue noted as `nxt` left it.
                self._queue.giveBack(nxt)
                break
            if any(kind in ("break", "pitch", "rate", "volume")
                   for kind, _ in nxt):
                items.extend(nxt)
                break
            items.extend(self._reportIndexes(nxt))
            text = _joinFragments([v for k, v in items if k == "text"])
            carried = self._modeAfter(text) is not None
        return items

    def _renderPieces(self, pieces, wpm, voice, adj, epoch, sink, fed, vol):
        """`_flush`'s render, piece by piece. -> the last PCM, or None."""
        pcm = None
        for piece in pieces:
            if self._stopped or self._epoch != epoch:
                break
            # Per piece, not per utterance: a failure in the middle of a
            # long post must not cost the rest of it.
            heard = len(fed)
            pcm = self._render(piece, wpm, voice, self._pitchOffset(adj),
                               sink=sink, volume=vol)
            if (pcm is None and len(fed) == heard and not self._stopped
                    and self._epoch == epoch):
                # Nothing was said and nothing was heard, and this utterance is
                # still the one the user is waiting for.  Two failures arrive
                # here.
                #
                # The host refused to stream, and streaming has just been
                # turned off -- so say it the old way rather than lose it,
                # because it could be the one telling the user what happened.
                #
                # Or a cancel retired the host a moment after this utterance
                # had started on it.  That cancel was for the utterance
                # *before* this one -- the queue was drained before this item
                # was taken off it -- so this text is still wanted, and the
                # retirement has left a fresh host to say it on.  Rule 3 at the
                # top of this file is the whole reason the case is handled
                # rather than reasoned about: an utterance dropped in silence
                # is the failure that matters.
                #
                # The epoch guard is what keeps it from costing anything.  Text
                # that really was cancelled is not rendered a second time only
                # to be thrown away, which would put back the wait the
                # retirement exists to remove.
                pcm = self._render(piece, wpm, voice,
                                   self._pitchOffset(adj), sink=sink,
                                   volume=vol)
        return pcm

    def _flush(self, run, wpm, voice, adj, epoch, pending=None, vol=0,
               trailing=None):
        """Render the text collected so far as ONE utterance.

        **A speech sequence is not a list of utterances.**  NVDA hands over the
        pieces of a line -- text, a link, more text -- as separate strings, and
        during say-all it hands over several wrapped lines at once, having
        already decided through `speakWithoutPauses` that they belong together.
        Rendering each piece on its own gave every one of them the falling
        intonation and final lengthening of a finished sentence.  Measured, the
        splitting cost 163 ms across two joins, and there is no silence in it
        to trim: the extra is in the speech itself.

        **With breathing on, every index is reported ahead of this audio**,
        rather than splitting it.  That matches what the say-all index means:
        it is the `lineReached` callback, placed at the *start* of a line, and
        it is also what asks NVDA for the next line -- and the joiner needs
        that next line in hand before it renders this one, or Alex has no
        boundary to breathe at.  The cost is that the cursor, and anything
        else hung on an index, leads the speech.

        **With breathing off, an index goes where its audio is**, as an
        `"index"` becomes a `"mark"`, which the feeder holds until playback
        reaches it: the ones in `pending` before this audio, so they fire when
        whatever was playing before it has finished; the ones in `trailing`
        -- collected after the text and followed by a break, a prosody change
        or the end of the sequence -- straight after it, and *before* the
        pauses appended below, so NVDA's next utterance renders under the
        pause instead of after it.  That is the eSpeak driver's shape, and
        it is what NVDA's own spelling-error sound and an add-on's earcon are
        placed for.  Nothing about the joiner changes, because with breathing
        off it is not running: the setting was made for exactly this trade.

        An index with text on both sides and no flush between has no known
        position without the engine telling us where it got to, so it stays
        at the head in both modes.  The engine can tell us -- `[[sync]]` fires
        a callback the host maps but does not yet install -- and that is the
        piece that would move it.
        """
        immediate = self._joinSentences
        heads = list(pending or [])
        tails = list(trailing or [])
        if pending:
            del pending[:]
        if trailing:
            del trailing[:]
        if immediate:
            heads += tails
            tails = []
        kind = "index" if immediate else "mark"
        if not run:
            for index in heads + tails:
                self._putIndex(kind, index)
            return
        text = _joinFragments(run)
        del run[:]
        # The exact string the engine is given.  Reconstructing it from the
        # sequence log is guesswork, and guessing is what has cost the time
        # here: this is the one thing that can be pasted straight into a
        # renderer to reproduce what somebody heard.
        if log.isEnabledFor(logging.DEBUG):
            log.debug("%s: " % self.name + "speaking %r" % (text,))
        # Indexes go in before the audio rather than after rendering it.  They
        # belonged at the head of this utterance already -- see the docstring
        # above -- and now that the audio arrives in pieces there is no later
        # moment that would still be the head.
        for index in heads:
            self._putIndex(kind, index)
        fed = []
        # What the user actually waits, measured where they wait it.  The two
        # numbers are different questions: how long until the first sound, and
        # how long the whole utterance took.  Streaming separated them --
        # before it, they were the same number.
        started = time.perf_counter()
        firstAt = []

        def sink(chunk):
            if self._stopped or self._epoch != epoch:
                return False        # interrupted: stop feeding, keep reading
            if not firstAt:
                firstAt.append(time.perf_counter())
            fed.append(len(chunk))
            self._audioQueue.put(("audio", chunk, epoch))
            return True

        # Long text goes to the engine a sentence at a time -- but only when
        # the host cannot stream.
        #
        # Splitting was measured against a host answering in one chunk, where
        # the wait before the first sound is set by how much audio has to exist
        # before any of it may be heard: 1323, 1383 and 1369 ms on one 792
        # character post.  Rendering the first sentence alone costs a fraction
        # of that.  Against a *streaming* host it buys nothing at all, because
        # the first chunk is already on its way while the rest renders --
        # measured on this driver, same text: 33.4 ms split against 30.8 ms
        # whole.
        #
        # And it is not free.  A sentence end is exactly where Alex breathes:
        # N sentences in one utterance give N-1 breaths, at the boundaries and
        # nowhere else, so cutting there is cutting the breath out.  Measured
        # on a four-sentence paragraph, whole against split into three: 9
        # pauses of 70 ms or more against 5, and 1.36 s of silence against
        # 1.08.  That is the same trade the streaming plan turned down, and it
        # is the opposite of what `joinSentences` above works to produce.
        #
        # So: stream and stay whole, or fall back and split.  In the fallback
        # the breath is worth giving up, because the alternative is a second
        # and a third of silence before anything is said at all.
        pieces = _splitUtterance(text) if not self._streaming else [text]
        # A failure here leaves `tails` unreported; `_run` reports them.
        pcm = self._renderPieces(pieces, wpm, voice, adj, epoch, sink, fed, vol)
        # Timing, at DEBUG, because "it lags on long text" is the report this
        # add-on gets most and it was never possible to check from a log.  Both
        # numbers, per utterance: a first sound that arrives late is a
        # different fault from an utterance that takes a long time in total,
        # and with Alex the second is expected -- he renders far more audio per
        # character than anything else here.
        if fed and log.isEnabledFor(logging.DEBUG):
            done = time.perf_counter()
            frames = sum(fed) / 2.0
            log.debug("%s: " % self.name + "%d chars in %d piece(s) -> %.2f s of "
                      "audio in %d chunk(s); first sound after %.0f ms, "
                      "all of it by %.0f ms%s"
                      % (len(text), len(pieces), frames / OUT_RATE,
                         len(fed),
                         (firstAt[0] - started) * 1000.0,
                         (done - started) * 1000.0,
                         "" if self._epoch == epoch
                         else " (interrupted)"))
        # After the words and before the gap, whatever the render did: an
        # index is never lost, and one that rode behind a cancelled utterance
        # is NVDA's to ignore.
        for index in tails:
            self._putIndex(kind, index)
        if pcm is not None and fed and self._epoch == epoch:
            gap = self.PAUSE_MS.get(self._pauseMode, 0)
            if gap:
                self._audioQueue.put(("audio", _silence(gap), epoch))

    # -- marks: indexes reported when playback reaches them ------------------
    #
    # NVDA's player takes a callback per fed chunk and calls it when that
    # chunk has finished sounding.  Bytes fed and bytes played are counted
    # from the last moment the device held nothing of ours, and a mark is a
    # byte count to wait for: the feeder dequeues it after everything before
    # it has been fed, so "everything fed so far" is exactly its position.
    #
    # The counters are guarded by their own lock, never the player's:
    # `feed()` fires due callbacks synchronously on the feeder thread while
    # `_playerLock` is held, and a callback that took that lock would
    # deadlock the driver on its first mark.  The generation is bumped by
    # `cancel()`, because NVDA's `stop()` drops its pending callbacks
    # without calling them and the C++ thread can still fire one in the
    # window between our reset and its stop; a callback from a retired
    # generation is ignored rather than counted against fresh audio.

    def _marksDeferred(self):
        """-> whether indexes are being held for playback right now."""
        return bool(getattr(self, "_playerTakesOnDone", False)
                    and not self._joinSentences)

    def _feedPiece(self, piece):
        """Hand one slice to the player, with a done callback when marks
        are in use.  Called under `_playerLock`."""
        if not self._marksDeferred():
            self._player.feed(piece)
            return
        with self._markLock:
            self._fedBytes += len(piece)
            end, gen = self._fedBytes, self._markGen
        self._player.feed(piece, onDone=lambda: self._played(gen, end))

    def _played(self, gen, end):
        """The player has finished the chunk ending at byte `end`."""
        due = []
        with self._markLock:
            if gen != self._markGen:
                return
            if end > self._playedBytes:
                self._playedBytes = end
            while self._marks and self._marks[0][0] <= self._playedBytes:
                due.append(self._marks.pop(0)[1])
        for index in due:
            synthIndexReached.notify(synth=self, index=index)

    def _markReached(self, index):
        """A mark came off the audio queue: report it now if its audio has
        already played, or when it does."""
        with self._markLock:
            wait = (self._marksDeferred()
                    and self._playedBytes < self._fedBytes)
            if wait:
                self._marks.append((self._fedBytes, index))
        if not wait:
            synthIndexReached.notify(synth=self, index=index)

    def _marksDrained(self):
        """Playback is over: report anything still held, and start counting
        from nothing.  The safety net for a player that never called back
        -- a mark is never lost, whatever the device did."""
        with self._markLock:
            due = [index for _target, index in self._marks]
            del self._marks[:]
            self._fedBytes = self._playedBytes = 0
        for index in due:
            synthIndexReached.notify(synth=self, index=index)

    def _resetMarks(self):
        """cancel(): whatever was held belongs to speech nobody will hear."""
        with self._markLock:
            self._markGen += 1
            del self._marks[:]
            self._fedBytes = self._playedBytes = 0

    def _feed(self):
        """Playback lives on its own thread because `feed()` blocks.

        If it ran on the worker, `synthDoneSpeaking` could not be reported
        until the audio had finished sounding, and NVDA would sit waiting.
        """
        while not self._stopped:
            item = self._audioQueue.get()
            if item is None:
                break
            kind, value, tag = item
            # Audio carries the epoch it was rendered under, checked *here*,
            # after it comes off the queue -- the only place a cancel cannot
            # slip past.  cancel() bumps the epoch and then drains this queue;
            # the worker checks the epoch and then puts.  A chunk landing
            # between those two steps survived the drain and played against
            # whatever the user asked for next, heard as a sentence from one
            # message bleeding into the one below it.  With a whole utterance
            # per put that was one narrow window; streaming made it twenty to
            # seventy of them.
            #
            # "index" and "done" are never tagged, so NVDA is always told the
            # utterance finished and always asks for the next one.
            if tag is not None and tag != self._epoch:
                continue
            try:
                if kind == "audio":
                    # The last hop, and the only part of the wait this driver
                    # cannot see from the render side.  Feeding the *first*
                    # chunk after the output has been idle or stopped is where
                    # the audio device has to start a stream again, and that
                    # cost belongs to what a user calls lag just as much as the
                    # render does -- so measure it rather than assume it is
                    # small.  Later chunks block on purpose, because the buffer
                    # is full, and timing those would say nothing.
                    # Hand the device roughly real time, not everything at
                    # once.
                    #
                    # Streaming made this urgent: 5.34 s of audio reached the
                    # player inside 363 ms, so an interrupt found seconds of
                    # it already in the sound device with a chunk possibly
                    # mid-feed, and that chunk lands at the head of the next
                    # stream -- heard as a fragment of the post above bleeding
                    # into the start of the post below.  Guarding this queue
                    # cannot catch it, because by then the audio has left us.
                    #
                    # Staying a fraction of a second ahead bounds what an
                    # interrupt can leave behind, and cannot underrun: the
                    # engine renders many times faster than real time.
                    #
                    # A slice at a time, because the host hands over a whole
                    # utterance in one chunk and one `feed()` of that size
                    # blocks for seconds -- see FEED_SLICE.  The epoch is
                    # rechecked between slices, so an interrupt stops this
                    # utterance here rather than after the device has drained
                    # what it was already given.
                    for piece in _sliceAudio(value, FEED_SLICE):
                        if self._stopped or (tag is not None
                                             and tag != self._epoch):
                            break
                        now = time.perf_counter()
                        if self._fedUntil < now:
                            self._fedUntil = now
                        while (self._fedUntil - now > FEED_LEAD
                               and not self._stopped
                               and tag == self._epoch):
                            time.sleep(0.01)
                            now = time.perf_counter()
                        if tag is not None and tag != self._epoch:
                            break       # interrupted while we waited
                        self._fedUntil = max(self._fedUntil, now) +                             len(piece) / 2.0 / OUT_RATE
                        # Serialised against cancel()'s stop().
                        #
                        # NVDA's WASAPI player changes its stream state in
                        # both feed() and stop() without synchronising the
                        # two, so a stop landing while a feed is starting the
                        # stream leaves the next start to stall -- measured at
                        # 1839 ms in one session, which is the "two seconds
                        # and you hear nothing" people reported -- and can let
                        # frames from the abandoned utterance through into the
                        # stream that follows.
                        #
                        # `cancel()` waits only 20 ms for this lock, because
                        # it runs on NVDA's main thread.  That is enough only
                        # while what is held under it is short, which is the
                        # whole reason the audio is sliced above.
                        with self._playerLock:
                            if self._playerIdle:
                                self._playerIdle = False
                                t0 = time.perf_counter()
                                self._feedPiece(piece)
                                ms = (time.perf_counter() - t0) * 1000.0
                                if ms >= 20.0 and log.isEnabledFor(logging.DEBUG):
                                    log.debug(
                                        "%s: the audio device took " % self.name +
                                        "%.0f ms to start playing (%.0f ms of "
                                        "audio, after %s)"
                                        % (ms,
                                           len(piece) / 2.0 / OUT_RATE * 1000.0,
                                           "an interruption"
                                           if self._afterCancel
                                           else "the previous utterance ended"))
                                if (self._afterCancel
                                        and log.isEnabledFor(logging.DEBUG)):
                                    #: The number a listener actually feels:
                                    #: their key, and the first sound after
                                    #: it.  Every stage of an interruption is
                                    #: already logged and every stage measures
                                    #: fast, so this exists because the pieces
                                    #: summing to less than the whole is worth
                                    #: being able to see.
                                    #:
                                    #: **Debug only, deliberately.**  It was
                                    #: written to warn above 400 ms, while a
                                    #: stall was being hunted.  Nobody is
                                    #: hunting it now, and a warning that
                                    #: fires on a busy machine is the mistake
                                    #: this driver already made once: one real
                                    #: log was forty host startups in ninety
                                    #: seconds at warning level, burying the
                                    #: single line that mattered.  A
                                    #: measurement kept for a question nobody
                                    #: is asking belongs where it costs
                                    #: nothing to ignore.
                                    log.debug(
                                        "%s: " % self.name +
                                        "interrupted; first playback feed returned %.0f ms later"
                                        % ((time.perf_counter()
                                            - self._cancelledAt) * 1000.0))
                                self._afterCancel = False
                            else:
                                self._feedPiece(piece)
                elif kind == "index":
                    synthIndexReached.notify(synth=self, index=value)
                elif kind == "mark":
                    self._markReached(value)
                elif kind == "done":
                    # idle() waits out the whole utterance, so it must NOT be
                    # held under the player lock: cancel() would then wait for
                    # playback to finish, and cancel must never block.
                    #
                    # The notification goes out whatever the audio device did.
                    # NVDA's speech manager resumes on synthDoneSpeaking, so
                    # losing it to an exception stalls everything queued behind
                    # it -- including the echo of a character just typed.
                    try:
                        self._player.idle()
                    finally:
                        self._playerIdle = True
                        # Before the completion notice, so NVDA hears every
                        # index of an utterance before it hears the end of it.
                        self._marksDrained()
                        synthDoneSpeaking.notify(synth=self)
            except Exception as e:
                # Never silently: a feed or idle that fails is exactly the
                # failure nobody can account for afterwards.
                log.debugWarning("%s: " % self.name + "feeding audio: %s" % e)
