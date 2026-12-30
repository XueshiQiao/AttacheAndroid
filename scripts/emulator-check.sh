#!/bin/bash
# emulator-check.sh: the chat mode on the test emulator against a throwaway
# host on this Mac, end to end, and every Timing flow checked for its steps.
#
# Nothing real is touched:
#   - sshd of its own on 127.0.0.1:2299 (the emulator's 10.0.2.2), its own
#     host key, the emulator's test key only; the far side gets a scratch
#     HOME, ATTACHE_TMUX_SOCKET (attache-host's tmux carries -L) and TMUX
#     (a bare `tmux` goes to the test server too)
#   - tmux -L attache-mobile-test -f /dev/null with two stand-in Claudes
#     (bash copies named claude, writing session files, with transcripts)
#   - the app's test host "tmux -L attache-mobile-test probe", already in
#     the emulator's database (2026-12-15); its known host key is replaced
#     by this run's
#   - the real tmux server is read before and after (global PATH, buffers)
#     and must not have changed
# At the end the app is stopped first, then the daemon, sshd and the test
# tmux server (AGENTS.md: nothing that attaches may outlive its server).
#
# Usage: scripts/emulator-check.sh   (the emulator running; the APK built)
#   ONLY_SEND=1     sending messages, and no files
#   ONLY_STORAGE=1  files through the cloud storage, and nothing else
#   SHOT=file.png   keeps a picture of the attachment that went that way
set -u
ADB="$HOME/Library/Android/sdk/platform-tools/adb"
PKG=me.xueshi.attache
APK="${APK:-$(cd "$(dirname "$0")/.." && pwd)/app/build/outputs/apk/oss/debug/app-oss-debug.apk}"
ARCH=$([ "$(uname -m)" = arm64 ] && echo arm64 || echo x86_64)
HOST_BIN="${HOST_BIN:-$HOME/Code/Attache/host/dist/darwin-$ARCH/attache-host}"
SOCK=attache-mobile-test
PORT=2299
KEY_ID=aaaaaaaa-0000-0000-0000-000000000002
NICK="tmux -L $SOCK probe"
TMUX_BIN=$(command -v tmux)
RUN=$(mktemp -d /tmp/attache-phonecheck.XXXXXX)
RUN=$(cd "$RUN" && pwd -P)
FAR="$RUN/home"
FAILED=0

t() { env HOME="$FAR" "$TMUX_BIN" -u -L "$SOCK" -f /dev/null "$@"; }
h() { env HOME="$FAR" ATTACHE_TMUX_SOCKET="$SOCK" "$FAR/.local/bin/attache-host" "$@"; }
db() { "$ADB" shell "run-as $PKG sqlite3 databases/connectbot.db \"$1\""; }
say() { printf '%s\n' "$*"; }
die() { say "STOP: $*"; exit 1; }

cleanup() {
    [ -n "${CLOUD_PID:-}" ] && kill "$CLOUD_PID" 2>/dev/null
    [ -n "${CLOUD_PORT:-}" ] && "$ADB" reverse --remove "tcp:$CLOUD_PORT" 2>/dev/null
    "$ADB" shell "run-as $PKG rm -f files/pretended-route" 2>/dev/null
    "$ADB" shell am force-stop "$PKG" 2>/dev/null
    [ -x "$FAR/.local/bin/attache-host" ] && h daemon stop >/dev/null 2>&1
    [ -s "$RUN/sshd.pid" ] && kill "$(cat "$RUN/sshd.pid")" 2>/dev/null
    t kill-server 2>/dev/null
    # The daemon's watches end on their own a moment after it; one still
    # ending would write its cards into a folder already gone.
    sleep 2
    rm -rf "$RUN"
}
trap cleanup EXIT

# --- preflight --------------------------------------------------------------
[ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] || die "no emulator booted"
[ -f "$APK" ] || die "no APK at $APK"
[ -x "$HOST_BIN" ] || die "no attache-host build at $HOST_BIN (host/build-all.sh)"
t has-session 2>/dev/null && die "a tmux -L $SOCK server is running already"
lsof -nP -iTCP:$PORT -sTCP:LISTEN >/dev/null 2>&1 && die "port $PORT is taken"
REAL_PATH_BEFORE=$("$TMUX_BIN" show-environment -g PATH 2>/dev/null)
REAL_BUFFERS_BEFORE=$("$TMUX_BIN" list-buffers 2>/dev/null | wc -l | tr -d ' ')

