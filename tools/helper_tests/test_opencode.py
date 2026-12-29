"""opencode sessions: the helper talks to opencode's background service (HTTP on loopback) and turns its sessions and
messages into Tether's Session objects and Claude Code transcript lines. A tiny fake service stands in for opencode
2.3.2; its answers are shaped like ones recorded from the real service (trimmed, ids kept, nothing secret).
Run: python3 -m unittest discover -s tools/helper_tests"""

import io
import json
import os
import shutil
import signal
import sys
import tempfile
import threading
import time
import unittest
from contextlib import redirect_stdout
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.path.insert(0, os.path.dirname(__file__))
from helper_loader import load_helper_at  # noqa

SID = "ses_dcc9ffdacffeD12rnoLQQ3SO9j"
CWD = "/work/octest"

INFO = {"id": SID, "projectID": "p1", "model": {"id": "deepseek-v4.1-flash-free", "providerID": "opencode",
                                                 "variant": "default"},
        "cost": 0, "tokens": {"input": 7186, "output": 46, "reasoning": 37, "cache": {"read": 2176, "write": 0}},
        "time": {"created": 1796158259803, "updated": 1796158264477, "busy": 1796158263722},
        "title": "Running echo hi in shell", "location": {"directory": CWD}}
CHILD = dict(INFO, id="ses_child000000000000000000", parentID=SID)

USER = {"id": "msg_u1", "time": {"created": 1796158263731}, "type": "user",
        "text": "Run the shell command `echo hi` and tell me what it printed."}
TOOL_MSG = {"id": "msg_a1", "time": {"created": 1796158263743, "completed": 1796158308627}, "type": "assistant",
            "agent": "build", "model": INFO["model"], "content": [
                {"type": "reasoning", "text": "Just call the shell tool.", "time": {"completed": 1796158264789}},
                {"type": "tool", "id": "call-1", "name": "shell", "state": {
                    "status": "completed", "input": {"command": "echo hi"}, "content": [{"type": "text", "text": "hi\n"}],
                    "metadata": {"status": "completed", "exit": 0}}, "time": {"completed": 1796158308600}},
                {"type": "tool", "id": "call-2", "name": "write", "state": {
                    "status": "error", "input": {"path": "out.txt", "content": "x"}, "error": "denied"}}],
            "finish": "tool-calls"}
WRITING = {"id": "msg_a2", "time": {"created": 1796158308639}, "type": "assistant", "model": INFO["model"],
           "content": [{"type": "text", "text": "It printed"}]}
IDLE = {"id": "msg_i1", "time": {"created": 1796158309417}, "type": "idle", "outcome": "interrupted"}

COMPACTION = {"id": "msg_c1", "time": {"created": 1796158310000}, "type": "compaction", "status": "completed",
              "reason": "manual", "summary": "<template>\n## Objective\n- Say hi\n</template>"}

PERMISSION = {"id": "per_1", "sessionID": SID, "action": "shell", "resources": ["echo hi"], "save": ["echo *"],
              "source": {"type": "tool", "messageID": "msg_a1", "id": "call-1"}}
FORM = {"id": "frm_1", "sessionID": SID, "title": "Questions",
        "metadata": {"kind": "question", "tool": {"messageID": "msg_a1", "id": "call-q"}},
        "fields": [{"key": "q0", "title": "Fruit picks", "description": "Which fruits do you like?",
                    "type": "multiselect", "options": [{"value": "Apple", "label": "Apple"},
                                                       {"value": "Pear", "label": "Pear"}], "custom": True},
                   {"key": "q1", "title": "Color", "description": "Which color?", "type": "string",
                    "options": [{"value": "red", "label": "Red"}, {"value": "blue", "label": "Blue"}]}]}


