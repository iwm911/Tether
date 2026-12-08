"""Accounts: the helper keeps a copy of every Claude login it sees on a machine and switches Claude Code between
them by putting one back; `account-login` drives `claude auth login` (a fake one here) from the phone.

    python3 -m unittest tools/helper_tests/test_accounts.py
"""

import json
import os
import stat
import sys
import time
import unittest

sys.path.insert(0, os.path.dirname(__file__))
from fake_home import FakeHome  # noqa

DAY = 86400 * 1000

# A stand-in `claude auth login`: prints the sign-in URL and the paste prompt, reads the code, and on "good-code-123"
# signs in as account C (writes its credentials and profile like Claude Code does); any other code fails.
FAKE_CLAUDE = r'''#!%(python)s
import json, os, sys, time
if sys.argv[1:] == ["--version"]:
    print("2.1.339 (Claude Code)")
    sys.exit(0)
home = os.environ["HOME"]
with open(os.path.join(home, "login-argv.json"), "w") as f:
    json.dump({"argv": sys.argv[1:], "browser": os.environ.get("BROWSER"), "display": os.environ.get("DISPLAY")}, f)
sys.stdout.write("Opening browser to sign in…\r\nIf the browser didn't open, visit:\r\n"
                 "\x1b]8;;https://claude.ai/oauth/authorize?z-abc\x07\x1b[94mhttps://claude.ai/oauth/authorize?z-abc"
                 "\x1b[39m\x1b]8;;\x07\r\nPaste code here if prompted > ")
sys.stdout.flush()
code = sys.stdin.readline().strip()
if code != "good-code-123":
    sys.stdout.write("\r\nLogin failed: Invalid code\r\n")
    sys.exit(1)
creds = {"claudeAiOauth": {"accessToken": "at-C", "refreshToken": "rt-C", "expiresAt": 1,
                           "refreshTokenExpiresAt": int(time.time() * 1000) + 30 * 86400000,
                           "subscriptionType": "pro", "accountUuid": "acct-C", "organizationUuid": "org-C"}}
with open(os.path.join(home, ".claude", ".credentials.json"), "w") as f:
    json.dump(creds, f)
p = os.path.join(home, ".claude.json")
data = json.load(open(p)) if os.path.exists(p) else {}
data["oauthAccount"] = {"accountUuid": "acct-C", "organizationUuid": "org-C", "emailAddress": "c@example.com",
                        "displayName": "Cee", "organizationName": "C org", "organizationType": "claude_pro"}
json.dump(data, open(p, "w"))
sys.stdout.write("\r\nLogin successful.\r\n")
'''


def creds(name, refresh_left=30 * DAY, uuid=True):
    o = {"accessToken": "at-" + name, "refreshToken": "rt-" + name, "expiresAt": 1,
         "refreshTokenExpiresAt": int(time.time() * 1000) + refresh_left, "subscriptionType": "max"}
    if uuid:
        o.update({"accountUuid": "acct-" + name, "organizationUuid": "org-" + name})
    return {"claudeAiOauth": o}


def profile(name):
    return {"accountUuid": "acct-" + name, "organizationUuid": "org-" + name, "emailAddress": name.lower() + "@example.com",
            "displayName": name, "organizationName": name + " org", "organizationType": "claude_max",
            "billingType": "stripe_subscription"}


