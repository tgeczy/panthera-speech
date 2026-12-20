# -*- coding: utf-8 -*-
"""Tell the user which engine folders are empty, and keep telling them.

The engines are not ours to ship, so a fresh install cannot speak until the
user supplies them.  That needs saying somewhere, and a settings panel would be
a lot of scaffolding around two folders -- so it is a dialog with a button that
opens the folder they share.

**It asks again on every start-up until either the engine is there or the user
says no.**  The sibling ROM add-on originally asked exactly once ever, and
recorded that it had asked *before* the dialog was even shown: anyone who
dismissed it without reading -- which is most people, for a dialog that
arrives six seconds after start-up -- never saw it again and was left with a
synthesizer that silently refused to appear in the list.  Repeating a question
is a much smaller harm than that, and "No" is honoured permanently.

The check runs off the main thread after a short delay: NVDA is still starting
up when global plugins load, and a modal dialog thrown at that moment is a
good way to make a screen reader look broken.

**One plugin for both generations.**  There used to be one per add-on, and the
pair had drifted in the ordinary way: 424 lines that differed only in strings,
so every fix had to be made twice and one of the two was eventually going to be
missed.  The generations live in `GENERATIONS` below, and adding Snow Leopard
or Lion is a table entry.
"""
import os
import textwrap
import threading

import globalPluginHandler
import globalVars
import gui
import wx
from logHandler import log

# Finding the engines lives in the tree modules, not here: the drivers need
# exactly the same answer, and two copies of a lookup is two chances to
# disagree about where an engine is.
#
# Named absolutely rather than relatively because this is `globalPlugins`, not
# `synthDrivers`; NVDA puts every add-on's `synthDrivers` folder on the real
# `synthDrivers.__path__`, so the package is reachable from here by name.
# That it is a package is the point.  Every NVDA add-on shares one
# `sys.modules`, and while somebody still has the old `tigerspeech` or
# `leopardspeech` add-on installed alongside this one, their private folders
# are on `sys.path` too -- both holding a `leopardtree`.  Nothing here is
# reached that way any more, so the fight cannot start.
from synthDrivers._panthera import (diagnostics, pantheraleopard,
                                    pantheralion, pantherasnowleopard,
                                    pantheratiger)

#: **One dialog covering every Macintosh speech add-on, not one each and not
#: one that only mentions whichever add-on got there first.**
#:
#: Tested by renaming the shared `macintalk` folder and restarting: three
#: add-ons meant *three* modal dialogs stacked at start-up, each naming its own
#: engine. For a screen-reader user that is three dialogs to hear and dismiss
#: before NVDA is usable.
#:
#: The first fix suppressed the others, which is worse than it sounds: you were
#: told Tiger had no engine and nothing at all about the two that also had
#: none. So they rendezvous instead. Each add-on that finds itself without an
#: engine adds a line to a shared list, and the first to arrive schedules one
#: dialog a moment later that reads the whole list out.
#:
#: **This only works because they share the `macintalk` folder now.** One
#: dialog, one "open the folder" button, and all the subfolders are in it.
#:
#: outSPOKEN cannot import this add-on -- separate add-on, separate repository
#: -- so the meeting place is an attribute on `globalVars` and this block of
#: code is duplicated there. Keep the key and the entry shape identical in both
#: or they will hold two separate meetings. **The literals are also the
#: contract with the two add-ons this one replaces**, which are still installed
#: on anybody mid-upgrade and are still speaking the 0.8.0 version of it.
_REGISTRY = "_macintalkMissingEngines"
_REGISTRY_LOCK = "_macintalkMissingEnginesLock"

#: How long to wait for the others to arrive. They all fire off a 6.0 s timer
#: so they are milliseconds apart; this is slack, not a real delay.
_RENDEZVOUS_MS = 1500


def _register_missing(entry):
    """Add this add-on to the shared list. -> True if it should show the dialog.

    Locked, because `append` then `len(...) == 1` is two operations and two
    threads can interleave between them so that *neither* sees itself as
    first -- and then nobody shows the dialog at all. `setdefault` for the
    lock itself is the one atomic step this needs.
    """
    lock = globalVars.__dict__.setdefault(_REGISTRY_LOCK, threading.Lock())
    with lock:
        registry = globalVars.__dict__.setdefault(_REGISTRY, [])
        registry.append(entry)
        return len(registry) == 1


def _missing_engines():
    return list(globalVars.__dict__.get(_REGISTRY, []))


def _folder_to_open(missing):
    """The one folder that holds all of them, when there is one.

    Since 0.9.0 every engine lives under `macintalk`, so one "open the folder"
    button can serve three add-ons -- which is the thing that makes a single
    dialog worth having rather than a compromise.
    """
    parents = {os.path.dirname(m["folder"]) for m in missing}
    if len(missing) > 1 and len(parents) == 1:
        return parents.pop()
    return missing[0]["folder"]


