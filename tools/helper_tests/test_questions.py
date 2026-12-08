"""Finding a question's tab on the machine's screen (goto_question / ensure_multi).
The TUI repaints only the characters that changed, so switching between two similar questions writes little more
than scattered letters: the tab must be recognised from the replayed screen, not from the output since the press.
Run: python3 -m unittest discover -s tools/helper_tests"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(__file__))
from helper_loader import load_helper_at  # noqa

HOME = tempfile.mkdtemp(prefix="tether-questions-")  # ensure_multi caches under ~/.tether
h = load_helper_at(HOME)

ROWS, COLS = h.KEY_ROWS, h.KEY_COLS

QS = [
    {"question": "Goal: a stuck bundle warns people, then expires. Build it this way?",
     "options": [{"label": "Approve - build it"}, {"label": "Smaller first slice"}, {"label": "Change the approach"}]},
    {"question": "When an admin overrides a zip that could not be opened, nothing inside it was judged. The issue says "
                 "the override forwards the zip as received. The routing rules, though, only move a bundle when some "
                 "file in it has a verdict, so today it would stay inside marked 'no policy judged'. What should happen?",
     "options": [{"label": "Route it as clean (Recommended)"}, {"label": "Keep it inside"}]},
    {"question": "The expiry clock starts when a bundle first gets stuck. Suppose an analyst approves it after 70 of 72 "
                 "hours, and it then waits on an open alert. Under the strict rule it would expire about 2 hours later, "
                 "possibly before anyone is warned. Should approving or overriding restart the clock?",
     "options": [{"label": "Restart on approve/override (Recommended)"}, {"label": "Never restart"}]},
]
TABS = "←  ☐ Build plan  ☐ Unread zip  ☐ Clock reset  ✔ Submit  →"


def tab_screen(i, multi=()):
    """The screen with question i (or the Submit review, i == len(QS)) showing, as ROWS lines of COLS cells.
    Questions in multi draw a box on each option."""
    lines = ["Earlier output from Claude, e.g. a checklist: [x] done", "", TABS, ""]
    if i < len(QS):
        q = QS[i]
        import textwrap
        lines += textwrap.wrap(q["question"], 116) + [""]
        box = "[ ] " if i in multi else ""
        for n, o in enumerate(q["options"], 1):
            lines.append(("❯ " if n == 1 else "  ") + "%d. %s%s" % (n, box, o["label"]))
        lines += ["  %d. Type something." % (len(q["options"]) + 1), "─" * COLS,
                  "  %d. Chat about this" % (len(q["options"]) + 2)]
    else:
        lines += ["Review your answers", "", "Ready to submit your answers?", "", "❯ 1. Submit answers",
                  "  2. Cancel"]
    lines += [""] * (ROWS - len(lines))
    return [l[:COLS].ljust(COLS) for l in lines[:ROWS]]


class DiffTui(object):
    """A DaemonTui stand-in: ←/→ move between the tabs (no wrap), and each move writes only the changed cells."""

    def __init__(self, at=0, multi=()):
        self.at, self.multi = at, multi
        self.sent = []
        self.buf = bytearray()
        self.screen, self.screen_fed = h.Screen(ROWS, COLS), 0
        import codecs
        self.screen_dec = codecs.getincrementaldecoder("utf-8")("replace")
        self._write("\x1b[2J\x1b[H" + "\r\n".join(tab_screen(at, multi)).rstrip())

    def _write(self, s):
        self.buf.extend(s.encode("utf-8"))

    def send(self, data, wait=0.8):
        self.sent.append(data)
        before = tab_screen(self.at, self.multi)
        if data == b"\x1b[C":
            self.at = min(self.at + 1, len(QS))
        elif data == b"\x1b[D":
            self.at = max(self.at - 1, 0)
        after = tab_screen(self.at, self.multi)
        out = []
        for r in range(ROWS):
            for c in range(COLS):
                if before[r][c] != after[r][c]:
                    out.append("\x1b[%d;%dH%s" % (r + 1, c + 1, after[r][c]))
        if getattr(self, "lag", False):
            self.late = getattr(self, "late", "") + "".join(out)  # repainted only once pumped again
        else:
            self._write("".join(out))

    def pump(self, seconds, until=None):
        self._write(getattr(self, "late", ""))
        self.late = ""
        return until is None

    def mark(self):
        return len(self.buf)

    text = h.DaemonTui.text
    lines = h.DaemonTui.lines
    screen_text = h.DaemonTui.screen_text

    def close(self):
        pass


class GotoQuestionTest(unittest.TestCase):
    def test_reaches_every_tab_across_diff_repaints(self):
        tui = DiffTui(0)
        seen = {}
        for i in range(len(QS)):
            self.assertTrue(h.goto_question(tui, QS, i, seen), "tab %d" % i)
            self.assertEqual(tui.at, i)
        self.assertTrue(h.goto_question(tui, QS, 0, seen))
        self.assertEqual(tui.at, 0)
        self.assertEqual(seen, {0: False, 1: False, 2: False})

    def test_steps_back_from_the_submit_review(self):
        tui = DiffTui(len(QS))
        self.assertEqual(h.current_question(tui.screen_text(), QS), (None, None))
        self.assertTrue(h.goto_question(tui, QS, 1))
        self.assertEqual(tui.at, 1)

    def test_ensure_multi_reads_all_three(self):
        st = {"needs": "q", "block": {"questions": [{"question": q["question"], "options": q["options"]} for q in QS]}}
        qs, multi = h.ensure_multi("nosuchagent", st, lambda: DiffTui(0))
        self.assertEqual(len(qs), 3)
        self.assertEqual(multi, [False, False, False])


class ToolInputTest(unittest.TestCase):
    """The daemon's block drops header and multiSelect (2.1.289): they come from the pending tool_use."""
    BLOCK = {"questions": [
        {"question": "Which pets do you like?", "options": [{"label": "Cats", "description": ""}, {"label": "Dogs", "description": ""}]},
        {"question": "Which color?", "options": [{"label": "Red", "description": ""}, {"label": "Blue", "description": ""}]}]}
    INPUT = {"questions": [
        {"question": "Which pets do you like?", "header": "Pets", "multiSelect": True,
         "options": [{"label": "Cats", "description": ""}, {"label": "Dogs", "description": ""}]},
        {"question": "Which color?", "header": "Color",
         "options": [{"label": "Red", "description": ""}, {"label": "Blue", "description": ""}]}]}

    def transcript(self, inp, answered=False):
        import json
        path = os.path.join(tempfile.mkdtemp(dir=HOME), "t.jsonl")
        lines = [{"type": "assistant", "message": {"role": "assistant", "content": [
            {"type": "tool_use", "id": "toolu_ASK", "name": "AskUserQuestion", "input": inp}]}}]
        if answered:
            lines.append({"type": "user", "message": {"role": "user", "content": [
                {"type": "tool_result", "tool_use_id": "toolu_ASK", "content": "ok"}]}})
        with open(path, "w") as f:
            f.write("".join(json.dumps(l) + "\n" for l in lines))
        return path

    def test_pending_question_takes_multi_select_and_header_from_the_transcript(self):
        import json
        st = {"needs": "answer: Which pets do you like?", "block": self.BLOCK}
        p = h.question_pending("nosuchagent", st, self.transcript(self.INPUT))
        inp = json.loads(p["inputJson"])
        self.assertTrue(inp["multiSelectKnown"])
        self.assertEqual([(q["header"], q["multiSelect"]) for q in inp["questions"]], [("Pets", True), ("Color", False)])
        # the request id stays the one the block alone gives, before the transcript has the tool_use
        self.assertEqual(p["toolUseId"], h.question_pending("nosuchagent", st)["toolUseId"])

    def test_unknown_without_a_matching_pending_tool_use(self):
        import json
        st = {"needs": "q", "block": self.BLOCK}
        other = {"questions": [dict(self.INPUT["questions"][0], question="Something else?")]}
        for tpath in (None, self.transcript(self.INPUT, answered=True), self.transcript(other)):
            inp = json.loads(h.question_pending("nosuchagent", st, tpath)["inputJson"])
            self.assertFalse(inp["multiSelectKnown"])

    def screen(self, tab):
        """The live screen with question tab (0 or 1) of BLOCK showing, as 2.1.292 draws it."""
        q = self.BLOCK["questions"][tab]
        box = "[ ] " if tab == 0 else ""
        return (["Earlier output: [x] done", "─" * 80, "←  ☐ Pets  ☐ Color  ✔ Submit  →", "│ " + q["question"]] +
                ["%s%d. %s%s" % ("❯ " if n == 1 else "  ", n, box, o["label"]) for n, o in enumerate(q["options"], 1)] +
                ["  3. %sType something" % box, "─" * 80, "  4. Chat about this", "Enter to select"])

    def test_pending_question_reads_multi_select_off_the_screen(self):
        # 2.1.292 writes the AskUserQuestion tool_use only once answered: the transcript can't tell.
        import json
        st = {"needs": "q-screen", "block": self.BLOCK}
        reads = []

        def screen(tab):
            return lambda: reads.append(tab) or self.screen(tab)
        inp = json.loads(h.question_pending("screenagent", st, None, screen(0))["inputJson"])
        self.assertEqual([(q["header"], q.get("multiSelect")) for q in inp["questions"]], [("Pets", True), ("", None)])
        self.assertFalse(inp["multiSelectKnown"])
        # the terminal moves to the second tab: what the first read saw is kept
        p = h.question_pending("screenagent", st, None, screen(1))
        inp = json.loads(p["inputJson"])
        self.assertTrue(inp["multiSelectKnown"])
        self.assertEqual([(q["header"], q["multiSelect"]) for q in inp["questions"]], [("Pets", True), ("Color", False)])
        # once every question is known, the screen is not read again; the request id never changes
        p2 = h.question_pending("screenagent", st, None, screen(0))
        self.assertEqual(reads, [0, 1])
        self.assertEqual(p2["inputJson"], p["inputJson"])
        self.assertEqual(p["toolUseId"], h.question_pending("screenagent", st)["toolUseId"])

    def test_transcript_wins_over_the_screen(self):
        def no_screen():
            raise AssertionError("read the screen")
        import json
        st = {"needs": "q", "block": self.BLOCK}
        inp = json.loads(h.question_pending("nosuchagent", st, self.transcript(self.INPUT), no_screen)["inputJson"])
        self.assertTrue(inp["multiSelectKnown"])

    def test_ensure_multi_reads_the_transcript_before_the_screen(self):
        def no_tui():
            raise AssertionError("pressed keys")
        qs, multi = h.ensure_multi("nosuchagent", {"needs": "q", "block": self.BLOCK}, no_tui, self.transcript(self.INPUT))
        self.assertEqual(multi, [True, False])


