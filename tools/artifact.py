"""VoxLumen version and JAR name shared by the offline builder and verifier."""
import json
from pathlib import Path
import re

METADATA = Path(__file__).resolve().parents[1] / "src/main/resources/fabric.mod.json"
SOURCE_VERSION = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+(?:-(?:alpha|beta|rc)\.[1-9][0-9]*)?")


def artifact_info(minecraft, dev=False):
    mod = json.loads(METADATA.read_text(encoding="utf-8"))
    if mod["id"] != "voxlumen" or mod["depends"]["minecraft"] != minecraft + ".x":
        raise ValueError("Unexpected mod ID or Minecraft target in fabric.mod.json")
    if not SOURCE_VERSION.fullmatch(mod["version"]):
        raise ValueError(f"Invalid source version {mod['version']!r}. Use --dev for snapshots.")
    if dev:
        mod["version"] += "-dev"
    return mod, f"{mod['id']}-fabric-mc{minecraft}-{mod['version']}.jar"


def check_identity(filename, mod, minecraft):
    expected, name = artifact_info(minecraft, dev=mod["version"].endswith("-dev"))
    if mod["id"] != expected["id"] or mod["version"] != expected["version"]:
        raise ValueError(f"Expected {expected['id']} version {expected['version']}")
    if filename != name:
        raise ValueError(f"Expected archive name {name}, got {filename}")
