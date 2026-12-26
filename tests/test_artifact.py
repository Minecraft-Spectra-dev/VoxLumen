"""Check the naming contract without an SDK, a Minecraft cache or a Git checkout."""
import json
import unittest
from unittest.mock import patch

from tools import artifact


class ArtifactTest(unittest.TestCase):
    def setUp(self):
        metadata = patch.object(artifact, "METADATA")
        self.source = metadata.start()
        self.addCleanup(metadata.stop)

    def use_version(self, version):
        self.source.read_text.return_value = json.dumps({
            "id": "voxlumen", "version": version, "depends": {"minecraft": "26.4.x"},
        })

    def test_snapshot_preserves_every_stage(self):
        for version in ("0.2.0", "0.2.0-alpha.3", "0.2.0-beta.1", "0.2.0-rc.1"):
            self.use_version(version)
            for dev in (False, True, True, False):
                with self.subTest(version=version, dev=dev):
                    mod, name = artifact.artifact_info("26.4", dev)
                    expected = version + ("-dev" if dev else "")
                    self.assertEqual(mod["version"], expected)
                    self.assertEqual(name, f"voxlumen-fabric-mc26.4-{expected}.jar")
                    artifact.check_identity(name, mod, "26.4")
        self.source.write_text.assert_not_called()

    def test_reject_invalid_source_versions(self):
        for suffix in ("-dev", "-alpha", "-alpha.0", "-Beta.1", "-rc.1-dev", "-DLSS", "+local"):
            with self.subTest(suffix=suffix), self.assertRaises(ValueError):
                self.use_version("0.2.0" + suffix)
                artifact.artifact_info("26.4", True)

    def test_reject_mismatched_or_renamed_packages(self):
        self.use_version("0.2.0-alpha.3")
        mod, name = artifact.artifact_info("26.4", True)
        for invalid in (name.replace("-dev", ""), name.replace("-dev", "-dev.123abc"),
                        name.replace("-dev", "-dev-dev"), name.replace(".jar", "-DLSS.jar"),
                        name.replace("mc26.4", "mc26.4.x")):
            with self.subTest(name=invalid), self.assertRaises(ValueError):
                artifact.check_identity(invalid, mod, "26.4")
        self.use_version("0.2.0-alpha.4")
        with self.assertRaises(ValueError):
            artifact.check_identity(name, mod, "26.4")