class AccountsTest(unittest.TestCase):
    def setUp(self):
        self.home = FakeHome()
        self.cred_path = self.home.path(".claude", ".credentials.json")
        self.cj = self.home.path(".claude.json")
        with open(self.cj, "w") as f:
            json.dump({"numStartups": 7, "projects": {"/x": {"hasTrustDialogAccepted": True}}}, f)
        bindir = self.home.path("bin")
        os.makedirs(bindir)
        self.claude = os.path.join(bindir, "claude")
        with open(self.claude, "w") as f:
            f.write(FAKE_CLAUDE % {"python": sys.executable})
        os.chmod(self.claude, 0o755)

    def tearDown(self):
        self.home.run("account-login-cancel")
        self.home.close()

    def login_as(self, name, **kw):
        """What `claude /login` leaves behind: that account's tokens and profile."""
        with open(self.cred_path, "w") as f:
            json.dump(creds(name, **kw), f)
        os.chmod(self.cred_path, 0o600)
        self.set_profile(profile(name))

    def set_profile(self, p):
        with open(self.cj) as f:
            data = json.load(f)
        data["oauthAccount"] = p
        with open(self.cj, "w") as f:
            json.dump(data, f)

    def live(self):
        with open(self.cred_path) as f:
            c = json.load(f)
        with open(self.cj) as f:
            return c, json.load(f)

    def ok(self, *args, stdin=None):
        rc, out, err = self.home.run(*args, "--claude", self.claude, stdin=stdin)
        self.assertEqual(0, rc, (out, err))
        return out

    def by_email(self, out):
        return dict((a["email"], a) for a in out["accounts"])

    def test_no_login_lists_nothing(self):
        out = self.ok("accounts")
        self.assertEqual([], out["accounts"])
        self.assertIsNone(out["current"])
        self.assertTrue(out["supported"])

    def test_remembers_each_login_it_sees_and_switches_back_without_signing_in(self):
        self.login_as("A")
        out = self.ok("accounts")
        self.assertEqual(["a@example.com"], [a["email"] for a in out["accounts"]])
        a = out["accounts"][0]
        self.assertTrue(a["current"])
        self.assertEqual("Claude Max", a["plan"])
        self.assertEqual("A org", a["org"])
        self.login_as("B")  # the user ran /login on the machine
        out = self.ok("accounts")
        accts = self.by_email(out)
        self.assertEqual({"a@example.com", "b@example.com"}, set(accts))
        self.assertTrue(accts["b@example.com"]["current"])
        self.assertEqual("b@example.com", out["accounts"][0]["email"])  # current first

        out = self.ok("account-use", accts["a@example.com"]["id"])
        self.assertTrue(self.by_email(out)["a@example.com"]["current"])
        c, data = self.live()
        self.assertEqual("rt-A", c["claudeAiOauth"]["refreshToken"])
        self.assertEqual("a@example.com", data["oauthAccount"]["emailAddress"])
        self.assertEqual(7, data["numStartups"])  # the rest of ~/.claude.json is untouched
        self.assertIn("/x", data["projects"])
        self.assertEqual(0o600, stat.S_IMODE(os.stat(self.cred_path).st_mode))
        self.assertEqual(0o600, stat.S_IMODE(os.stat(self.home.path(".tether", "accounts.json")).st_mode))

        out = self.ok("account-use", accts["b@example.com"]["id"])
        c, data = self.live()
        self.assertEqual("rt-B", c["claudeAiOauth"]["refreshToken"])
        self.assertEqual("b@example.com", data["oauthAccount"]["emailAddress"])

    def test_switching_away_keeps_the_freshest_tokens(self):
        self.login_as("A")
        a = self.ok("accounts")["accounts"][0]["id"]
        self.login_as("B")
        b = [x for x in self.ok("accounts")["accounts"] if x["current"]][0]["id"]
        # Claude Code refreshed B's tokens since Tether last looked.
        c = creds("B")
        c["claudeAiOauth"]["refreshToken"] = "rt-B2"
        with open(self.cred_path, "w") as f:
            json.dump(c, f)
        self.ok("account-use", a)
        self.ok("account-use", b)
        self.assertEqual("rt-B2", self.live()[0]["claudeAiOauth"]["refreshToken"])

    def test_identity_comes_from_the_tokens_not_a_stale_profile(self):
        self.login_as("A")
        self.ok("accounts")
        # New tokens for B while ~/.claude.json still describes A: must not overwrite A's saved login.
        with open(self.cred_path, "w") as f:
            json.dump(creds("B"), f)
        out = self.ok("accounts")
        self.assertEqual(2, len(out["accounts"]))
        a = [x for x in out["accounts"] if x["email"] == "a@example.com"][0]
        self.ok("account-use", a["id"])
        self.assertEqual("rt-A", self.live()[0]["claudeAiOauth"]["refreshToken"])

    def test_older_tokens_without_an_account_id_use_the_profile(self):
        self.login_as("A", uuid=False)
        out = self.ok("accounts")
        self.assertEqual("a@example.com", out["accounts"][0]["email"])

    def test_an_expired_sign_in_is_flagged_and_refused(self):
        self.login_as("A", refresh_left=-DAY)
        a = self.ok("accounts")["accounts"][0]
        self.assertFalse(a.get("expired"))  # the current one is Claude Code's to renew
        self.login_as("B")
        out = self.ok("accounts")
        self.assertTrue(self.by_email(out)["a@example.com"]["expired"])
        rc, err, _ = self.home.run("account-use", a["id"])
        self.assertEqual(1, rc)
        self.assertEqual("EEXPIRED", err["code"])
        self.assertEqual("rt-B", self.live()[0]["claudeAiOauth"]["refreshToken"])

    def test_forget(self):
        self.login_as("A")
        a = self.ok("accounts")["accounts"][0]["id"]
        rc, err, _ = self.home.run("account-forget", a)
        self.assertEqual(1, rc)  # not the one in use
        self.login_as("B")
        self.ok("accounts")
        out = self.ok("account-forget", a)
        self.assertEqual(["b@example.com"], [x["email"] for x in out["accounts"]])
        rc, err, _ = self.home.run("account-use", a)
        self.assertEqual("ENOACCOUNT", err["code"])

    def test_bad_ids_are_refused(self):
        rc, err, _ = self.home.run("account-use", "../../etc")
        self.assertEqual(1, rc)
        self.assertEqual("EINVAL", err["code"])

    def test_env_token_means_no_switching(self):
        self.login_as("A")
        self.home.extra_env["CLAUDE_CODE_OAUTH_TOKEN"] = "x"
        out = self.ok("accounts")
        self.assertFalse(out["supported"])
        self.assertIn("CLAUDE_CODE_OAUTH_TOKEN", out["reason"])

    def test_probe_saves_the_live_login(self):
        self.login_as("A")
        self.ok("probe")
        with open(self.home.path(".tether", "accounts.json")) as f:
            saved = json.load(f)
        self.assertEqual(1, len(saved["accounts"]))

    def test_add_account_from_the_phone(self):
        self.login_as("A")
        out = self.ok("account-login", stdin=json.dumps({"email": "c@example.com"}))
        self.assertEqual("https://claude.ai/oauth/authorize?z-abc", out["url"])
        with open(self.home.path("login-argv.json")) as f:
            started = json.load(f)
        self.assertEqual(["auth", "login", "--claudeai", "--email", "c@example.com"], started["argv"])
        self.assertIsNone(started["display"])  # no browser on the machine
        self.assertEqual(out["url"], self.ok("accounts")["login"]["url"])
        out = self.ok("account-login-code", stdin=json.dumps({"code": "good-code-123"}))
        accts = self.by_email(out)
        self.assertEqual({"a@example.com", "c@example.com"}, set(accts))
        self.assertTrue(accts["c@example.com"]["current"])
        self.assertEqual(accts["c@example.com"]["id"], out["added"])
        self.assertNotIn("login", out)
        # and back to A with no sign-in
        self.ok("account-use", accts["a@example.com"]["id"])
        self.assertEqual("rt-A", self.live()[0]["claudeAiOauth"]["refreshToken"])

    def test_a_wrong_code_fails_and_keeps_the_old_login(self):
        self.login_as("A")
        self.ok("account-login")
        rc, err, _ = self.home.run("account-login-code", "--claude", self.claude, stdin=json.dumps({"code": "wrong-code-999"}))
        self.assertEqual(1, rc)
        self.assertEqual("ELOGIN", err["code"])
        self.assertIn("Invalid code", err["error"])
        self.assertEqual("rt-A", self.live()[0]["claudeAiOauth"]["refreshToken"])
        rc, err, _ = self.home.run("account-login-code", stdin=json.dumps({"code": "good-code-123"}))
        self.assertEqual("ESTALE", err["code"])

    def test_cancel(self):
        self.login_as("A")
        self.ok("account-login")
        self.ok("account-login-cancel")
        rc, err, _ = self.home.run("account-login-code", stdin=json.dumps({"code": "good-code-123"}))
        self.assertEqual("ESTALE", err["code"])
        self.assertNotIn("login", self.ok("accounts"))


if __name__ == "__main__":
    unittest.main()