def _combined_message(missing):
    """One question about however many add-ons turned up. -> str

    Singular when it is one, which is the common case and should not read like
    a form letter about a list of one.
    """
    one = len(missing) == 1
    if one:
        head = ("%s has no engine yet.\n\nIt goes in:\n    %s\n"
                % (missing[0]["label"], missing[0]["folder"]))
        body = ("\nThis add-on ships no part of Apple's or Berkeley's "
                "software, and it never will. That is a decision rather than "
                "an oversight, and the project README says why. You supply it "
                "from %s.\n\n"
                "There is a tool for that in this add-on: point it at an ISO "
                "or a disk image and it works out which release it is and "
                "installs the engine for you. Nothing else is needed -- no "
                "Python and no unpacking software -- and nothing is "
                "downloaded.\n\n"
                "You can open it at any time from NVDA's Tools menu, under "
                "Mac OS X speech data. It also says what each engine is "
                "missing.\n\n" % missing[0]["source"])
        refuse = "No  -  do not ask again\n"
    else:
        head = ("%d Macintosh speech engines are missing:\n\n"
                % len(missing))
        for m in missing:
            head += "    %s\n        %s\n" % (m["label"], m["folder"])
        body = ("\nNone of them ships any part of Apple's or Berkeley's "
                "software, and none of them ever will. That is a decision "
                "rather than an oversight, and the project README says why. "
                "You supply it from your own Macintosh discs and disk "
                "images.\n\n"
                "There is a tool for that in this add-on: point it at an ISO "
                "or a disk image and it works out which release it is and "
                "installs the engine for you. Nothing else is needed -- no "
                "Python and no unpacking software -- and nothing is "
                "downloaded.\n\n"
                "You can open it at any time from NVDA's Tools menu, under "
                "Mac OS X speech data. It also says what each engine is "
                "missing.\n\n")
        refuse = "No  -  do not ask again about any of them\n"
    return (head + body +
            "Yes  -  open the speech data tool now\n" + refuse +
            "Cancel  -  remind me next time NVDA starts")


#: Every Mac OS X speech engine that can report on itself. This add-on holds
#: two of them and outSPOKEN is a separate add-on that cannot import it, so the
#: shared Tools menu item is owned by whichever registers first and reads this
#: list when it is *clicked* -- not at start-up, when only the first has
#: registered.
#:
#: Three menu items to answer one question ("what voice data do I have?") is
#: what this replaces. outSPOKEN keeps its own, because it is a different
#: lineage in a different repository: classic Mac OS engines, not Mac OS X.
_REPORTERS = "_macosxSpeechEngineReporters"

#: How the placeholder synthesizer opens the speech data tool.
#:
#: `synthDrivers/pantheraspeech.py` is the one entry in the synthesizer list
#: when no generation has any data, and all it does is offer the tool that
#: fixes that.  It cannot import this module -- a synth driver reaching into a
#: global plugin is a bet on load order -- so the plugin leaves a callable here
#: and the driver uses it if it finds one.
_OPENER = "_macosxSpeechDataOpener"


def _register_reporter(entry):
    """-> True if this add-on should own the shared Tools menu item."""
    lock = globalVars.__dict__.setdefault(_REGISTRY_LOCK, threading.Lock())
    with lock:
        reporters = globalVars.__dict__.setdefault(_REPORTERS, [])
        reporters.append(entry)
        return len(reporters) == 1


def _engine_report():
    """Every registered add-on's verdict, in one page. -> (lines, [missing])

    Anything that failed recently is appended, because this field is the only
    diagnostic channel a secure screen has: NVDA will not turn debug logging
    on there and its log belongs to SYSTEM, but a read-only edit control can
    be read back a line at a time by the person in front of it.
    """
    lines, missing = [], []
    for r in globalVars.__dict__.get(_REPORTERS, []):
        try:
            ok, detail = r["explain"]()
            folder = r["folder"]()
        except Exception:
            ok, detail, folder = False, ["could not be checked"], "?"
        lines.append(r["label"])
        lines.append("    %s   %s" % ("ready  " if ok else "MISSING", folder))
        # Invisible state that presents exactly like a broken dialog:
        # somebody clicks "do not ask again" during a test and wonders
        # months later why start-up says nothing.
        if os.path.exists(os.path.join(folder, _MARKER)):
            lines.append("        start-up reminders are OFF for this "
                         "one -- delete %s in the folder above to turn "
                         "them back on" % _MARKER)
        for d in detail:
            lines.append("        %s" % d)
        lines.append("")
        if not ok:
            missing.append({"label": r["label"], "folder": folder,
                            "source": r["source"]})
    lines.extend(diagnostics.lines())
    return lines, missing


#: The dialog speaks for every add-on that registered, so it is titled
#: after none of them. It read "Tiger-speech" while listing outSPOKEN and
#: Leopard -- confusing in the ordinary way, and worse on a screen reader,
#: where the title is the first thing announced.
_DIALOG_TITLE = "Macintosh speech"


#: Written only when the user explicitly says "stop asking".
_MARKER = "do-not-ask"


#: Left in each folder so the instructions are where the user is looking, not
#: only in a dialog they have already dismissed.
_TIGER_README = """Tiger speech needs Apple's speech engine, which this add-on
does not ship.

Put the contents of a Mac OS X 10.4 (Tiger) install here, so that this folder
contains:

    Speech\\Synthesizers\\MacinTalk.SpeechSynthesizer\\
    Speech\\Voices\\<name>.SpeechVoice\\
    SpeechDictionary.framework\\Versions\\A\\

Dropping the extracted folder in whole, one level down, works too.

The easiest way to get it is NVDA's Tools menu: "Mac OS X speech data...",
then point it at your own install disc image. It reads the image directly and
writes into this folder. Nothing is downloaded and no other software is needed.

On a command line instead, the extractor in the project repository does the
same job:

    py -3 tools\\extract_tiger.py "Mac OS X 10.4 Tiger.iso"

It needs 7-Zip installed, reads your own installer image, and writes straight
into this folder. You need an Intel Tiger image; the PowerPC discs carry the
same voices but a PowerPC engine, which cannot run here.

The extractor is a single Python file. It is not bundled with the add-on
because reading an ISO or DMG needs 7-Zip, which cannot be shipped inside an
NVDA add-on -- so you download and run it yourself:

    https://github.com/tgeczy/panthera-speech/blob/main/tiger/tools/extract_tiger.py

It needs Python 3.8 or newer installed (tested on 3.13), and 7-Zip.

If you would rather keep the engine on another drive, put its full path into a
file called tigerspeech-data.txt in the configuration folder instead.

If that file appeared on its own after an upgrade, it is a note left behind
when the engine folder moved into macintalk, so that going back to an older
version of this add-on still finds it. Deleting it is safe unless you do that.

Delete the file called "do-not-ask" here if you told NVDA to stop reminding
you and would like the reminder back.
"""

