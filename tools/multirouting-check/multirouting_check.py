#!/usr/bin/env python3
"""Estimate whether a phone can play the music and the prelisten on two outputs at once.

For every phone adb sees (or the ones given with -s), reads `dumpsys media.audio_policy` and
reports which audio hardware module drives Bluetooth, the 3.5 mm jack and USB audio. Two outputs
on separate modules have separate mixers and play at the same time (Samsung A32). Two outputs
on the same module depend on its vendor HAL: Qualcomm's routes each mix port to its own device
(Xperia 5 III works), MediaTek's plays everything on one device (Motorola edge 60 fusion fails).

    tools/multirouting-check/multirouting_check.py [-s SERIAL ...] [--live]

--live also shows where the app's active tracks are routed right now: start a track and the
prelisten in the app first. That is what audio policy believes; a MediaTek HAL may still
collapse both onto one device, so trust your ears over it.
"""
import argparse
import re
import subprocess
import sys

PACKAGE = "com.shaforostoff.livequeueplayer"
GROUPS = {
    "Bluetooth": ("BLUETOOTH_A2DP", "BLE_HEADSET", "BLE_SPEAKER"),
    "3.5 mm":    ("WIRED_HEADSET", "WIRED_HEADPHONE", "LINE"),
    "USB":       ("USB_DEVICE", "USB_HEADSET"),
}
# Mix ports a media or game stream can never land on.
UNUSABLE_PORT = re.compile(r"voice|voip|incall|haptic|mmap|hearing|telephony|submix", re.I)
BT_ONLY_MODULE = re.compile(r"a2dp|bluetooth", re.I)


def adb(serial, *args):
    return subprocess.run(["adb", "-s", serial, *args], capture_output=True, text=True).stdout


def group_of(device):
    for group, names in GROUPS.items():
        if any(device == "AUDIO_DEVICE_OUT_" + n for n in names):
            return group
    return None


def parse_modules(dump):
    """{module name: {group: [mix ports]}} for output mix ports. Handles the Android 12+ layout
    ('1. Handle: 10; "primary"') and the Android 11 one ('- HW Module 1:' / '- name: primary')."""
    modules, module, port, in_outputs, in_modules = {}, None, None, False, False
    old_module_pending = False
    for line in dump.splitlines():
        if re.match(r"^\s?(Hardware modules|HW Modules dump)", line):
            in_modules = True
            continue
        if not in_modules:
            continue
        if re.match(r"^ ?[A-Z][\w ]*(\(\d+\))?:", line):
            break  # next top-level section
        m = re.match(r"^\s+\d+\. Handle: \d+; \"([^\"]+)\"", line)
        if m or line.startswith("- HW Module"):
            module, port, in_outputs = (m.group(1) if m else None), None, False
            old_module_pending = not m
            if module:
                modules.setdefault(module, {})
            continue
        if old_module_pending:
            m = re.match(r"^  - name: (\S+)", line)
            if m:
                module, old_module_pending = m.group(1), False
                modules.setdefault(module, {})
            continue
        m = re.match(r"^ {2,3}- (\w[\w ]*)", line)  # module-level section
        if m:
            in_outputs = m.group(1).lower().startswith(("output", "outputs"))
            port = None
            continue
        if not in_outputs:
            continue
        m = re.match(r"^ {6}\d+\. \"([^\"]*)\"; 0x", line) or re.match(r"^ {4}- name: (.+)", line)
        if m:
            port = m.group(1).strip()
            continue
        if port is None or UNUSABLE_PORT.search(port):
            continue
        for device in re.findall(r"AUDIO_DEVICE_OUT_\w+", line):
            group = group_of(device)
            if group and port not in modules[module].setdefault(group, []):
                modules[module][group].append(port)
    return modules


def bluetooth_offloaded(dump):
    """True/False when the dump says whether A2DP is offloaded to the main DSP, else None."""
    m = re.search(r"BtOffloadEnabled: (\d)", dump)
    if m:
        return m.group(1) == "1"
    m = re.search(r"Config source: (\S+)", dump)
    if m and "offload_disabled" in m.group(1):
        return False
    if m and "offload_enable" in m.group(1):
        return True
    return None


