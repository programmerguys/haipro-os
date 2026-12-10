# SPDX-License-Identifier: Apache-2.0
"""FM-0: spec/fusion/tokens.json is the one source of the Fusion tokens; `tokens.py gen --check` catches drift."""

from __future__ import annotations

import importlib.util
import io
import json
import pathlib
import shutil
import tempfile
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
_SPEC = importlib.util.spec_from_file_location("fusion_tokens_cli", HAIPRO / "fusion" / "cli" / "tokens.py")
tokens = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(tokens)


class TokensTest(unittest.TestCase):
    def setUp(self):
        self._dir = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._dir.name)
        for rel in (tokens.SOURCE, tokens.KOTLIN, tokens.TYPESCRIPT):
            target = self.root / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            if (REPO_ROOT / rel).exists():
                shutil.copyfile(REPO_ROOT / rel, target)

    def tearDown(self):
        self._dir.cleanup()

    def run_gen(self, check):
        out, err = io.StringIO(), io.StringIO()
        code = tokens.generate(self.root, check, out=out, err=err)
        return code, out.getvalue(), err.getvalue()

    def test_committed_files_are_what_the_generator_writes(self):
        for rel in (tokens.KOTLIN, tokens.TYPESCRIPT):
            (self.root / rel).unlink()
        self.assertEqual(self.run_gen(False)[0], 0)
        for rel in (tokens.KOTLIN, tokens.TYPESCRIPT):
            self.assertEqual((self.root / rel).read_bytes(), (REPO_ROOT / rel).read_bytes(), rel)
        self.assertEqual(self.run_gen(True)[0], 0)

    def test_check_names_a_hand_edited_file(self):
        path = self.root / tokens.KOTLIN
        path.write_text(path.read_text().replace("0xFFFF5A1F", "0xFFFF6A28", 1))
        code, _, err = self.run_gen(True)
        self.assertEqual(code, 1)
        self.assertIn(tokens.KOTLIN, err)
        self.assertNotIn(tokens.TYPESCRIPT, err)

    def test_check_names_a_missing_file_and_a_changed_source(self):
        (self.root / tokens.TYPESCRIPT).unlink()
        code, _, err = self.run_gen(True)
        self.assertEqual(code, 1)
        self.assertIn(tokens.TYPESCRIPT + " is missing", err)
        self.run_gen(False)
        source = json.loads((self.root / tokens.SOURCE).read_text())
        source["timing"]["lineSweep"] = 1400
        (self.root / tokens.SOURCE).write_text(json.dumps(source))
        code, _, err = self.run_gen(True)
        self.assertEqual(code, 1)
        self.assertIn(tokens.KOTLIN, err)
        self.assertIn(tokens.TYPESCRIPT, err)

    def test_island_target_only_when_fm_c1_created_it(self):
        island = self.root / tokens.ISLAND
        self.assertEqual(self.run_gen(False)[0], 0)
        self.assertFalse(island.exists(), "FM-0 must not create the island file")
        self.assertEqual(self.run_gen(True)[0], 0)
        island.parent.mkdir(parents=True)
        island.write_text("// placeholder FM-C1 created\n")
        self.assertEqual(self.run_gen(True)[0], 1)
        self.assertEqual(self.run_gen(False)[0], 0)
        text = island.read_text()
        self.assertIn("package com.android.systemui.taku.island", text)
        self.assertIn("val cardRadiusDp = 40.0f", text)
        self.assertNotIn("androidx.compose", text)
        self.assertEqual(self.run_gen(True)[0], 0)

    def test_invalid_source_is_a_usage_error(self):
        source = json.loads((self.root / tokens.SOURCE).read_text())
        source["color"]["dark"].pop("brand")
        (self.root / tokens.SOURCE).write_text(json.dumps(source))
        code, _, err = self.run_gen(True)
        self.assertEqual(code, 2)
        self.assertIn("same tokens", err)

    def test_colour_parsing_and_rounding(self):
        self.assertEqual(tokens.argb("#FF5A1F"), 0xFFFF5A1F)
        self.assertEqual(tokens.argb("rgba(0,0,0,0.92)"), 0xEB000000)
        self.assertEqual(tokens.argb("rgba(0,0,0,0.70)"), 0xB3000000)  # 178.5 rounds up, as CSS does
        with self.assertRaises(tokens.TokenError):
            tokens.argb("rgba(0,0,0,1.5)")
        with self.assertRaises(tokens.TokenError):
            tokens.argb("#FFF")

    def test_spec_values_that_override_the_board(self):
        source = json.loads((REPO_ROOT / tokens.SOURCE).read_text())
        geometry = source["notch"]["geometry"]
        self.assertEqual(geometry["cardRadius"], 40)
        self.assertEqual((geometry["lineWidth"], geometry["lineHeight"], geometry["lineRadius"]), (76, 2, 1))
        self.assertEqual(source["color"]["light"]["brand"], "#FF5A1F")
        self.assertEqual(source["motion"]["drawer"], [0.22, 1.0, 0.36, 1.0])


if __name__ == "__main__":
    unittest.main()
