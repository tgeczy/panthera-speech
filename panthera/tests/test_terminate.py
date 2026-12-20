"""What a driver hands back when NVDA switches away from it.

Both driver bodies stopped their host and left two things behind: the
settings-save callback NVDA registered for them, so a synthesizer no longer in
use could still write its settings at the next configuration save, and the
Windows event that cancels a render, one handle per switch for the rest of the
session.
"""
import ctypes
import importlib
import os
import time
from ctypes import wintypes

import pytest

SYNCHRONIZE = 0x00100000


def _eventExists(name):
    k32 = ctypes.WinDLL("kernel32", use_last_error=True)
    k32.OpenEventW.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.LPCWSTR]
    k32.OpenEventW.restype = wintypes.HANDLE
    k32.CloseHandle.argtypes = [wintypes.HANDLE]
    handle = k32.OpenEventW(SYNCHRONIZE, False, name)
    if handle:
        k32.CloseHandle(handle)
    return bool(handle)


@pytest.fixture(params=["tigerspeech", "leopardspeech"])
def driver(request):
    """One of each body: Tiger's own, and the one the other three share."""
    module = importlib.import_module("synthDrivers." + request.param)
    if not module.find_tree() or not os.path.isfile(module.HOST_EXE):
        pytest.skip("no speech tree or no host for %s" % request.param)
    d = module.SynthDriver()
    yield d
    d.terminate()


def test_nvda_no_longer_saves_settings_for_a_terminated_driver(driver):
    """Unregistered, and NOT saved: by the time a configuration profile has
    switched synthesizers the new profile is the active one, so a save here
    would write the old profile's voice settings into it."""
    calls = []
    driver._unregisterConfigSaveAction = lambda: calls.append("unregister")
    driver.saveSettings = lambda: calls.append("save")
    driver.terminate()
    assert calls == ["unregister"]


def test_a_failure_to_unregister_still_stops_the_host(driver):
    driver.speak(["hello"])
    end = time.perf_counter() + 20
    while driver._proc is None and time.perf_counter() < end:
        time.sleep(0.01)
    proc = driver._proc
    assert proc is not None

    def refuse():
        raise AttributeError("pre_configSave")
    driver._unregisterConfigSaveAction = refuse
    driver.terminate()
    proc.wait(timeout=5)


def test_the_cancel_event_is_closed(driver):
    """By name, which Windows forgets when the last handle to it is closed."""
    name = driver._cancelEventName
    assert name and _eventExists(name)
    driver.terminate()
    assert not driver._worker.is_alive()
    end = time.perf_counter() + 5
    while _eventExists(name) and time.perf_counter() < end:
        time.sleep(0.01)
    assert not _eventExists(name), "the cancel event outlived terminate()"
    driver.cancel()     # harmless afterwards
