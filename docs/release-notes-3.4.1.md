# Panthera 3.4.1 (Android only)

**Two faults in importing engine data from a zip, both of which 3.4.0 said it
had fixed and had only narrowed.** A second review found them the same day,
while the same fixes were being carried to outSPOKEN. Nothing else changes:
the NVDA add-on, the SAPI installer and the Linux builds are 3.4.0's, attached
here unchanged so that everything is in one place.

## What was wrong

- **Importing over an engine that was speaking could still leave the old
  engine running with the new voice files** (#41). 3.4.0 stopped that
  engine's worker before it replaced the folder. But every utterance asks for
  a worker, and asking starts one: a screen reader that is speaking -- it
  announces the import's progress with this very engine -- sends its next
  utterance the moment the old worker stops, and the worker started for it
  could open the old folder in the instant before the new one was in place.
  Now nothing can start for that engine until its new folder is there. The
  other engines go on speaking meanwhile. Removing an engine's data works the
  same way.

- **Turning the screen while "Import engine data?" was showing lost the
  import** (#38). 3.4.0 kept the zip check alive when the screen was rebuilt
  -- turned, dark mode, font size, a keyboard -- but not the question that
  follows it, which is where you spend the time, reading what will be
  replaced. The question now waits for your answer, and the rebuilt screen
  asks it again. Back counts as Cancel.

## Smaller things, in the same code

- Cancel on "Checking zip" now stops the reading as well as the waiting.
- In split screen, a second Panthera screen that takes over a zip check puts
  away the first one's dialog, whose Cancel could have cancelled it.
- A zip holding two engines, the second one cut short, no longer replaces the
  first before it finds out.

## How it was checked

On a phone: the settings screen was rebuilt while the question was up, on
3.4.0's code and on this. On 3.4.0's the question's window was gone afterwards
and the plan with it; on this one the question is asked again. The check
being rebuilt mid-read, the zip suite, and the engine suite on all four
generations pass as they did.

Not checked on a phone: a real import over an engine that is speaking, which
would replace the phone's own engine data. That half rests on its unit tests.

## Updating

**Check for updates** on the app's Setup page offers this release. If you
use Panthera only on Windows or Linux, there is nothing here for you: 3.4.0
is still the latest there.

No Apple engines or voice data are included. Keep using your extracted data.
