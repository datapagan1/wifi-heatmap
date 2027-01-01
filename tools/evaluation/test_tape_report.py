import unittest

from tools.evaluation import tape_report as tr


def fixture(legs=6, void=(), images=5):
    stopped = legs < 6
    lines = [
        "Taped depth, invented phone",
        "Distance 2 m, slide 100 cm",
    ]
    if stopped:
        lines.append("Stopped early")
    lines.append(
        f"run distance_m=2 slide_cm=100 closure_mm={'-' if stopped else '3.2'} "
        f"legs={legs} stopped={'yes' if stopped else 'no'}"
    )
    for n in range(1, legs + 1):
        lines.append(
            f"leg n={n} way={'out' if n % 2 else 'back'} "
            f"void={'yes' if n in void else 'no'} lost={int(n in void)} gap_ms=33 "
            "travel_mm=1000.0 sideways_mm=10.0 heading_deg=0.1 rest_mm=1.0/1.0"
        )
        if n not in void:
            for band in tr.BANDS:
                lines.append(
                    f"depth n={n} band={band} images={images} few=1 "
                    f"axial_m=2.000 iqr_mm=10.0 plane_m=2.000 wide={images} "
                    "residual_mm=1.0 angle_deg=1.0 spread_mm=35.0 points=50"
                )
    used = legs * (images + 1) + (2 if stopped else 0)
    for kind in tr.KINDS:
        lines.append(
            f"images kind={kind} new={used + 2} used={used} edge=2 old=20 "
            "missing=1 invalid=0 unpaired=0 same=0 lag_ms=10/20/30"
        )
    return "\n".join(lines)


