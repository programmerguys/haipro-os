import unittest

from os_design import SURFACES, design_for


class DesignRouting(unittest.TestCase):
    def test_destinations_do_not_inherit_each_others_layout(self):
        for surface, name in SURFACES.items():
            rules = design_for(surface)
            self.assertIn("## Common", rules)
            if surface in ("feed", "panel"):
                continue
            self.assertIn("## " + name + "\n", rules)
            for other in set(SURFACES.values()) - {name}:
                self.assertNotIn("## " + other + "\n", rules)
            self.assertNotIn("LiveKit · React Native", rules)

    def test_only_load_kit_when_present_and_never_guess_surface(self):
        self.assertIn("LiveKit · React Native", design_for("home", library=True))
        with self.assertRaises(ValueError):
            design_for("flight")

    def test_home_is_not_specific_to_the_journey_demo(self):
        for token in ("org.haipro.liveos.journey", "演示行程", "出发清单", "杭州", "航站楼", "云旅"):
            self.assertNotIn(token, design_for("home"))