_LEOPARD_README = """Leopard speech needs Apple's speech engine, which this
add-on does not ship.

Put the contents of a Mac OS X 10.5 (Leopard) install here, so that this folder
contains:

    Speech\\Synthesizers\\MacinTalk.SpeechSynthesizer\\
    Speech\\Voices\\<name>.SpeechVoice\\
    SpeechDictionary.framework\\Versions\\A\\

Dropping the extracted folder in whole, one level down, works too.

The easiest way to get it is NVDA's Tools menu: "Mac OS X speech data...",
then point it at your own install disc image. It reads the image directly and
writes into this folder. Nothing is downloaded and no other software is needed.

On a command line instead, the extractor in the project repository does the
same job:

    py -3 tools\\extract_leopard.py "Mac OS X 10.5 Leopard.iso"

It reads your own installer image directly -- no 7-Zip, no other tool -- and
writes straight into this folder. You need an Intel Leopard image; the PowerPC
discs carry the same voices but a PowerPC engine, which cannot run here.

Leopard's engine also needs Apple's C++ runtime, libstdc++.6.0.4.dylib, which
is on the same disc under usr/lib. The extractor takes it. Without it nothing
loads at all -- not one voice.

The extractor is a single Python file. It is not bundled with the add-on --
Leopard's reads the DVD image itself, but Tiger's needs 7-Zip and that cannot
be shipped inside an NVDA add-on, so both are downloaded and run the same way:

    https://github.com/tgeczy/panthera-speech/blob/main/leopard/tools/extract_leopard.py

It needs Python 3.8 or newer installed (tested on 3.13).

If you would rather keep the engine on another drive, put its full path into a
file called leopardspeech-data.txt in the configuration folder instead.

If that file appeared on its own after an upgrade, it is a note left behind
when the engine folder moved into macintalk, so that going back to an older
version of this add-on still finds it. Deleting it is safe unless you do that.

Delete the file called "do-not-ask" here if you told NVDA to stop reminding
you and would like the reminder back.
"""


_LION_README = """Lion speech needs Apple's speech engine, which this
add-on does not ship.

Put the contents of a Mac OS X 10.7 (Lion) install here, so that this folder
contains:

    Speech\\Synthesizers\\MacinTalk.SpeechSynthesizer\\
    Speech\\Voices\\<name>.SpeechVoice\\
    SpeechDictionary.framework\\Versions\\A\\

Dropping the extracted folder in whole, one level down, works too.

The easiest way to get it is NVDA's Tools menu: "Mac OS X speech data...",
then point it at your own install disc image. It reads the image directly and
writes into this folder. Nothing is downloaded and no other software is needed.

On a command line instead, the extractor in the project repository does the
same job:

    py -3 tools\\extract_lion.py "InstallESD.dmg"

It reads your own installer image directly -- no 7-Zip, no other tool -- and
writes straight into this folder.

Lion needs two libraries of Apple's, not one: libstdc++.6.0.9.dylib and
libc++abi.dylib, both from usr/lib on the same image. 10.7 moved the C++ ABI
out of libstdc++ into a library of its own, and without either one the engine
will not work. The extractor takes both.

It takes them from the installer's BaseSystemBinaries.pkg rather than from
BaseSystem.dmg, and so should you if you do it by hand: the copies on that
disk image are 64-bit only, because Lion Recovery is, and cannot load here.

The extractor is a single Python file, downloaded and run separately:

    https://github.com/tgeczy/panthera-speech/blob/main/lion/tools/extract_lion.py

It needs Python 3.8 or newer installed (tested on 3.13).

If you would rather keep the engine on another drive, put its full path into a
file called lionspeech-data.txt in the configuration folder instead.

Newer voice files work here too. A Mac running macOS 15 (Sequoia) keeps its
downloadable voices under /System/Library/AssetsV2: one directory per asset,
named in hexadecimal, with the .SpeechVoice bundle inside a folder called
AssetData -- one level deeper than older systems put it. Copied into
Speech\\Voices under a name of your choosing, such as alex-sequoia, such a voice
is listed and spoken like any other, because a voice is named after its folder
rather than the name inside it.

This is not a supported configuration and nothing here was built for it. 10.7's
synthesizer is what does the speaking, and whether a particular newer voice
works is yours to find out.

The multilingual "Compact" voices on that image are neither extracted nor
listed. They are a different synthesizer with a different lineage, and this
project does not load them.

Delete the file called "do-not-ask" here if you told NVDA to stop reminding
you and would like the reminder back.
"""