class TapeReportTest(unittest.TestCase):
    def setUp(self):
        self.bounds = tr.PhysicalBounds(2, 2, 0.01, 0, 2, 1, 0.01)

    def test_kotlin_complete_and_stopped_report_contract(self):
        # Literal numeric contract from the corresponding TapeTest fixtures.
        lines = [
            "Taped depth, test",
            "Distance 2 m, slide 60 cm",
            "run distance_m=2 slide_cm=60 closure_mm=0.0 legs=6 stopped=no",
        ]
        for n in range(1, 7):
            lines.append(
                f"leg n={n} way={'out' if n % 2 else 'back'} void=no lost=0 gap_ms=1 "
                "travel_mm=600.0 sideways_mm=5.0 heading_deg=0.0 rest_mm=0.0/0.0"
            )
            for band in tr.BANDS:
                lines.append(
                    f"depth n={n} band={band} images=1 few=0 axial_m=2.000 "
                    "iqr_mm=0.0 plane_m=2.000 wide=1 residual_mm=0.0 angle_deg=0.0 "
                    "spread_mm=151.0 points=716"
                )
        lines.extend(
            f"images kind={kind} new=6 used=6 edge=0 old=0 missing=0 invalid=0 "
            "unpaired=0 same=0 lag_ms=40/40/40"
            for kind in tr.KINDS
        )
        result = tr.analyze(tr.parse_report("\n".join(lines)), self.bounds)
        self.assertEqual(len(result["report"]["legs"]), 6)
        self.assertTrue(all(b["result"] == "insufficient" for b in result["bands"].values()))
        stopped = [
            "Taped depth, test",
            "Distance 3 m, slide 20 cm",
            "Stopped early",
            "run distance_m=3 slide_cm=20 closure_mm=- legs=0 stopped=yes",
        ]
        stopped.extend(
            f"images kind={kind} new=0 used=0 edge=0 old=0 missing=0 invalid=0 "
            "unpaired=0 same=0 lag_ms=-/-/-"
            for kind in tr.KINDS
        )
        result = tr.analyze(tr.parse_report("\n".join(stopped)))
        self.assertFalse(result["legs"])

    def test_no_depth_samples_keep_missing_not_zero(self):
        text = fixture().replace(
            "images=5 few=1 axial_m=2.000 iqr_mm=10.0 plane_m=2.000 "
            "wide=5 residual_mm=1.0 angle_deg=1.0 spread_mm=35.0 points=50",
            "images=0 few=6 axial_m=- iqr_mm=- plane_m=- wide=0 "
            "residual_mm=- angle_deg=- spread_mm=- points=-",
        )
        result = tr.analyze(tr.parse_report(text), self.bounds)
        self.assertIsNone(result["report"]["legs"][0]["depth"]["raw_all"]["axial_m"])
        self.assertTrue(all(r["result"] == "insufficient" for r in result["legs"]))

    def test_exact_report_and_separate_bands(self):
        parsed = tr.parse_report(fixture())
        self.assertEqual(len(parsed["legs"]), 6)
        result = tr.analyze(parsed, self.bounds)
        self.assertEqual(len(result["legs"]), 24)
        self.assertEqual(result["bands"]["raw_all"]["eligible_legs"], {"out": 3, "back": 3})
        self.assertEqual(result["bands"]["raw_192"]["result"], "constant_compatible")
        self.assertEqual(result["bands"]["smooth"]["result"], "constant_compatible")
        first = result["legs"][0]
        self.assertEqual(first["tolerance_3pct"], "within")
        self.assertLess(first["relative_depth_path_error"][0], 0)
        self.assertGreater(first["relative_depth_path_error"][1], 0)

    def test_void_and_stopped_are_not_success(self):
        result = tr.analyze(tr.parse_report(fixture(4, void=(1,))), self.bounds)
        self.assertEqual(result["legs"][0]["reason"], "void leg")
        self.assertEqual(result["bands"]["raw_all"]["result"], "insufficient")
        self.assertEqual(result["bands"]["raw_all"]["eligible_legs"], {"out": 1, "back": 2})

    def test_missing_physical_bounds_never_yield_verdict(self):
        result = tr.analyze(tr.parse_report(fixture()))
        self.assertTrue(all(row["result"] == "insufficient" for row in result["legs"]))
        self.assertTrue(all(b["result"] == "insufficient" for b in result["bands"].values()))

    def test_insufficient_raw_samples_never_borrow_smooth(self):
        s = fixture().replace("band=raw_192 images=5 few=1", "band=raw_192 images=4 few=2")
        # Clear fits cannot exceed measured images.
        lines = [
            line.replace("wide=5", "wide=4") if "band=raw_192" in line else line
            for line in s.splitlines()
        ]
        parsed = tr.parse_report("\n".join(lines))
        result = tr.analyze(parsed, self.bounds)
        self.assertEqual(result["bands"]["raw_192"]["result"], "insufficient")
        self.assertEqual(result["bands"]["raw_all"]["result"], "constant_compatible")

    def test_geometry_endpoint_and_guide_uncertainty(self):
        ref = tr.PhysicalBounds(1.99, 2.01, 0.01, 0.003, 0, 1, 0.01).axial()
        self.assertAlmostEqual(ref[0], 1.977)
        self.assertAlmostEqual(ref[1], 2.023)

    def test_rounding_keeps_borderline_classification_inconclusive(self):
        text = (
            fixture()
            .replace("axial_m=2.000", "axial_m=2.060")
            .replace("plane_m=2.000", "plane_m=2.060")
        )
        exact = tr.PhysicalBounds(2, 2, 0, 0, 0, 1, 0)
        result = tr.analyze(tr.parse_report(text), exact)
        self.assertEqual(result["legs"][0]["tolerance_3pct"], "inconclusive")

    def test_gap_rounding_and_shared_endpoint(self):
        lost = fixture(void=(1,)).replace("void=yes lost=1 gap_ms=33", "void=yes lost=0 gap_ms=200")
        self.assertTrue(tr.parse_report(lost)["legs"][0]["void"])
        with self.assertRaises(ValueError):
            tr.parse_report(fixture().replace("gap_ms=33", "gap_ms=201", 1))
        with self.assertRaises(ValueError):
            tr.parse_report(fixture().replace("rest_mm=1.0/1.0", "rest_mm=1.0/2.0", 1))

    def test_unpaired_confidence_makes_all_raw_exploratory(self):
        text = fixture().replace("unpaired=0", "unpaired=1", 1)
        result = tr.analyze(tr.parse_report(text), self.bounds)
        for band in tr.BANDS[:3]:
            self.assertEqual(result["bands"][band]["result"], "insufficient")
        self.assertEqual(result["legs"][0]["result"], "exploratory")
        self.assertEqual(result["bands"]["smooth"]["result"], "constant_compatible")

    def test_plane_disagreement_preserves_axial_bounds_but_not_vote(self):
        result = tr.analyze(
            tr.parse_report(fixture().replace("plane_m=2.000", "plane_m=2.500")),
            self.bounds,
        )
        self.assertEqual(result["legs"][0]["result"], "exploratory")
        self.assertEqual(result["legs"][0]["plane_consistency"], "disjoint")
        self.assertIn("relative_depth_path_error", result["legs"][0])
        self.assertEqual(result["bands"]["raw_all"]["result"], "insufficient")

    def test_malformed_reports_refused(self):
        good = fixture()
        for old, new in (
            ("legs=6", "legs=6 legs=6"),
            ("Distance 2 m", "Distance 1 m"),
            ("unpaired=0", "unpaired=999"),
            ("invalid=0 unpaired=0", "invalid=10 unpaired=37"),
            ("same=0", "same=1"),
            ("stopped=no", "stopped=yes"),
            ("leg n=1 way=out", "leg n=1 way=back"),
            ("void=no lost=0", "void=no lost=1"),
            ("axial_m=2.000", "axial_m=NaN"),
            ("travel_mm=1000.0", "travel_mm=-1"),
            ("band=raw_192 images=5 few=1", "band=raw_192 images=5 few=2"),
            ("images=5 few=1", "images=0 few=6"),
            ("plane_m=2.000", "plane_m=-"),
            ("new=38 used=36", "new=38 used=37"),
            ("lag_ms=10/20/30", "lag_ms=-5/20/30"),
        ):
            with self.subTest(old=old, new=new), self.assertRaises(ValueError):
                tr.parse_report(good.replace(old, new, 1))
        with self.assertRaises(ValueError):
            tr.parse_report("\n".join(good.splitlines()[:-1]))
        with self.assertRaises(ValueError):
            tr.parse_report(good + "\nextra")