class PickerTui(object):
    """Claude Code 2.1.335's question picker, for press_answers. Each question is (question, label rows, previews).
    Next to a preview pane a digit only moves the cursor and Enter selects; in the plain list a digit selects."""

    def __init__(self, qs, stuck=False):
        self.qs, self.stuck = qs, stuck
        self.at, self.cur, self.answers, self.chat, self.keys = 0, 0, {}, False, []

    def lines(self):
        if self.chat or self.at >= len(self.qs):
            return ["Ready to submit your answers?", "", "❯ 1. Submit answers", "  2. Cancel"]
        question, labels, previews = self.qs[self.at]
        rule = "─" * COLS
        out = ["❯ 1. an earlier message", rule]
        out += [" ☐ Layout" if len(self.qs) == 1 else "←  ☐ Layout  ☐ Palette  ✔ Submit  →", ""]
        out += ["│ " + l for l in question] + [""]
        left = []
        for n, rows in enumerate(labels):
            left += [("❯ " if n == self.cur else "  ") + "%d. %s" % (n + 1, rows[0])] + ["    " + r for r in rows[1:]]
        chat = "❯ " if self.cur == len(labels) else "  "
        if not previews:
            return out + left + ["  %d. Type something." % (len(labels) + 1), rule, "  %d. Chat about this" % (len(labels) + 2),
                                 "", "Enter to select · ↑/↓ to navigate · Esc to cancel"]
        box = ["┌" + "─" * 42 + "┐"] + ["│ preview" + " " * 34 + "│"] * max(4, len(left)) + ["└" + "─" * 42 + "┘"]
        left += [""] * (len(box) - len(left))
        out += [l.ljust(34) + b for l, b in zip(left, box)]
        return out + ["", " " * 34 + "Notes: press n to add notes", "", rule, chat + "Chat about this", "",
                      "Enter to select · ↑/↓ to navigate · n to add notes · Esc to cancel"]

    def send(self, data, wait=0.8):
        self.keys.append(data)
        if self.chat or self.at >= len(self.qs):
            return
        _q, labels, previews = self.qs[self.at]
        if data == b"\x1b[B":
            self.cur = min(self.cur + 1, len(labels))
        elif data.isdigit() and int(data) <= len(labels) and not self.stuck:
            self.cur = int(data) - 1
            if not previews:
                self.select()
        elif data == b"\r":
            if self.cur == len(labels):
                self.chat = True
            else:
                self.select()

    def select(self):
        self.answers[self.at] = self.cur
        self.at, self.cur = self.at + 1, 0

    def pump(self, seconds, until=None):
        return until is None

    def mark(self):
        return 0

    def text(self, since=0):
        return "".join("".join(self.lines()).split())

    def screen_text(self):
        return self.text()


