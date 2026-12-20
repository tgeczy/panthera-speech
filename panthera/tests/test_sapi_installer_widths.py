# -*- coding: utf-8 -*-
"""An upgrade on 32-bit Windows replaces the 64-bit files it finds.

Through 3.3.3 the installer put the 64-bit settings launcher and the 64-bit
Python down on every Windows (panthera-speech#37).  3.4.1 installs the pair
that matches -- but Setup keeps an existing file whose version number is the
same as the new one's unless told otherwise, and the 64-bit and 32-bit builds
of Python 3.8.10 carry the same number.  So an upgrade on 32-bit Windows kept
the 64-bit python.exe and python38.dll beside a 32-bit vcruntime, and the
extractor still could not start.  Found in the review of outSPOKEN's port of
the same fix, with a probe installer over the real python.org zips ("Same
version. Skipping.").  Fresh installs and 64-bit Windows were never affected.

Every [Files] entry that depends on the install mode says `ignoreversion`.
"""
import re
from pathlib import Path

INSTALLER = Path(__file__).resolve().parents[2] / "sapi" / "installer.iss"


def test_a_file_that_differs_by_width_is_replaced_whatever_its_version():
    text = INSTALLER.read_text(encoding="utf-8-sig")
    section = text.split("[Files]", 1)[1].split("\n[", 1)[0]
    conditional = [line for line in section.splitlines()
                   if line.startswith("Source:") and "Check:" in line]
    assert len(conditional) >= 6, conditional
    for line in conditional:
        flags = re.search(r"Flags:\s*([^;]+)", line)
        assert flags and "ignoreversion" in flags.group(1).split(), line
