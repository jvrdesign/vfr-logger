# PyInstaller recipe for the Windows download. From this folder:
#   python -m pip install -r requirements-build.txt
#   python -m PyInstaller --noconfirm vfrlog.spec        -> dist\vfr-logger\vfr-logger.exe
# The version comes from the environment variable VFR_VERSION (the release workflow sets it).
import os
import sys
from importlib import metadata

build = os.path.join(SPECPATH, "build")
os.makedirs(build, exist_ok=True)
with open(os.path.join(build, "version.txt"), "w", encoding="utf-8") as f:
    f.write(os.environ.get("VFR_VERSION") or "development build")


def licence(package, name):
    """The licence file that came with an installed package."""
    found = [p for p in metadata.files(package) or [] if p.name.lower() == name.lower()]
    if not found:
        raise SystemExit("no %s in package %s" % (name, package))
    return str(found[0].locate())


def existing(path):
    if not os.path.isfile(path):
        raise SystemExit("licence file not found: " + path)
    return path


datas = [
    (os.path.join(build, "version.txt"), "."),
    (os.path.join(SPECPATH, "LICENSE"), "licenses/vfr-logger"),
    (licence("ftd2xx", "LICENSE"), "licenses/ftd2xx"),
    (licence("pywin32", "license.txt"), "licenses/pywin32"),
    (licence("pyinstaller", "COPYING.txt"), "licenses/pyinstaller"),
    (existing(os.path.join(sys.base_prefix, "LICENSE.txt")), "licenses/python"),
    (existing(os.path.join(sys.base_prefix, "tcl", "tk8.6", "license.terms")), "licenses/tcl-tk"),
]

a = Analysis(["gui.py"], pathex=[SPECPATH], datas=datas)
# FTDI's library is never shipped: the user installs the driver. PyInstaller
# would pack it when the build PC has it.
a.binaries = [b for b in a.binaries if "ftd2xx" not in os.path.basename(b[0]).lower()]
pyz = PYZ(a.pure)
exe = EXE(pyz, a.scripts, exclude_binaries=True, name="vfr-logger", console=False, upx=False)
coll = COLLECT(exe, a.binaries, a.datas, upx=False, name="vfr-logger")