class PressAnswersTest(unittest.TestCase):
    LAYOUT = (["Which layout?"], [["Alpha"], ["Beta"], ["Gamma"]], True)
    LONG = (["You are designing the main screen for a companion app that lets people watch long running", "coding sessions,"
             " answer prompts, read replies and send messages while away from their desk. Which", "layout comes first?"],
            [["Bottom sheet with actions", "reachable by your thumb"], ["Full screen cards that", "you swipe between sessions"]],
            True)

    def press(self, tui, answers):
        qs = [{"question": " ".join(q), "options": [{"label": " ".join(l)} for l in labels]} for q, labels, _p in tui.qs]
        return h.press_answers(tui, qs, qs, h.question_plan(qs, answers))

    def test_enter_selects_next_to_a_preview_pane(self):
        for choice in range(3):
            tui = PickerTui([self.LAYOUT])
            self.assertIsNone(self.press(tui, [{"choices": [choice]}]))
            self.assertEqual(tui.answers, {0: choice})

    def test_a_digit_alone_selects_in_the_plain_list(self):
        tui = PickerTui([(self.LAYOUT[0], self.LAYOUT[1], False)])
        self.press(tui, [{"choices": [1]}])
        self.assertEqual((tui.answers, tui.keys), ({0: 1}, [b"2"]))

    def test_long_question_with_wrapped_labels_then_a_plain_one(self):
        tui = PickerTui([self.LONG, (["Which palette?"], [["Ocean"], ["Forest"]], False)])
        self.press(tui, [{"choices": [1]}, {"choices": [0]}])
        self.assertEqual(tui.answers, {0: 1, 1: 0})
        self.assertEqual(tui.keys, [b"2", b"\r", b"1", b"1"])  # the last one is "Submit answers"

    def test_typed_answer_next_to_a_preview_pane_goes_as_a_message(self):
        # There is no "Type something" row: the old keys (4, paste, Enter) picked the option under the cursor.
        tui = PickerTui([self.LAYOUT])
        self.assertEqual(self.press(tui, [{"other": "Make it round"}]), "Make it round")
        self.assertEqual((tui.answers, tui.chat), ({}, True))
        tui = PickerTui([self.LAYOUT, (["Which palette?"], [["Ocean"], ["Forest"]], True)])
        self.assertEqual(self.press(tui, [{"choices": [1]}, {"other": "Grey"}]),
                         "Which layout?\n→ Beta\nWhich palette?\n→ Grey")
        self.assertTrue(tui.chat)

    def test_no_enter_when_the_cursor_is_not_on_the_choice(self):
        tui = PickerTui([self.LAYOUT], stuck=True)
        with self.assertRaises(h.HelperError):
            self.press(tui, [{"choices": [2]}])
        self.assertNotIn(b"\r", tui.keys)


