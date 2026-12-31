#!/usr/bin/env python3
"""emulator_fork_check.py: forking a conversation from the chat page, on the
test emulator, against a throwaway host on this Mac.

It holds that Fork under a message of the person's opens a copy with the turns
before it, in a new window, its words in the box and none of them sent; that
the copy names its original and a tap there goes back; that Fork on a turn's
card opens a copy with that turn, beside; that the top bar's menu copies all of
it; that before the first message it is a new conversation, which says nothing
was said yet; and that the original's file and agent are left as they were.

The host is emulator_resume_check.py's, with the made-up conversation and the
stand-in `claude` of the desktop repository's fork checks.

    scripts/emulator_fork_check.py [folder for screenshots and a film]

The emulator running and the APK built. ANDROID_APK and HOST_PROGRAM choose others.
"""

import os
import re
import stat
import sys

sys.path[:0] = [os.path.dirname(os.path.realpath(__file__))]
import emulator_resume_check as resume_check  # noqa: E402

# TuiForkCheck first: both have a run_check.
sys.path[:0] = [os.path.join(resume_check.DESKTOP_TOOLS, "TuiForkCheck"), os.path.join(resume_check.DESKTOP_TOOLS, "ForkCheck")]
from made_turns import SOURCE_ID, write_turns  # noqa: E402
from run_check import CLAUDE_TEXT, STAND_IN  # noqa: E402


