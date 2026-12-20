"""Every setting of every synthesizer, changed and read back.

The settings all four drivers have live in one base class now
(`_panthera/basedriver.py`), and NVDA makes a setting work only where the
class that declares its accessors is itself a driver class: from a plain mixin
the control appears and does nothing.  Reading a setting back unchanged would
not notice one that ignores what it is given, so this writes something else.
"""
import importlib
import os

import pytest

#: What every synthesizer has, and what only the Leopard family has.
COMMON = ["voice", "rate", "pitch", "volume", "inflection", "acceptCommands",
          "rateBoost", "pauseMode"]
LEOPARD_ON = ["phrasing", "joinSentences", "numberStyle",
              "expandAbbreviations", "fixStress"]


@pytest.fixture(params=["tigerspeech", "leopardspeech", "snowleopardspeech",
                        "lionspeech"])
def driver(request):
    module = importlib.import_module("synthDrivers." + request.param)
    tree = getattr(module.SynthDriver, "TREE", module)
    if not tree.find_tree():
        pytest.skip("no speech tree for %s" % request.param)
    if not os.path.isfile(module.HOST_EXE):
        pytest.skip("panthera_host.exe not built; run sh build.sh")
    d = module.SynthDriver()
    yield d
    d.terminate()


def _another(driver, settingId, was):
    """-> a value this setting accepts, other than the one it has."""
    if isinstance(was, bool):
        return not was
    if isinstance(was, int):
        return was - 7 if was >= 50 else was + 7
    choices = getattr(driver, "available%ss" % settingId.capitalize())
    return next(c for c in choices if c != was)


def test_every_setting_takes_a_new_value(driver):
    for setting in driver.supportedSettings:
        was = getattr(driver, setting.id)
        new = _another(driver, setting.id, was)
        setattr(driver, setting.id, new)
        assert getattr(driver, setting.id) == new, setting.id
        setattr(driver, setting.id, was)
        assert getattr(driver, setting.id) == was, setting.id


def test_each_driver_offers_its_own_settings(driver):
    """Tiger's engine has nothing behind the other five."""
    wanted = set(COMMON if driver.name == "tigerspeech" else COMMON + LEOPARD_ON)
    assert {s.id for s in driver.supportedSettings} == wanted