# --- the far side: attache-host as the TUI would have put it, two Claudes ---
mkdir -p "$FAR/.local/bin" "$RUN/w" "$RUN/bin"
cp "$HOST_BIN" "$FAR/.local/bin/attache-host"
cp /bin/bash "$RUN/bin/claude"
codesign -s - -f "$RUN/bin/claude" 2>/dev/null
cat > "$RUN/agent.sh" <<'AGENT'
# $1 the session id, $2 its transcript: what is typed in comes back in the
# transcript as the person's message, as Claude writes it, so the phone
# sees what it sent.
mkdir -p "$HOME/.claude/sessions"
printf '{"pid":%s,"sessionId":"%s","cwd":"%s","status":"idle","statusUpdatedAt":1}' "$$" "$1" "$(pwd -P)" > "$HOME/.claude/sessions/$$.json"
trap 'rm -f "$HOME/.claude/sessions/$$.json"; exit 0' HUP TERM
# Claude's input box, as attache-host recognises it (host/src/screen.rs,
# input_box): a rule, a line starting with ❯, a rule. Without it the page
# reads the screen as a panel open and the message box stays shut.
R=$(printf '%.0s─' $(seq 1 40))
printf '\n%s\n❯ \n%s\n' "$R" "$R"
while IFS= read -r line; do
    line=$(printf '%s' "$line" | sed $'s/\x1b\\[20[01]~//g; s/["\\\\]//g')
    [ -n "$line" ] && printf '{"type":"user","uuid":"typed-%s","message":{"role":"user","content":"%s"}}\n' "$RANDOM" "$line" >> "$2"
done
while :; do sleep 1; done
AGENT
FOLDER=$(printf '%s' "$RUN/w" | sed 's/[^A-Za-z0-9]/-/g')
mkdir -p "$FAR/.claude/projects/$FOLDER"
for sid in sid-one sid-two; do
    for i in $(seq 1 30); do
        printf '{"type":"user","uuid":"u%s","message":{"role":"user","content":"question %s"}}\n' "$i" "$i"
        printf '{"type":"assistant","uuid":"a%s","message":{"role":"assistant","content":[{"type":"text","text":"answer number %s"}]}}\n' "$i" "$i"
    done > "$FAR/.claude/projects/$FOLDER/$sid.jsonl"
done
T1="$FAR/.claude/projects/$FOLDER/sid-one.jsonl"
T2="$FAR/.claude/projects/$FOLDER/sid-two.jsonl"
t new-session -d -s probe -x 120 -y 40 -c "$RUN/w" "$RUN/bin/claude $RUN/agent.sh sid-one $T1" || die "tmux did not start"
t new-window -t probe: -c "$RUN/w" "$RUN/bin/claude $RUN/agent.sh sid-two $T2"
for _ in $(seq 1 50); do [ "$(ls "$FAR/.claude/sessions" 2>/dev/null | wc -l)" -ge 2 ] && break; sleep 0.2; done
AGENTS=$(h agents 2>/dev/null | grep -c '"kind":"claude"')
[ "$AGENTS" = 2 ] || die "attache-host sees $AGENTS stand-in Claudes, not 2"
SOCK_PATH=$(t display -p '#{socket_path}')
[ "$(env TMUX="$SOCK_PATH,0,0" "$TMUX_BIN" display -p '#{socket_path}' 2>/dev/null)" = "$SOCK_PATH" ] \
    || die "TMUX does not send a bare tmux to the test server"

# --- keys and sshd ----------------------------------------------------------
"$ADB" shell am force-stop "$PKG"
db "select private_key from pubkeys where id='$KEY_ID'" | tr -d '\r' > "$RUN/client.key"
chmod 600 "$RUN/client.key"
ssh-keygen -y -f "$RUN/client.key" > "$RUN/authorized_keys" 2>/dev/null || die "the emulator's test key could not be read"
ssh-keygen -q -t ed25519 -N '' -f "$RUN/hostkey"
HOSTKEY_HEX=$(cut -d' ' -f2 "$RUN/hostkey.pub" | base64 -d | xxd -p | tr -d '\n')
db "update known_hosts set host_key=X'$HOSTKEY_HEX' where port=$PORT"
cat > "$RUN/sshd_config" <<CFG
ListenAddress 127.0.0.1
Port $PORT
HostKey $RUN/hostkey
AuthorizedKeysFile $RUN/authorized_keys
PasswordAuthentication no
KbdInteractiveAuthentication no
UsePAM no
StrictModes no
PidFile $RUN/sshd.pid
SetEnv HOME=$FAR ATTACHE_TMUX_SOCKET=$SOCK TMUX=$SOCK_PATH,0,0
CFG
/usr/sbin/sshd -f "$RUN/sshd_config" -E "$RUN/sshd.log" || die "sshd did not start"
for _ in $(seq 1 20); do [ -s "$RUN/sshd.pid" ] && break; sleep 0.2; done

