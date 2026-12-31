"""`ls`: the folder listing behind the phone's folder picker and file browser.

    python3 -m unittest tools/helper_tests/test_ls.py
"""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
from fake_home import FakeHome  # noqa


class LsTest(unittest.TestCase):
    def setUp(self):
        self.home = FakeHome()
        self.dir = self.home.path("proj")
        os.makedirs(os.path.join(self.dir, "src"))
        for name, body in ((".env", "A=1"), ("a.txt", "hello")):
            with open(os.path.join(self.dir, name), "w") as f:
                f.write(body)

    def tearDown(self):
        self.home.close()

    def ls(self, *args):
        rc, out, err = self.home.run("ls", self.dir, *args)
        self.assertEqual(rc, 0, err)
        return out, dict((e["name"], e) for e in out["entries"])

    def test_hidden_entries_only_with_all(self):
        self.assertEqual(sorted(self.ls()[1]), ["a.txt", "src"])
        self.assertEqual(sorted(self.ls("--all")[1]), [".env", "a.txt", "src"])

    def test_sizes_and_special_files(self):
        os.mkfifo(os.path.join(self.dir, "pipe"))
        es = self.ls()[1]
        self.assertEqual((es["a.txt"]["size"], es["a.txt"]["isSpecial"]), (5, False))
        self.assertTrue(es["src"]["isDir"] and not es["src"]["isSpecial"])
        self.assertTrue(es["pipe"]["isSpecial"])

    def test_a_cut_listing_says_how_many_there_are(self):
        for i in range(1005):
            open(os.path.join(self.dir, "f%04d" % i), "w").close()
        out = self.ls()[0]
        self.assertEqual((len(out["entries"]), out["total"]), (1000, 1007))


if __name__ == "__main__":
    unittest.main()