class TabWalkTest(unittest.TestCase):
    """2.1.292 writes the tool_use only once answered and a passive read sees one tab: the rest come from a walk."""
    ST = {"needs": "q-walk", "block": {"questions": [{"question": q["question"], "options": q["options"]} for q in QS]}}

    def test_pending_question_walks_the_tabs_it_could_not_see(self):
        import json
        tui = DiffTui(0, multi=(0, 1, 2))
        walks = []

        def walk(key, qs):
            walks.append(key)
            h.walk_question_tabs("walkagent", key, qs, lambda: tui)
        p = h.question_pending("walkagent", self.ST, None, tui.lines, walk)
        self.assertFalse(json.loads(p["inputJson"])["multiSelectKnown"])  # this read saw only the first tab
        self.assertEqual(tui.at, 0)  # back where it was
        p2 = h.question_pending("walkagent", self.ST, None, tui.lines, walk)
        inp = json.loads(p2["inputJson"])
        self.assertTrue(inp["multiSelectKnown"])
        self.assertEqual([(q["header"], q["multiSelect"]) for q in inp["questions"]],
                         [("Build plan", True), ("Unread zip", True), ("Clock reset", True)])
        self.assertEqual(len(walks), 1)
        self.assertEqual(p2["toolUseId"], p["toolUseId"])

    def test_walk_returns_to_the_tab_that_was_showing(self):
        tui = DiffTui(1, multi=(2,))
        seen = h.walk_question_tabs("walkagent2", "k", QS, lambda: tui)
        self.assertEqual(tui.at, 1)
        self.assertEqual(dict((i, f["multiSelect"]) for i, f in seen.items()), {"0": False, "1": False, "2": True})
        self.assertNotIn(b"\r", tui.sent)  # nothing chosen

    def test_only_what_is_below_the_tab_bar_counts(self):
        # the prompt above may quote every question and option
        above = [" ".join(q["question"] + " " + " ".join(o["label"] for o in q["options"]) for q in QS)]
        for i in range(len(QS)):
            text = "".join(above + tab_screen(i, multi=(2,))).replace(" ", "")
            self.assertEqual(h.current_question(text, QS), (i, i == 2))

    def test_question_with_no_job_dir_and_no_transcript_is_read_off_the_screen(self):
        # A session claimed from the daemon's spare has no state.json, and 2.1.33x writes the AskUserQuestion
        # to the transcript only once answered: the phone showed a bare "Chat about this" dialog card.
        import json
        tui = DiffTui(1, multi=(0,))
        reads = []

        def read_all(since):
            reads.append(since)
            qs = h.read_questions_from_tui(lambda: tui)
            h.ensure_dir(os.path.dirname(h.qcache_path("spareagent")))
            h.write_json_atomic(h.qcache_path("spareagent"), {"questions": qs, "status_at": since, "fromScreen": True})
        self.assertIsNone(h.question_pending("spareagent", {}, None, tui.lines, None, 111, read_all))
        self.assertEqual(reads, [111])
        self.assertEqual(tui.at, 1)  # back on the tab that was showing
        p = h.question_pending("spareagent", {}, None, tui.lines, None, 111, read_all)
        inp = json.loads(p["inputJson"])
        self.assertTrue(inp["multiSelectKnown"])
        self.assertEqual([(q["header"], q["multiSelect"]) for q in inp["questions"]],
                         [("Build plan", True), ("Unread zip", False), ("Clock reset", False)])
        self.assertEqual(reads, [111])
        # a later wait in the same session never reuses that read
        self.assertIsNone(h.question_pending("spareagent", {}, None, tui.lines, None, 222, lambda s: None))

    def test_screen_read_waits_for_a_slow_repaint_and_returns_to_its_tab(self):
        # A busy session repainted after the walk had looked: it stopped at the third tab and went back one short.
        tui = DiffTui(1)
        tui.lag = True
        qs = h.read_questions_from_tui(lambda: tui)
        self.assertEqual([q["question"] for q in qs], [q["question"] for q in QS])
        self.assertEqual(tui.at, 1)

    def test_one_question_with_a_header_chip_and_no_tab_bar(self):
        # 2.1.332: a lone question draws "☐ Confirm" above it and no Submit tab bar; the rule between its options
        # and "Chat about this" must not be taken for the start of the question
        lines = ["  - Labels: enhancement", "", "  ---", "─" * 100, " ☐ Confirm", "",
                 "│ Create the issue as drafted above (title: \"Hebrew text is harsh\",",
                 "│ priority High)?", "", "❯ 1. Approve and create", "     Create the GitHub issue as drafted",
                 "  2. Revise", "     Tell me what to change", "  3. Cancel", "  4. Type something.", "─" * 100,
                 "  5. Chat about this", "", "Enter to select · ↑/↓ to navigate · Esc to cancel"]
        q = h.screen_question_shown(lines)
        self.assertEqual(q["question"], "Create the issue as drafted above (title: \"Hebrew text is harsh\", priority High)?")
        self.assertEqual(q["tabs"], ["Confirm"])
        self.assertEqual([o["label"] for o in q["options"]], ["Approve and create", "Revise", "Cancel"])
        import json
        p = h.question_pending("loneagent", {}, None, lambda: lines, None, 5, lambda s: self.fail("walked"))
        inp = json.loads(p["inputJson"])
        self.assertEqual((inp["questions"][0]["header"], inp["questions"][0]["multiSelect"]), ("Confirm", False))

    def test_options_with_previews_drawn_side_by_side(self):
        # 2.1.332: options that carry a preview sit in a narrow left column (labels wrap) with the preview boxed to
        # their right, and "Chat about this" has no number. The phone showed a bare "Chat about this" dialog card.
        W = 200
        box = ["\u250c" + "\u2500" * 50 + "\u2510", "\u2502 Violations (12)" + " " * 34 + "\u2502",
               "\u2502 contract.docx   3 violations   Awaiting review   \u2502", "\u2514" + "\u2500" * 50 + "\u2518"]
        left = ["\u276f 1. Nav = Violations, row =", "    file (Recommended)", "  2. Each Review becomes a",
                "    Violation"]
        lines = ["Earlier text", "\u2500" * W, "\u2190  \u2610 Queue unit  \u2610 Item term  \u2714 Submit  \u2192", "",
                 "\u2502 What is the thing in the queue called after the rename?", ""]
        lines += [l.ljust(34) + b for l, b in zip(left, box)]
        lines += ["", " " * 34 + "Notes: press n to add notes", "", "\u2500" * W, "  Chat about this", "",
                  "Enter to select \u00b7 \u2191/\u2193 to navigate \u00b7 n to add notes \u00b7 Tab to switch questions"]
        q = h.screen_question_shown(lines)
        self.assertEqual(q["question"], "What is the thing in the queue called after the rename?")
        self.assertEqual(q["options"], [{"label": "Nav = Violations, row = file (Recommended)", "description": ""},
                                        {"label": "Each Review becomes a Violation", "description": ""}])
        self.assertEqual(q["tabs"], ["Queue unit", "Item term"])

    def test_answering_a_later_lone_question_ignores_an_earlier_cached_one(self):
        # The draft above the confirm question quoted the earlier question's words: the fuzzy match took the old
        # 4-question cache and the phone's one answer could not be typed.
        old = [{"question": "What makes Hebrew text tiring today?", "multiSelect": True,
                "options": [{"label": "Too dark"}, {"label": "Too small"}]},
               {"question": "Where does it hurt most?", "options": [{"label": "Everywhere"}]}]
        h.ensure_dir(os.path.dirname(h.qcache_path("lateragent")))
        h.write_json_atomic(h.qcache_path("lateragent"), {"questions": old, "status_at": 1, "fromScreen": True})
        lines = ["Draft: What makes Hebrew text tiring today? Too dark, Too small. Where does it hurt most? Everywhere",
                 "─" * 100, " ☐ Confirm", "", "│ Create the issue as drafted?", "", "❯ 1. Approve and create",
                 "  2. Cancel", "  3. Type something.", "─" * 100, "  4. Chat about this"]

        class StillTui(object):
            def lines(self):
                return lines

            def close(self):
                pass
        qs, multi = h.ensure_multi("lateragent", {}, StillTui)
        self.assertEqual([q["question"] for q in qs], ["Create the issue as drafted?"])
        self.assertEqual(multi, [False])

    def test_a_lone_question_is_not_one_of_an_earlier_set_with_the_same_words(self):
        both = [{"question": "Which layout?"}, {"question": "Which palette?"}]
        self.assertFalse(h.question_in({"question": "Which layout?", "tabs": ["Layout"]}, both))
        self.assertTrue(h.question_in({"question": "Which layout?", "tabs": ["Layout", "Palette"]}, both))

    def test_a_permission_prompt_is_not_read_as_a_question(self):
        lines = ["Bash command", "", "  rm -rf build", "", "Do you want to proceed?", "❯ 1. Yes", "  2. No", "",
                 "Esc to cancel"]
        self.assertIsNone(h.screen_question_shown(lines))
        self.assertIsNone(h.question_pending("permagent", {}, None, lambda: lines, None, 1, lambda s: None))

    def test_ensure_multi_without_job_dir_checks_the_cache_against_the_screen(self):
        tui = DiffTui(0)
        stale = [{"question": "Something asked earlier?", "options": [{"label": "Keep the old plan"}, {"label": "Drop the old plan"}],
                  "multiSelect": True}]
        h.ensure_dir(os.path.dirname(h.qcache_path("staleagent")))
        h.write_json_atomic(h.qcache_path("staleagent"), {"questions": stale, "status_at": None})
        qs, multi = h.ensure_multi("staleagent", {}, lambda: tui)
        self.assertEqual([q["question"] for q in qs], [q["question"] for q in QS])
        self.assertEqual(multi, [False, False, False])

    def test_one_walk_per_question_block(self):
        self.assertTrue(h.claim_tab_walk("walkagent3", "k1"))
        self.assertFalse(h.claim_tab_walk("walkagent3", "k1"))
        self.assertTrue(h.claim_tab_walk("walkagent3", "k2"))