# --- the app ----------------------------------------------------------------
"$ADB" install -r "$APK" >/dev/null || die "the APK did not install"
"$ADB" shell pm clear-cache "$PKG" >/dev/null 2>&1

# The screen's nodes as "x y|text|desc|class" lines.
cat > "$RUN/nodes.py" <<'PY'
import html, re, sys
for m in re.finditer(r"<node [^>]*>", sys.stdin.read()):
    a = dict(re.findall(r'([\w-]+)="([^"]*)"', m.group(0)))
    b = [int(v) for v in re.findall(r"\d+", a.get("bounds", ""))]
    if len(b) == 4:
        x, y = (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
        print("%d %d|%s|%s|%s" % (x, y, html.unescape(a.get("text", "")), html.unescape(a.get("content-desc", "")), a.get("class", "")))
PY
ui() {
    "$ADB" shell uiautomator dump /sdcard/attache-ui.xml >/dev/null 2>&1
    "$ADB" exec-out cat /sdcard/attache-ui.xml | python3 "$RUN/nodes.py"
}
# Waits for a node whose text or description matches the pattern; prints x y.
seek() {
    local pattern=$1 secs=${2:-20} end=$((SECONDS + ${2:-20}))
    while [ $SECONDS -lt $end ]; do
        local hit; hit=$(ui | grep -E -- "$pattern" | head -1)
        [ -n "$hit" ] && { printf '%s\n' "${hit%%|*}"; return 0; }
        sleep 0.5
    done
    return 1
}
tap() { local at; at=$(seek "$1" "${2:-20}") || return 1; "$ADB" shell input tap $at; }

"$ADB" shell am start -n "$PKG/org.connectbot.ui.MainActivity" >/dev/null
tap "\|$NICK\|" 30 || die "the test host is not in the host list"
# First time for this host: the mode chooser.
if at=$(seek '\|Chat\|' 3); then "$ADB" shell input tap $at; fi
seek '\|2 agents\|' 60 >/dev/null || { ui | cut -d'|' -f2 | grep -v '^$' | head -20; die "the list did not show the 2 stand-in agents"; }
sleep 1
# Open the first agent's chat page.
tap '\|claude · ' 10 || tap 'claude' 10 || die "no agent row to open"
seek 'answer number 30' 30 >/dev/null || say "note: the conversation's last answer was not seen on screen"
sleep 1
# Send a message (the stand-in has no Claude input box: attache-host refuses
# it, after the input round trip, which is what is timed).
# The chat's watches are the daemon's children (one channel for all of
# them), not each on an SSH channel of its own.
DAEMON_PID=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["pid"])' "$FAR/.local/state/attache/daemon.lock" 2>/dev/null)
WATCHES=$(ps -A -o pid=,ppid=,command= | awk -v bin="$FAR/.local/bin/attache-host" '$3 == bin && ($4 == "agents" || $4 == "follow") {print $2}')
if [ -n "$DAEMON_PID" ] && [ -n "$WATCHES" ] && [ -z "$(printf '%s\n' "$WATCHES" | grep -vx "$DAEMON_PID")" ]; then
    say "ok   the chat's $(printf '%s\n' "$WATCHES" | wc -l | tr -d ' ') watches run under the daemon"
else
    say "FAIL the chat's watches are not all the daemon's (daemon ${DAEMON_PID:-none}, parents: $(printf '%s ' $WATCHES))"; FAILED=$((FAILED + 1))
fi
if [ -n "${HOLD_AT_CHAT:-}" ]; then
    # For looking by hand: everything stays up; stop it with the lines printed.
    trap - EXIT
    say "held at the chat page; afterwards: adb shell am force-stop $PKG; HOME=$FAR $FAR/.local/bin/attache-host daemon stop; kill \$(cat $RUN/sshd.pid); tmux -L $SOCK -f /dev/null kill-server; rm -rf $RUN"
    exit 0
fi

