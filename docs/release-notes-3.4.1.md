# Panthera 3.4.1

**3.4.1 is 3.4.0 with two faults in the Android app put right.** Everything
is on this page, so there is one place to get Panthera from.

- **Android:** `panthera-android-3.4.1.apk` is new. Check for updates on the
  app's Setup page offers it.
- **NVDA, SAPI and Linux:** nothing changed, so the files here are 3.4.0's own,
  under their 3.4.0 names. If you already have 3.4.0 there, you have them:
  Check for updates reads the version from each file's name, and will not
  offer them again.

The notes for 3.4.0, which came out the same day, follow the Android ones
below, so this page describes everything in these files.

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

## New in 3.4.1: importing engine data on Android

Two faults in importing engine data from a zip, both of which 3.4.0 said it
had fixed and had only narrowed. A second review found them the same day,
while the same fixes were being carried to outSPOKEN.

### What was wrong

- **Importing over an engine that was speaking could still leave the old
  engine running with the new voice files** (#41). 3.4.0 stopped that
  engine's worker before it replaced the folder. But every utterance asks for
  a worker, and asking starts one: a screen reader that is speaking -- it
  announces the import's progress with this very engine -- sends its next
  utterance the moment the old worker stops, and the worker started for it
  could open the old folder in the instant before the new one was in place.
  Now no worker is started for that engine until its new folder is there:
  speech in that engine waits for the swap, a moment, and then uses the new
  one. Removing an engine's data works the same way, and so does the move
  into protected storage of data copied to the phone as a folder, which had
  the same fault and no guard at all.

- **Turning the screen while "Import engine data?" was showing lost the
  import** (#38). 3.4.0 kept the zip check alive when the screen was rebuilt
  -- turned, dark mode, font size, a keyboard -- but not the question that
  follows it, which is where you spend the time, reading what will be
  replaced. The question now waits for your answer, and the rebuilt screen
  asks it again. Back counts as Cancel.

### Smaller things, in the same code

- Cancel on "Checking zip" now stops the reading as well as the waiting.
- In split screen, a second Panthera screen that takes over a zip check puts
  away the first one's dialog, whose Cancel could have cancelled it.
- A zip holding two engines, the second one cut short, no longer replaces the
  first before it finds out.

### How it was checked

A second reviewer read this release before it went out, and found that its
first version still left a gap of a few millionths of a second. That is
closed, and the reviewer's other findings are in.

On a phone:

- The settings screen was rebuilt while the question was up, on 3.4.0's code
  and on this. On 3.4.0's the question's window was gone afterwards and the
  plan with it; on this one it is still there and is asked again.
- For each of the four engines: its worker is stopped when a swap begins, a
  worker asked for during the swap is not started until it ends, and the
  other three engines are served meanwhile.
- The check being rebuilt mid-read, the zip suite, and the engine suite on
  all four generations pass as they did.

Not done on a phone: a real import over an engine that is speaking, which
would replace the phone's own engine data. The pieces are each tested, on
the phone and off it; the whole has not been run end to end.

## Everything in 3.4.0

**A reliability release.** In November we read through all of Panthera's own
code looking for faults nobody had reported yet, and this release fixes the
ones that could cost you speech. Every fix came with a test that failed before
it. The voices sound the way they always have: the same text gives the same
audio as 3.3.3, apart from the specific faults listed here.

### Stopping speech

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

### NVDA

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

### SAPI

- Panthera SAPI registers and runs on 32-bit Windows (#37), and the installer
  says so if registering the voices fails.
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

### Linux

- A cancel sent while the host was still starting ended it. It survives now
  (#45).
- The host no longer leaves an empty file named NUL in the folder it was
  started from (#46).
- The tools the README mentions are in the source archive (#47).

### Android

- **TalkBack could fall silent for ten seconds** when you moved by character
  through an emoji. The parts of an emoji that have no name of their own, such
  as a skin tone, were sent to the engine as empty text, and it waited out its
  whole time limit on each one. They are skipped now and take a few thousandths
  of a second (#53).
- Importing a zip over an engine that was already speaking left the old engine
  running with the new voice files until the app was restarted. The import now
  stops it first (#41).

Importing a zip:

- A zip containing a file name from an older Windows or DOS tool imports (#42).
- A damaged or oversized zip is refused instead of crashing the app (#55).
- Turning the screen while a zip is being checked no longer loses the import
  or closes the app (#38).

### Still to come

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
the Linux tarballs are all attached below; only the APK is new since 3.4.0.
