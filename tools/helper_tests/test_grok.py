"""Grok Build sessions: the helper reads them from ~/.grok and talks to Grok's leader over ACP. A fake `grok` relays
to a fake leader in this process; its messages are shaped like ones recorded from Grok 1.0.112.
Run: python3 -m unittest discover -s tools/helper_tests"""

import io
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from contextlib import redirect_stdout
from urllib.parse import quote

sys.path.insert(0, os.path.dirname(__file__))
from helper_loader import HELPER_PATH, load_helper_at  # noqa

SID = "01a26e73-e121-71b0-89dd-8eab82b02621"
SID2 = "01a26e33-7089-7d53-a216-4b0079a4c603"
NEW = "01a26fff-0000-7000-8000-000000000001"

FAKE_GROK = r'''#!%s
import os, socket, sys, threading
home = %r
with open(os.path.join(home, "grok_calls"), "a") as f:
    f.write(" ".join(sys.argv[1:]) + "\n")
if sys.argv[1:] == ["--version"]:
    print("grok 1.0.112 (abcdef)")
    sys.exit(0)
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
s.connect(os.path.join(home, ".grok", "leader.sock" if "--leader" in sys.argv else "private.sock"))
def up():
    for l in sys.stdin.buffer:
        s.sendall(l)
    s.shutdown(socket.SHUT_WR)
threading.Thread(target=up, daemon=True).start()
while True:
    d = s.recv(65536)
    if not d:
        break
    sys.stdout.buffer.write(d)
    sys.stdout.buffer.flush()
'''


def permission(sid, tool_id="call-1", command="echo hi"):
    return {"id": 900, "method": "session/request_permission", "params": {
        "sessionId": sid,
        "toolCall": {"toolCallId": tool_id, "kind": "execute", "title": "Execute `%s`" % command,
                     "rawInput": {"variant": "Bash", "command": command, "description": "Say hi"},
                     "_meta": {"x.ai/tool": {"name": "run_terminal_command"}}},
        "options": [{"optionId": "always-allow", "name": "Yes, and don't ask again for bash commands",
                     "kind": "allow_always"},
                    {"optionId": "allow-once", "name": "Yes, proceed", "kind": "allow_once"},
                    {"optionId": "reject-once", "name": "No, reject", "kind": "reject_once"}]}}


def question(sid):
    return {"id": 901, "method": "_x.ai/ask_user_question", "params": {"sessionId": sid, "toolCallId": "call-q", "questions": [
        {"question": "Which color?", "options": [{"label": "Red", "description": "r"}, {"label": "Blue", "description": "b"}],
         "multiSelect": False},
        {"question": "Toppings?", "options": [{"label": "Ham"}, {"label": "Olives"}], "multiSelect": True}]}}


def plan(sid):
    return {"id": 902, "method": "_x.ai/exit_plan_mode",
            "params": {"sessionId": sid, "toolCallId": "call-p", "planContent": "# Plan\nAdd a README"}}


class FakeLeader(object):
    """What Grok's leader does as far as Tether sees it: holds sessions, repeats open requests to whoever joins."""

    def __init__(self, path):
        self.resident = {}  # sid -> roster entry
        self.open = {}      # sid -> request
        self.got = []       # every message from a client, in order
        self.silent = False
        self.refuse_prompt = None
        self.refuse_resume = set()
        self.on_new = None
        self.conns = []
        self.lock = threading.Lock()
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.bind(path)
        self.sock.listen(8)
        self.path = path
        threading.Thread(target=self.serve, daemon=True).start()

    def serve(self):
        while True:
            try:
                c, _ = self.sock.accept()
            except OSError:
                return
            threading.Thread(target=self.client, args=(c,), daemon=True).start()

    def send(self, c, obj):
        try:
            with self.lock:
                c.sendall((json.dumps(dict(obj, jsonrpc="2.0")) + "\n").encode())
        except OSError:
            pass

    def broadcast(self, obj):
        for c in list(self.conns):
            self.send(c, obj)

    def client(self, c):
        self.conns.append(c)
        with c, c.makefile("rb") as f:
            for raw in f:
                o = json.loads(raw)
                self.got.append(o)
                if not self.silent:
                    self.handle(c, o)
        self.conns.remove(c)

    def handle(self, c, o):
        m, p = o.get("method"), o.get("params") or {}
        sid = p.get("sessionId")
        ok = lambda r: self.send(c, {"id": o["id"], "result": r})  # noqa
        if m is None:  # an answer to an open request
            for s, req in list(self.open.items()):
                if req["id"] == o["id"]:
                    del self.open[s]
                    key = req["params"].get("toolCallId") or req["params"]["toolCall"]["toolCallId"]
                    self.broadcast({"method": "_x.ai/session_notification", "params": {
                        "sessionId": s, "update": {"sessionUpdate": "interaction_resolved", "tool_call_id": key}}})
        elif m == "initialize":
            ok({"protocolVersion": 1, "_meta": {"agentVersion": "1.0.112", "modelState": {
                "currentModelId": "grok-4.7", "availableModels": [
                    {"modelId": "grok-4.6", "name": "Grok 4.6"},
                    {"modelId": "grok-4.7", "name": "Grok 4.7", "description": "Frontier"}]}}})
        elif m == "_x.ai/sessions/list":
            ok({"result": {"sessions": [dict({"sessionId": s, "resident": True}, **e) for s, e in self.resident.items()]}})
        elif m == "_x.ai/commands/list":
            ok({"commands": [{"name": "compact", "description": "Compress", "input": {"hint": "what"}}]})
        elif m == "session/new":
            self.resident[NEW] = {}
            if self.on_new:
                self.on_new(NEW)
            ok({"sessionId": NEW})
        elif m == "session/resume" and sid in self.refuse_resume:
            self.send(c, {"id": o["id"], "error": {"code": -32603, "message": "Internal error"}})
        elif m == "session/resume":
            self.resident.setdefault(sid, {})
            ok({})
            if sid in self.open:
                self.send(c, self.open[sid])
        elif m == "session/prompt":
            if self.refuse_prompt:
                self.send(c, {"id": o["id"], "error": {"code": -32000, "message": "Authentication required"}})
            else:
                self.send(c, {"method": "_x.ai/queue/changed", "params": {"sessionId": sid, "entries": [],
                                                                         "runningPromptId": "p1"}})
        elif "id" in o:
            ok({})

    def methods(self):
        return [o.get("method") for o in self.got]

    def sent(self, method):
        return [o["params"] for o in self.got if o.get("method") == method]

    def answers(self):
        return [o["result"] for o in self.got if "method" not in o]

    def close(self):
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()
        os.unlink(self.path)