# --- files through the cloud storage ------------------------------------------
# The app is told it is behind a relay and the host is given a storage, a
# stand-in on this Mac both of them reach as 127.0.0.1. A file each way, then
# one the storage drops half-way, which SSH has to finish.
look() { # what the page shows, beside a failure
    "$ADB" exec-out screencap -p > "${TMPDIR:-/tmp}/attache-$1.png"
    say "     screenshot: ${TMPDIR:-/tmp}/attache-$1.png; the page:"; ui | cut -d'|' -f2-4 | grep -v '^||' | tail -12 | sed 's/^/     /'
}
passed() { say "ok   $*"; }
failed() { say "FAIL $*"; FAILED=$((FAILED + 1)); }
sum_here() { shasum -a 256 "$1" | cut -d' ' -f1; }
newest() { h device timings -n 50 2>/dev/null | awk -v name="$1" '/^[0-9][0-9]-[0-9][0-9] / { on = index($0, " " name " — ") > 0; if (on) out = "" } on { out = out $0 "\n" } END { printf "%s", out }'; }
receive() { # name, what "via" must say
    local before; before=$(h device timings -n 50 2>/dev/null | grep -c ' receive file — ')
    head -c 6000123 /dev/urandom > "$RUN/$1"
    h send "$RUN/$1" >/dev/null 2>&1 || say "note: attache-host send failed"
    for _ in $(seq 1 60); do [ "$(h device timings -n 50 2>/dev/null | grep -c ' receive file — ')" -gt "$before" ] && break; sleep 1; done
    local there; there=$("$ADB" shell "sha256sum '/sdcard/Download/Attache/$1'" 2>/dev/null | cut -d' ' -f1)
    [ "$there" = "$(sum_here "$RUN/$1")" ] && passed "$1: the same on the phone" || { failed "$1: not the same on the phone"; newest "receive file"; }
    if [ "$2" = none ]; then
        newest "receive file" | grep -q "via=" && { failed "$1: went through the storage with no relay in the way"; newest "receive file"; } || passed "$1: over SSH, no relay in the way"
        return
    fi
    newest "receive file" | grep -q "via=$2" && passed "$1: went via $2" || { failed "$1: did not go via $2"; newest "receive file"; }
}
storage_check() {
    mkdir -p "$RUN/cloud" "$FAR/.config/attache" "$FAR/.local/state/attache/storage"
    python3 -I "$(dirname "$0")/stand-in-cloud.py" "$RUN/cloud" & CLOUD_PID=$!
    for _ in $(seq 1 30); do [ -s "$RUN/cloud/port" ] && break; sleep 0.2; done
    CLOUD_PORT=$(cat "$RUN/cloud/port")
    "$ADB" reverse "tcp:$CLOUD_PORT" "tcp:$CLOUD_PORT" >/dev/null || { failed "adb reverse"; return; }
    printf '\n[storage]\ntype = "s3"\nendpoint = "http://127.0.0.1:%s"\nregion = "auto"\nbucket = "b"\npath_style = true\n' "$CLOUD_PORT" >> "$FAR/.config/attache/config.toml"
    printf '{"access_key_id":"made-up","secret_access_key":"made-up"}' > "$FAR/.local/state/attache/storage/keys.json"
    local tag=$RANDOM$RANDOM
    receive "attache-near-$tag.bin" "none"
    "$ADB" shell "run-as $PKG sh -c 'echo DERP pretended > files/pretended-route'"
    receive "attache-cloud-$tag.bin" "storage"
    touch "$RUN/cloud/cut"
    receive "attache-cut-$tag.bin" "ssh: "
    grep -q ' bytes=2097184- 503' "$RUN/cloud/log" && passed "the storage failed after two whole pieces" || failed "the storage was not asked to carry on: $(tail -3 "$RUN/cloud/log")"
    rm "$RUN/cloud/cut"
    # From the phone.
    head -c 6000123 /dev/urandom > "$RUN/up.bin"
    "$ADB" push "$RUN/up.bin" "/sdcard/Download/attache-up-$tag.bin" >/dev/null
    "$ADB" shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/Download/attache-up-$tag.bin" >/dev/null 2>&1
    if tap '\|File\|' 10 && { tap "attache-up-$tag.bin" 15 || { { tap '\|Downloads\|' 5 || { tap 'Show roots' 5 && tap '\|Downloads\|' 5; }; } && tap "attache-up-$tag.bin" 15; }; }; then
        for _ in $(seq 1 40); do newest "send file" | grep -q via= && break; sleep 1; done
        local got; got=$(ls /tmp/attache-*-attache-up-"$tag".bin 2>/dev/null | head -1)
        [ -n "$got" ] && [ "$(sum_here "$got")" = "$(sum_here "$RUN/up.bin")" ] && passed "a file from the phone: the same in /tmp" || failed "a file from the phone: ${got:-not there}"
        newest "send file" | grep -q 'via=storage' && passed "a file from the phone: went via storage" || { failed "a file from the phone: not via storage"; newest "send file"; }
        seek '\|经云存储\|' 10 >/dev/null && passed "a file from the phone: its attachment says so" || { failed "a file from the phone: its attachment does not say so"; look via-storage; }
        # The notices of the files before it lie over the attachments.
        [ -n "${SHOT:-}" ] && sleep 20 && "$ADB" exec-out screencap -p > "$SHOT"
        [ -n "$got" ] && rm -f "$got"
    else
        failed "the picker did not offer the file"; look picker
    fi
    [ "$(awk '$1 == "PUT"' "$RUN/cloud/log" | wc -l)" -eq "$(awk '$1 == "DELETE" {print $2}' "$RUN/cloud/log" | sort -u | wc -l)" ] \
        && passed "nothing is left in the storage" || { failed "something is left in the storage"; cat "$RUN/cloud/log"; }
    "$ADB" shell "rm -f /sdcard/Download/attache-up-$tag.bin /sdcard/Download/Attache/attache-*-$tag.bin; run-as $PKG rm -f files/pretended-route"
}
if [ -n "${ONLY_STORAGE:-}" ]; then
    storage_check
    [ $FAILED -eq 0 ] && say "all passed (storage only)" || say "$FAILED failed"; exit $FAILED