class TypeSomethingTui(object):
    """A multi-select question as 2.1.339 draws it: ↑ wraps from the first option to "Type something else", whose
    footer offers "ctrl+g to edit in VS Code". Each move writes only the cells that changed, so the footer arrives
    as "trl+g to editin VS Code" (its c and a space were already on the screen)."""

    OPTS = ["Table", "List", "Prose"]

    def __init__(self):
        self.cur = 0
        self.sent = []
        self.buf = bytearray()
        self.screen, self.screen_fed = h.Screen(ROWS, COLS), 0
        import codecs
        self.screen_dec = codecs.getincrementaldecoder("utf-8")("replace")
        self.buf.extend(("\x1b[2J\x1b[H" + "\r\n".join(self.draw()).rstrip()).encode("utf-8"))

    def draw(self):
        lines = ["  Ask  Color ✔   Format   Submit", "", "  Format?"]
        for n, o in enumerate(self.OPTS + ["Type something else"]):
            lines.append(("  ❯ " if n == self.cur else "    ") + "%d. [ ] %s" % (n + 1, o))
        lines += ["       Next", ""]
        if self.cur == len(self.OPTS):
            lines.append("  ↑/↓ to navigate · Enter to confirm · ctrl+g to edit in VS Code · Esc to cancel")
        else:
            lines.append("  ↑/↓ to navigate · ←/→ to switch · Space to toggle · Esc to cancel")
        lines += [""] * (ROWS - len(lines))
        return [l[:COLS].ljust(COLS) for l in lines[:ROWS]]

    def send(self, data, wait=0.8):
        self.sent.append(data)
        before = self.draw()
        if data == b"\x1b[A":
            self.cur = (self.cur - 1) % (len(self.OPTS) + 1)
        after = self.draw()
        out = []
        for r in range(ROWS):
            for c in range(COLS):
                if before[r][c] != after[r][c]:
                    out.append("\x1b[%d;%dH%s" % (r + 1, c + 1, after[r][c]))
        self.buf.extend("".join(out).encode("utf-8"))

    def pump(self, seconds, until=None):
        return until is None

    def mark(self):
        return len(self.buf)

    text = h.DaemonTui.text
    lines = h.DaemonTui.lines
    screen_text = h.DaemonTui.screen_text