class GrokTest(unittest.TestCase):
    def setUp(self):
        self.home = os.path.realpath(tempfile.mkdtemp())
        self.cwd = os.path.join(self.home, "work")
        os.makedirs(self.cwd)
        os.makedirs(os.path.join(self.home, "bin"))
        self.grok = os.path.join(self.home, ".grok")
        os.makedirs(self.grok)
        exe = os.path.join(self.home, "bin", "grok")
        with open(exe, "w") as f:
            f.write(FAKE_GROK % (sys.executable, self.home))
        os.chmod(exe, 0o755)
        self.env = {k: os.environ.get(k) for k in ("PATH", "GROK_HOME", "GROK_LEADER_SOCKET")}
        os.environ["PATH"] = os.path.join(self.home, "bin") + ":/usr/bin:/bin"
        os.environ.pop("GROK_HOME", None)
        os.environ.pop("GROK_LEADER_SOCKET", None)
        self.h = load_helper_at(self.home)
        self.leader = None
        self.files = {}

    def tearDown(self):
        if self.leader:
            self.leader.close()
        for k, v in self.env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        shutil.rmtree(self.home, ignore_errors=True)

    def start_leader(self, *resident):
        self.leader = FakeLeader(os.path.join(self.grok, "leader.sock"))
        os.utime(self.leader.path, (1, 1))  # it was there before the sessions
        for sid in resident:
            self.leader.resident[sid] = {}
        return self.leader

    def session(self, sid=SID, events=(), title="Say hi", cwd=None, **summary):
        d = os.path.join(self.grok, "sessions", quote(cwd or self.cwd, safe=""), sid)
        os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, "summary.json"), "w") as f:
            json.dump(dict({"info": {"id": sid, "cwd": cwd or self.cwd}, "generated_title": title,
                            "created_at": "2026-12-13T08:10:17.765545728Z", "last_active_at": "2026-12-13T08:11:30.938814043Z",
                            "current_model_id": "grok-4.7", "last_turn_summary": "Said hi", "head_branch": "main"}, **summary), f)
        self.files[sid] = d
        self.events(sid, *(events or [self.started(), {"type": "turn_ended", "outcome": "completed"}]))
        return d

    def started(self, yolo=False):
        return {"type": "turn_started", "ts": "2026-12-13T08:10:17.870Z", "yolo_mode": yolo}

    def events(self, sid, *evs):
        with open(os.path.join(self.files[sid], "events.jsonl"), "a") as f:
            for e in evs:
                f.write(json.dumps(e) + "\n")

    def updates(self, sid, *ups):
        with open(os.path.join(self.files[sid], "updates.jsonl"), "a") as f:
            for u in ups:
                f.write(json.dumps({"timestamp": 1797149486, "method": "session/update",
                                    "params": {"sessionId": sid, "update": u}}) + "\n")

    WAITING = {"type": "phase_changed", "phase": "permission_prompt"}

    def run_main(self, argv, stdin=None):
        out = io.StringIO()
        saved = sys.stdin
        sys.stdin = io.StringIO(json.dumps(stdin) if stdin is not None else "")
        try:
            with redirect_stdout(out):
                self.h.main(argv)
        finally:
            sys.stdin = saved
        return [json.loads(l) for l in out.getvalue().splitlines() if l.strip()]

    def refused(self, argv, stdin=None):
        """The error code a command ends with."""
        try:
            out = self.run_main(argv, stdin)
        except SystemExit:
            self.fail("exited without a reply")
        except self.h.HelperError as e:
            return getattr(e, "code", None)
        return out[-1].get("code") or out[-1]

    def grok_calls(self):
        try:
            with open(os.path.join(self.home, "grok_calls")) as f:
                return f.read().splitlines()
        except OSError:
            return []

    def mode_calls(self):
        return [(p["yolo_mode"], p["auto_mode"]) for p in self.leader.sent("_x.ai/yolo_mode_changed")]

    # ── listing ──

    def test_lists_sessions_from_disk_without_running_grok(self):
        self.session()
        s, = self.h.gk_sessions()
        self.assertEqual((s["sessionId"], s["backend"], s["state"], s["name"], s["cwd"], s["model"], s["heldBy"]),
                         (SID, "grok", "idle", "Say hi", self.cwd, "grok-4.7", "daemon"))
        self.assertEqual((s["gitBranch"], s["lastText"], s["updatedAt"]), ("main", "Said hi", 1797149490938))
        self.assertEqual(self.grok_calls(), [])

    def test_a_folder_filter_and_empty_sessions(self):
        self.session()
        self.session(SID2, cwd="/elsewhere")
        self.assertEqual([s["sessionId"] for s in self.h.gk_sessions(self.cwd)], [SID])
        os.unlink(os.path.join(self.files[SID2], "events.jsonl"))  # opened, never written to
        self.assertEqual([s["sessionId"] for s in self.h.gk_sessions()], [SID])

    def test_an_open_turn_is_asked_about(self):
        self.session(events=[self.started(), self.WAITING])
        self.session(SID2, events=[self.started()])
        leader = self.start_leader(SID, SID2)
        leader.open[SID] = permission(SID)
        by = {s["sessionId"]: s for s in self.h.gk_sessions()}
        self.assertEqual(by[SID2]["state"], "working")
        self.assertEqual(by[SID]["state"], "needs_you")
        p = by[SID]["pending"]
        self.assertEqual((p["kind"], p["toolName"], p["toolUseId"]), ("permission", "Bash", "call-1"))
        self.assertEqual(json.loads(p["inputJson"])["command"], "echo hi")
        self.assertEqual((p["summary"], p["alwaysLabel"]), ("echo hi", "Always allow bash commands"))

    def test_a_turn_whose_process_is_gone_is_not_working(self):
        self.session(events=[self.started()])
        self.assertEqual(self.h.gk_sessions()[0]["state"], "idle")  # no leader at all
        self.assertEqual(self.grok_calls(), [])
        self.start_leader()  # one that doesn't have it
        self.assertEqual(self.h.gk_sessions()[0]["state"], "idle")

    def test_a_turn_longer_than_the_tail_still_counts_as_running(self):
        self.session(events=[self.started()] + [{"type": "phase_changed", "phase": "streaming_text"}] * 5000)
        self.assertTrue(self.h.gk_turn(self.files[SID])["running"])

    def test_a_broken_grok_never_breaks_the_list(self):
        self.session(events=[self.started(), self.WAITING])
        self.start_leader(SID).silent = True
        self.h.GK_POLL_TIMEOUT = 0.5
        self.assertEqual(self.h.gk_sessions(), [])  # it may be waiting for the user: the app keeps what it has
        self.assertEqual([s["sessionId"] for s in self.h.GkLister(0.5).sessions()], [SID])  # `watch`: what the disk says
        with open(os.path.join(self.files[SID], "summary.json"), "w") as f:
            f.write("{not json")
        self.session(SID2)
        self.assertEqual([s["sessionId"] for s in self.h.gk_sessions()], [SID2])
        self.h.GkLister.files = lambda _s: 1 / 0
        self.assertEqual(self.h.gk_sessions(), [])
        self.assertIsInstance(self.run_main(["sessions"])[0]["sessions"], list)

    def test_watch_survives_a_grok_that_dies(self):
        self.session(events=[self.started(), self.WAITING])
        self.start_leader(SID)
        with open(os.path.join(self.home, "bin", "grok"), "w") as f:
            f.write("#!/bin/sh\nread l\nexec <&-\necho '{\"id\":1,\"result\":{}}'\nsleep 1\n")  # the next write: SIGPIPE
        p = subprocess.Popen([sys.executable, HELPER_PATH, "watch"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                             env=dict(os.environ, HOME=self.home))
        try:
            self.assertIn(SID, p.stdout.readline().decode())
            time.sleep(3)
            self.assertIsNone(p.poll())
        finally:
            p.kill()
            p.wait()
            p.stdout.close()

    def test_a_slow_grok_does_not_hold_up_the_other_agents(self):
        self.session(events=[self.started(), self.WAITING])
        self.start_leader(SID).silent = True
        at = time.time()
        self.run_main(["sessions"])
        self.assertLess(time.time() - at, 3.0)
        p = subprocess.Popen([sys.executable, HELPER_PATH, "watch"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                             env=dict(os.environ, HOME=self.home))
        try:
            at = time.time()
            first = p.stdout.readline().decode()
            self.assertIn("snapshot", first)
            self.assertIn(SID, first)  # what the disk says, until Grok answers
            self.assertLess(time.time() - at, 2.0)
        finally:
            p.kill()
            p.wait()
            p.stdout.close()

    def two_waiting(self):
        self.session(events=[self.started(), self.WAITING])
        self.session(SID2, events=[self.started(), self.WAITING])
        leader = self.start_leader(SID, SID2)
        leader.open[SID] = permission(SID, "call-1")
        leader.open[SID2] = permission(SID2, "call-2")
        return leader

    def states(self, lister):
        return {s["sessionId"]: (s["state"], (s["pending"] or {}).get("toolUseId")) for s in lister.sessions()}

    def test_each_session_shows_its_own_request(self):
        leader = self.two_waiting()
        handle = leader.handle

        def noisy(c, o):  # whoever joins one session also hears the other one's request first
            if o.get("method") == "session/resume":
                sid = o["params"]["sessionId"]
                leader.send(c, leader.open[SID2 if sid == SID else SID])
            handle(c, o)
        leader.handle = noisy
        self.assertEqual(self.states(self.h.GkLister()), {SID: ("needs_you", "call-1"), SID2: ("needs_you", "call-2")})

    def test_one_session_that_cannot_be_asked_about_hides_no_other(self):
        leader = self.two_waiting()
        leader.refuse_resume.add(SID)
        leader.resident[SID] = {"activity": "needs_input"}
        self.assertEqual(self.states(self.h.GkLister()), {SID: ("needs_you", None), SID2: ("needs_you", "call-2")})

    def test_a_grok_that_stops_answering_takes_no_prompt_back(self):
        leader = self.two_waiting()
        lister = self.h.GkLister(0.5)
        waits = {SID: ("needs_you", "call-1"), SID2: ("needs_you", "call-2")}
        self.assertEqual(self.states(lister), waits)
        lister.RECHECK = 0
        leader.silent = True
        self.assertEqual(self.states(lister), waits)
        leader.silent = False
        leader.refuse_resume.add(SID)
        self.assertEqual(self.states(lister), waits)
        del leader.open[SID2]  # answered elsewhere
        self.assertEqual(self.states(lister), {SID: ("needs_you", "call-1"), SID2: ("working", None)})

    def test_a_new_turn_after_a_dead_one_is_working(self):
        self.session(events=[self.started()])
        leader = self.start_leader()
        lister = self.h.GkLister()
        follower = self.h.GkFollower(SID, self.files[SID])
        self.assertEqual(self.states(lister)[SID][0], "idle")
        with redirect_stdout(io.StringIO()):
            follower.attach()
        self.assertIsNone(follower.client)
        leader.resident[SID] = {"activity": "working"}
        self.events(SID, dict(self.started(), ts="2026-12-13T09:00:00Z"))
        self.assertEqual(self.states(lister)[SID][0], "working")
        with redirect_stdout(io.StringIO()):
            follower.attach()
        self.assertIsNotNone(follower.client)
        follower.client.close()

    def subagent(self, *events):
        """SID2 as a subagent of SID, as Grok leaves it on disk."""
        self.session(SID2, events=list(events) or [self.started(), self.WAITING], session_kind="subagent")
        d = os.path.join(self.files[SID], "subagents", SID2)
        os.makedirs(d)
        with open(os.path.join(d, "meta.json"), "w") as f:
            json.dump({"parent_session_id": SID, "child_session_id": SID2, "status": "running"}, f)

    def test_a_subagent_waiting_for_approval_is_its_sessions_wait(self):
        end = {"type": "turn_ended", "outcome": "completed"}
        for running, events in ((True, [self.started()]), (False, [self.started(), end])):  # the second: in the background
            with self.subTest(running=running):
                shutil.rmtree(os.path.join(self.grok, "sessions"), ignore_errors=True)
                self.session(events=events)
                self.subagent()
                leader = self.start_leader(SID)
                leader.resident[SID] = {"activity": "working" if running else "idle"}
                leader.open[SID] = permission(SID, "call-sub")
                lister = self.h.GkLister()
                self.assertEqual(self.states(lister), {SID: ("needs_you", "call-sub")})  # and no row of its own
                self.run_main(["answer", SID], {"toolUseId": "call-sub", "decision": "allow"})
                self.assertEqual(len(leader.answers()), 1)
                self.events(SID2, {"type": "phase_changed", "phase": "tool_execution"})
                self.assertEqual(self.states(lister), {SID: ("working" if running else "idle", None)})
                leader.close()
                self.leader = None

    def test_a_turn_older_than_the_leader_is_over_before_grok_says_so(self):
        self.session(events=[self.started()])
        self.session(SID2, events=[self.started()])
        os.utime(os.path.join(self.files[SID2], "events.jsonl"), (0, 0))
        self.start_leader(SID)
        self.assertEqual({s["sessionId"]: s["state"] for s in self.h.GkLister().sessions(ask=False)},
                         {SID: "working", SID2: "idle"})
        self.assertEqual(self.h.gk_session_now(SID2)["state"], "idle")
        self.h.GkFollower(SID2, self.files[SID2]).attach()
        self.assertEqual(self.grok_calls(), [])

    def test_follow_of_a_turn_that_ends_while_joining(self):
        self.session(events=[self.started()])
        leader = self.start_leader(SID)
        handle = leader.handle

        def ending(c, o):
            if o.get("method") == "session/resume":
                self.events(SID, {"type": "turn_ended", "outcome": "completed"})
            handle(c, o)
        leader.handle = ending
        f = self.h.GkFollower(SID, self.files[SID])
        with redirect_stdout(io.StringIO()):
            f.attach()
        self.assertIsNotNone(f.client)
        self.assertIsNone(f.status)
        f.detach()

    def test_follow_keeps_a_background_subagents_prompt_when_the_turn_ends(self):
        self.session(events=[self.started()])
        self.subagent()
        leader = self.start_leader(SID)
        leader.open[SID] = permission(SID, "call-sub")
        f = self.h.GkFollower(SID, self.files[SID])

        def pending():
            end = time.time() + 2
            while time.time() < end:
                f.attach()
                o = f.client and f.client.message(0.1)
                while o:
                    f.on_message(o)
                    o = f.client.message(0)
            f.emit_state()
            s = json.loads(f.session_json)
            return s["state"], (s["pending"] or {}).get("toolUseId")

        out = io.StringIO()
        with redirect_stdout(out):
            self.assertEqual(pending(), ("needs_you", "call-sub"))
            self.events(SID, {"type": "turn_ended", "outcome": "completed"})
            leader.broadcast({"method": "_x.ai/session_notification", "params": {
                "sessionId": SID, "update": {"sessionUpdate": "turn_completed"}}})
            self.assertEqual(pending(), ("needs_you", "call-sub"))
            self.assertIsNone(f.status)  # nothing runs: no "Working…"
            leader.open.clear()  # answered elsewhere
            leader.broadcast({"method": "_x.ai/session_notification", "params": {
                "sessionId": SID, "update": {"sessionUpdate": "interaction_resolved", "tool_call_id": "call-sub"}}})
            self.events(SID2, {"type": "turn_ended", "outcome": "completed"})
            self.assertEqual(pending(), ("idle", None))
            f.detach()

    def test_a_wait_ends_with_the_leader(self):
        self.two_waiting()
        lister = self.h.GkLister()
        self.assertEqual(self.states(lister)[SID][0], "needs_you")
        self.leader.close()
        self.leader = None
        self.assertEqual(self.states(lister), {SID: ("idle", None), SID2: ("idle", None)})

    def test_a_dead_turn_of_a_reloaded_session_is_not_working(self):
        self.session(events=[self.started()])
        self.start_leader(SID).resident[SID] = {"activity": "idle"}
        self.assertEqual(self.h.gk_sessions()[0]["state"], "idle")

    def hold_in_terminal(self, sid):
        with open(os.path.join(self.grok, "active_sessions.json"), "w") as f:
            json.dump([{"session_id": sid, "pid": os.getpid(), "cwd": self.cwd}], f)

    def test_open_in_a_terminal_is_read_only(self):
        self.session(events=[self.started()])
        self.hold_in_terminal(SID)
        leader = self.start_leader()
        s, = self.h.gk_sessions()
        self.assertEqual((s["heldBy"], s["state"]), ("terminal", "working"))
        for cmd, req in (("send", {"text": "hi"}), ("answer", {"decision": "allow"}), ("ask", {"answers": []}),
                         ("interrupt", None), ("stop", None), ("rm", None)):
            self.assertEqual(self.refused([cmd, SID], req), "EHELD", cmd)
        self.assertEqual(leader.got, [])  # loading it here too would split the conversation

    def test_a_terminal_that_is_gone_holds_nothing(self):
        self.session()
        with open(os.path.join(self.grok, "active_sessions.json"), "w") as f:
            json.dump([{"session_id": SID, "pid": 2 ** 22 + 5}], f)
        self.assertEqual(self.h.gk_sessions()[0]["heldBy"], "daemon")

    # ── the mode picked on the phone ──

    def test_new_sets_the_mode_before_the_first_message(self):
        for mode, flags in (("default", (False, False)), ("auto", (False, True)), ("bypassPermissions", (True, False)),
                            ("plan", (False, False))):
            leader = self.start_leader()
            leader.on_new = self.session
            s, = self.run_main(["new"], {"backend": "grok", "cwd": self.cwd, "prompt": "hi", "permissionMode": mode,
                                         "model": "grok-4.6"})
            self.assertEqual((s["sessionId"], s["state"], s["permissionMode"] == mode),
                             (NEW, "working", mode != "bypassPermissions"))  # the fake's turn ran without it
            self.assertEqual(leader.sent("session/new")[0]["_meta"]["yoloMode"], mode == "bypassPermissions")
            self.assertEqual(self.mode_calls(), [flags])
            m = leader.methods()
            self.assertLess(m.index("_x.ai/yolo_mode_changed"), m.index("session/prompt"))
            self.assertLess(m.index("session/set_config_option"), m.index("session/prompt"))
            self.assertEqual("session/set_mode" in m, mode == "plan")
            leader.close()
            self.leader = None

    def test_a_woken_session_gets_its_mode_back_before_the_message(self):
        self.session()
        self.h.gk_remember(self.h.GK_MODES_PATH, SID, "default")
        leader = self.start_leader()  # not resident: Grok's config would decide, and it may say always-approve
        self.run_main(["send", SID], {"text": "go on"})
        self.assertEqual(leader.sent("session/resume")[0]["_meta"], {"yoloMode": False})
        self.assertEqual(self.mode_calls(), [(False, False)])
        m = leader.methods()
        self.assertLess(m.index("_x.ai/yolo_mode_changed"), m.index("session/prompt"))

    def test_waking_a_session_the_phone_did_not_start(self):
        for yolo, flags in ((True, (True, False)), (False, (False, False)), (None, (False, False))):
            shutil.rmtree(os.path.join(self.grok, "sessions"), ignore_errors=True)
            self.session(events=[self.started(yolo), {"type": "turn_ended", "outcome": "completed"}])
            self.h._gk_turn_cache.clear()
            self.start_leader()
            self.run_main(["send", SID], {"text": "go on"})
            self.assertEqual(self.mode_calls(), [flags])
            self.leader.close()
            self.leader = None

    def test_always_approve_switched_off_in_a_terminal_stays_off(self):
        self.session(events=[self.started(True), {"type": "turn_ended"}, {"type": "yolo_toggled", "enabled": False}])
        self.h.gk_remember(self.h.GK_MODES_PATH, SID, "bypassPermissions")
        self.start_leader()
        self.run_main(["send", SID], {"text": "go on"})
        self.assertEqual(self.mode_calls(), [(False, False)])

    LONG = [{"type": "phase_changed", "phase": "streaming_text"}] * 3000  # more than one tail read

    def test_the_mode_of_a_long_finished_turn_is_found(self):
        self.session(events=[self.started(True)] + self.LONG + [{"type": "turn_ended", "outcome": "completed"}])
        t = self.h.gk_turn(self.files[SID])
        self.assertEqual((t["running"], t["yolo"], t["started"] > 0), (False, True, True))

    def test_always_approve_switched_off_before_a_long_turn_stays_off(self):
        self.session(events=[self.started(True), {"type": "turn_ended"}, {"type": "yolo_toggled", "enabled": False},
                             self.started(False)] + self.LONG + [{"type": "turn_ended", "outcome": "completed"}])
        self.h.gk_remember(self.h.GK_MODES_PATH, SID, "bypassPermissions")
        self.start_leader()
        self.run_main(["send", SID], {"text": "go on"})
        self.assertEqual(self.leader.sent("session/resume")[0]["_meta"], {"yoloMode": False})
        self.assertEqual(self.mode_calls(), [(False, False)])

    def test_the_phones_mode_wins_over_another_window(self):
        self.session()
        self.h.gk_remember(self.h.GK_MODES_PATH, SID, "default")
        leader = self.start_leader(SID)  # whose roster may not even say so
        self.run_main(["send", SID], {"text": "go on"})
        self.assertEqual(self.mode_calls(), [(False, False)])
        m = leader.methods()
        self.assertLess(m.index("_x.ai/yolo_mode_changed"), m.index("session/prompt"))

    def test_always_approve_sent_from_the_phone_is_remembered(self):
        self.session(events=[self.started(True), {"type": "turn_ended", "outcome": "completed"}])
        self.start_leader(SID)
        self.h.gk_remember(self.h.GK_MODES_PATH, SID, "default")
        for text, on in (("/always-approve on", True), ("/always-approve off", False), ("/always-approve", True),
                         ("/yolo", False)):
            with self.subTest(text=text):
                self.leader.got.clear()
                self.run_main(["send", SID], {"text": text})
                # Grok takes a bare command as "on".
                self.assertEqual(self.mode_calls()[-1], (on, False))
                self.assertEqual(self.leader.sent("session/prompt")[0]["prompt"][0]["text"],
                                 "/always-approve " + ("on" if on else "off"))
                m = self.leader.methods()
                self.assertGreater(len(m) - m[::-1].index("_x.ai/yolo_mode_changed") - 1, m.index("session/prompt"))
                self.events(SID, {"type": "yolo_toggled", "enabled": on})
                self.assertEqual(self.h.gk_mode(SID, self.files[SID]), "bypassPermissions" if on else "default")
                self.leader.got.clear()
                self.run_main(["send", SID], {"text": "go on"})
                self.assertEqual(self.mode_calls(), [(on, False)])

    def test_a_loaded_session_keeps_the_mode_it_is_in(self):
        self.session()
        leader = self.start_leader(SID)
        self.run_main(["send", SID], {"text": "go on"})
        self.assertNotIn("_meta", leader.sent("session/resume")[0])
        self.assertEqual(self.mode_calls(), [])

    # ── writes ──

    def test_send_with_an_image_and_a_model_switch(self):
        self.session()
        leader = self.start_leader(SID)
        img = os.path.join(self.home, "a b.png")
        with open(img, "wb") as f:
            f.write(b"png")
        self.assertEqual(self.run_main(["send", SID], {"text": "look", "images": [img]}), [{"ok": True, "woke": False}])
        blocks = leader.sent("session/prompt")[0]["prompt"]
        self.assertEqual(blocks[0]["text"], "look " + img.replace(" ", "\\ "))
        self.assertEqual((blocks[1]["type"], blocks[1]["mimeType"], blocks[1]["data"]), ("image", "image/png", "cG5n"))
        self.run_main(["send", SID], {"text": "/model grok-4.6"})
        self.assertEqual(leader.sent("session/set_config_option")[0]["value"], "grok-4.6")
        self.assertEqual(len(leader.sent("session/prompt")), 1)

    def test_a_refused_message_is_an_error(self):
        self.session()
        self.start_leader(SID).refuse_prompt = True
        self.assertEqual(self.refused(["send", SID], {"text": "hi"}), "EAUTH")

    def waiting(self, req):
        self.session(events=[self.started(), self.WAITING])
        self.start_leader(SID).open[SID] = req
        return self.leader

    def test_permission_answers(self):
        for decision, option in (("allow", "allow-once"), ("allow_always", "always-allow"), ("deny", "reject-once")):
            leader = self.waiting(permission(SID))
            self.run_main(["answer", SID], {"toolUseId": "call-1", "decision": decision})
            self.assertEqual(leader.answers(), [{"outcome": {"outcome": "selected", "optionId": option}}])
            leader.close()
            self.leader = None

    def test_a_denial_with_a_note_sends_the_note(self):
        leader = self.waiting(permission(SID))
        self.run_main(["answer", SID], {"toolUseId": "call-1", "decision": "deny", "message": "use ls"})
        self.assertEqual(leader.sent("session/prompt")[0]["prompt"][0]["text"], "use ls")

    def test_only_the_request_that_was_shown_is_answered(self):
        self.h.GK_POLL_TIMEOUT = 1
        leader = self.waiting(permission(SID, "call-2", "rm -rf x"))
        self.assertEqual(self.refused(["answer", SID], {"toolUseId": "call-1", "decision": "allow"}), "ESTALE")
        self.assertEqual(leader.answers(), [])

    def test_an_answer_names_its_prompt(self):
        leader = self.waiting(question(SID))
        self.assertEqual(self.refused(["ask", SID], {"answers": [{"choices": [0]}]}), "EINVAL")
        self.assertEqual(self.refused(["ask", SID], {"toolUseId": "call-old", "answers": [{"choices": [0]}]}), "ESTALE")
        self.assertEqual(leader.answers(), [])

    def test_a_late_answer_does_not_wake_a_session(self):
        self.session(events=[self.started(), self.WAITING])
        leader = self.start_leader()
        self.assertEqual(self.refused(["answer", SID], {"toolUseId": "call-1", "decision": "allow"}), "ESTALE")
        self.assertNotIn("session/resume", leader.methods())

    def test_questions(self):
        leader = self.waiting(question(SID))
        s, = [x for x in self.h.gk_sessions()]
        self.assertEqual((s["pending"]["kind"], s["waitingFor"]), ("question", "Which color?"))
        self.run_main(["ask", SID], {"toolUseId": "call-q", "answers": [{"choices": [1]}, {"choices": [0], "other": "Corn"}]})
        self.assertEqual(leader.answers(), [{"outcome": "accepted", "answers": {"Which color?": ["Blue"],
                                                                               "Toppings?": ["Ham", "Corn"]}}])

    def test_skipping_a_question(self):
        leader = self.waiting(question(SID))
        self.run_main(["answer", SID], {"toolUseId": "call-q", "decision": "deny"})
        self.assertEqual(leader.answers(), [{"outcome": "cancelled"}])

    def test_plans(self):
        self.h.gk_remember(self.h.GK_MODES_PATH, SID, "plan")
        leader = self.waiting(plan(SID))
        self.assertEqual(json.loads(self.h.gk_sessions()[0]["pending"]["inputJson"])["plan"], "# Plan\nAdd a README")
        self.run_main(["answer", SID], {"toolUseId": "call-p", "decision": "deny", "message": "shorter"})
        leader.open[SID] = plan(SID)
        self.run_main(["answer", SID], {"toolUseId": "call-p", "decision": "allow"})
        self.assertEqual(leader.answers(), [{"outcome": "cancelled", "feedback": "shorter"}, {"outcome": "approved"}])
        self.assertEqual(leader.sent("session/prompt"), [])  # the feedback goes with the answer
        self.assertEqual(self.h.gk_mode(SID, self.files[SID]), "default")

    def test_a_plan_approved_in_bypass_stays_in_bypass(self):
        self.h.gk_remember(self.h.GK_MODES_PATH, SID, "bypassPermissions")
        self.session(events=[self.started(True), self.WAITING])
        self.start_leader(SID).open[SID] = plan(SID)
        self.run_main(["answer", SID], {"toolUseId": "call-p", "decision": "allow"})
        self.assertEqual(self.h.gk_mode(SID, self.files[SID]), "bypassPermissions")

    def test_interrupt_and_stop(self):
        self.session(events=[self.started()])
        leader = self.start_leader(SID)
        handle = leader.handle

        def cancel(c, o):
            if o.get("method") == "session/cancel":
                self.events(SID, {"type": "turn_ended", "outcome": "cancelled"})
            handle(c, o)
        leader.handle = cancel
        s, = self.run_main(["interrupt", SID])
        self.assertEqual(s["state"], "idle")
        self.assertNotIn("_x.ai/session/close", leader.methods())
        self.assertEqual(self.run_main(["stop", SID]), [{"ok": True}])
        self.assertIn("_x.ai/session/close", leader.methods())

    def test_remove_hides_until_the_session_goes_on(self):
        d = self.session()
        self.updates(SID, {"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": "hi"}})
        self.assertEqual(self.run_main(["rm", SID]), [{"ok": True}])
        self.assertTrue(os.path.isfile(os.path.join(d, "updates.jsonl")))  # Grok keeps it
        self.updates(SID, {"sessionUpdate": "hook_execution"})  # what Grok writes while closing it
        self.assertEqual(self.h.gk_sessions(), [])
        self.events(SID, dict(self.started(), ts="2126-12-13T08:10:17.870Z"), *(self.LONG + [{"type": "turn_ended"}]))
        self.assertEqual([s["sessionId"] for s in self.h.gk_sessions()], [SID])
        self.assertEqual(self.grok_calls(), [])

    def test_what_grok_has_no_equivalent_for(self):
        self.session()
        for cmd in ("key", "btw", "rewind"):
            self.assertEqual(self.refused([cmd, SID], {"keys": ["esc"], "text": "x"}), "EINVAL", cmd)

    def test_models_commands_and_version(self):
        self.leader = FakeLeader(os.path.join(self.grok, "private.sock"))
        models = self.run_main(["models", "--backend", "grok"])[0]["models"]
        self.assertEqual([m["value"] for m in models], ["grok-4.7", "grok-4.6"])  # the default first
        cmds = self.run_main(["commands", "--backend", "grok", "--cwd", self.cwd])[0]["commands"]
        self.assertEqual(cmds, [{"name": "compact", "description": "Compress", "argumentHint": "what"}])
        self.assertEqual(self.h.gk_version(), "1.0.112")

    # ── the conversation ──

    TURN = [
        {"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": "Say hi"},
         "_meta": {"promptIndex": 0, "modelId": "grok-4.7"}},
        {"sessionUpdate": "agent_thought_chunk", "content": {"type": "text", "text": "Use the shell."}},
        {"sessionUpdate": "tool_call", "toolCallId": "c1", "title": "run_terminal_command",
         "rawInput": {"command": "echo hi", "description": "Say hi"}},
        {"sessionUpdate": "tool_call_update", "toolCallId": "c1", "kind": "execute", "title": "Execute `echo hi`"},
        {"sessionUpdate": "tool_call_update", "toolCallId": "c1", "status": "completed", "content": [
            {"type": "content", "content": {"type": "text", "text": "hi\n"}}],
         "rawOutput": {"type": "Bash", "exit_code": 0}},
        {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "It said hi."}},
        {"sessionUpdate": "turn_completed", "stop_reason": "end_turn"}]

    def lines(self, *ups):
        self.session()
        self.updates(SID, *ups)
        return [l for l, _o in self.h.GkReader(SID, self.files[SID]).read()]

    def blocks(self, *ups):
        out = []
        for l in self.lines(*ups):
            c = (l.get("message") or {}).get("content")
            out.append(c if isinstance(c, str) else c[0] if c else l.get("subtype"))
        return out

    def test_a_turn_as_transcript_lines(self):
        out = self.lines(*self.TURN)
        self.assertEqual([l["type"] for l in out], ["user", "assistant", "assistant", "user", "assistant"])
        self.assertEqual(out[0]["message"]["content"], "Say hi")
        self.assertEqual(out[2]["message"]["content"][0], {"type": "tool_use", "id": "c1", "name": "Bash",
                                                           "input": {"command": "echo hi", "description": "Say hi"}})
        self.assertEqual(out[3]["message"]["content"][0], {"type": "tool_result", "tool_use_id": "c1", "content": "hi\n",
                                                           "is_error": False})
        self.assertEqual(out[4]["message"]["model"], "grok-4.7")
        self.assertEqual(len(set(l["uuid"] for l in out)), 5)
        self.assertEqual(self.run_main(["transcript", SID]), out)

    def test_tools_take_claude_codes_names(self):
        def call(name, inp):
            return self.h.gk_tool(name, inp, "/w")
        self.assertEqual(call("read_file", {"target_file": "a.txt"}), ("Read", {"file_path": "/w/a.txt"}))
        self.assertEqual(call("search_replace", {"file_path": "/a", "old_string": "x", "new_string": "y"})[0], "Edit")
        self.assertEqual(call("search_replace", {"file_path": "/a", "old_string": "", "new_string": "y"}),
                         ("Write", {"file_path": "/a", "content": "y"}))
        self.assertEqual(call("list_dir", {"target_directory": "/w"}), ("LS", {"path": "/w"}))
        self.assertEqual(call("use_tool", {"tool_name": "mem__search", "tool_input": {"query": "q"}}),
                         ("mcp__mem__search", {"query": "q"}))
        self.assertEqual(call("something_new", {"a": 1}), ("something_new", {"a": 1}))

    def test_hidden_denied_interrupted_and_failed(self):
        b = self.blocks(
            {"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": "<system-reminder>x"},
             "_meta": {"hideFromScrollback": True}},
            {"sessionUpdate": "tool_call_update", "toolCallId": "c1", "status": "failed", "content": [
                {"type": "content", "content": {"type": "text", "text": "User rejected the execution for tool `x`"}}]},
            {"sessionUpdate": "turn_completed", "stop_reason": "cancelled"},
            {"sessionUpdate": "turn_completed", "stop_reason": "interrupted", "agent_result": "Grok stopped early"},
            {"sessionUpdate": "auto_compact_completed"})
        self.assertTrue(b[0]["content"].startswith("The user doesn't want to proceed"))
        self.assertTrue(b[0]["is_error"])
        self.assertEqual(b[1], "[Request interrupted by user]")
        self.assertEqual(b[2]["text"], "Grok stopped early")
        self.assertEqual(b[3], "compact_boundary")

    def test_todos_web_search_and_the_plan(self):
        pf = os.path.join(self.grok, "sessions", quote(self.cwd, safe=""), SID, "plan.md")
        b = self.blocks(
            {"sessionUpdate": "plan", "entries": [{"content": "One", "status": "in_progress"}]},
            {"sessionUpdate": "tool_call", "toolCallId": "w", "title": "Web search:", "rawInput": {}},
            {"sessionUpdate": "tool_call_update", "toolCallId": "w", "status": "completed", "rawOutput": {
                "action": {"type": "search", "query": "cats", "sources": [{"type": "url", "url": "https://c.at"}]}}},
            {"sessionUpdate": "tool_call", "toolCallId": "e1", "title": "search_replace",
             "rawInput": {"file_path": pf, "old_string": "", "new_string": "Step A"}},
            {"sessionUpdate": "tool_call", "toolCallId": "e2", "title": "search_replace",
             "rawInput": {"file_path": pf, "old_string": "A", "new_string": "B"}},
            {"sessionUpdate": "tool_call", "toolCallId": "p", "title": "exit_plan_mode", "rawInput": {}})
        self.assertEqual((b[0]["name"], b[0]["input"]["todos"][0]["status"]), ("TodoWrite", "in_progress"))
        self.assertEqual((b[1]["name"], b[1]["input"]), ("WebSearch", {"query": "cats"}))
        self.assertEqual(b[2]["content"], "https://c.at")
        self.assertEqual((b[-1]["name"], b[-1]["input"]), ("ExitPlanMode", {"plan": "Step B"}))

    def test_a_half_written_entry_waits(self):
        self.session()
        self.updates(SID, *self.TURN)
        path = os.path.join(self.files[SID], "updates.jsonl")
        with open(path, "rb") as f:
            data = f.read()
        with open(path, "wb") as f:
            f.write(data[:-30 - len(data.splitlines()[-1])])
        r = self.h.GkReader(SID, self.files[SID])
        self.assertEqual(len(r.read()), 4)
        with open(path, "wb") as f:
            f.write(data)
        self.assertEqual(len(r.read()), 1)

    def test_a_resumed_read_brings_only_what_is_new(self):
        self.session()
        self.updates(SID, *self.TURN)
        full = self.h.GkReader(SID, self.files[SID]).read()
        rest = self.h.GkReader(SID, self.files[SID], full[2][1]).read()
        self.assertEqual(rest, full[3:])  # same uuids, and the model known from before the offset

    def test_a_rewind_drops_what_came_after(self):
        second = [dict(self.TURN[0], content={"type": "text", "text": "Second"}, _meta={"promptIndex": 1}), self.TURN[5]]
        self.session()
        self.updates(SID, *(self.TURN + second))
        r = self.h.GkReader(SID, self.files[SID])
        before = r.read()
        self.updates(SID, {"sessionUpdate": "rewind_marker", "target_prompt_index": 1})
        (line, _off), = r.read()
        gone = [l["uuid"] for l, _o in before[-2:]]
        self.assertEqual(line, {"type": "tether-rewind", "uuids": gone})
        # reconnecting with the offset from before the rewind says it too; a first read never shows the dropped part
        self.assertEqual(self.h.GkReader(SID, self.files[SID], before[-1][1]).read()[0][0]["uuids"], gone)
        self.assertEqual([l for l, _o in self.h.GkReader(SID, self.files[SID]).read()], [l for l, _o in before[:-2]])

    def test_a_very_long_chat_is_cut_to_the_newest(self):
        self.session()
        big = [{"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "%d %s" % (i, "x" * 900)}}
               for i in range(400)]
        self.updates(SID, *big)
        self.h.TRANSCRIPT_MAX_BYTES = 100000
        out = self.run_main(["transcript", SID])
        self.assertEqual(out[0]["type"], "tether-truncated")
        self.assertEqual(out[0]["droppedLines"] + len(out) - 1, 400)
        self.assertTrue(out[-1]["message"]["content"][0]["text"].startswith("399 "))

    # ── follow ──

    def follow(self, steps, seconds=8.0, offset=0):
        """Runs follow, calling each step once the events so far satisfy the one before: [(predicate, action)]."""
        evs = []
        f = self.h.GkFollower(SID, self.files[SID], offset)
        f.write = evs.append

        class Out(object):
            def write(_s, t):
                evs.append(json.loads(t))

            def flush(_s):
                pass

        steps = list(steps)
        end = time.time() + seconds

        class Gone(object):
            def wait(_s, s):
                time.sleep(s)
                while steps and steps[0][0](evs):
                    steps.pop(0)[1]()
                return not steps or time.time() > end
        f.gone = Gone()
        saved, sys.stdout = sys.stdout, Out()
        try:
            f.run()
        finally:
            sys.stdout = saved
        self.assertFalse(steps, "still waiting; got %s" % [e.get("e") for e in evs])
        return evs

    def test_follow_shows_the_reply_as_it_is_written_and_what_it_waits_for(self):
        self.session(events=[self.started()])
        self.updates(SID, *self.TURN[:2])
        leader = self.start_leader(SID)

        def up(**u):
            leader.broadcast({"method": "session/update", "params": {"sessionId": SID, "update": u}})

        def caught(evs):
            return any(e["e"] == "caughtUp" for e in evs)

        def finish():
            self.updates(SID, self.TURN[5], self.TURN[6])
            self.events(SID, {"type": "turn_ended", "outcome": "completed"})
            up(sessionUpdate="turn_completed", stop_reason="end_turn")

        def ask():
            self.events(SID, self.WAITING)
            leader.open[SID] = permission(SID)
            leader.broadcast(leader.open[SID])
        evs = self.follow([
            (caught, lambda: up(sessionUpdate="agent_message_chunk", content={"type": "text", "text": "It said"})),
            (lambda e: any(x.get("text") == "It said" for x in e), ask),
            (lambda e: e[-1]["e"] == "state" and e[-1]["session"]["state"] == "needs_you",
             lambda: up(sessionUpdate="interaction_resolved", tool_call_id="call-1")),
            (lambda e: e[-1]["e"] == "state" and e[-1]["session"]["state"] == "working", finish),
            (lambda e: e[-1]["e"] == "state" and e[-1]["session"]["state"] == "idle", lambda: None)])
        kinds = [e["e"] for e in evs]
        last = max(i for i, e in enumerate(evs) if e["e"] == "line")
        self.assertEqual(evs[last]["line"]["message"]["content"][0]["text"], "It said hi.")
        self.assertIn("draftClear", kinds[last:])  # only once the text itself is there

    def test_follow_opens_on_the_waiting_request(self):
        self.waiting(permission(SID))
        evs = self.follow([(lambda e: any(x["e"] == "caughtUp" for x in e), lambda: None)])
        first = next(e for e in evs if e["e"] == "state")
        self.assertEqual(first["session"]["pending"]["toolUseId"], "call-1")

    def test_follow_never_wakes_a_sleeping_session(self):
        self.session()
        self.updates(SID, *self.TURN)
        leader = self.start_leader()
        evs = self.follow([(lambda e: any(x["e"] == "caughtUp" for x in e), lambda: None)])
        self.assertEqual(len([e for e in evs if e["e"] == "line"]), 6)  # 5 and the title
        self.assertEqual(leader.got, [])

    def test_follow_of_a_dead_turn_does_not_keep_starting_grok(self):
        self.session(events=[self.started(), self.WAITING])
        self.start_leader()  # up, but it doesn't have the session
        end = time.time() + 4
        self.follow([(lambda e: time.time() > end, lambda: None)])
        self.assertLessEqual(len(self.grok_calls()), 2)

    def test_follow_outlives_the_leader(self):
        self.session(events=[self.started()])
        leader = self.start_leader(SID)

        def die():
            leader.close()
            self.leader = None
            for c in list(leader.conns):
                c.shutdown(socket.SHUT_RDWR)
        evs = self.follow([(lambda e: any(x["e"] == "caughtUp" for x in e) and leader.conns, die),
                           (lambda e: e[-1]["e"] == "state" and e[-1]["session"]["state"] == "idle",
                            lambda: self.updates(SID, *self.TURN[:1])),
                           (lambda e: e[-1]["e"] == "line", lambda: None)])
        self.assertEqual(evs[-1]["line"]["message"]["content"], "Say hi")


if __name__ == "__main__":
    unittest.main()