_SNOWLEOPARD_README = r"""Snow Leopard speech needs Apple's speech engine, which
this add-on does not ship.

The easiest way to get it is NVDA's Tools menu: "Mac OS X speech data...", then
point it at your own 10.6 install disc image. It reads the image directly and
writes into this folder. Nothing is downloaded and no other software is needed.

By hand, put the contents of a Mac OS X 10.6 (Snow Leopard) install here, so
that this folder contains:

    Speech\Synthesizers\MacinTalk.SpeechSynthesizer\
    Speech\Voices\<name>.SpeechVoice\
    SpeechDictionary.framework\Versions\A\

Dropping the extracted folder in whole, one level down, works too.

Snow Leopard's engine also needs Apple's C++ runtime, libstdc++.6.0.9.dylib,
which is on the same disc under usr/lib. Without it nothing loads at all -- not
one voice.

Take that file from the 10.6 disc and no other. Lion ships a file of the same
name and it is a different library: 10.7 moved the C++ ABI out into
libc++abi.dylib and its libstdc++ only re-exports it, so Lion's copy here would
load and then behave inexplicably. Snow Leopard's is the larger of the two.

There is a command-line extractor in the project repository as well, for anyone
who would rather not use the dialog:

    py -3 snowleopard/tools/extract_snowleopard.py "Mac OS X 10.6.iso"

It needs Python 3.8 or newer installed (tested on 3.13) and a clone of the
repository, because it uses the same disc reader the add-on does.

If you would rather keep the engine on another drive, put its full path into a
file called snowleopardspeech-data.txt in the configuration folder instead.

Delete the file called "do-not-ask" here if you told NVDA to stop reminding
you and would like the reminder back.
"""


#: One entry per generation this add-on carries.
#:
#: `oldAddon` is the add-on that used to carry it on its own. It is not
#: history: those add-ons can still be installed next to this one, and while
#: they are, they contribute a `synthDrivers/tigerspeech.py` of their own to
#: the same package path. See `_old_addons` below.
GENERATIONS = (
    {
        "key": "tiger",
        "tree": pantheratiger,
        "label": "Tiger speech -- Mac OS X 10.4, twenty-three voices",
        "source": "your own Mac OS X 10.4 install disc",
        "readme": _TIGER_README,
        "oldAddon": "tigerspeech",
    },
    {
        "key": "leopard",
        "tree": pantheraleopard,
        "label": "Leopard speech -- Mac OS X 10.5, Alex and twenty-three more",
        "source": "your own Mac OS X 10.5 install disc",
        "readme": _LEOPARD_README,
        "oldAddon": "leopardspeech",
    },
    {
        "key": "snowleopard",
        "tree": pantherasnowleopard,
        "label": "Snow Leopard speech -- Mac OS X 10.6, Alex and "
                 "twenty-three more",
        "source": "your own Mac OS X 10.6 install disc",
        "readme": _SNOWLEOPARD_README,
        # No add-on ever carried Snow Leopard on its own; like Lion, it
        # arrived after the merge.  See `_old_addons`.
        "oldAddon": None,
    },
    {
        "key": "lion",
        "tree": pantheralion,
        "label": "Lion speech -- Mac OS X 10.7, Alex and twenty-three more",
        "source": "your own Mac OS X 10.7 installer image",
        "readme": _LION_README,
        # No add-on ever carried Lion on its own, so there is nothing of an
        # older vintage to shadow this one.  None rather than a name, and
        # `_old_addons` drops it.
        "oldAddon": None,
    },
)


def _pending_remove(name):
    """-> True if this add-on is already marked for removal on restart.

    Without it, saying yes and then reloading plugins without restarting asks
    the same question again, about a decision the user has already made.
    """
    try:
        from addonHandler import state
        from addonStore.models.status import AddonStateCategory
        return name in state[AddonStateCategory.PENDING_REMOVE]
    except Exception:
        return False


def _old_addons():
    """The replaced add-ons that are installed and running. -> [Addon]

    **NVDA's manifest has no `replaces` or `conflicts` field** -- the whole
    spec is name, summary, description, author, version, changelog,
    minimum/lastTested, url, docFileName, braille tables and symbol
    dictionaries -- so nothing stops both being installed at once and nothing
    warns anybody that they are.

    What happens then is quiet rather than loud. `Addon.addToPackagePath` does
    `package.__path__.insert(0, ...)` for each running add-on in turn, so the
    *last* one added wins the name -- and add-ons are walked in the order the
    add-ons folder lists them, which is alphabetical. `tigerspeech` sorts after
    `pantheraspeech` and `leopardspeech` sorts before it, so the likely result
    is not even consistently one or the other: Tiger from the old add-on and
    Leopard from this one, at the same time. Nothing errors. The user simply
    runs some of last month's code and cannot tell.

    Only *running* add-ons count. A disabled one contributes nothing to the
    package path, so it cannot shadow anything, and asking about it would be
    asking about a problem the user has already solved.
    """
    names = {g["oldAddon"] for g in GENERATIONS if g["oldAddon"]}
    try:
        import addonHandler
        return [a for a in addonHandler.getRunningAddons()
                if a.name in names and not _pending_remove(a.name)]
    except Exception:
        # Nothing here is worth breaking start-up for. Worst case the user is
        # not warned, which is exactly where they were before this existed.
        log.error("Panthera: could not look for the older add-ons",
                  exc_info=True)
        return []


