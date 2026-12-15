"""Tests for score.py. Run: python -m unittest discover -s tools/ocr_bench -p "test_*.py" """
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import score  # noqa: E402


class ParseTest(unittest.TestCase):
    def test_splits_prose_display_and_inline_math(self):
        parsed = score.parse_markdown("## Motion\n\nThe speed is \\(v = \\frac{d}{t}\\) here.\n\n$$\nE = mc^2\n$$\n\n- item \\* one")
        self.assertEqual(parsed["display"], ["E = mc^2"])
        self.assertEqual(parsed["inline"], ["v = \\frac{d}{t}"])
        self.assertEqual(parsed["blocks"], ["Motion", "The speed is here.", "item * one"])

    def test_dollar_inline_math_and_images_are_removed_from_prose(self):
        parsed = score.parse_markdown("Area $a^2$ and ![Figure](diagram:abc) end")
        self.assertEqual(parsed["inline"], ["a^2"])
        self.assertEqual(parsed["blocks"], ["Area and end"])

    def test_review_placeholders_are_not_prose(self):
        parsed = score.parse_markdown("[Text needs review]\n\n[Equation needs review]")
        self.assertEqual(parsed["blocks"], [])


class DistanceTest(unittest.TestCase):
    def test_levenshtein_strings_and_lists(self):
        self.assertEqual(score.levenshtein("kitten", "sitting"), 3)
        self.assertEqual(score.levenshtein([1, 2, 3], [1, 3]), 1)
        self.assertEqual(score.levenshtein("", "abc"), 3)

    def test_error_rate_uses_truth_length(self):
        self.assertAlmostEqual(score.error_rate("abcd", "abxd"), 0.25)
        self.assertEqual(score.error_rate("", ""), 0.0)
        self.assertEqual(score.error_rate([], ["x"]), 1.0)

    def test_latex_spacing_commands_do_not_count(self):
        self.assertEqual(score.latex_tokens("\\left( x \\, + y \\right)"), score.latex_tokens("(x+y)"))

    def test_single_token_braces_do_not_count(self):
        self.assertEqual(score.latex_tokens("E = m c ^ { 2 }"), score.latex_tokens("E=mc^2"))
        self.assertEqual(score.latex_tokens("\\frac { d } { t }"), score.latex_tokens("\\frac{d}{t}"))
        self.assertNotEqual(score.latex_tokens("x^{ab}"), score.latex_tokens("x^ab"))


class PageMetricTest(unittest.TestCase):
    def test_math_read_as_text_still_counts_in_page_distance(self):
        truth = "Area is\n\n$$\nx^{2}\n$$"
        self.assertEqual(score.score_page(truth, "Area is x^2")["pageDistance"], 0.0)
        self.assertGreater(score.score_page(truth, "Volume")["pageDistance"], 0.5)

    def test_mostly_math_pages_have_no_text_cer(self):
        result = score.score_page("(d)\n\n$$\nV_a = 0\n$$", "noise noise\n\n$$\nV_a = 0\n$$")
        self.assertIsNone(result["cer"])
        self.assertEqual(result["formulaDistance"], 0.0)


class FormulaMatchTest(unittest.TestCase):
    def test_exact_match_missing_and_extra(self):
        distances, extra = score.match_formulas(["E=mc^2", "\\frac{a}{b}"], ["E=mc^2", "zzzzzzzz"])
        self.assertEqual(distances[0], 0.0)
        self.assertEqual(distances[1], 1.0)
        self.assertEqual(extra, 1)

    def test_order_does_not_matter(self):
        distances, extra = score.match_formulas(["a+b", "x^2"], ["x^2", "a+b"])
        self.assertEqual(distances, [0.0, 0.0])
        self.assertEqual(extra, 0)


class ReadingOrderTest(unittest.TestCase):
    def test_swapped_columns_cost_order(self):
        truth = ["first column paragraph text", "second column paragraph text", "closing remarks here"]
        self.assertEqual(score.reading_order_distance(truth, truth), 0.0)
        swapped = [truth[1], truth[0], truth[2]]
        self.assertGreater(score.reading_order_distance(truth, swapped), 0.0)

    def test_too_few_matches_is_none(self):
        self.assertIsNone(score.reading_order_distance(["only block"], ["only block"]))


class EndToEndTest(unittest.TestCase):
    def test_scores_a_run_folder(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            truth, run = root / "truth", root / "results" / "20261213-120000"
            truth.mkdir(); run.mkdir(parents=True)
            (truth / "p1.md").write_text("The speed of the moving object is \\(v\\).\n\n$$\nE=mc^2\n$$\n", encoding="utf-8")
            (truth / "p1.json").write_text(json.dumps({"category": "printed"}), encoding="utf-8")
            (run / "device.json").write_text(json.dumps({"model": "Test", "layoutInstalled": True}), encoding="utf-8")
            trace = {"totalMs": 1000, "loadMs": 300, "runMs": 600, "cpuMs": 100,
                     "stages": [{"stage": "mfd.run", "kind": "RUN", "ms": 200, "calls": 1}, {"stage": "layout.run", "kind": "RUN", "ms": 400, "calls": 1}],
                     "counts": {"text lines": 2}, "peakMemory": {"nativeBytes": 5e8, "javaBytes": 1e8, "pssKb": 0}}
            for variant, md in (("app", "The speed of the moving object is \\(v\\).\n\n$$\nE=mc^2\n$$"), ("v3", "The speed of the moving object is.\n\n$$\nE=mc^3\n$$")):
                (run / f"p1.{variant}.json").write_text(json.dumps({"page": "p1", "variant": variant, "draft": {"markdown": md}, "trace": trace}), encoding="utf-8")
            summary = score.evaluate(truth, score.find_run(root / "results"))
            app = summary["pages"]["app"][0]
            self.assertEqual(app["cer"], 0.0)
            self.assertEqual(app["formulaDistance"], 0.0)
            self.assertEqual(app["pageDistance"], 0.0)
            self.assertEqual(app["category"], "printed")
            self.assertEqual(app["mfdMs"], 200)
            v3 = summary["pages"]["v3"][0]
            self.assertEqual(v3["formulasMissed"], 1)
            text = score.report(summary)
            self.assertIn("Detector decision", text)
            self.assertIn("| app | 1 | 0 |", text)
            self.assertNotIn("translation", text)

            summary["device"].update({"deviceAbi": "x86_64", "nativeLibraryAbi": "arm64"})
            self.assertIn("CPU translation", score.report(summary))
            summary["device"].update({"deviceAbi": "arm64-v8a", "nativeLibraryAbi": "arm64"})
            self.assertNotIn("CPU translation", score.report(summary))


if __name__ == "__main__":
    unittest.main()