class ForkCheck(resume_check.ResumeCheck):
    film_name = "fork"

    def start_agents(self):
        self.log_folder = os.path.join(self.run_folder, "logs")
        program_folder = os.path.join(self.run_folder, "bin")
        os.makedirs(self.log_folder)
        os.makedirs(program_folder)
        self.source_path = write_turns(self.far_home, self.work_folder)
        with open(self.source_path, encoding="utf-8") as source_file:
            self.source_text = source_file.read()
        claude_path = os.path.join(program_folder, "claude")
        with open(claude_path, "w", encoding="utf-8") as claude_file:
            claude_file.write(CLAUDE_TEXT.format(python_program=sys.executable, stand_in=STAND_IN, log_folder=self.log_folder))
        os.chmod(claude_path, os.stat(claude_path).st_mode | stat.S_IXUSR)
        # The login shell a copy starts in puts the system's folders first.
        with open(os.path.join(self.far_home, ".zshrc"), "w", encoding="utf-8") as shell_file:
            shell_file.write(f"export PATH='{program_folder}:{self.tmux_server.environment['PATH']}'\n")
        self.source_pane, self.source_window = self.tmux_server.run_tmux(
            "new-session", "-d", "-P", "-F", "#{pane_id} #{window_id}", "-s", "probe", "-n", "source", "-x", "120", "-y", "45", "-c", self.work_folder, claude_path, "--resume", SOURCE_ID).split()

    def sent_keys(self):
        return sorted(os.listdir(self.log_folder))

    def list_windows(self):
        return self.tmux_server.run_tmux("list-windows", "-a", "-F", "#{window_id} #{window_panes}").split("\n")

    def tap_fork(self, beside_text, place_text):
        """The Fork on the same line as this text."""
        node_rows = self.phone_screen.read_nodes()
        beside_row = next(node_row for node_row in node_rows if re.search(beside_text, node_row[2]))
        fork_row = min((node_row for node_row in node_rows if node_row[2] == "Fork"), key=lambda node_row: abs(node_row[1] - beside_row[1]))
        resume_check.run_adb("shell", "input", "tap", str(fork_row[0]), str(fork_row[1]))
        self.phone_screen.find_node("^Fork below$")
        self.keep_shot(f"menu-{place_text}".replace(" ", "-"))
        return self.phone_screen.tap_node(f"^{place_text}$")

    def scroll_up(self):
        resume_check.run_adb("shell", "input", "swipe", "500", "700", "500", "1500", "300")

    def check_app(self):
        phone_screen = self.phone_screen
        self.check_that("the APK is installed", "Success" in resume_check.run_adb("install", "-r", resume_check.APK_PATH, most_seconds=120))
        self.open_agent_list()
        phone_screen.tap_node("^Parser rewrite$", 40)
        self.check_that("the page shows the conversation", phone_screen.find_node("^answer three", 30) and phone_screen.find_node("^Commands$"))
        self.keep_shot("source")

        self.start_film()
        self.check_that("Fork is under a message, with three places", self.tap_fork("^#3 ", "Fork to a new window"))
        self.check_that("the copy opens, and names its original", phone_screen.find_node("Forked from “Parser rewrite”", 30))
        self.check_that("with the words in its box", any(node_row[2] == "rewrite it with a regex" and "EditText" in node_row[4] for node_row in phone_screen.read_nodes()))
        self.keep_shot("copy-from-message")
        shown_texts = phone_screen.shown_texts()
        self.check_that("the turns before it and not its own", "answer two" in shown_texts and not any("answer three" in one_text for one_text in shown_texts) and shown_texts.count("rewrite it with a regex") == 1)
        self.check_that("in a window of its own", len(self.list_windows()) == 2)
        phone_screen.tap_node("Forked from “Parser rewrite”")
        self.check_that("a tap on the original's name goes to it", phone_screen.find_node("^answer three"))
        self.finish_film()

        self.scroll_up()
        self.check_that("Fork is on a turn's card", self.fork_turn("answer two", "Fork beside"))
        self.check_that("the copy has that turn", phone_screen.find_node("Forked from “Parser rewrite”", 30) and phone_screen.find_node("^answer two$"))
        self.keep_shot("copy-from-turn")
        shown_texts = phone_screen.shown_texts()
        self.check_that("and nothing after it, nor in the box", not any("answer three" in one_text for one_text in shown_texts) and "rewrite it with a regex" not in shown_texts)
        self.check_that("in a pane beside", f"{self.source_window} 2" in self.list_windows())
        phone_screen.tap_node("Forked from “Parser rewrite”")
        phone_screen.find_node("^answer three")

        phone_screen.tap_node("^Split$")
        self.keep_shot("menu-split")
        phone_screen.tap_node("^Fork to a new window$")
        self.check_that("the top bar's menu copies all of it", phone_screen.find_node("Forked from “Parser rewrite”", 30) and phone_screen.find_node("^answer three"))
        phone_screen.tap_node("Forked from “Parser rewrite”")
        phone_screen.is_gone("Forked from")

        self.scroll_up()
        self.tap_fork("^#1 ", "Fork to a new window")
        self.check_that("before the first message: a new conversation, and it says so", phone_screen.find_node("^Nothing said yet. Type below.$", 30))
        self.check_that("with the words in its box", any(node_row[2] == "ask one" and "EditText" in node_row[4] for node_row in phone_screen.read_nodes()))
        self.keep_shot("copy-from-first")
        with open(self.source_path, encoding="utf-8") as source_file:
            self.check_that("the original's file is as it was", source_file.read() == self.source_text)
        self.check_that("and no key reached any agent", self.sent_keys() == [])

    def fork_turn(self, answer_text, place_text):
        """The Fork on the card under this answer: the first one below it."""
        node_rows = self.phone_screen.read_nodes()
        answer_row = next(node_row for node_row in node_rows if node_row[2] == answer_text)
        fork_row = min((node_row for node_row in node_rows if node_row[2] == "Fork" and node_row[1] > answer_row[1]), key=lambda node_row: node_row[1])
        resume_check.run_adb("shell", "input", "tap", str(fork_row[0]), str(fork_row[1]))
        self.phone_screen.find_node("^Fork below$")
        self.keep_shot("menu-turn")
        return self.phone_screen.tap_node(f"^{place_text}$")


if __name__ == "__main__":
    sys.exit(resume_check.run_checks(ForkCheck))
