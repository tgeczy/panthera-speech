# Panthera 3.4.1

**A reliability release.** In November we read through all of Panthera's own
code looking for faults nobody had reported yet, and this release fixes the
ones that could cost you speech. Every fix came with a test that failed before
it, and the release was read by a second reviewer before it went out. The
voices sound the way they always have: the same text gives the same audio as
3.3.3, apart from the specific faults listed here.

This is the release after 3.3.3. A 3.4.0 was out for a few hours on the same
day and has been withdrawn; if you installed it, this replaces it, and Check
for updates will offer it.

## Where to get Panthera

Panthera is published only at
[github.com/tgeczy/panthera-speech](https://github.com/tgeczy/panthera-speech).
It contains no Apple engine, voice or dictionary, and it never downloads any:
you supply them from a disc or installer you own.

Panthera is open source, so other people can build on it, and some do. Those
are separate projects. We do not make, test or support them, and they may get
Apple's files in ways Panthera deliberately does not. Before you install one,
look at who publishes it, what it downloads and what Apple's licence says
about that. Please report problems with them to the people who make them.

## Stopping speech

Most of what you will notice is here, because stopping speech is what a screen
reader does most.

- A line you had just interrupted could still be spoken, ahead of what you
  asked for next (#51).
- A key pressed at just the wrong moment had its interruption thrown away, and
  the engine went on preparing speech nobody would hear while your next line
  waited (#29).
- A scrap of the previous utterance could land at the start of the next one
  (#52), and speech could be cut off or run on when the engine paused for a
  moment mid-sentence (#26, #30).

## NVDA

- One utterance that failed could stop speech until NVDA was restarted. Now
  only that utterance is lost, and reading carries on (#28).
- **Tiger:** after a single engine hiccup, long text arrived late and in one
  piece until NVDA was restarted, and the log wrongly said to reinstall the
  add-on (#32).
- **Sign-in and other secure screens:** your Inflection setting was ignored
  there. It is applied now.
- Switching to another synthesizer now cleans up fully behind itself.
- **If you have no engine installed yet**, NVDA now tells you so a few
  seconds after it starts and offers to open the speech data manager. That
  message was written long ago and, because of a fault, had never once been
  shown (#33). If at least one engine works, you are not asked about the
  others; the Tools menu still lists them.
- Engines in a folder whose name has characters outside your system's code
  page now speak (#27).
- Numbers with leading zeros are read digit by digit, so 2026.01.05 keeps its
  zeros (#31). Very long numbers are read by the same rules everywhere (#44),
  and Leopard no longer goes silent on a number longer than 36 digits: it
  spells it.
- Invisible zero-width characters no longer disturb a word, and joined letters
  such as the single character for "fi" are read as letters (#43).

## SAPI

- Panthera SAPI registers and runs on 32-bit Windows (#37), and the installer
  says so if registering the voices fails. An upgrade there replaces the
  64-bit Python an older version left behind, so **Extract** in the settings
  window can start.
- **Move voices for all users** could leave the moved voices unreadable, and
  so silent. They stay readable now.
- Saving a setting while another program had the settings file open could
  erase every other setting. It no longer can (#58).
- Two programs speaking at once take turns in order, and one that is cancelled
  while waiting gives up its place.
- The settings window has working access keys, copes with a drive root as the
  data folder, and no longer fails when you say no to the Windows permission
  prompt (#34, #35, #36).
- Bookmarks, spelling, skipping and markup follow SAPI's rules more closely.

## Linux

- A cancel sent while the host was still starting ended it. It survives now
  (#45).
- The host no longer leaves an empty file named NUL in the folder it was
  started from (#46).
- The tools the README mentions are in the source archive (#47).

## Android

- **TalkBack could fall silent for ten seconds** when you moved by character
  through an emoji. The parts of an emoji that have no name of their own, such
  as a skin tone, were sent to the engine as empty text, and it waited out its
  whole time limit on each one. They are skipped now and take a few thousandths
  of a second (#53).

Importing engine data:

- **Importing over an engine that was speaking left the old engine running
  with the new voice files** until the app was restarted (#41). Stopping the
  engine first is not enough on its own: a screen reader that is speaking
  sends its next utterance at once, and that starts the engine again on
  whatever is on disk at that instant. Now nothing is started for that engine
  until its new folder is in place; speech in it waits a moment for the swap,
  and then uses the new one. Removing an engine's data works the same way, and
  so does data copied to the phone as a folder and moved into protected
  storage.
- **Turning the screen while a zip was being checked could close the app**,
  and the screen reader's voice with it (#38). The check now carries on, and
  the "Import engine data?" question that follows it waits for your answer:
  the rebuilt screen asks it again. Back counts as Cancel.
- A zip containing a file name from an older Windows or DOS tool imports (#42).
- A damaged or oversized zip is refused instead of crashing the app (#55).
- A zip holding two engines, the second one cut short, no longer replaces the
  first before it finds out.
- Cancel on "Checking zip" stops the reading as well as the waiting.

## How it was checked

On Windows: the whole suite, the SAPI build's own checks in 32 and 64 bits,
and a comparison of the audio against 3.3.3 on every voice of all four
engines.

On a phone, for each of the four engines: its worker is stopped when a swap
begins, a worker asked for during the swap is not started until it ends, and
the other three engines are served meanwhile. The settings screen was rebuilt
during a zip check and again while the question was up; the check carries on
and the question is still there. The zip suite and the engine suite pass on
all four.

Not done on a phone: a real import over an engine that is speaking, which
would replace the phone's own engine data. The pieces are each tested, on the
phone and off it; the whole has not been run end to end. Not available to
test: Windows 7, 32-bit Windows, and ARM Linux by ear.

## Still to come

The review is not finished. Five of its findings are still open, listed under
the "host audit" label in the issue tracker. The one most likely to be noticed
is on Android: with TalkBack running, the Speak button on the Setup page can be
cut off by TalkBack's own speech (#39). None of the five is known to cost
speech in ordinary use.

No Apple engines or voice data are included. Keep using your extracted data.

## Updating

Press **Check for updates** in the speech data manager (NVDA's Tools menu) or in
the SAPI settings window, and this release installs itself; on Android, Check for
updates on the app's Setup page. The NVDA add-on, the SAPI installer, the APK and
the Linux tarballs are all attached below.