class FocusTypeSomethingTest(unittest.TestCase):
    def test_reaches_the_row_when_the_footer_is_repainted_in_pieces(self):
        tui = TypeSomethingTui()
        m = tui.mark()
        h.focus_type_something(tui, 3)
        self.assertEqual(tui.cur, 3)
        self.assertEqual(tui.sent, [b"\x1b[A"])
        self.assertNotIn("ctrl+gtoedit", tui.text(m))  # the raw output alone never says it

    def test_already_on_the_row_presses_nothing(self):
        tui = TypeSomethingTui()
        tui.send(b"\x1b[A")
        tui.sent = []
        h.focus_type_something(tui, 3)
        self.assertEqual(tui.sent, [])


RULE = "─" * 120
FOOT = "  ↑/↓ to navigate · ←/→ to switch · Enter to select · Esc to cancel"


class Screen339Test(unittest.TestCase):
    """The question screens of 2.1.339, as captured: no arrows or boxes on the tab bar, no "Chat about this"."""

    TWO = ["Earlier output", RULE, "  Ask  Color ✔   Format   Submit", "", "  Format?", "",
           "  ❯ 1. [ ] Table", "           Table", "    2. [✔] List", "           List", "    3. [ ] Prose",
           "           Prose", "    4. [ ] Type something else", "       Next", "",
           "  ↑/↓ to navigate · ←/→ to switch · Space to toggle · Esc to cancel"]
    ONE = ["Earlier output", RULE, "  Ask · Pick", "", "  Which sides?", "", "  ❯ 1. [ ] North",
           "           North side", "    2. [ ] South", "           South side", "    3. [ ] Type something else",
           "       Submit", "", "  ↑/↓ to navigate · Space to toggle · Esc to cancel"]
    SINGLE = ["Earlier output", RULE, "  Ask  Color   Format   Submit", "", "  Color?", "", "  ❯ 1. Red",
              "       Red", "    2. Blue", "       Blue", "    3. Type something else", "", FOOT]
    REVIEW = ["Earlier output", RULE, "  Ask  Color ✔   Format ✔   Submit", "", "  Color:   Red",
              "  Format:  List", "", "  ❯ 1. Submit answers", "    2. Cancel", "", FOOT]

    def test_tab_bar(self):
        q = h.screen_question_shown(self.TWO)
        self.assertEqual((q["question"], q["tabs"], q["multiSelect"]), ("Format?", ["Color", "Format"], True))
        self.assertEqual([o["label"] for o in q["options"]], ["Table", "List", "Prose"])

    def test_single_select_tab(self):
        q = h.screen_question_shown(self.SINGLE)
        self.assertEqual((q["question"], q["multiSelect"]), ("Color?", False))
        self.assertEqual([o["label"] for o in q["options"]], ["Red", "Blue"])

    def test_one_question_with_a_header(self):
        q = h.screen_question_shown(self.ONE)
        self.assertEqual((q["question"], q["tabs"]), ("Which sides?", ["Pick"]))
        self.assertEqual([o["description"] for o in q["options"]], ["North side", "South side"])

    def test_the_submit_review_is_no_question(self):
        self.assertIsNone(h.parse_question_screen(self.REVIEW))
        qs = [{"question": "Color?", "options": [{"label": "Red"}, {"label": "Blue"}]}]
        self.assertEqual(h.question_on(self.REVIEW, qs), (None, None))

    def test_a_line_saying_ask_is_no_tab_bar(self):
        self.assertIsNone(h.question_bar("  Ask the user what to do next"))
        self.assertIsNone(h.question_bar("Ask"))


if __name__ == "__main__":
    unittest.main()