class FakeOpencode(object):
    """The routes Tether uses; every request is recorded."""

    def __init__(self):
        self.sessions = [INFO, CHILD]
        self.messages = [USER, TOOL_MSG]
        self.active = {}
        self.permissions = []
        self.forms = []
        self.commands = [{"name": "review", "description": "review changes"}]
        self.calls = []
        self.delay = 0.0
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def answer(self, obj, status=200):
                raw = json.dumps(obj).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def handle_any(self, method):
                if fake.delay:
                    time.sleep(fake.delay)
                n = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(n).decode()) if n else None
                path, _, query = self.path.partition("?")
                fake.calls.append((method, path, query, body, self.headers.get("Authorization")))
                if self.headers.get("Authorization") != "Basic b3BlbmNvZGU6c2VjcmV0":  # opencode:secret
                    return self.answer({"message": "unauthorized"}, 401)
                parts = path.strip("/").split("/")
                if path == "/api/session" and method == "GET":
                    return self.answer({"data": fake.sessions, "cursor": {}})
                if path == "/api/session" and method == "POST":
                    made = dict(INFO, id="ses_new0000000000000000000000", location=body["location"])
                    fake.sessions = fake.sessions + [made]
                    return self.answer({"data": made})
                if path == "/api/session/active":
                    return self.answer({"data": fake.active})
                if path == "/api/command":
                    return self.answer({"data": fake.commands})
                if path == "/api/model":
                    return self.answer({"data": [{"id": "glm", "providerID": "local", "name": "GLM"},
                                                 {"id": "big", "providerID": "opencode", "name": "Big"}]})
                if path == "/api/model/default":
                    return self.answer({"data": {"id": "big", "providerID": "opencode"}})
                if len(parts) >= 3 and parts[:2] == ["api", "session"]:
                    sid = parts[2]
                    known = [s for s in fake.sessions if s["id"] == sid]
                    if not known:
                        return self.answer({"message": "Session not found"}, 404)
                    rest = parts[3:]
                    if not rest and method == "GET":
                        return self.answer({"data": known[0]})
                    if not rest and method == "PATCH":
                        return self.answer({"data": known[0]})
                    if len(rest) == 2 and rest[0] == "message":
                        hit = [m for m in fake.messages if m["id"] == rest[1]]
                        return self.answer({"data": hit[0]} if hit else {"message": "no message"}, 200 if hit else 404)
                    if rest == ["message"]:
                        msgs = list(fake.messages)
                        if "order=desc" in query:
                            msgs.reverse()
                        return self.answer({"data": msgs, "cursor": {}})
                    if rest == ["permission"]:
                        return self.answer({"data": fake.permissions})
                    if rest == ["form"]:
                        return self.answer({"data": fake.forms})
                    if rest in (["prompt"], ["command"], ["interrupt"], ["compact"]) or rest[-1:] == ["reply"]:
                        return self.answer({"data": {"ok": True}})
                return self.answer({"message": "no route %s %s" % (method, path)}, 404)

            def do_GET(self):
                self.handle_any("GET")

            def do_POST(self):
                self.handle_any("POST")

            def do_PATCH(self):
                self.handle_any("PATCH")

        self.server = HTTPServer(("127.0.0.1", 0), Handler)
        self.url = "http://127.0.0.1:%d" % self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def bodies(self, method, path):
        return [c[3] for c in self.calls if c[0] == method and c[1] == path]


