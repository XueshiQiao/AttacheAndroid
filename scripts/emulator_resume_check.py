#!/usr/bin/env python3
"""emulator_resume_check.py: going back to an earlier conversation from the
chat page, on the test emulator, against a throwaway host on this Mac.

It holds that Commands > /resume and a bare /resume sent open the page's list
and reach the agent not at all; that a search narrows it; that a tap is sent
as one `/resume <id>` and the page then shows that conversation; that a
`/resume <id>` sent whole is not left "Not confirmed yet"; that a question of
Claude's own is shown and answered on the page, as a panel and as a menu; that
a working agent is left alone and it is said; and that a conversation open in
another window is gone to.

The host is the one of emulator-check.sh, whose head says what makes it safe:
an sshd of its own on the loopback, a scratch HOME, and `tmux -L
attache-mobile-test -f /dev/null`. The stand-in Claude and the conversations
are the desktop repository's (Tools/TuiResumeCheck, beside this one).

    scripts/emulator_resume_check.py [folder for screenshots]

The emulator running and the APK built. ANDROID_APK and HOST_PROGRAM choose others.
"""

import base64
import html
import json
import os
import platform
import re
import signal
import subprocess
import sys
import tempfile
import time

HOME_FOLDER = os.path.expanduser("~")
REPOSITORY_ROOT = os.path.dirname(os.path.dirname(os.path.realpath(__file__)))
DESKTOP_TOOLS = os.path.join(os.path.dirname(REPOSITORY_ROOT), "Attache", "Tools")
sys.path[:0] = [DESKTOP_TOOLS, os.path.join(DESKTOP_TOOLS, "ResumeCheck")]

from made_transcripts import saved_id, write_transcripts  # noqa: E402
from tmux_check import TMUX_PROGRAM, CheckList, ThrowawayServer  # noqa: E402

ADB_PROGRAM = os.path.join(HOME_FOLDER, "Library/Android/sdk/platform-tools/adb")
APP_PACKAGE = "me.xueshi.attache"
APK_PATH = os.environ.get("ANDROID_APK", os.path.join(REPOSITORY_ROOT, "app/build/outputs/apk/oss/debug/app-oss-debug.apk"))
HOST_BUILD = "darwin-arm64" if platform.machine() == "arm64" else "darwin-x86_64"
HOST_PROGRAM = os.environ.get("HOST_PROGRAM", os.path.join(os.path.dirname(DESKTOP_TOOLS), "host/dist", HOST_BUILD, "attache-host"))
SOCKET_NAME = "attache-mobile-test"
HOST_NICKNAME = f"tmux -L {SOCKET_NAME} probe"
SSHD_PORT = 2299
CLIENT_KEY_ID = "aaaaaaaa-0000-0000-0000-000000000002"


class CheckStopped(Exception):
    pass


def run_adb(*adb_arguments, as_bytes=False, most_seconds=60):
    adb_run = subprocess.run([ADB_PROGRAM, *adb_arguments], capture_output=True, timeout=most_seconds, stdin=subprocess.DEVNULL)
    return adb_run.stdout if as_bytes else adb_run.stdout.decode("utf-8", "replace").replace("\r", "")


def query_database(sql_text):
    return run_adb("shell", f'run-as {APP_PACKAGE} sqlite3 databases/connectbot.db "{sql_text}"')


