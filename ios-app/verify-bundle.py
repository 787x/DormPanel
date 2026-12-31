"""Check the processed plists, including the manual signing build override."""
import plistlib
import re
import sys
from pathlib import Path

project = Path(__file__).with_name("project.yml").read_text(encoding="utf-8")


def setting(name):
    values = re.findall(rf"^    {name}: +([0-9.]+) *$", project, re.MULTILINE)
    if len(values) != 1:
        raise SystemExit(f"无法确定 project.yml 中的 {name}")
    return values[0]


app = Path(sys.argv[1])
version = setting("MARKETING_VERSION")
build = sys.argv[2] if len(sys.argv) > 2 else setting("CURRENT_PROJECT_VERSION")
for bundle in (app, app / "PlugIns/DormWidgets.appex"):
    with (bundle / "Info.plist").open("rb") as source:
        info = plistlib.load(source)
    actual = (info.get("CFBundleShortVersionString"), info.get("CFBundleVersion"))
    if actual != (version, build):
        raise SystemExit(f"{bundle.name} 版本错误，实际 {actual}，预期 {(version, build)}")
    print(f"{bundle.name} {version} ({build})")
