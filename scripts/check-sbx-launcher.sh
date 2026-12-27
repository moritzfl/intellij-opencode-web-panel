#!/usr/bin/env bash
# Launcher smoke tests. Uses a fake sbx, never creates a VM or calls a provider.
# bash scripts/check-sbx-launcher.sh [path/to/opencode-sbx.sh]
# POSIX script(1) adds PTY checks; other cases also run under Git Bash.
set -euo pipefail
SOURCE="${1:-$(cd "$(dirname "$0")/.." && pwd)/src/main/resources/de/moritzf/opencodewebpanel/server/opencode-sbx.sh}"
SOURCE="$(cd "$(dirname "$SOURCE")" && pwd)/$(basename "$SOURCE")"
ROOT="$(mktemp -d)"
trap 'rm -rf -- "$ROOT"' EXIT
ROOT="$(cd "$ROOT" && pwd -P)"
PASSED=0
FAILED=0
SKIPPED=0

host_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -a -m -l -C UTF8 "$1"; else printf '%s' "$1"; fi
}
guest_path() {
  local p
  p="$(host_path "$1")"
  if [[ "$p" == [A-Za-z]:/* ]]; then
    printf '/%s%s' "$(printf '%s' "${p:0:1}" | LC_ALL=C tr '[:upper:]' '[:lower:]')" "${p:2}"
  else
    printf '%s' "$p"
  fi
}

fixture() {
  CASE="$ROOT/$1"
  PROJECT="$CASE/sample repo"
  mkdir -p "$PROJECT/opencode-sbx" "$PROJECT/app space" "$CASE/home" "$CASE/log" "$CASE/bin"
  LAUNCHER="$PROJECT/opencode-sbx/opencode-sbx.sh"
  cp "$SOURCE" "$LAUNCHER"
  cat > "$PROJECT/opencode-sbx/opencode-sbx.yaml" <<'YAML'
canonicalDirectory: ./
workingDirectory: ./app space
persistSandboxSessions: false
YAML
  local canonical name
  canonical="$(host_path "$PROJECT")"
  if command -v sha256sum >/dev/null 2>&1; then
    name="$(printf '%s' "$canonical" | sha256sum | cut -c1-12)"
  else
    name="$(printf '%s' "$canonical" | shasum -a 256 | cut -c1-12)"
  fi
  export SMOKE_LOG="$CASE/log"
  export SMOKE_INVENTORY="{\"sandboxes\":[{\"name\":\"ide-ocwp-$name\",\"id\":\"owned-id\",\"agent\":\"opencode\",\"status\":\"running\",\"workspaces\":[\"$canonical\"]}]}"
  export HOME="$CASE/home" OCWP_CONFIG_DIR="$CASE/config" OCWP_DATA_DIR="$CASE/data"
  export OCWP_SBX="$CASE/bin/sbx"
  unset BASH_ENV ENV XDG_CONFIG_HOME XDG_DATA_HOME OPENCODE_SERVER_PASSWORD OPENCODE_PASSWORD SMOKE_LS_FAIL SMOKE_TTY SMOKE_WEB SMOKE_REMAP
  export SMOKE_SBX_VERSION='sbx version v0.53.0 2c62838074'
  export SMOKE_GUEST_VERSION=''
  cat > "$OCWP_SBX" <<'SBX'
#!/usr/bin/env bash
set -eu
# Existing-VM version probe: `exec -w / NAME opencode --version`.
if [[ "$1" == exec && "$3" == / && "${5:-}" == opencode && "${6:-}" == --version && $# -eq 6 ]]; then
  printf '%s\n' probe >> "$SMOKE_LOG/probes"
  printf '%s\n' "$SMOKE_GUEST_VERSION"
  exit 0
fi
printf '%s\n' "$1" >> "$SMOKE_LOG/calls"
case "$1" in
  version) printf '%s\n' "$SMOKE_SBX_VERSION" ;;
  daemon)
    if [[ "${SMOKE_TTY:-0}" != 1 ]]; then cat > "$SMOKE_LOG/setup-input"; fi
    echo 'daemon setup noise'
    ;;
  ls)
    if [[ "${SMOKE_LS_FAIL:-0}" == 1 ]]; then echo 'inventory unavailable' >&2; exit 9; fi
    if [[ "${SMOKE_REMAP:-}" == transient && -f "$SMOKE_LOG/health" && ! -f "$SMOKE_LOG/rechecked" ]]; then
      touch "$SMOKE_LOG/rechecked"
      exit 9
    fi
    if [[ ( "${SMOKE_REMAP:-}" == replaced && -f "$SMOKE_LOG/health" ) ||
          ( "${SMOKE_REMAP:-}" == reused && -f "$SMOKE_LOG/published" ) ||
          ( "${SMOKE_REMAP:-}" == before-health && -f "$SMOKE_LOG/inspected" ) ]]; then
      SMOKE_INVENTORY="${SMOKE_INVENTORY/owned-id/replaced-id}"
      touch "$SMOKE_LOG/rechecked"
    fi
    printf '%s\n' "$SMOKE_INVENTORY"
    ;;
  create) printf '%s\0' "$@" > "$SMOKE_LOG/create-argv"; echo 'create failed' >&2; exit 23 ;;
  exec)
    printf '%s\0' "$@" > "$SMOKE_LOG/argv"
    while [[ $# -gt 0 && "$1" != opencode ]]; do shift; done
    shift
    if [[ $# -gt 0 ]]; then printf '%s\0' "$@" > "$SMOKE_LOG/native-args"; else : > "$SMOKE_LOG/native-args"; fi
    if [[ "${SMOKE_TTY:-0}" != 1 ]]; then cat > "$SMOKE_LOG/input"; fi
    if [[ "${SMOKE_WEB:-0}" == 1 ]]; then
      for ((i=0; i<200; i++)); do
        [[ "${SMOKE_REMAP:-}" == before-health && -f "$SMOKE_LOG/rechecked" ]] && break
        [[ -f "$SMOKE_LOG/health" && ( ( "${SMOKE_REMAP:-}" != success && "${SMOKE_REMAP:-}" != transient ) || -f "$SMOKE_LOG/removed" ) &&
           ( "${SMOKE_REMAP:-}" != replaced || -f "$SMOKE_LOG/rechecked" ) ]] && break
        sleep 0.01
      done
    fi
    printf '{"ok":true}\n'
    exit 19
    ;;
  ports)
    case "$3" in
      --publish)
        [[ "$4" == 127.0.0.1:49123:4096/tcp4 && "$SMOKE_REMAP" != occupied ]] || exit 1
        touch "$SMOKE_LOG/published" ;;
      --unpublish)
        [[ -f "$SMOKE_LOG/health" ]] || touch "$SMOKE_LOG/early"
        echo "$4" > "$SMOKE_LOG/removed" ;;
      --json)
        port=49123
        if [[ -n "${SMOKE_REMAP:-}" && ! -f "$SMOKE_LOG/published" ]]; then port=49122; fi
        old=''
        if [[ -f "$SMOKE_LOG/published" ]]; then
          touch "$SMOKE_LOG/inspected"
          old=',{"host_ip":"127.0.0.1","host_port":49122,"sandbox_port":4096,"protocol":"tcp4"}'
        fi
        printf '[{"host_ip":"127.0.0.1","host_port":%s,"sandbox_port":4096,"protocol":"tcp4"}%s]\n' "$port" "$old" ;;
    esac ;;
  *) echo "Unexpected command: $1" >&2; exit 97 ;;
esac
SBX
  chmod +x "$OCWP_SBX"
  cat > "$CASE/bin/curl" <<'CURL'
#!/usr/bin/env bash
touch "$SMOKE_LOG/health"
printf '{"healthy":true}\n'
CURL
  chmod +x "$CASE/bin/curl"
  export PATH="$CASE/bin:$PATH"
  : > "$CASE/input"
}

invoke() {
  set +e
  (cd "$PROJECT" && bash "$LAUNCHER" "$@") < "$CASE/input" > "$CASE/stdout" 2> "$CASE/stderr"
  STATUS=$?
  set -e
}

expect_args() {
  [[ "$STATUS" -eq 19 ]] || return 1
  if [[ $# -gt 0 ]]; then printf '%s\0' "$@" > "$CASE/expected"; else : > "$CASE/expected"; fi
  cmp -s "$CASE/expected" "$SMOKE_LOG/native-args" &&
    cmp -s "$CASE/input" "$SMOKE_LOG/input" &&
    [[ ! -s "$SMOKE_LOG/setup-input" ]] &&
    [[ "$(cat "$CASE/stdout")" == '{"ok":true}' ]] &&
    [[ "$(cat "$SMOKE_LOG/calls")" == $'version\ndaemon\nls\nls\nexec' ]]
}

result() {
  local name="$1"; shift
  if "$@"; then
    PASSED=$((PASSED + 1)); printf 'passed: %s\n' "$name"
  else
    FAILED=$((FAILED + 1)); printf 'failed: %s (exit %s)\n' "$name" "$STATUS"
    cat "$CASE/stderr" >&2
  fi
}

wait_for_url() {
  # print_url is a child process; let its final echo finish after the fake serve.
  local attempt
  for ((attempt=0; attempt<50; attempt++)); do
    grep -q 'http://127.0.0.1:49123' "$CASE/stderr" && return 0
    sleep 0.1
  done
  return 1
}

fixture default-tui
invoke
result default-tui expect_args

fixture run-pipe
printf 'piped prompt\n' > "$CASE/input"
# shellcheck disable=SC2016 # Literal shell metacharacters must survive forwarding.
literal='a "quote"; $(false) * \ ä'
invoke run "$literal" --model fixture/model
result run-pipe expect_args run "$literal" --model fixture/model

fixture export-json
invoke export ses_fixture
result export-json expect_args export ses_fixture

fixture native-acp
printf '{"id":1}\n' > "$CASE/input"
invoke --print-logs --log-level ERROR acp
result native-acp expect_args --print-logs --log-level ERROR acp

fixture acp-alias
printf '{"id":1}\n' > "$CASE/input"
invoke --acp --print-logs
result acp-alias expect_args acp --print-logs

fixture project-after-options
invoke --model fixture/model -c './app space'
result project-after-options expect_args --model fixture/model -c "$(guest_path "$PROJECT/app space")"

fixture project-first
invoke './app space' --continue
result project-first expect_args "$(guest_path "$PROJECT/app space")" --continue

fixture raw-serve
invoke --print-logs serve --port 5000
result raw-serve expect_args --print-logs serve --port 5000

fixture future-command
invoke future-command --new-option '' --web
result future-command expect_args future-command --new-option '' --web

fixture separator
invoke -- --web
result separator expect_args --web

fixture native-help
invoke --help
result native-help expect_args --help

fixture native-version
invoke --version
result native-version expect_args --version

# Each version is a Docker kit; the launcher runs its `opencode` from PATH.
fixture version-two
printf 'openCodeVersion: 2.x\n' >> "$PROJECT/opencode-sbx/opencode-sbx.yaml"
export SMOKE_GUEST_VERSION='opencode v2.3.0'
invoke --version
result version-two expect_args --version
result version-two-no-guest-binary sh -c '! grep -aq ".opencode/bin" "$1"' _ "$SMOKE_LOG/argv"
result version-two-probe test "$(cat "$SMOKE_LOG/probes")" = probe

fixture version-mismatch
printf 'openCodeVersion: 2.x\n' >> "$PROJECT/opencode-sbx/opencode-sbx.yaml"
export SMOKE_GUEST_VERSION='1.19.5'
invoke --version
result version-mismatch-refused test "$STATUS" -eq 1
result version-mismatch-hint grep -q -- '--recreate' "$CASE/stderr"
result version-mismatch-no-exec test ! -e "$SMOKE_LOG/argv"

for kit_case in one two; do
  fixture "create-kit-$kit_case"
  export SMOKE_INVENTORY='{"sandboxes":[]}'
  if [[ "$kit_case" == two ]]; then
    printf 'openCodeVersion: 2.x\n' >> "$PROJECT/opencode-sbx/opencode-sbx.yaml"
    expected_agent=opencode
  else
    expected_agent=docker.io/sbx/opencode:1.18.31
  fi
  invoke --version
  result "create-kit-$kit_case-create" test "$STATUS" -eq 23
  # The agent/kit argument directly precedes the workspace.
  result "create-kit-$kit_case-agent" test "$(tr '\0' '\n' < "$SMOKE_LOG/create-argv" | grep -B1 -xF -- "$(host_path "$PROJECT")" | head -1)" = "$expected_agent"
  result "create-kit-$kit_case-no-probe" test ! -e "$SMOKE_LOG/probes"
done

fixture legacy-guest-opencode-vm
printf 'openCodeVersion: 2.x\n' >> "$PROJECT/opencode-sbx/opencode-sbx.yaml"
name="${SMOKE_INVENTORY#*\"name\":\"}"
name="${name%%\"*}"
# Same spelling as the launcher's OCWP_DATA_DIR-based path.
legacy="$OCWP_DATA_DIR/sbx-opencode/$name"
export SMOKE_INVENTORY="${SMOKE_INVENTORY%\"]\}]\}}\",\"$legacy\"]}]}"
invoke --version
result legacy-guest-opencode-refused test "$STATUS" -eq 1
result legacy-guest-opencode-hint grep -q -- '--recreate' "$CASE/stderr"
result legacy-guest-opencode-no-exec test ! -e "$SMOKE_LOG/argv"

fixture old-sbx
export SMOKE_SBX_VERSION='sbx version v0.49.1 c5b19951af'
invoke --version
result old-sbx-refused test "$STATUS" -eq 1
result old-sbx-message grep -q '0.49.1 is too old' "$CASE/stderr"
result old-sbx-no-provisioning test "$(cat "$SMOKE_LOG/calls")" = version

fixture unreadable-sbx-version
export SMOKE_SBX_VERSION='version unavailable'
invoke --version
result unreadable-sbx-version expect_args --version

fixture web-help
invoke --web --help
result web-help expect_args serve --hostname 0.0.0.0 --port 4096 --print-logs --help
result web-help-no-poller test ! -e "$SMOKE_LOG/health"

fixture web-publish
export SMOKE_WEB=1
invoke --web
result web-publish-exit test "$STATUS" -eq 19
result web-publish-health test -e "$SMOKE_LOG/health"
result web-publish-url wait_for_url

for remap in success occupied replaced reused before-health transient; do
  fixture "web-port-$remap"
  export SMOKE_WEB=1 SMOKE_REMAP="$remap"
  echo 'hostPort: 49123' >> "$PROJECT/opencode-sbx/opencode-sbx.yaml"
  invoke --web
  if [[ "$remap" == occupied || "$remap" == reused ]]; then
    result "web-port-$remap" test "$STATUS" -eq 1
    result "web-port-$remap-no-serve" test ! -f "$SMOKE_LOG/argv"
  elif [[ "$remap" == success || "$remap" == transient ]]; then
    result "web-port-$remap-url" wait_for_url
    if [[ "$remap" == transient ]]; then
      result web-port-transient-rechecked test -f "$SMOKE_LOG/rechecked"
    fi
  else
    result "web-port-$remap-rechecked" test -f "$SMOKE_LOG/rechecked"
    if [[ "$remap" == before-health ]]; then
      result web-port-no-foreign-probe test ! -f "$SMOKE_LOG/health"
    fi
    result "web-port-$remap-no-url" test -z "$(grep -F 'http://127.0.0.1:49123' "$CASE/stderr" || true)"
  fi
  if [[ "$remap" == success || "$remap" == transient ]]; then
    result "web-port-$remap-after-health" test ! -f "$SMOKE_LOG/early"
    result "web-port-$remap-remove-old" grep -qxF '127.0.0.1:49122:4096/tcp4' "$SMOKE_LOG/removed"
  else
    result "web-port-$remap-preserved" test ! -f "$SMOKE_LOG/removed"
  fi
done

fixture web-invalid-port
invoke --web --port 12345
result web-invalid-port test "$STATUS" -eq 2
result web-invalid-port-no-sbx test ! -e "$SMOKE_LOG/calls"

fixture directory-equals
invoke "--sbx-directory=$PROJECT" --version
result directory-equals expect_args --version

fixture malformed-inventory
export SMOKE_INVENTORY='unavailable'
invoke
result malformed-inventory test "$STATUS" -eq 1
result malformed-inventory-no-create test "$(cat "$SMOKE_LOG/calls")" = $'version\ndaemon\nls'

# v0.48+ removes the envelope. Reuse, ownership checks and recreate must agree.
fixture array-inventory
export SMOKE_INVENTORY="${SMOKE_INVENTORY#*\"sandboxes\":}"
export SMOKE_INVENTORY="${SMOKE_INVENTORY%\}}"
invoke --version
result array-inventory expect_args --version

fixture pretty-array-inventory
row="${SMOKE_INVENTORY#*\"sandboxes\":[}"
row="${row%\]\}}"
row="${row/\"name\":/\"name\" :    }"
export SMOKE_INVENTORY=$'[\n {"name":"another-sandbox","metadata":{"name":"ignored","text":"braces } [ and \\\" quotes"}},\n '"$row"$'\n]'
invoke --version
result pretty-array-inventory expect_args --version

fixture extended-legacy-inventory
export SMOKE_INVENTORY='{"future":{"sandboxes":[]},'"${SMOKE_INVENTORY#\{}"
invoke --version
result extended-legacy-inventory expect_args --version

fixture array-foreign-vm
export SMOKE_INVENTORY="${SMOKE_INVENTORY#*\"sandboxes\":}"
export SMOKE_INVENTORY="${SMOKE_INVENTORY%\}}"
export SMOKE_INVENTORY="${SMOKE_INVENTORY/$(host_path "$PROJECT")/unmounted-project}"
invoke --recreate
result array-foreign-recreate test "$STATUS" -eq 1
result array-foreign-no-remove test "$(cat "$SMOKE_LOG/calls")" = $'version\ndaemon\nls'

inventory_case=0
for inventory in '[]' '{"sandboxes":[]}' $'\n [\n ]\n'; do
  inventory_case=$((inventory_case + 1))
  fixture "empty-inventory-$inventory_case"
  export SMOKE_INVENTORY="$inventory"
  invoke --recreate
  result empty-recreate-reaches-create test "$STATUS" -eq 23
  result empty-recreate-no-remove test "$(cat "$SMOKE_LOG/calls")" = $'version\ndaemon\nls\nls\ncreate'
done

for inventory in '[' '{"sandboxes":[' '{}' 'null' '[] noise' '[garbage]' '[{"name":"broken"}' '[{},]' '[{}]' '{"other":{"sandboxes":[]}}' '{"sandboxes":[],"sandboxes":[]}' ; do
  inventory_case=$((inventory_case + 1))
  fixture "truncated-inventory-$inventory_case"
  export SMOKE_INVENTORY="$inventory"
  invoke --recreate
  result invalid-recreate test "$STATUS" -eq 1
  result invalid-recreate-no-remove test "$(cat "$SMOKE_LOG/calls")" = $'version\ndaemon\nls'
done

fixture foreign-vm
export SMOKE_INVENTORY="${SMOKE_INVENTORY/$(host_path "$PROJECT")/unmounted-project}"
invoke
result foreign-vm test "$STATUS" -eq 1
result foreign-vm-no-exec test ! -e "$SMOKE_LOG/argv"

fixture launcher-help
invoke --sbx-help
result launcher-help test "$STATUS" -eq 0
result help-no-sbx test ! -e "$SMOKE_LOG/calls"

fixture missing-dir
invoke --sbx-directory
result missing-dir test "$STATUS" -eq 2

fixture unusable-project-spec
mv "$PROJECT/opencode-sbx/opencode-sbx.yaml" "$PROJECT/opencode-sbx.yaml"
mkdir "$PROJECT/opencode-sbx/opencode-sbx.yaml"
invoke --init
result unusable-project-spec test "$STATUS" -eq 1
result unusable-project-spec-no-fallback test ! -e "$SMOKE_LOG/calls"

fixture failed-inventory
export SMOKE_LS_FAIL=1
invoke
result failed-inventory test "$STATUS" -ne 0
result inventory-no-create test "$(cat "$SMOKE_LOG/calls")" = $'version\ndaemon\nls'

# Host mount interpolation is literal, portable and read-only for configuration.
has_mount() {
  local arg
  # BSD grep can miss multibyte matches after a NUL in a UTF-8 locale.
  while IFS= read -r -d '' arg; do
    if [[ "$arg" == "$1" ]]; then return 0; fi
  done < "$SMOKE_LOG/create-argv"
  return 1
}
fixture spec-flow
export SMOKE_INVENTORY='[]'
cat >> "$PROJECT/opencode-sbx/opencode-sbx.yaml" <<'YAML'
cpus: ' 002 '
kits: ["./münchen #1",'./team''s, kit', .\kit.yaml, './"quoted", kit'] # local kits
extraMounts: [] # none
YAML
invoke --version
result spec-flow-create test "$STATUS" -eq 23
result spec-flow-hash has_mount './münchen #1'
result spec-flow-apostrophe has_mount "\"./team's, kit\""
result spec-flow-quotes has_mount '"./""quoted"", kit"'
result spec-flow-backslash has_mount './kit.yaml'

spec_case=0
for invalid in "name: Default" "name: bad-.name" "cpus: 18446744073709551618" \
  'hostPort: 18446744073709551617' 'kits: ["a" "b"]' "kits: ['unclosed]" 'kits: [--help]' \
  $'kits: []\n  - ./kit' $'extraMounts:\n  - host: ./docs\n    readOnly:'; do
  spec_case=$((spec_case + 1))
  fixture "spec-invalid-$spec_case"
  printf '%s\n' "$invalid" >> "$PROJECT/opencode-sbx/opencode-sbx.yaml"
  invoke --recreate
  result "spec-invalid-$spec_case" test "$STATUS" -eq 1
  result "spec-invalid-$spec_case-no-setup" test "$(cat "$SMOKE_LOG/calls")" = version
done

for mount_case in unset empty custom literal; do
  fixture "mount-$mount_case"
  export SMOKE_INVENTORY='{"sandboxes":[]}'
  unset OCWP_SMOKE_GRADLE_HOME
  expected="$HOME/.gradle"
  case "$mount_case" in
    empty) export OCWP_SMOKE_GRADLE_HOME='' ;;
    custom) expected="$CASE/Gradle home ä" ;;
    literal) expected="$CASE/\$(touch SHOULD_NOT_EXIST)" ;;
  esac
  if [[ "$mount_case" == custom || "$mount_case" == literal ]]; then
    OCWP_SMOKE_GRADLE_HOME="$(host_path "$expected")"
    export OCWP_SMOKE_GRADLE_HOME
  fi
  mkdir -p "$expected"
  cat >> "$PROJECT/opencode-sbx/opencode-sbx.yaml" <<'YAML'
extraMounts:
  - host: '${OCWP_SMOKE_GRADLE_HOME:-~/.gradle}'
    sandbox: /home/agent/.gradle-host
    readOnly: true
YAML
  invoke --version
  result "mount-$mount_case-create" test "$STATUS" -eq 23
  result "mount-$mount_case-path" has_mount "$(host_path "$expected"):ro"
  result "mount-$mount_case-no-eval" test ! -e "$PROJECT/SHOULD_NOT_EXIST"
done
fixture mount-missing-variable
unset OCWP_SMOKE_GRADLE_HOME
cat >> "$PROJECT/opencode-sbx/opencode-sbx.yaml" <<'YAML'
extraMounts:
  - host: '${OCWP_SMOKE_GRADLE_HOME}'
    sandbox: /home/agent/.gradle-host
YAML
invoke
result mount-missing-variable test "$STATUS" -ne 0
result mount-missing-no-create test ! -e "$SMOKE_LOG/create-argv"

# Use a real PTY for the launcher while keeping sbx fake. macOS script returns
# the child status by default; util-linux needs -e.
pty=()
if [[ "$(uname -s)" == Darwin ]]; then
  pty=(script -q /dev/null bash -c)
elif command -v script >/dev/null 2>&1 && [[ "$(script --help 2>&1)" == *--return* ]]; then
  pty=(script -q -e -c)
fi
if [[ ${#pty[@]} -gt 0 ]]; then
  for tty_case in terminal redirected-output piped-input acp-global; do
    fixture "pty-$tty_case"
    export SMOKE_TTY=1
    printf -v quoted '%q ' bash "$LAUNCHER"
    expected_tty=1
    case "$tty_case" in
      redirected-output) quoted="$quoted > /dev/null"; expected_tty=0 ;;
      piped-input) quoted="printf prompt | $quoted run prompt"; expected_tty=0 ;;
      acp-global) quoted="$quoted --print-logs acp"; expected_tty=0 ;;
    esac
    set +e
    (cd "$PROJECT" && "${pty[@]}" "$quoted" /dev/null) </dev/null > "$CASE/stdout" 2> "$CASE/stderr"
    STATUS=$?
    set -e
    actual_tty=0
    while IFS= read -r -d '' arg; do [[ "$arg" != -t ]] || actual_tty=1; done < "$SMOKE_LOG/argv"
    result "pty-$tty_case-exit" test "$STATUS" -eq 19
    result "pty-$tty_case-tty" test "$actual_tty" -eq "$expected_tty"
  done
else
  SKIPPED=4
  printf 'unrun: four PTY cases require macOS or util-linux script(1)\n'
fi
printf '\nSmoke result: %s passed, %s failed, %s unrun\n' "$PASSED" "$FAILED" "$SKIPPED"
[[ "$FAILED" -eq 0 ]]