class OpencodeTest(unittest.TestCase):
    def setUp(self):
        self.home = tempfile.mkdtemp()
        self.fake = FakeOpencode()
        state = os.path.join(self.home, ".local", "state", "opencode")
        os.makedirs(state)
        with open(os.path.join(state, "service.json"), "w") as f:
            json.dump({"url": self.fake.url, "pid": os.getpid(), "password": "secret", "version": "2.3.2"}, f)
        self.saved_xdg = os.environ.pop("XDG_STATE_HOME", None)
        self.h = load_helper_at(self.home)
        self.h.HOME = self.home

    def tearDown(self):
        self.fake.close()
        shutil.rmtree(self.home, ignore_errors=True)
        if self.saved_xdg is not None:
            os.environ["XDG_STATE_HOME"] = self.saved_xdg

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

    # ── listing ──

    def test_sessions_are_top_level_and_shaped_like_claude_sessions(self):
        out = self.h.oc_sessions()
        self.assertEqual([s["sessionId"] for s in out], [SID])  # the child (a subagent) is left out
        s = out[0]
        self.assertEqual(s["backend"], "opencode")
        self.assertEqual(s["short"], SID[-8:])
        self.assertEqual(s["cwd"], CWD)
        self.assertEqual(s["name"], "Running echo hi in shell")
        self.assertEqual(s["state"], "idle")
        self.assertEqual(s["process"], "live")
        self.assertEqual(s["model"], "opencode/deepseek-v4.1-flash-free")
        self.assertEqual(s["updatedAt"], 1796158264477)
        self.assertIn("parentID=null", self.fake.calls[0][2])
        self.assertIn("archived=false", self.fake.calls[0][2])

    def test_running_session_with_a_permission_needs_you(self):
        self.fake.active = {SID: {"type": "running"}}
        self.fake.permissions = [PERMISSION]
        s = self.h.oc_sessions()[0]
        self.assertEqual(s["state"], "needs_you")
        p = s["pending"]
        self.assertEqual(p["kind"], "permission")
        self.assertEqual(p["toolUseId"], "call-1")
        self.assertEqual(p["toolName"], "Bash")
        self.assertEqual(json.loads(p["inputJson"]), {"command": "echo hi"})
        self.assertNotIn("requestId", p)  # helper-side only

    def test_permission_card_shows_the_whole_call(self):
        # opencode splits "echo a && echo b" into two resources; Allow approves the whole call.
        split = dict(PERMISSION, resources=["echo a", "echo b"], save=["echo *", "echo *"],
                     source={"type": "tool", "messageID": "msg_run", "id": "call-ab"})
        self.fake.messages = [USER, {"id": "msg_run", "time": {"created": 1}, "type": "assistant", "content": [
            {"type": "tool", "id": "call-ab", "name": "shell",
             "state": {"status": "running", "input": {"command": "echo a && echo b"}}}]}]
        self.fake.active = {SID: {"type": "running"}}
        self.fake.permissions = [split]
        p = self.h.oc_sessions()[0]["pending"]
        self.assertEqual(json.loads(p["inputJson"]), {"command": "echo a && echo b"})
        self.assertIn("Always allows echo *", p["summary"])
        self.assertEqual(p["summary"].count("echo *"), 1)

    def test_permission_summary_is_the_whole_call(self):
        # The home row and the notification show the summary next to Allow: it must be what Allow approves.
        split = dict(PERMISSION, resources=["echo a", "echo b"], save=["echo *"],
                     source={"type": "tool", "messageID": "msg_run", "id": "call-ab"})
        self.fake.messages = [{"id": "msg_run", "time": {"created": 1}, "type": "assistant", "content": [
            {"type": "tool", "id": "call-ab", "name": "shell",
             "state": {"status": "running", "input": {"command": "echo a && echo b"}}}]}]
        p = self.h.oc_permission_pending(split, CWD, SID)
        self.assertEqual(p["summary"], "echo a && echo b · Always allows echo *")

    def test_permission_card_without_its_message_joins_the_parts(self):
        split = dict(PERMISSION, resources=["echo a", "echo b"], source={"type": "tool", "messageID": "gone", "id": "x"})
        p = self.h.oc_permission_pending(split, CWD, SID)
        self.assertEqual(json.loads(p["inputJson"]), {"command": "echo a && echo b"})

    def test_a_form_is_a_question(self):
        self.fake.active = {SID: {"type": "running"}}
        self.fake.forms = [FORM]
        s = self.h.oc_sessions()[0]
        self.assertEqual(s["state"], "needs_you")
        p = s["pending"]
        self.assertEqual((p["kind"], p["toolName"], p["toolUseId"]), ("question", "AskUserQuestion", "call-q"))
        qs = json.loads(p["inputJson"])["questions"]
        self.assertEqual(qs[0]["question"], "Which fruits do you like?")
        self.assertTrue(qs[0]["multiSelect"])
        self.assertEqual([o["label"] for o in qs[1]["options"]], ["Red", "Blue"])

    def test_running_without_prompt_is_working(self):
        self.fake.active = {SID: {"type": "running"}}
        self.assertEqual(self.h.oc_sessions()[0]["state"], "working")

    def test_cwd_and_before_filters(self):
        self.assertEqual(self.h.oc_sessions(want_cwd="/elsewhere"), [])
        self.assertEqual(len(self.h.oc_sessions(want_cwd="/work")), 1)
        self.assertEqual(self.h.oc_sessions(before=1796158264477), [])

    def test_no_service_means_no_sessions(self):
        os.remove(os.path.join(self.home, ".local", "state", "opencode", "service.json"))
        self.h._oc_endpoint[0] = None
        self.assertEqual(self.h.oc_sessions(), [])

    def test_unreachable_service_means_no_sessions(self):
        self.fake.close()
        self.assertEqual(self.h.oc_sessions(), [])

    def test_only_a_loopback_service_is_used(self):
        with open(os.path.join(self.home, ".local", "state", "opencode", "service.json"), "w") as f:
            json.dump({"url": "http://example.com:80", "password": "secret"}, f)
        self.assertIsNone(self.h.oc_endpoint(refresh=True))

    def test_a_slow_service_never_stalls_the_listing(self):
        self.fake.delay = 6.0  # past OC_POLL_TIMEOUT (3 s)
        t = time.time()
        self.assertEqual(self.h.oc_sessions(), [])
        self.assertLess(time.time() - t, 2 * self.h.OC_POLL_TIMEOUT + 1.5)  # one call, plus one retry
        with self.assertRaises(self.h.OcUnavailable):
            self.h.oc_sessions(strict=True)  # watch keeps its last list instead of dropping every session

    def test_merge_orders_by_update_time(self):
        a = {"sessionId": "a", "updatedAt": 5}
        b = {"sessionId": "b", "updatedAt": 9}
        c = {"sessionId": "c", "updatedAt": 1}
        self.assertEqual([s["sessionId"] for s in self.h.merge_sessions([a, c], [b], 2)], ["b", "a"])

    # ── transcript lines ──

    def test_lines_in_claude_code_shape(self):
        lines = self.h.oc_lines(USER, SID, CWD) + self.h.oc_lines(TOOL_MSG, SID, CWD)
        self.assertEqual([l["uuid"] for l in lines],
                         ["msg_u1", "msg_a1#0", "msg_a1#1", "call-1:result", "msg_a1#2", "call-2:result"])
        self.assertEqual(lines[0]["message"], {"role": "user", "content": USER["text"]})
        self.assertEqual(lines[1]["message"]["content"], [{"type": "thinking", "thinking": "Just call the shell tool."}])
        use = lines[2]["message"]["content"][0]
        self.assertEqual((use["type"], use["id"], use["name"], use["input"]),
                         ("tool_use", "call-1", "Bash", {"command": "echo hi"}))
        res = lines[3]["message"]["content"][0]
        self.assertEqual((res["type"], res["tool_use_id"], res["content"], res["is_error"]),
                         ("tool_result", "call-1", "hi\n", False))
        write = lines[4]["message"]["content"][0]
        self.assertEqual((write["name"], write["input"]["file_path"]), ("Write", "/work/octest/out.txt"))
        self.assertTrue(lines[5]["message"]["content"][0]["is_error"])
        for l in lines:
            self.assertEqual((l["sessionId"], l["cwd"]), (SID, CWD))

    def test_block_still_being_written_is_left_for_the_draft(self):
        self.assertEqual(self.h.oc_lines(WRITING, SID, CWD), [])
        done = dict(WRITING, time={"created": 1, "completed": 2})
        self.assertEqual(self.h.oc_lines(done, SID, CWD)[0]["message"]["content"],
                         [{"type": "text", "text": "It printed"}])

    def test_denied_and_interrupted_tool_calls(self):
        msg = {"id": "m", "time": {"created": 1, "completed": 2}, "type": "assistant", "content": [
            {"type": "tool", "id": "c1", "name": "shell", "state": {
                "status": "error", "input": {"command": "rm x"},
                "error": {"type": "permission.rejected", "message": "not now"}}},
            {"type": "tool", "id": "c2", "name": "shell", "state": {
                "status": "error", "input": {"command": "sleep 9"}, "error": {"type": "aborted"}}}]}
        res = [l["message"]["content"][0]["content"] for l in self.h.oc_lines(msg, SID, CWD) if l["type"] == "user"]
        self.assertEqual(res, ["The user doesn't want to proceed with this tool use. not now",
                               "[Request interrupted by user]"])

    def test_attached_image_shows_its_path(self):
        msg = dict(USER, text="look", files=[{"mime": "image/png", "name": "red.png", "data": "AAAA",
                                               "source": {"type": "uri", "uri": "file:///tmp/up/red.png"}}])
        self.assertEqual(self.h.oc_lines(msg, SID, CWD)[0]["message"]["content"], "look\n/tmp/up/red.png")

    def test_retrying_turn_says_so(self):
        f = self.h.OcFollower(SID)
        retrying = {"id": "msg_r", "time": {"created": 1}, "type": "assistant", "content": [],
                    "retry": {"attempt": 5, "error": {"type": "provider.transport", "message": "ECONNREFUSED"}}}
        out = io.StringIO()
        with redirect_stdout(out):
            f.show_retry([USER, retrying])
            f.show_retry([USER, dict(retrying, retry=None, time={"created": 1, "completed": 2})])
        evs = [json.loads(l) for l in out.getvalue().splitlines()]
        self.assertEqual(evs, [{"e": "status", "verb": "Retrying — ECONNREFUSED (attempt 5)"}, {"e": "status"}])

    def test_sessions_lists_opencode_next_to_claude_code(self):
        # No ~/.claude in this home (Claude Code's side may still see the real daemon): opencode's session shows.
        out = self.run_main(["sessions"])
        ids = [s["sessionId"] for s in out[0]["sessions"]]
        self.assertIn(SID, ids)
        self.assertNotIn(CHILD["id"], ids)

    def test_long_tool_output_is_capped(self):
        big = dict(TOOL_MSG, content=[dict(TOOL_MSG["content"][1], state=dict(
            TOOL_MSG["content"][1]["state"], content=[{"type": "text", "text": "x" * 200000}]))])
        lines = self.h.oc_capped_lines(big, SID, CWD)
        out = lines[1]["message"]["content"][0]["content"]
        self.assertLess(len(out), 200000)
        self.assertIn("more characters", out)

    def test_watch_without_claude_code_shows_opencode(self):
        # A machine with only opencode: no daemon to ask, no ~/.claude. The first watch snapshot still lists it.
        self.h.daemon_records = lambda: None
        self.h.daemon_list = lambda: []
        self.h.find_daemon_socket = lambda: None

        class Gone(object):
            def wait(self, _s):
                return True
        self.h.ReaderGone = Gone
        saved = signal.getsignal(signal.SIGPIPE)  # watch makes SIGPIPE fatal: not for the rest of the suite
        try:
            out = self.run_main(["watch"])
        finally:
            signal.signal(signal.SIGPIPE, saved)
        self.assertIn(SID, [s["sessionId"] for s in out[0]["snapshot"]])

    def test_interrupted_turn(self):
        self.assertEqual(self.h.oc_lines(IDLE, SID, CWD)[0]["message"]["content"], "[Request interrupted by user]")

    def test_transcript_lines_are_valid_for_the_app_reducer(self):
        out = self.run_main(["transcript", SID])
        self.assertEqual(len(out), 6)

    # ── follow (history part) ──

    def test_follow_history_then_caught_up(self):
        f = self.h.OcFollower(SID)
        out = io.StringIO()
        with redirect_stdout(out):
            f.sync(full=True)
            f.emit_title(f.info)
            f.emit_state(force=True)
            f.sync(full=True)  # again: nothing new is sent twice
        evs = [json.loads(l) for l in out.getvalue().splitlines()]
        lines = [e for e in evs if e["e"] == "line"]
        self.assertEqual([e["offset"] for e in lines if "offset" in e], [1, 2, 3, 4, 5, 6])
        self.assertEqual(lines[-1]["line"], {"type": "ai-title", "aiTitle": "Running echo hi in shell",
                                             "sessionId": SID})
        self.assertEqual(evs[-1]["e"], "state")

    def test_follow_draft_then_line(self):
        f = self.h.OcFollower(SID)
        out = io.StringIO()
        with redirect_stdout(out):
            f.sync(full=True)
            f.on_event({"type": "session.text.delta", "data": {"sessionID": SID, "assistantMessageID": "msg_a2",
                                                               "ordinal": 0, "delta": "It printed"}})
            self.fake.messages = [USER, TOOL_MSG, dict(WRITING, time={"created": 1, "completed": 2})]
            f.on_event({"type": "session.execution.succeeded", "data": {"sessionID": SID}})
        evs = [json.loads(l) for l in out.getvalue().splitlines()]
        kinds = [e["e"] for e in evs[6:]]
        self.assertEqual(kinds, ["status", "draft", "status", "line", "draftClear"])
        self.assertEqual(evs[-2]["line"]["uuid"], "msg_a2#0")

    def test_a_compaction_shows_its_command_and_summary(self):
        cmd, done = self.h.oc_lines(COMPACTION, SID, CWD)
        self.assertEqual(cmd["message"]["content"], "<command-name>/compact</command-name>")
        self.assertEqual((done["uuid"], done["subtype"], done["summary"]),
                         ("msg_c1", "compact_boundary", "## Objective\n- Say hi"))
        auto = self.h.oc_lines(dict(COMPACTION, reason="auto"), SID, CWD)  # nobody typed it
        self.assertEqual([l["subtype"] for l in auto], ["compact_boundary"])

    def test_a_failed_compaction_says_why(self):
        failed = dict(COMPACTION, status="failed", error={"type": "compaction.unavailable",
                                                          "message": "Nothing to compact yet"})
        self.assertEqual([(l.get("subtype"), l.get("message")) for l in self.h.oc_lines(failed, SID, CWD)][1],
                         ("compact_failed", "Nothing to compact yet"))
        self.assertEqual(self.h.oc_lines(dict(failed, error=None), SID, CWD)[1]["message"], "")

    def test_follow_a_compaction(self):
        f = self.h.OcFollower(SID)
        out = io.StringIO()
        with redirect_stdout(out):
            f.sync(full=True)
            self.fake.messages = [USER, TOOL_MSG, dict(COMPACTION, status="running", summary="")]
            f.on_event({"type": "session.compaction.started", "data": {"sessionID": SID, "reason": "manual"}})
            self.assertIsNotNone(f.sync_due)
            f.sync()
            self.fake.messages = [USER, TOOL_MSG, COMPACTION]
            f.on_event({"type": "session.compaction.ended", "data": {"sessionID": SID, "reason": "manual"}})
            f.sync()
            f.on_event({"type": "session.execution.succeeded", "data": {"sessionID": SID}})
        evs = [json.loads(l) for l in out.getvalue().splitlines()][6:]
        self.assertEqual([(e["e"], e.get("verb") or (e.get("line") or {}).get("uuid")) for e in evs],
                         [("status", "Compacting\u2026"), ("line", "msg_c1:command"),
                          ("status", "Working\u2026"), ("line", "msg_c1"), ("status", None)])

    def test_follow_that_joins_a_compaction_says_so_only_while_it_runs(self):
        self.fake.messages = [USER, dict(COMPACTION, status="running", summary="")]
        for active, verb in (({SID: {"type": "running"}}, "Compacting\u2026"), ({}, None)):  # {}: opencode died in it
            self.fake.active = active
            f = self.h.OcFollower(SID)
            with redirect_stdout(io.StringIO()):
                f.sync(full=True)
            self.assertEqual(f.status, verb)

    def test_follow_without_history_is_not_caught_up(self):
        f = self.h.OcFollower(SID)

        def down(*a, **k):
            raise self.h.OcUnavailable("down")
        self.h.oc_messages = down
        out = io.StringIO()
        with redirect_stdout(out), self.assertRaises(self.h.OcUnavailable):
            f.run()
        self.assertNotIn("caughtUp", out.getvalue())

    def test_event_session_id(self):
        self.assertEqual(self.h.oc_event_session({"data": {"sessionID": SID}}), SID)
        self.assertEqual(self.h.oc_event_session({"data": {"form": {"sessionID": SID}}}), SID)
        self.assertIsNone(self.h.oc_event_session({"data": {}}))

    # ── writes ──

    def test_send_routes_by_id_and_posts_a_prompt(self):
        out = self.run_main(["send", SID], {"text": "hello", "images": ["/tmp/a.png"]})
        self.assertEqual(out, [{"ok": True, "woke": False}])
        self.assertEqual(self.fake.bodies("POST", "/api/session/%s/prompt" % SID),
                         [{"text": "hello", "files": [{"uri": "file:///tmp/a.png"}]}])

    def test_send_slash_command(self):
        self.run_main(["send", SID], {"text": "/review HEAD~1"})
        self.assertEqual(self.fake.bodies("POST", "/api/session/%s/command" % SID),
                         [{"name": "review", "text": "HEAD~1"}])
        self.run_main(["send", SID], {"text": "/nope"})
        self.assertEqual(self.fake.bodies("POST", "/api/session/%s/prompt" % SID), [{"text": "/nope"}])

    def test_send_compact_compacts(self):
        path = "/api/session/%s/" % SID
        self.run_main(["send", SID], {"text": " /compact "})
        self.assertEqual(self.fake.bodies("POST", path + "compact"), [{}])
        with self.assertRaises(self.h.HelperError):  # opencode takes no instructions: don't drop them silently
            self.run_main(["send", SID], {"text": "/compact keep the tests"})
        self.assertEqual(self.fake.bodies("POST", path + "prompt"), [])
        self.assertEqual(len(self.fake.bodies("POST", path + "compact")), 1)
        self.fake.commands = [{"name": "compact", "description": "the project's own"}]
        self.run_main(["send", SID], {"text": "/compact it"})
        self.assertEqual(self.fake.bodies("POST", path + "command"), [{"name": "compact", "text": "it"}])
        self.assertEqual([c["description"] for c in self.h.oc_commands(CWD)], ["the project's own"])

    def test_answer_maps_decisions(self):
        self.fake.active = {SID: {"type": "running"}}
        self.fake.permissions = [PERMISSION]
        for decision, wire in (("allow", "once"), ("allow_always", "always"), ("deny", "reject")):
            self.run_main(["answer", SID], {"decision": decision, "toolUseId": "call-1", "message": "no"})
            body = self.fake.bodies("POST", "/api/session/%s/permission/per_1/reply" % SID)[-1]
            self.assertEqual(body["decision"], wire)
            self.assertEqual(body.get("message"), "no" if wire == "reject" else None)

    def test_answer_a_prompt_that_moved_on_is_stale(self):
        self.fake.permissions = [PERMISSION]
        with self.assertRaises(self.h.HelperError) as c:
            self.run_main(["answer", SID], {"decision": "allow", "toolUseId": "call-other"})
        self.assertEqual(c.exception.code, "ESTALE")

    def test_ask_maps_choices_and_other(self):
        self.fake.forms = [FORM]
        self.run_main(["ask", SID], {"answers": [{"choices": [1], "other": "kiwi"}, {"choices": [0], "other": None}]})
        self.assertEqual(self.fake.bodies("POST", "/api/session/%s/form/frm_1/reply" % SID),
                         [{"answer": {"q0": ["Pear", "kiwi"], "q1": "red"}}])

    def test_new_session(self):
        out = self.run_main(["new"], {"backend": "opencode", "cwd": self.home, "prompt": "hi",
                                      "model": "opencode/big:high", "permissionMode": "bypassPermissions"})
        body = self.fake.bodies("POST", "/api/session")[0]
        self.assertEqual(body["location"], {"directory": self.home})
        self.assertEqual(body["model"], {"providerID": "opencode", "id": "big", "variant": "high"})
        self.assertEqual(body["permissions"], [{"action": "*", "resource": "*", "effect": "allow"}])
        self.assertEqual(self.fake.bodies("POST", "/api/session/ses_new0000000000000000000000/prompt"),
                         [{"text": "hi"}])
        self.assertEqual(out[0]["backend"], "opencode")

    def test_rm_archives(self):
        self.assertEqual(self.run_main(["rm", SID]), [{"ok": True}])
        self.assertEqual(self.fake.bodies("PATCH", "/api/session/%s" % SID), [{"archived": True}])

    def test_terminal_only_commands_are_refused(self):
        for cmd in ("key", "btw", "rewind"):
            with self.assertRaises(self.h.HelperError) as c:
                self.run_main([cmd, SID], {})
            self.assertEqual(c.exception.code, "EINVAL")

    def test_unknown_session_is_enosession(self):
        with self.assertRaises(self.h.HelperError) as c:
            self.run_main(["interrupt", "ses_unknown000000000000000"])
        self.assertEqual(c.exception.code, "ENOSESSION")

    def test_models_and_commands(self):
        out = self.run_main(["models", "--backend", "opencode"])[0]
        self.assertEqual(out["source"], "opencode")
        self.assertEqual([m["value"] for m in out["models"]], ["opencode/big", "local/glm"])  # the default first
        out = self.run_main(["commands", "--backend", "opencode", "--cwd", "/work"])[0]
        self.assertEqual([c["name"] for c in out["commands"]], ["compact", "review"])
        self.assertEqual(out["commands"][1], {"name": "review", "description": "review changes", "argumentHint": None})
        q = [c[2] for c in self.fake.calls if c[1] == "/api/command"][-1]
        self.assertEqual(q, "location[directory]=%2Fwork")


if __name__ == "__main__":
    unittest.main()