#: The heading the shared Tools report shows the conflict under.
#:
#: It is worded so that the line the report prints under it -- `ready` and a
#: folder, in a format this add-on does not control -- says something true.
#: "Panthera speech: ready" is correct; the detail underneath is the warning.
_CONFLICT_LABEL = "Panthera speech -- installed, and so are the add-ons it replaces"


def _macintalk_root():
    """The folder both generations live under. -> str

    Only ever printed. The report also looks for a `do-not-ask` beside it,
    which nothing writes here -- and if one ever appeared it would add a
    harmless "reminders are off" line to an entry that has no reminder.
    """
    return os.path.dirname(pantheratiger.config_dir())


def _conflict_report(addons):
    """The conflict, in the shape `_engine_report` reads. -> (True, [lines])

    **This is how the warning reaches the Tools menu at all.** In the state it
    describes, the older add-ons are running, so this add-on skips registering
    both generations -- and then owns no reporter, and so does not own the
    shared menu item either. The report is being drawn by one of the 0.8.0
    plugins, whose code cannot be changed retroactively and knows nothing
    about any of this.

    What it does know is how to read a registered entry and print its detail
    lines. So the conflict registers as an entry of its own: `True` for the
    verdict, because Panthera speech itself is fine, and the sentences that
    matter go in the detail.
    """
    if not addons:
        return True, []
    one = len(addons) == 1
    names = " and ".join(a.name for a in addons)
    # Wrapped rather than hand-broken: the report indents every detail line
    # under its label, and two add-on names in one sentence is already past
    # the width a hand-broken line was measured at.
    return True, textwrap.wrap(
        "%s %s still installed, and %s been replaced by this add-on. Both "
        "offer a synthesizer of the same name, so which copy NVDA loads "
        "depends on the order it reads the add-ons folder in. You can end up "
        "running the older code with nothing saying so. Remove the older "
        "add-on%s in the Add-on Store, under Tools."
        % (names, "is" if one else "are", "it has" if one else "they have",
           "" if one else "s"),
        width=68)


def _conflict_message(addons):
    """-> str, or the empty string when there is nothing to say.

    "can take priority", not "will": which copy wins is decided by the order
    NVDA reads the add-ons folder in, and promising a direction we have not
    measured on the user's machine would be a guess dressed as a fact.
    """
    if not addons:
        return ""
    one = len(addons) == 1
    names = " and ".join(a.name for a in addons)
    return (
        "The %s add-on%s still installed alongside Panthera speech.\n\n"
        "%s been replaced: Panthera speech carries the same synthesizers "
        "under the same names, so your voice, rate, pitch and volume settings "
        "carry over untouched.\n\n"
        "Leaving %s installed is not harmless. Both copies offer a "
        "synthesizer of the same name, and which one NVDA loads depends on "
        "the order it happens to read the add-ons folder in. You can end up "
        "running the older code with nothing saying so.\n\n"
        "Remove the older add-on%s now?\n\n"
        "Yes  -  remove, then restart NVDA\n"
        "No  -  leave %s for now, and ask again next time"
        % (names, " is" if one else "s are",
           "It has" if one else "They have",
           "it" if one else "them",
           "" if one else "s",
           "it" if one else "them"))


def open_speech_data_dialog(select=None):
    """Show the speech data tool. -> True if it opened.

    Module level, and registered in `globalVars` under `_OPENER`, so that the
    placeholder synthesizer can reach it without importing this file.
    """
    try:
        import gui
        from synthDrivers._panthera import pantheramanager
        lines, _still_missing = _engine_report()
        pantheramanager.SpeechDataDialog.show(gui.mainFrame, GENERATIONS,
                                              lines, select=select)
        return True
    except Exception:
        log.error("Panthera: could not open the speech data dialog",
                  exc_info=True)
        return False