class PhoneScreen:
    """The app's screen as (x, y, text, description, class) rows."""

    def read_nodes(self):
        run_adb("shell", "uiautomator", "dump", "/sdcard/attache-ui.xml")
        node_rows = []
        for node_match in re.finditer(r"<node [^>]*>", run_adb("exec-out", "cat", "/sdcard/attache-ui.xml")):
            node_values = dict(re.findall(r'([\w-]+)="([^"]*)"', node_match.group(0)))
            edge_values = [int(edge_text) for edge_text in re.findall(r"-?\d+", node_values.get("bounds", ""))]
            if len(edge_values) == 4:
                centre_place = ((edge_values[0] + edge_values[2]) // 2, (edge_values[1] + edge_values[3]) // 2)
                node_rows.append((*centre_place, html.unescape(node_values.get("text", "")), html.unescape(node_values.get("content-desc", "")), node_values.get("class", "")))
        return node_rows

    def find_node(self, text_pattern, most_seconds=20.0):
        give_up_at = time.monotonic() + most_seconds
        while True:
            for node_row in self.read_nodes():
                if any(re.search(text_pattern, node_text) for node_text in node_row[2:]):
                    return node_row
            if time.monotonic() > give_up_at:
                return None
            time.sleep(0.3)

    def is_gone(self, text_pattern, most_seconds=10.0):
        give_up_at = time.monotonic() + most_seconds
        while time.monotonic() < give_up_at:
            if not any(re.search(text_pattern, node_text) for node_row in self.read_nodes() for node_text in node_row[2:]):
                return True
            time.sleep(0.3)
        return False

    def tap_node(self, text_pattern, most_seconds=20.0):
        found_node = self.find_node(text_pattern, most_seconds)
        if found_node:
            run_adb("shell", "input", "tap", str(found_node[0]), str(found_node[1]))
            time.sleep(0.4)
        return bool(found_node)

    def type_text(self, plain_text):
        run_adb("shell", "input", "text", plain_text.replace(" ", "%s"))
        # The keyboard slides the box up as it opens.
        time.sleep(1.2)

    def shown_texts(self):
        return [node_text for node_row in self.read_nodes() for node_text in node_row[2:4] if node_text]


class ResumeCheck:
    film_name = "resume"

    def __init__(self, run_folder, shots_folder):
        self.check_list, self.phone_screen, self.shots_folder = CheckList(), PhoneScreen(), shots_folder
        self.run_folder = run_folder
        self.far_home, self.work_folder = os.path.join(run_folder, "home"), os.path.join(run_folder, "w")
        self.key_log, self.status_file = os.path.join(run_folder, "keys.log"), os.path.join(run_folder, "status")
        self.far_host = os.path.join(self.far_home, ".local/bin/attache-host")
        self.tmux_server = ThrowawayServer(SOCKET_NAME, self.far_home, ASKS_FIRST=f"{saved_id(6)}=idle-panel,{saved_id(8)}=idle-menu", STATUS_FILE=self.status_file)
        # The app's test host names this very socket.
        self.tmux_server.socket_name = SOCKET_NAME
        self.sshd_process = self.film_process = None

    def start_host(self):
        os.makedirs(os.path.dirname(self.far_host))
        os.makedirs(self.work_folder)
        subprocess.run(["/bin/cp", HOST_PROGRAM, self.far_host], check=True, timeout=30)
        self.start_agents()
        self.start_sshd()

    def start_agents(self):
        write_transcripts(self.far_home, self.work_folder)
        stand_in = [sys.executable, os.path.join(DESKTOP_TOOLS, "TuiResumeCheck/stand_in_claude.py")]
        self.agent_pane = self.tmux_server.run_tmux(
            "new-session", "-d", "-P", "-F", "#{pane_id}", "-s", "probe", "-n", "resumehere", "-x", "120", "-y", "45", "-c", self.work_folder, *stand_in, saved_id(1), self.key_log)
        self.tmux_server.run_tmux("new-window", "-d", "-t", "probe:", "-n", "elsewhere", "-c", self.work_folder, *stand_in, saved_id(3), self.key_log + ".other")

    def start_sshd(self):
        socket_path = self.tmux_server.run_tmux("display-message", "-p", "#{socket_path}")
        run_adb("shell", "am", "force-stop", APP_PACKAGE)
        client_key = os.path.join(self.run_folder, "client.key")
        with open(os.open(client_key, os.O_CREAT | os.O_WRONLY, 0o600), "w", encoding="utf-8") as key_file:
            key_file.write(query_database(f"select private_key from pubkeys where id='{CLIENT_KEY_ID}'"))
        public_key = subprocess.run(["ssh-keygen", "-y", "-f", client_key], capture_output=True, text=True, check=True, timeout=20).stdout
        with open(os.path.join(self.run_folder, "authorized_keys"), "w", encoding="utf-8") as open_file:
            open_file.write(public_key)
        host_key = os.path.join(self.run_folder, "hostkey")
        subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", host_key], check=True, timeout=20)
        with open(host_key + ".pub", encoding="utf-8") as open_file:
            key_hex = base64.b64decode(open_file.read().split()[1]).hex()
        query_database(f"update known_hosts set host_key=X'{key_hex}' where port={SSHD_PORT}")
        sshd_config = os.path.join(self.run_folder, "sshd_config")
        with open(sshd_config, "w", encoding="utf-8") as open_file:
            open_file.write("\n".join([
                "ListenAddress localhost", f"Port {SSHD_PORT}", f"HostKey {host_key}", f"AuthorizedKeysFile {self.run_folder}/authorized_keys",
                "PasswordAuthentication no", "KbdInteractiveAuthentication no", "UsePAM no", "StrictModes no", "PidFile none",
                f"SetEnv HOME={self.far_home} ATTACHE_TMUX_SOCKET={SOCKET_NAME} TMUX={socket_path},0,0", ""]))
        self.sshd_process = subprocess.Popen(["/usr/sbin/sshd", "-D", "-f", sshd_config, "-E", os.path.join(self.run_folder, "sshd.log")])

    def stop_all(self):
        """The app first, then what it was attached to."""
        run_adb("shell", "am", "force-stop", APP_PACKAGE)
        if os.path.exists(self.far_host):
            subprocess.run([self.far_host, "daemon", "stop"], env={**self.tmux_server.environment, "ATTACHE_TMUX_SOCKET": SOCKET_NAME}, capture_output=True, timeout=20)
        if self.sshd_process:
            self.sshd_process.terminate()
            self.sshd_process.wait(timeout=10)
        self.tmux_server.stop_server()
        # The daemon's watches end a moment after it.
        time.sleep(2)

    def sent_keys(self):
        if not os.path.exists(self.key_log):
            return []
        with open(self.key_log, encoding="utf-8") as open_file:
            return open_file.read().splitlines()

    def check_that(self, what_holds, did_hold):
        """Stops at the first failure: each check goes on from the one before."""
        seen_instead = ""
        if not did_hold:
            self.keep_shot("failed")
            with open(os.path.join(self.run_folder, "sshd.log"), encoding="utf-8") as open_file:
                sshd_lines = open_file.read().splitlines()[-4:]
            seen_instead = "\n".join([*self.phone_screen.shown_texts()[-30:], f"keys: {self.sent_keys()}", *sshd_lines])
        if not self.check_list.check_that(what_holds, bool(did_hold), seen_instead):
            raise CheckStopped

    def keep_shot(self, shot_name):
        if self.shots_folder:
            os.makedirs(self.shots_folder, exist_ok=True)
            with open(os.path.join(self.shots_folder, f"phone-{shot_name}.png"), "wb") as shot_file:
                shot_file.write(run_adb("exec-out", "screencap", "-p", as_bytes=True))

    def start_film(self):
        """What follows, to look at frame by frame."""
        if self.shots_folder:
            self.film_process = subprocess.Popen([ADB_PROGRAM, "shell", "screenrecord", "--time-limit", "60", "/sdcard/attache-resume.mp4"], stdin=subprocess.DEVNULL)
            time.sleep(1)

    def finish_film(self):
        if self.film_process:
            time.sleep(1)
            run_adb("shell", "pkill", "-INT", "screenrecord")
            self.film_process.wait(timeout=20)
            time.sleep(1)
            run_adb("pull", "/sdcard/attache-resume.mp4", os.path.join(self.shots_folder, f"phone-{self.film_name}.mp4"))
            run_adb("shell", "rm", "/sdcard/attache-resume.mp4")

    def open_list(self):
        self.phone_screen.tap_node("^Commands$")
        self.phone_screen.tap_node("^/resume$")
        return self.phone_screen.find_node("^Resume a conversation$") and self.phone_screen.find_node("^Here now$")

    def send_words(self, plain_text):
        self.phone_screen.tap_node("EditText")
        self.phone_screen.type_text(plain_text)
        return self.phone_screen.tap_node("^Send$")

    def open_agent_list(self):
        run_adb("shell", "am", "start", "-n", f"{APP_PACKAGE}/org.connectbot.ui.MainActivity")
        host_node = self.phone_screen.find_node(f"^{re.escape(HOST_NICKNAME)}$", 30)
        self.check_that("the test host is there", host_node)
        # Its own button for the chat mode, whichever mode it was last opened in.
        chat_buttons = [node_row for node_row in self.phone_screen.read_nodes() if node_row[3] == "Open as chat"]
        nearest_button = min(chat_buttons, key=lambda node_row: abs(node_row[1] - host_node[1]))
        run_adb("shell", "input", "tap", str(nearest_button[0]), str(nearest_button[1]))

    def check_app(self):
        phone_screen = self.phone_screen
        install_text = run_adb("install", "-r", APK_PATH, most_seconds=120)
        self.check_that("the APK is installed", "Success" in install_text)
        self.open_agent_list()
        self.check_that("its two agents are listed", phone_screen.find_node("^2 agents$", 40))
        phone_screen.tap_node("resumehere")
        self.check_that("the page shows the conversation it is on", phone_screen.find_node("the two loops are one", 30) and phone_screen.find_node("^Commands$"))

        self.start_film()
        self.check_that("Commands > /resume opens the list", self.open_list())
        self.keep_shot("list")
        shown_texts = phone_screen.shown_texts()
        self.check_that("one is marked as open elsewhere", any(one_text.startswith("Open in another window") for one_text in shown_texts))
        self.check_that("nothing of that reached the agent", self.sent_keys() == [])
        phone_screen.tap_node("Search titles|EditText")
        phone_screen.type_text("feature y")
        self.check_that("a search narrows it", phone_screen.find_node("^搜索一下日志$") and phone_screen.is_gone("^看看列表怎么写$"))
        self.keep_shot("search")
        phone_screen.tap_node("^搜索一下日志$")
        self.keep_shot("resuming")
        self.check_that("a tap goes to that conversation", phone_screen.find_node("找到了") and phone_screen.is_gone("^Resume a conversation$"))
        self.finish_film()
        self.check_that("sent as one command, with no key besides", self.sent_keys() == [f"sent /resume {saved_id(9)}"])

        self.send_words(f"/resume {saved_id(7)}")
        self.check_that("a /resume sent with its id is the agent's", phone_screen.find_node("older words"))
        # Longer than the page waits before it calls a message unconfirmed.
        time.sleep(17)
        is_clean = not any("onfirmed" in one_text or "/resume" in one_text for one_text in phone_screen.shown_texts())
        self.check_that("and is not left unconfirmed", is_clean)

        self.send_words("/resume")
        self.check_that("a bare /resume sent opens the list too", phone_screen.find_node("^Resume a conversation$") and len(self.sent_keys()) == 2)
        phone_screen.tap_node("^/review the parser$")
        self.check_that("Claude's own question is shown (a panel)", phone_screen.find_node("Resume full session as-is"))
        self.keep_shot("panel")
        phone_screen.tap_node("^Enter$")
        self.check_that("and answered on the page", phone_screen.find_node("Reviewed") and self.sent_keys()[-1] == "answered Enter")
        self.open_list()
        phone_screen.tap_node("^a long one, left for long$")
        self.check_that("Claude's own question is shown (a menu while idle)", phone_screen.find_node("^2. Resume full session as-is$"))
        self.keep_shot("menu")
        phone_screen.tap_node("^2. Resume full session as-is$")
        self.check_that("and answered on the page", phone_screen.find_node("Read all of it") and self.sent_keys()[-1] == "answered 2")

        keys_before = self.sent_keys()
        with open(self.status_file, "w", encoding="utf-8") as open_file:
            open_file.write("busy")
        os.kill(int(self.tmux_server.run_tmux("display-message", "-p", "-t", self.agent_pane, "#{pane_pid}")), signal.SIGUSR1)
        time.sleep(1)
        self.open_list()
        phone_screen.tap_node("^Tidy the build script$")
        self.check_that("a working agent is left alone, and it is said", phone_screen.find_node("^The agent is working; resume when its turn ends$"))
        self.keep_shot("working")
        phone_screen.tap_node("^我起的名字$")
        self.check_that("one open in another window is gone to", phone_screen.find_node("The name is yours") and phone_screen.is_gone("^Resume a conversation$"))
        self.check_that("no key of all that reached the agent", self.sent_keys() == keys_before)


def real_server_state():
    """The person's own tmux server, read only, to say it is as it was."""
    window_list = subprocess.run([TMUX_PROGRAM, "list-panes", "-a", "-F", "#{pane_id}"], capture_output=True, text=True, timeout=20).stdout
    return len(window_list.split())


def run_checks(check_class=ResumeCheck):
    if run_adb("shell", "getprop", "sys.boot_completed").strip() != "1" or not run_adb("shell", "getprop", "ro.kernel.qemu").strip() + run_adb("shell", "getprop", "ro.boot.qemu").strip():
        print("no emulator is running")
        return 2
    panes_before = real_server_state()
    with tempfile.TemporaryDirectory(prefix="attache-phoneresume.", dir="/tmp", ignore_cleanup_errors=True) as run_folder:
        resume_check = check_class(os.path.realpath(run_folder), sys.argv[1] if len(sys.argv) > 1 else "")
        try:
            resume_check.start_host()
            resume_check.check_app()
        except CheckStopped:
            pass
        finally:
            resume_check.stop_all()
        print(f"the real tmux server: {panes_before} panes before, {real_server_state()} after")
        return resume_check.check_list.exit_code()


if __name__ == "__main__":
    sys.exit(run_checks())