def modules_for(modules, group, offloaded):
    found = [name for name, groups in modules.items() if groups.get(group)]
    if group == "Bluetooth" and len(found) > 1 and offloaded is not None:
        # A dedicated a2dp/bluetooth module is the software path; offload uses the main one.
        narrowed = [n for n in found if bool(BT_ONLY_MODULE.search(n)) != offloaded]
        found = narrowed or found
    return found


def vendor(serial):
    props = " ".join(adb(serial, "shell", "getprop ro.soc.manufacturer; getprop ro.board.platform;"
                                          " getprop ro.hardware").split()).lower()
    if re.search(r"mediatek|\bmt\d", props):
        return "MediaTek", props
    if re.search(r"qti|qcom|qualcomm", props):
        return "Qualcomm", props
    return "unknown", props


def verdict(a_modules, b_modules, chip):
    if not a_modules or not b_modules:
        return "n/a", "not declared"
    if len(a_modules) > 1 or len(b_modules) > 1:
        return "unsure", "a device sits on more than one module and the dump doesn't say which is used"
    if a_modules != b_modules:
        return "likely yes", "separate hardware modules, separate mixers"
    if chip == "Qualcomm":
        return "likely yes", "same module; Qualcomm HALs route each mix port on its own (Xperia 5 III works)"
    if chip == "MediaTek":
        return "likely NO", "same module; MediaTek HALs play all its mix ports on one device (Motorola edge 60 fusion)"
    return "unsure", "same module, unknown HAL vendor"


def live(serial, dump):
    """Where audio policy routed this app's active clients (Android 12+ layout only)."""
    uid = re.search(r"uid:(\d+)", adb(serial, "shell", "pm list packages -U " + PACKAGE))
    if not uid:
        print("  live: app not installed")
        return
    uid, devices, seen = uid.group(1), None, []
    for line in dump.splitlines():
        m = re.match(r"^\s+Devices: \{(.*)\}", line)
        if m:
            devices = ", ".join(re.findall(r"AUDIO_DEVICE_OUT_(\w+)", m.group(1)))
        m = re.search(r"Port ID: (\d+); Session ID: \d+; uid (\d+); State: Active", line)
        if m and m.group(2) == uid and m.group(1) not in [s[0] for s in seen]:
            seen.append((m.group(1), devices))
    if not seen:
        print("  live: no active tracks from the app (or Android 11 layout, not parsed)")
        return
    for port, dev in seen:
        print(f"  live: client {port} -> {dev}")
    if len({dev for _, dev in seen}) > 1:
        print("  live: policy has the app's tracks on different devices")
    else:
        print("  live: all of the app's tracks share one device")


def check(serial, show_live):
    model = adb(serial, "shell", "getprop ro.product.model").strip()
    release = adb(serial, "shell", "getprop ro.build.version.release").strip()
    chip, props = vendor(serial)
    dump = adb(serial, "shell", "dumpsys media.audio_policy")
    modules = parse_modules(dump)
    if not modules:
        print(f"== {serial}: could not parse the audio policy dump")
        return
    offloaded = bluetooth_offloaded(dump)
    print(f"== {model} ({serial}), Android {release}, {chip} [{props}]")
    print(f"  Bluetooth offload: {'unknown' if offloaded is None else 'on' if offloaded else 'off'}")
    where = {g: modules_for(modules, g, offloaded) for g in GROUPS}
    for group, mods in where.items():
        detail = "; ".join(f"{m}: {', '.join(modules[m][group])}" for m in mods) or "not declared"
        print(f"  {group:9} {detail}")
    names = list(GROUPS)
    for i, a in enumerate(names):
        for b in names[i + 1:]:
            answer, why = verdict(where[a], where[b], chip)
            print(f"  {a} + {b}: {answer} ({why})")
    if show_live:
        live(serial, dump)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("-s", dest="serials", action="append", help="adb serial; repeatable")
    parser.add_argument("--live", action="store_true", help="also show the app's current routing")
    args = parser.parse_args()
    serials = args.serials or [l.split()[0] for l in
                               subprocess.run(["adb", "devices"], capture_output=True, text=True)
                               .stdout.splitlines()[1:] if l.endswith("\tdevice")]
    if not serials:
        sys.exit("no adb devices")
    seen = set()
    for serial in serials:
        hw = adb(serial, "shell", "getprop ro.serialno").strip()
        if hw in seen:
            continue  # same phone over both ip:port and its mDNS name
        seen.add(hw)
        check(serial, args.live)


if __name__ == "__main__":
    main()