class GlobalPlugin(globalPluginHandler.GlobalPlugin):

    #: Shown in NVDA's Tools menu. Translators: an item in NVDA's Tools menu.
    MENU_LABEL = _("Mac OS X &speech data...")
    MENU_HELP = _("See which Mac OS X speech engines are installed, and get "
                  "them from your own install disc image.")

    def __init__(self):
        super().__init__()
        self._menuItem = None
        self._conflicts = []
        #: On a secure screen, the menu item yes, the automatic check no.
        #:
        #: This used to return outright here, written when the add-on could not
        #: speak on a secure screen at all -- and it is the whole reason there
        #: was no "Mac OS speech data" entry under Tools there.  NVDA was not
        #: withholding it; we were.  outSPOKEN does the same thing for the same
        #: reason and wants the same repair.
        #:
        #: The two halves want opposite answers.  The **timer** must not run:
        #: it exists to offer extraction to somebody who has just installed the
        #: add-on, and a dialog appearing by itself in front of a password box
        #: is the last thing anyone wants.  The **menu item** must be there: a
        #: secure screen is precisely where speech fails for a reason nobody
        #: can see, and this report is the only thing that says which folder
        #: was looked in and what was missing.
        secure = bool(globalVars.appArgs.secure)

        # The placeholder synthesizer's route to the tool.  Left here rather
        # than imported, so a driver never has to know whether this plugin has
        # loaded -- if the key is absent it falls back to opening the folder.
        globalVars.__dict__[_OPENER] = open_speech_data_dialog

        self._conflicts = _old_addons()
        if self._conflicts:
            log.warning("Panthera: the replaced add-on(s) %s are still "
                        "running; either copy of a driver may be the one NVDA "
                        "loaded" % ", ".join(a.name for a in self._conflicts))

        owner = False
        for gen in GENERATIONS:
            # An old add-on still running reports on this generation itself,
            # with its own entry and its own folder. Registering a second one
            # would list the same engine twice in a dialog this add-on may not
            # even be the one showing.
            if self._covered(gen):
                continue
            if _register_reporter({
                    "label": gen["label"],
                    "source": gen["source"],
                    "explain": gen["tree"].explain,
                    "folder": gen["tree"].config_dir,
            }):
                owner = True
        # After the loop, and unconditional on ownership: in the state this
        # describes, every generation is covered, so nothing above registered
        # and the shared menu item belongs to a 0.8.0 plugin that has never
        # heard of any of this. Registering the conflict as an entry is what
        # puts it into the report that plugin draws.
        if self._conflicts:
            if _register_reporter({
                    "label": _CONFLICT_LABEL,
                    "source": "the Add-on Store, under Tools",
                    "explain": lambda: _conflict_report(self._conflicts),
                    "folder": _macintalk_root,
            }):
                owner = True
        if owner:
            self._addMenuItem()
        if secure:
            log.debug("Panthera: secure mode, so the engine check is not armed")
            return
        log.debug("Panthera: engine check armed")
        threading.Timer(6.0, self._check).start()

    def _covered(self, gen):
        """-> True if a still-running older add-on speaks for this generation."""
        return any(a.name == gen["oldAddon"] for a in self._conflicts)

    def _addMenuItem(self):
        """A way to ask on purpose, which is what makes "do not ask" safe.

        Without this, saying no once meant deleting a file called
        `do-not-ask` by hand to ever see it again -- and there was no route at
        all to "is my engine actually installed?" short of selecting the
        synthesizer and listening for silence.
        """
        try:
            sysTrayIcon = gui.mainFrame.sysTrayIcon
            self._menuItem = sysTrayIcon.toolsMenu.Append(
                wx.ID_ANY, self.MENU_LABEL, self.MENU_HELP)
            sysTrayIcon.Bind(wx.EVT_MENU, self._onMenu, self._menuItem)
            log.debug("Panthera: added the Tools menu item")
        except Exception:
            # Never fatal: the add-on still speaks without a menu entry, and
            # global plugins load while the GUI is still assembling itself.
            log.error("Panthera: could not add the Tools menu item",
                      exc_info=True)

    def terminate(self):
        """Take the menu item away again, or reloading duplicates it."""
        try:
            if self._menuItem is not None:
                gui.mainFrame.sysTrayIcon.toolsMenu.Remove(self._menuItem.Id)
                self._menuItem.Destroy()
                self._menuItem = None
        except Exception:
            log.error("Panthera: could not remove the Tools menu item",
                      exc_info=True)
        super().terminate()

    def _onMenu(self, evt):
        """Report on every Mac OS X engine, not only this add-on's.

        Always answers, whatever the do-not-ask marker says: somebody opening
        this from a menu is asking the question right now.
        """
        try:
            # The conflict is in here without being added here. It registered
            # as a reporter at start-up, so it appears whether this add-on
            # draws the report or one of the older plugins does -- and it
            # cannot appear twice, which appending it here as well would have
            # managed in the one case where this add-on owns the menu.
            lines, missing = _engine_report()
            log.info("Panthera: Tools menu report\n  %s" % "\n  ".join(lines))
            for m in missing:
                try:
                    os.makedirs(m["folder"], exist_ok=True)
                except OSError:
                    pass
            # **The dialog replaces the message box, and only if it loads.**
            # It is the same report either way; what the dialog adds is a way
            # to act on it. An import error here must not cost the user the
            # answer they came for, so the old box is still the fallback.
            try:
                from synthDrivers._panthera import pantheramanager
                pantheramanager.SpeechDataDialog.show(
                    gui.mainFrame, GENERATIONS, lines)
                return
            except Exception:
                log.error("Panthera: could not open the speech data dialog; "
                          "falling back to the report", exc_info=True)
            report = "\n".join(lines).rstrip()
            if not missing:
                gui.messageBox(report, _DIALOG_TITLE,
                               wx.OK | wx.ICON_INFORMATION)
                return
            answer = gui.messageBox(
                report + "\n\nOpen the folder they go in?",
                _DIALOG_TITLE, wx.YES_NO | wx.ICON_INFORMATION)
            if answer == wx.YES:
                os.startfile(_folder_to_open(missing))
        except Exception:
            log.error("Panthera: Tools menu report failed", exc_info=True)

    def _check(self):
        """Decide whether to ask, and leave a record either way.

        Every step here logs.  Users reported no synthesizer *and* no dialog,
        which are two different failures with the same appearance -- nothing
        happening -- and no way to tell them apart after the fact.  A handful of
        log lines is the difference between "we need another test build" and an
        answer from the log they already sent.

        The conflict is asked about first and on its own. It is the more
        urgent of the two -- until it is settled the user may not be running
        the code they think they are -- and folding it into the engine dialog
        would make one question with two subjects and one answer.
        """
        if self._conflicts:
            log.info("Panthera: asking about %d older add-on(s)"
                     % len(self._conflicts))
            wx.CallAfter(self._askConflict, list(self._conflicts))
        #: How many generations can speak, and the ones that cannot and have
        #: not been declined -- see `_askAbout` for what becomes of them.
        speaking, wanting = 0, []
        for gen in GENERATIONS:
            # Migrate first, and whether or not an older add-on covers this
            # generation. **The data and the add-on move independently** --
            # somebody on tigerspeech 0.7.7 has old folders *and* old add-ons,
            # and 0.7.7 has never heard of `macintalk`, so nothing else in the
            # process will move that folder. Skipping it here would leave the
            # data behind until the old add-on was removed and NVDA restarted
            # a second time, which makes one axis wait on the other for no
            # reason.
            #
            # Safe to do underneath a running older add-on: `migrate()` leaves
            # a `<name>-data.txt` breadcrumb pointing at the new location, and
            # every version that predates the move reads it. That is the whole
            # reason the breadcrumb exists.
            try:
                moved = gen["tree"].migrate()
                if moved:
                    log.info("Panthera: moved the %s engine folder to %s"
                             % (gen["key"], moved))
            except Exception:
                log.error("Panthera: could not migrate %s" % gen["key"],
                          exc_info=True)
            if self._covered(gen):
                log.info("Panthera: %s is being reported by the older %s "
                         "add-on, not by this one"
                         % (gen["key"], gen["oldAddon"]))
                speaking += 1
                continue
            try:
                ready, entry = self._checkOne(gen)
                speaking += bool(ready)
                if entry:
                    wanting.append(entry)
            except Exception:
                log.error("Panthera: %s engine check failed" % gen["key"],
                          exc_info=True)
        try:
            self._askAbout(wanting, speaking)
        except Exception:
            log.error("Panthera: could not arrange the engine dialog",
                      exc_info=True)

    def _askAbout(self, wanting, speaking):
        """Join the shared dialog -- but only for somebody who has no engine.

        **Asked only when nothing here can speak.**  The dialog is for the
        person who installed the add-on and has no speech data yet: without
        it they have a synthesizer they cannot find and nothing to say why.
        Somebody with one generation working chose that generation; most
        people do not own four install discs, and a question about the other
        three at every start-up is a nag, with the Tools menu already there
        for anyone who wants to add one.  (Tomi's decision, 2026-12-20, made
        when the dialog was about to appear for the first time -- see below.)

        **`wx.CallLater` through `wx.CallAfter`** (panthera-speech#33).  This
        runs on a `threading.Timer` thread, and wx refuses to start a timer
        anywhere but the main thread: the bare call raised, the `except`
        around the engine check logged "check failed", and the dialog had
        never once been shown by any release.  `CallAfter` is the one wx call
        that is safe from another thread, and it runs `CallLater` where a
        timer may be started.  NVDA's own `core.callLater` does the same.
        """
        if not wanting:
            return
        if speaking:
            log.info("Panthera: %d generation(s) have no speech data; not "
                     "asking, because %d can speak. The Tools menu lists them."
                     % (len(wanting), speaking))
            return
        first = False
        for entry in wanting:
            if _register_missing({
                    "label": entry["label"],
                    "folder": entry["folder"],
                    "source": entry["source"],
            }):
                first = True
        if not first:
            log.info("Panthera: joined another add-on's engine dialog")
            return
        log.info("Panthera: will show the combined engine-missing dialog")
        wx.CallAfter(wx.CallLater, _RENDEZVOUS_MS, self._askCombined)

    def _checkOne(self, gen):
        """One generation: log the verdict and leave its README.
        -> (whether it can speak, the entry to ask about or None)."""
        tree = gen["tree"]
        ok, lines = tree.explain()
        #: **One line at INFO when it works; the whole report only when it
        #: does not.**  Four generations times a ten-line report of paths,
        #: folder listings and library locations, on every start, at the level
        #: a stable NVDA shows by default, reads exactly like debugging left
        #: on -- Andre said as much within a day of 2.0.1.  A working engine
        #: earns one line naming what it found; the report stays available at
        #: debug, and a generation that is NOT ready keeps it at INFO, because
        #: that is the one time somebody will need it.
        if ok:
            found = [ln.strip() for ln in lines if ln.strip().startswith("voices:")]
            log.info("Panthera: %s engine ready%s"
                     % (gen["key"], (" -- " + found[0]) if found else ""))
            log.debug("Panthera: %s engine report\n  %s"
                      % (gen["key"], "\n  ".join(lines)))
        else:
            log.info("Panthera: %s engine NOT ready\n  %s"
                     % (gen["key"], "\n  ".join(lines)))
        folder = tree.config_dir()
        #: **The README goes in whether or not the engine is ready.**  It was
        #: written only on the way to the missing-engine dialog, below the
        #: `if ok` -- so a generation that has always had data never got one.
        #: Tomi found exactly that: Tiger and Leopard carried a README.txt
        #: because they had each once been empty, Snow Leopard and Lion had
        #: none because they never were.
        #:
        #: They stay one per generation rather than one shared file, because
        #: each names the command-line extractor for *its own* disc; a single
        #: README would have to name four and leave the reader working out
        #: which paragraph is theirs.
        #:
        #: An existing folder only, when the engine is ready: a generation
        #: whose tree lives somewhere else entirely -- `%ProgramData%`, or the
        #: SAPI world -- should not have an empty folder conjured in NVDA's
        #: configuration directory just to hold a note.
        if not ok:
            os.makedirs(folder, exist_ok=True)
        if os.path.isdir(folder):
            readme = os.path.join(folder, "README.txt")
            if not os.path.exists(readme):
                try:
                    with open(readme, "w", encoding="utf-8") as f:
                        f.write(gen["readme"])
                except OSError:
                    log.debugWarning("Panthera: could not write %s" % readme,
                                     exc_info=True)
        if ok:
            return True, None
        if os.path.exists(os.path.join(folder, _MARKER)):
            log.info("Panthera: not asking about %s, %s exists in %s"
                     % (gen["key"], _MARKER, folder))
            return False, None
        return False, {"label": gen["label"], "folder": folder,
                       "source": gen["source"]}

    def _askCombined(self):
        """One dialog for every add-on that registered, however many that is.

        Whoever got here first shows it and speaks for all of them, so this
        code has to be identical in each add-on -- it is duplicated, not
        shared, because outSPOKEN is a separate add-on in a separate
        repository and cannot import this one.
        """
        try:
            missing = _missing_engines()
            if not missing:
                return
            log.info("Panthera: combined dialog for %d engine(s): %s"
                     % (len(missing),
                        ", ".join(m["folder"] for m in missing)))
            wx.CallAfter(self._ask, missing)
        except Exception:
            log.error("Panthera: combined dialog failed", exc_info=True)

    def _openManager(self, missing):
        """Show the speech data dialog. -> True if it opened.

        Reporting success falsely here would leave somebody who just asked for
        help with nothing at all, so the caller falls back to opening the
        folder -- which is what this dialog did before there was better.
        """
        try:
            from synthDrivers._panthera import pantheramanager
            lines, _still_missing = _engine_report()
            pantheramanager.SpeechDataDialog.show(
                gui.mainFrame, GENERATIONS, lines,
                select=missing[0]["label"] if len(missing) == 1 else None)
            return True
        except Exception:
            log.error("Panthera: could not open the speech data dialog",
                      exc_info=True)
            return False

    def _ask(self, missing):
        """Ask once, about all of them, and honour the answer for all of them.

        `missing` is the shared registry: one entry per engine that is not
        there. Passing a list rather than a folder is what turns "Tiger has no
        engine, and nothing about the other two" into one honest question.

        The style is `wx.YES_NO | wx.CANCEL`. It was `YES_NO_CANCEL`, which
        wxWidgets has in C++ and wxPython does not, so this raised
        AttributeError every single time and the dialog had never once appeared
        in any release of either add-on. It presented as nothing happening --
        which is also what a missing add-on, a suppressed reminder and a
        too-early timer all look like, so it was blamed on each of those in
        turn. A user's log gave it up in one line.
        """
        try:
            answer = gui.messageBox(_combined_message(missing),
                                    _DIALOG_TITLE,
                                    wx.YES_NO | wx.CANCEL | wx.ICON_INFORMATION)
            if answer == wx.YES:
                # **The tool, not the folder.**  Opening the folder was the
                # only thing this dialog could offer while the answer to "how
                # do I get the engine" was a README, a Python install and a
                # command line.  It is a file picker now, and this dialog is
                # the first thing a new user ever sees, so it should offer the
                # thing that finishes the job rather than the folder it
                # finishes into.
                #
                # The folder is not lost -- the tool has a button for it, and
                # opens with the right generation already selected.
                if not self._openManager(missing):
                    os.startfile(_folder_to_open(missing))
            elif answer == wx.NO:
                # Answered about all of them, so recorded for all of them.
                for m in missing:
                    try:
                        with open(os.path.join(m["folder"], _MARKER), "w",
                                  encoding="utf-8") as f:
                            f.write("Delete this file to be asked about the "
                                    "engine again.\n")
                    except OSError:
                        log.error("Panthera: could not write %s in %s"
                                  % (_MARKER, m["folder"]), exc_info=True)
            # wx.CANCEL, and closing the dialog, both leave no marker, so the
            # question comes back next start-up.  That is the default on
            # purpose: the alternative is a synthesizer the user cannot find
            # and has no way to be told about.
        except Exception:
            log.error("Panthera: could not open the engine folder",
                      exc_info=True)

    def _askConflict(self, addons):
        """Offer to remove the add-ons this one replaces.

        No marker file and no "do not ask again", unlike the missing-engine
        question. That one is about something the user may simply not want;
        this one is about a state where which code NVDA runs is decided by the
        order of a directory listing. It is asked every start-up until it is
        settled one way or the other, and the Tools report names it meanwhile.

        Nothing is removed without being asked. They are the user's add-ons.
        """
        try:
            answer = gui.messageBox(_conflict_message(addons), _DIALOG_TITLE,
                                    wx.YES_NO | wx.ICON_WARNING)
            if answer != wx.YES:
                log.info("Panthera: user left the older add-on(s) in place")
                return
            removed = []
            for addon in addons:
                try:
                    addon.requestRemove()
                    removed.append(addon.name)
                except Exception:
                    log.error("Panthera: could not mark %s for removal"
                              % addon.name, exc_info=True)
            if not removed:
                gui.messageBox(
                    "NVDA would not remove %s automatically.\n\nYou can "
                    "remove it yourself from the Add-on Store, under Tools."
                    % ", ".join(a.name for a in addons),
                    _DIALOG_TITLE, wx.OK | wx.ICON_WARNING)
                return
            log.info("Panthera: marked %s for removal" % ", ".join(removed))
            self._conflicts = [a for a in addons if a.name not in removed]
            if gui.messageBox(
                    "%s will be removed when NVDA restarts.\n\nRestart now?"
                    % ", ".join(removed),
                    _DIALOG_TITLE,
                    wx.YES_NO | wx.ICON_INFORMATION) == wx.YES:
                import core
                core.restart()
        except Exception:
            log.error("Panthera: the conflict dialog failed", exc_info=True)