fi
if [ -n "${DEBUG_UI:-}" ]; then say "--- chat page:"; ui | cut -d'|' -f2-4 | grep -v '^||' | head -40; fi
tap 'EditText' 10 || say "note: no message box"
if [ -n "${DEBUG_UI:-}" ]; then say "--- after tapping the box:"; ui | cut -d'|' -f2-4 | grep -v '^||' | head -20; fi
"$ADB" shell input text 'timing%scheck'
sleep 0.5
if [ -n "${DEBUG_UI:-}" ]; then say "--- typed:"; ui | grep -E 'EditText|timing' | cut -d'|' -f2-4; fi
# The keyboard slides the box up as it opens: the button is looked for
# once it has stopped moving.
sleep 1.5
tap '\|Send\|' 5 || { say "note: no Send button; the page shows:"; ui | grep -E 'EditText|Button|Send|\|[A-Z]' | cut -d'|' -f2-4 | head -15; }
for _ in $(seq 1 25); do h device timings -n 50 2>/dev/null | grep -q ' send message — ' && break; sleep 1; done
if [ -n "${DEBUG_UI:-}" ]; then say "--- after Send:"; ui | cut -d'|' -f2-4 | grep -v '^||' | tail -25; fi
# A message the host does not send stays in the box (the owner's rule,
# 2026-12-29). The pane's input lock is held, as by another device typing:
# attache-host answers "busy" after 10 s.
box() { ui | grep EditText | head -1 | cut -d'|' -f2; }
hold_pane() { # seconds
    python3 -I -c 'import fcntl,sys,time
f = open(sys.argv[1], "a"); fcntl.flock(f, fcntl.LOCK_EX); time.sleep(float(sys.argv[2]))' "$LOCK" "$1" &
    sleep 0.5
}
# Types it, and only then takes the lock and taps Send: finding the button
# takes seconds, and a lock let go before the tap holds nothing back.
send_held() { # text, seconds
    tap 'EditText' 10; "$ADB" shell input text "$1"; sleep 2
    local at; at=$(seek '\|Send\|' 5) || return 1
    hold_pane "$2"; "$ADB" shell input tap $at
}
LOCK=$(ls -t "$FAR"/.local/state/attache/input/*.lock 2>/dev/null | head -1)
if [ -n "$LOCK" ]; then
    send_held 'keep%sthese%swords' 13; sleep 2
    BOX=$(box); [ "$BOX" = "keep these words" ] && say "ok   the words stay in the box while the host has not answered" \
        || { say "FAIL while waiting for the host the box says: $BOX"; FAILED=$((FAILED + 1)); }
    for _ in $(seq 1 15); do h device timings -n 50 2>/dev/null | grep -q 'refused: busy' && break; sleep 1; done
    BOX=$(box); [ "$BOX" = "keep these words" ] && say "ok   a refused message is still in the box" \
        || { say "FAIL after a refusal the box says: $BOX"; FAILED=$((FAILED + 1)); look refusal; }
    wait %% 2>/dev/null; sleep 4
    tap '\|Send\|' 5
    for _ in $(seq 1 15); do grep -q 'keep these words' "$T1" "$T2" && break; sleep 1; done
    sleep 1; BOX=$(box)
    [ "$(cat "$T1" "$T2" | grep -c 'keep these words')" = 1 ] && [[ "$BOX" != *"keep these"* ]] \
        && say "ok   sent again as it was, it goes out once and leaves the box" \
        || { say "FAIL sent again: in the conversation $(cat "$T1" "$T2" | grep -c 'keep these words') times, the box says: $BOX"; FAILED=$((FAILED + 1)); }
    # The link goes before the answer: nobody can say whether it was sent.
    # Here it is, a few seconds later, by the command the daemon had started.
    send_held 'lost%sanswer' 8; sleep 0.5
    kill -9 "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["pid"])' "$FAR/.local/state/attache/daemon.lock")"
    BOX=$(box); [ "$BOX" = "lost answer" ] && say "ok   with no answer the words stay in the box" \
        || { say "FAIL with no answer the box says: $BOX"; FAILED=$((FAILED + 1)); look no-answer; }
    for _ in $(seq 1 30); do BOX=$(box); [[ "$BOX" != *"lost answer"* ]] && break; sleep 1; done
    if grep -q 'lost answer' "$T1" "$T2" && [[ "$BOX" != *"lost answer"* ]]; then say "ok   and leave it once the conversation shows them"; else
        say "FAIL in the conversation: $(cat "$T1" "$T2" | grep -c 'lost answer'), the box says: $BOX"; FAILED=$((FAILED + 1)); fi
else
    say "FAIL no input lock: nothing was typed into the pane"; FAILED=$((FAILED + 1))
fi
if [ -n "${ONLY_SEND:-}" ]; then [ $FAILED -eq 0 ] && say "all passed (send only)" || say "$FAILED failed"; exit $FAILED; fi
# A file from the phone: put one in Downloads, pick it with the File chip.
head -c 524288 /dev/urandom > "$RUN/upload.bin"
"$ADB" push "$RUN/upload.bin" /sdcard/Download/attache-upload.bin >/dev/null
"$ADB" shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/attache-upload.bin >/dev/null 2>&1
if tap '\|File\|' 10; then
    tap 'attache-upload.bin' 15 || { tap '\|Downloads\|' 5 || tap 'Show roots' 5 && tap '\|Downloads\|' 5; tap 'attache-upload.bin' 15; } \
        || { say "note: the picker did not show the file:"; ui | cut -d'|' -f2-3 | grep -v '^|$' | head -15; }
    for _ in $(seq 1 30); do h device timings -n 50 2>/dev/null | grep -q ' send file — ' && break; sleep 1; done
else
    say "note: no File chip"
fi
# A file from the computer.
head -c 1048576 /dev/urandom > "$RUN/sample.bin"
h send "$RUN/sample.bin" >/dev/null 2>&1 || say "note: attache-host send failed"
for _ in $(seq 1 60); do h device timings -n 50 2>/dev/null | grep -q ' receive file — ' && break; sleep 1; done
sleep 2
# The same file pushed again: its timing says it was already in the inbox,
# and a warning goes up, so a file offered twice shows in the logs
# without asking the person what they tapped.
h send "$RUN/sample.bin" >/dev/null 2>&1 || say "note: attache-host send failed"
for _ in $(seq 1 60); do [ "$(h device timings -n 50 2>/dev/null | grep -c ' receive file — ')" -ge 2 ] && break; sleep 1; done
sleep 2
# A download the person cancels: the timing says so, not "failed" or
# "abandoned" (b160 logged a cancel as a failure). 300 MB, so it is still
# going when the Files sheet's Cancel is tapped.
head -c 314572800 /dev/zero > "$RUN/big.bin"
h send "$RUN/big.bin" >/dev/null 2>&1 || say "note: attache-host send failed"
if tap '\|Files\|' 20 && tap '\|取消\|' 30; then
    for _ in $(seq 1 30); do h device timings -n 50 2>/dev/null | grep -q 'cancelled by the person' && break; sleep 1; done
else
    say "note: no Cancel on the Files sheet:"; ui | cut -d'|' -f2 | grep -v '^$' | head -12
fi
"$ADB" shell input keyevent KEYCODE_BACK
rm -f "$RUN/big.bin"

storage_check

if [ -n "${DEBUG_UI:-}" ]; then say "--- the app's log:"; h device call logs --args '{"n":400}' 2>&1 | grep -iE 'timing|send|input|refus|error' | tail -30; fi

# --- the timings --------------------------------------------------------------
TIMINGS=$(h device timings -n 50 2>/dev/null)
say "$TIMINGS"
say ""
flow() { awk -v name="$1" '/^[0-9][0-9]-[0-9][0-9] / { on = index($0, " " name " — ") > 0 } on' <<<"$TIMINGS"; }
need() {
    local name=$1; shift
    local text; text=$(flow "$name")
    [ -n "$text" ] || { say "FAIL $name: no such flow"; FAILED=$((FAILED + 1)); return; }
    local missing=()
    for step in "$@"; do grep -qF -- "  $step" <<<"$text" || missing+=("$step"); done
    if [ ${#missing[@]} -eq 0 ]; then say "ok   $name: all ${#@} steps"; else
        say "FAIL $name: missing ${missing[*]}"; FAILED=$((FAILED + 1)); fi
}
need "open host" "bridge: connection starting" "ssh: starting" "ssh: crypto policy read" "ssh: route chosen" "ssh: dialling" \
    "ssh: connected (handshake done)" "ssh: signing in" "ssh: signed in" "ssh: shell channel open" "ssh: shell ready" \
    "tmux -C: channel open" "tmux -C: attach started" "tmux -C: first answer" "chat ready (tmux channel)" \
    "attache-host check: channel open" "attache-host check: command started" "attache-host check: first bytes" \
    "attache-host check: command done" "attache-host: version checked" "attache-host setup: channel open" \
    "attache-host: setup done" "attache-host: ready" "daemon link: channel open" "daemon link: command started" \
    "daemon link: ready" "agents: waiting for attache-host" "agents: watch asked for" \
    "agents: stream opened" "agents: first bytes" "agents: first list" "list drawn"
need "open chat" "page created" "chat ready (tmux channel)" "pane watch: stream opened" "pane watch: first bytes" \
    "pane: first agent row" "pane: first screen" "conversation: follow asked for" "conversation: first items" "conversation drawn"
need "send message" "input: stream opened" "input: answered" "typed into the agent (attache-host input)" "seen in the conversation"
need "send file" "upload: sftp channel open" "upload: sftp ready" "upload: file open" "upload: first bytes confirmed" "upload: all bytes confirmed"
need "receive file" "download started" "sftp: sftp channel open" "sftp: sftp ready" "sftp: file open" "sftp: first bytes"
need "open device link"
# Each transfer says which path it took (here no Tailscale; on the phone
# "direct", "peer relay <name>" or "DERP <region>"), and never an address.
for name in "send file" "receive file"; do
    if flow "$name" | grep -q 'path=no tailscale'; then say "ok   $name: says its path"; else
        say "FAIL $name: no path"; FAILED=$((FAILED + 1)); fi
done
if flow "receive file" | grep -q 'source=push'; then say "ok   receive file: says who asked for it"; else
    say "FAIL receive file: no source"; FAILED=$((FAILED + 1)); fi
if flow "receive file" | grep -q 'already in inbox=true' \
    && h device logs 2>/dev/null | grep -q 'already in the inbox is being received again'; then
    say "ok   a file pushed twice is noticed and warned about"; else
    say "FAIL a file pushed twice went unnoticed"; FAILED=$((FAILED + 1)); fi
if grep -q ' receive file — .*cancelled by the person' <<<"$TIMINGS"; then say "ok   a cancelled download says the person cancelled it"; else
    say "FAIL the cancelled download is not recorded as cancelled"; FAILED=$((FAILED + 1)); fi

# --- a copy of the host: random letters in its name, tmux all the same -----
# The copy's name no longer reads "tmux …", so it gets the default target:
# the session used last; sshd's TMUX keeps its bare tmux on the test server.
"$ADB" shell am force-stop "$PKG"
"$ADB" shell am start -n "$PKG/org.connectbot.ui.MainActivity" >/dev/null
seek "\|$NICK\|" 30 >/dev/null
ROW_Y=$(ui | grep -F "|$NICK|" | head -1 | cut -d' ' -f2 | cut -d'|' -f1)
OPT=$(ui | grep -F '|Host options|' | awk -v y="$ROW_Y" -F'[ |]' '{d = $2 - y; if (d < 0) d = -d; print d, $1, $2}' | sort -n | head -1 | cut -d' ' -f2-)
if [ -n "$OPT" ]; then "$ADB" shell input tap $OPT; fi
if tap '\|Duplicate host\|' 10; then
    if COPY=$(ui | grep -F "|$NICK (copy " | head -1 | cut -d'|' -f2) && [ -n "$COPY" ] || { sleep 2; COPY=$(ui | grep -F "|$NICK (copy " | head -1 | cut -d'|' -f2); [ -n "$COPY" ]; }; then
        if [[ "$COPY" =~ \(copy\ [a-z2-9]{4}\)$ ]]; then say "ok   the copy is named with four random letters"; else say "FAIL the copy is named: $COPY"; FAILED=$((FAILED + 1)); fi
        # A copy starts without the host key (ConnectBot's own rule: the
        # person confirms it once); the test confirms it for it.
        "$ADB" shell am force-stop "$PKG"
        db "insert into known_hosts (id, host_id, hostname, port, host_key_algo, host_key) select '$(uuidgen | tr 'A-Z' 'a-z')', (select id from hosts where nickname = '$COPY'), hostname, port, host_key_algo, host_key from known_hosts where port = $PORT limit 1"
        "$ADB" shell am start -n "$PKG/org.connectbot.ui.MainActivity" >/dev/null
        tap "\|$(printf '%s' "$COPY" | sed 's/[][()*.^$|+?{}\\]/\\&/g')\|" 20
        # A copy is opened for the first time: the mode chooser.
        if at=$(seek '\|Chat \(experimental\)\|' 5); then "$ADB" shell input tap $at; fi
        if seek '\|2 agents\|' 60 >/dev/null; then say "ok   a host not named tmux still attaches to tmux"; else
            say "FAIL the copy's chat did not list the agents; screenshot: ${TMPDIR:-/tmp}/attache-copy-fail.png"
            "$ADB" exec-out screencap -p > "${TMPDIR:-/tmp}/attache-copy-fail.png"; FAILED=$((FAILED + 1)); fi
    else
        say "FAIL no copy appeared"; FAILED=$((FAILED + 1))
    fi
else
    say "FAIL no Duplicate host in the host's menu"; FAILED=$((FAILED + 1))
fi
"$ADB" shell am force-stop "$PKG"
# Its known host goes too (the shell's sqlite3 does not cascade).
db "delete from known_hosts where host_id in (select id from hosts where nickname like '$NICK (copy %'); delete from hosts where nickname like '$NICK (copy %'"

# --- a computer without attache-host: the list says what to install ---------
"$ADB" shell am force-stop "$PKG"
h daemon stop >/dev/null 2>&1
mv "$FAR/.local/bin/attache-host" "$RUN/attache-host.away"
"$ADB" shell am start -n "$PKG/org.connectbot.ui.MainActivity" >/dev/null
tap "\|$NICK\|" 30 >/dev/null
if seek 'attache-host is not on this computer' 40 >/dev/null; then say "ok   without attache-host the list says to install the TUI"; else
    say "FAIL without attache-host the list did not say so; it shows:"; ui | cut -d'|' -f2 | grep -v '^$' | head -10; FAILED=$((FAILED + 1)); fi
"$ADB" shell am force-stop "$PKG"
mv "$RUN/attache-host.away" "$FAR/.local/bin/attache-host"

# --- the real tmux server is as it was ---------------------------------------
[ "$("$TMUX_BIN" show-environment -g PATH 2>/dev/null)" = "$REAL_PATH_BEFORE" ] && say "ok   the real tmux server's PATH is unchanged" \
    || { say "FAIL the real tmux server's PATH changed"; FAILED=$((FAILED + 1)); }
[ "$("$TMUX_BIN" list-buffers 2>/dev/null | wc -l | tr -d ' ')" = "$REAL_BUFFERS_BEFORE" ] && say "ok   no buffer left on the real tmux server" \
    || { say "FAIL the real tmux server's buffers changed"; FAILED=$((FAILED + 1)); }

[ $FAILED -eq 0 ] && say "all passed" || say "$FAILED failed"
exit $FAILED
