#!/usr/bin/env bash
# OpenCode Docker Sandbox launcher (no IDE required).
#
# Same sandbox as the IntelliJ plugin: reads opencode-sbx/opencode-sbx.yaml,
# creates the VM if needed, then runs OpenCode inside it with sbx exec
# (never sbx run).
#
# Usage:
#   ./opencode-sbx/opencode-sbx.sh [project] [opencode-args...]  Start the TUI
#   ./opencode-sbx/opencode-sbx.sh run 'prompt'                 Forward a CLI command
#   ./opencode-sbx/opencode-sbx.sh --web                        Start published serve
#   ./opencode-sbx/opencode-sbx.sh acp                          Start ACP (stdio JSON-RPC)
#   ./opencode-sbx/opencode-sbx.sh --sbx-directory DIR [opencode-args...]
#   ./opencode-sbx/opencode-sbx.sh --recreate [--web|--cli|--acp]
#   ./opencode-sbx/opencode-sbx.sh --rm                         Delete the sandbox
#
# Default is the TUI; other OpenCode commands and flags pass through unchanged.
# Web (--web) prints http://127.0.0.1:<port> when healthy.
# ACP is for editor/agent hosts (stdin/stdout JSON-RPC; no TTY).
# Set OPENCODE_PASSWORD (or OPENCODE_SERVER_PASSWORD) for --web basic auth (user opencode).
# If unset, --web prints a temporary password on 2.x; 1.x runs without auth.
# Requires Docker Sandboxes (sbx) on PATH, or set OCWP_SBX.
# Provider credentials belong to sbx secret or a separate OpenCode login in the sandbox.
#
# Literal tilde patterns are intentional: YAML/argv home paths are expanded below.
# shellcheck disable=SC2088
set -euo pipefail

case "$(uname -s 2>/dev/null || true)" in
  MINGW*|MSYS*|CYGWIN*)
    # Git Bash rewrites /-leading argv and env for native programs such as sbx.exe:
    # /home/agent/... would become C:/Program Files/Git/home/agent/...
    export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' MSYS2_ENV_CONV_EXCL='*'
    ;;
esac

CONTROL_DIR="opencode-sbx"
SPEC_NAME="opencode-sbx.yaml"
IN_VM_PORT=4096
# Docker's published OpenCode kits, as in SbxCli.agentFor: the built-in `opencode` agent is
# the latest 2.x kit, or openCodeImage pins a tag or digest of it; 1.x uses the fixed 1.x kit.
V2_AGENT="opencode"
V2_IMAGE_REPOSITORY="docker.io/sbx/opencode"
V1_KIT="docker.io/sbx/opencode:1.18.31"
# First sbx with Docker's v3 OpenCode kits.
MINIMUM_SBX_VERSION="0.51.0"

print_usage() {
  cat <<'USAGE'
Usage: opencode-sbx.sh [launcher-options] [project|opencode-command] [opencode-args...]
  No arguments: start the OpenCode TUI in the existing sandbox (sbx exec, not sbx run).
  --web            Start published opencode serve; print its healthy host URL.
  --cli            Explicit TUI mode (also the default).
  --acp            Start ACP over stdin/stdout (sbx exec -i, no TTY).
  --sbx-directory DIR  Select another project's sandbox (not an OpenCode project argument).
  --init           Write opencode-sbx/opencode-sbx.yaml if missing, then start.
  --recreate       Delete and recreate the sandbox from Docker's selected OpenCode kit, then start.
  --rm             Delete the sandbox and exit.
  --sbx-help       Show launcher help without starting a sandbox.
  -- or --oc-args  Pass remaining arguments directly to OpenCode.
OpenCode flags and commands such as --help, --version, --continue, run and acp
are forwarded. --web is the managed browser mode; plain serve runs inside the VM.
USAGE
}

usage() {
  local status="${1:-2}"
  if [[ "$status" -eq 0 ]]; then print_usage; else print_usage >&2; fi
  exit "$status"
}

INIT=0
RECREATE=0
REMOVE=0
MODE=""
DIR=""
OPENCODE_ARGS=()
CALLER_CWD="$(pwd -P)"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --init) INIT=1 ;;
    --recreate) RECREATE=1 ;;
    --rm) REMOVE=1 ;;
    --web|--cli|--acp)
      [[ -z "$MODE" || "$MODE" == "${1#--}" ]] || usage
      MODE="${1#--}"
      ;;
    --sbx-directory)
      shift
      [[ $# -gt 0 && -n "$1" && -z "$DIR" ]] || usage
      DIR="$1"
      ;;
    --sbx-directory=*)
      [[ -n "${1#*=}" && -z "$DIR" ]] || usage
      DIR="${1#*=}"
      ;;
    --sbx-help) usage 0 ;;
    --oc-args|--) shift; OPENCODE_ARGS=("$@"); break ;;
    --sbx-*) echo "opencode-sbx: unknown launcher option: $1" >&2; usage ;;
    *) OPENCODE_ARGS=("$@"); break ;;
  esac
  shift
done

# Locate OpenCode's command/project after known global options without rewriting
# their values. Unknown options still pass through; never guess whether their
# next argument is a value or a project. OpenCode remains the argument validator.
NATIVE_INDEX=-1
for ((arg_index = 0; arg_index < ${#OPENCODE_ARGS[@]}; arg_index++)); do
  case "${OPENCODE_ARGS[$arg_index]}" in
    --log-level|--model|-m|--session|-s|--prompt|--agent|--port|--hostname|--mdns-domain|--replay-limit)
      arg_index=$((arg_index + 1)) ;;
    --help|-h|--version|-v|--print-logs|--pure|--continue|-c|--fork|--mdns|--auto|--mini|--no-replay) ;;
    --*=*|-m?*|-s?*) ;;
    --) NATIVE_INDEX=$((arg_index + 1)); break ;;
    -*) break ;;
    *) NATIVE_INDEX=$arg_index; break ;;
  esac
done
NATIVE_COMMAND=""
PROJECT_INDEX=-1
if [[ "$NATIVE_INDEX" -ge 0 && "$NATIVE_INDEX" -lt ${#OPENCODE_ARGS[@]} ]]; then
  case "${OPENCODE_ARGS[$NATIVE_INDEX]}" in
    completion|acp|mcp|attach|run|debug|providers|auth|agent|upgrade|uninstall|serve|web|models|stats|export|import|github|pr|session|plugin|plug|db)
      NATIVE_COMMAND="${OPENCODE_ARGS[$NATIVE_INDEX]}" ;;
    *) PROJECT_INDEX=$NATIVE_INDEX ;;
  esac
fi
if [[ "$NATIVE_COMMAND" == acp ]]; then
  [[ -z "$MODE" || "$MODE" == cli || "$MODE" == acp ]] || usage
  MODE=acp
elif [[ "$MODE" == web && "$NATIVE_COMMAND" == serve ]]; then
  # --web already supplies the serve subcommand.
  OPENCODE_ARGS=("${OPENCODE_ARGS[@]:0:$NATIVE_INDEX}" "${OPENCODE_ARGS[@]:$((NATIVE_INDEX + 1))}")
elif [[ "$MODE" != web && ( "$NATIVE_COMMAND" == serve || "$NATIVE_COMMAND" == web ) ]]; then
  [[ "$MODE" != acp ]] || usage
  MODE="command"
fi
MODE="${MODE:-cli}"
if [[ "$REMOVE" -eq 1 && ( "$RECREATE" -eq 1 || ${#OPENCODE_ARGS[@]} -gt 0 ) ]]; then usage; fi
if [[ "$MODE" == web && ${#OPENCODE_ARGS[@]} -gt 0 ]]; then
  for arg in "${OPENCODE_ARGS[@]}"; do
    case "$arg" in
      --port|--port=*|--hostname|--hostname=*)
        echo "opencode-sbx: --web uses guest 0.0.0.0:4096. Set hostPort in the project YAML for the published port, or use native 'serve' for custom guest flags." >&2
        exit 2 ;;
    esac
  done
fi

# Preserve pipes for run/import and ACP, not just interactive input. sbx setup
# can consume stdin even without -i. Reserve stdout for OpenCode's own output.
exec 3<&0 4>&1
exec 1>&2
if [[ "$MODE" == acp || ! -t 3 ]]; then
  exec </dev/null
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
if [[ -z "$DIR" ]]; then
  DIR="$(pwd)"
  if [[ -f "$SCRIPT_DIR/$SPEC_NAME" || -f "$SCRIPT_DIR/opencode.sbx.yaml" || -f "$SCRIPT_DIR/opencode-web-panel.sbx.yaml" ]]; then
    if [[ "$(basename "$SCRIPT_DIR")" == "$CONTROL_DIR" ]]; then
      DIR="$(cd "$SCRIPT_DIR/.." && pwd -P)"
    else
      DIR="$SCRIPT_DIR"
    fi
  elif [[ -f "$SCRIPT_DIR/$CONTROL_DIR/$SPEC_NAME" ]]; then
    DIR="$SCRIPT_DIR"
  fi
fi
if [[ ! -d "$DIR" ]]; then
  echo "opencode-sbx: not a directory: $DIR" >&2
  exit 1
fi
CANONICAL="$(cd "$DIR" && pwd -P)"

identity_path() {
  local p="$1"
  local os drive
  os="$(uname -s 2>/dev/null || true)"
  case "$os" in
    MINGW*|MSYS*|CYGWIN*)
      if command -v cygpath >/dev/null 2>&1; then
        # Git Bash HOME can use an 8.3 alias; sbx/IDE report the long Unicode path.
        p="$(cygpath -a -m -l -C UTF8 "$p" 2>/dev/null || cygpath -u "$p" 2>/dev/null || printf '%s' "$p")"
      fi
      p="${p//\\//}"
      if [[ "$p" =~ ^/([a-zA-Z])(/.*)$ ]]; then
        drive="$(printf '%s' "${BASH_REMATCH[1]}" | LC_ALL=C tr '[:lower:]' '[:upper:]')"
        p="${drive}:${BASH_REMATCH[2]}"
      elif [[ "$p" =~ ^[a-zA-Z]: ]]; then
        drive="$(printf '%s' "${p:0:1}" | LC_ALL=C tr '[:lower:]' '[:upper:]')"
        p="${drive}${p:1}"
      fi
      ;;
  esac
  printf '%s' "$p"
}

is_absolute() {
  [[ "$1" == /* || "$1" =~ ^[A-Za-z]:(/|\\) ]]
}

posix_path() {
  # Like portablePathSeparators: a backslash in an absolute POSIX path is a filename character.
  if [[ "$1" == /* && "$1" != //* ]]; then
    printf '%s' "$1"
  else
    printf '%s' "${1//\\//}"
  fi
}

guest_bind_path() {
  local p
  p="$(posix_path "$1")"
  if [[ "$p" =~ ^[A-Za-z]:/ ]]; then
    local drive
    drive="$(printf '%s' "${p:0:1}" | LC_ALL=C tr '[:upper:]' '[:lower:]')"
    printf '/%s%s' "$drive" "${p:2}"
  else
    printf '%s' "$p"
  fi
}

hash12() {
  if command -v openssl >/dev/null 2>&1; then
    printf '%s' "$1" | openssl dgst -sha256 -r | awk '{print substr($1,1,12)}'
  elif command -v shasum >/dev/null 2>&1; then
    printf '%s' "$1" | shasum -a 256 | awk '{print substr($1,1,12)}'
  else
    printf '%s' "$1" | sha256sum | awk '{print substr($1,1,12)}'
  fi
}
CANONICAL="$(identity_path "$CANONICAL")"
NAME="ide-ocwp-$(hash12 "$CANONICAL")"

check_control_dir() {
  if [[ -L "$CANONICAL/$CONTROL_DIR" ]]; then
    echo "opencode-sbx: expected a project folder at $CANONICAL/$CONTROL_DIR. Remove the symbolic link first." >&2
    exit 1
  fi
  if [[ -e "$CANONICAL/$CONTROL_DIR" && ( ! -d "$CANONICAL/$CONTROL_DIR" || ! -x "$CANONICAL/$CONTROL_DIR" ) ]]; then
    echo "opencode-sbx: cannot open the project folder at $CANONICAL/$CONTROL_DIR." >&2
    exit 1
  fi
}

SPEC=""
check_control_dir
for candidate in \
  "$CANONICAL/$CONTROL_DIR/$SPEC_NAME" \
  "$CANONICAL/$SPEC_NAME" \
  "$CANONICAL/opencode.sbx.yaml" \
  "$CANONICAL/opencode-web-panel.sbx.yaml" \
  "${OCWP_CONFIG_DIR:-${HOME}/.config/opencode-web-panel}/sbx/${NAME}.yaml"; do
  # Match SbxLaunchSpec.inspect: only a missing file permits a lower-priority spec.
  if [[ -L "$candidate" ]]; then
    echo "opencode-sbx: replace the symbolic link at $candidate with a regular file." >&2
    exit 1
  fi
  if [[ ! -e "$candidate" ]]; then continue; fi
  if [[ ! -f "$candidate" || ! -r "$candidate" ]]; then
    echo "opencode-sbx: expected a readable regular file at $candidate." >&2
    exit 1
  fi
  SPEC="$candidate"
  break
done

SBX="${OCWP_SBX:-sbx}"
if ! command -v "$SBX" >/dev/null 2>&1; then
  echo "opencode-sbx: sbx not found. Install Docker Sandboxes and ensure sbx is on PATH." >&2
  exit 1
fi
if [[ "$SBX" == */* ]] && ! is_absolute "$SBX"; then
  SBX="$(pwd)/$SBX"
fi
# Same check as SbxCli.unsupportedSbxVersion: an unreadable version is not proof of an old CLI.
sbx_version_pattern='(^|[^0-9A-Za-z_.])v?([0-9]+)\.([0-9]+)\.([0-9]+)'
if [[ "$("$SBX" version 2>/dev/null || true)" =~ $sbx_version_pattern ]]; then
  sbx_major=$((10#${BASH_REMATCH[2]}))
  sbx_minor=$((10#${BASH_REMATCH[3]}))
  sbx_patch=$((10#${BASH_REMATCH[4]}))
  IFS=. read -r min_major min_minor min_patch <<< "$MINIMUM_SBX_VERSION"
  if (( sbx_major < min_major ||
        (sbx_major == min_major && sbx_minor < min_minor) ||
        (sbx_major == min_major && sbx_minor == min_minor && sbx_patch < min_patch) )); then
    echo "opencode-sbx: Docker Sandboxes $sbx_major.$sbx_minor.$sbx_patch is too old; Docker's OpenCode kit needs sbx $MINIMUM_SBX_VERSION or later." >&2
    exit 1
  fi
fi

# Read one scalar without a subshell: invalid input must stop the whole launcher.
# Quotes can start a scalar, but an apostrophe in a plain path is literal.
yaml_scalar() {
  local raw="$1" flow="${2:-}" v quote="'" single="^'([^']|'')*'" double='^"([^"\\]|\\.)*"'
  YAML_REST=""
  case "$raw" in
    \"*|\'*)
      [[ "$raw" =~ $single || "$raw" =~ $double ]] || spec_error "unterminated quoted value"
      v="${BASH_REMATCH[0]}"
      YAML_REST="${raw:${#v}}"
      if [[ "$v" == \"* ]]; then
        v="${v:1:${#v}-2}"
        v="${v//\\\"/\"}"
        v="${v//\\\\/\\}"
      else
        v="${v:1:${#v}-2}"
        v="${v//$quote$quote/$quote}"
      fi
      if [[ -z "$flow" && -n "$YAML_REST" && ! "$YAML_REST" =~ ^[[:blank:]]+# ]]; then
        spec_error "unexpected text after quoted value"
      fi
      ;;
    *)
      v="${raw%%[[:blank:]]#*}"
      [[ "$v" != \#* ]] || v=""
      if [[ -n "$flow" ]]; then
        v="${v%%,*}"
        v="${v%%\]*}"
        YAML_REST="${raw:${#v}}"
        [[ "$v" != *"["* ]] || spec_error "invalid kits list"
      fi
      v="${v%"${v##*[![:space:]]}"}"
      case "$v" in
        "|"|">"|"{"*|"["*) spec_error "expected a plain or quoted value" ;;
      esac
      ;;
  esac
  YAML_VALUE="$v"
}

MEMORY="4g"
CPUS="2"
WORKDIR="./"
SHARE_CONFIG="false"
OPENCODE_VERSION=""
OPENCODE_IMAGE=""
PROTECT_FILES="true"
PERSIST_SESSIONS="true"
HOST_PORT=""
KITS=()
MOUNT_HOSTS=()
MOUNT_SANDBOXES=()
MOUNT_READONLY=()

add_kit() {
  local ref="$1"
  case "$ref" in
    ""|\#*|-*|[[:space:]]*|*[[:space:]]) spec_error "invalid kit reference" ;;
  esac
  ref="$(posix_path "$ref")"
  if [[ "$ref" == "~" || "$ref" == "~/"* ]]; then ref="${HOME}${ref:1}"; fi
  [[ "$seen_kits" != *$'\n'"$ref"$'\n'* ]] || return 0
  seen_kits+="$ref"$'\n'
  KITS+=("$ref")
}

parse_flow_kits() {
  local rest="${1#\[}"
  while :; do
    rest="${rest#"${rest%%[![:blank:]]*}"}"
    [[ "$rest" != "]"* ]] || break
    yaml_scalar "$rest" flow
    add_kit "$YAML_VALUE"
    rest="${YAML_REST#"${YAML_REST%%[![:blank:]]*}"}"
    [[ "$rest" != "]"* ]] || break
    [[ "$rest" == ,* ]] || spec_error "invalid kits list"
    rest="${rest:1}"
  done
  [[ "$rest" == "]" || "${rest:1}" =~ ^[[:blank:]]+# ]] || spec_error "invalid kits list"
}

spec_error() {
  echo "opencode-sbx: invalid spec $SPEC: $*" >&2
  exit 1
}

lower() {
  printf '%s' "$1" | LC_ALL=C tr '[:upper:]' '[:lower:]'
}

valid_sandbox_name() {
  local label='[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?' name
  [[ ${#1} -ge 2 && ${#1} -le 63 && "$1" =~ ^$label(\.$label)*$ ]] || return 1
  name="$(lower "$1")"
  [[ "$name" != default ]] || return 1
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
      [[ ! "${name%%.*}" =~ ^(con|prn|aux|nul|com[1-9]|lpt[1-9])$ ]] || return 1 ;;
  esac
}

# Bound the number of digits before letting Bash perform any arithmetic.
positive_decimal() {
  local digits="${1#+}"
  [[ "$digits" =~ ^0*([1-9][0-9]*)$ ]] || return 1
  DECIMAL="${BASH_REMATCH[1]}"
  [[ ${#DECIMAL} -le ${#2} && "$DECIMAL" -le "$2" ]]
}

# Same rules as SbxLaunchSpec.parseYamlResult: anything outside the subset the plugin writes
# makes the spec invalid instead of being skipped. Sets FLAG_VALUE (no subshell, so
# spec_error can exit the launcher).
spec_flag() {
  FLAG_VALUE="$(lower "$2")"
  case "$FLAG_VALUE" in
    true|false) ;;
    *) spec_error "$1 must be true or false" ;;
  esac
}

finish_mount() {
  [[ "$MOUNT_OPEN" -eq 1 ]] || return 0
  MOUNT_OPEN=0
  local host sandbox ro="0"
  host="$(posix_path "$MOUNT_HOST")"
  if [[ "$(lower "$host")" == *:ro && "${#host}" -gt 3 ]]; then
    host="${host:0:${#host}-3}"
    ro="1"
  fi
  [[ "$host" == *[![:space:]]* ]] || spec_error "every extraMounts entry needs a host"
  if [[ -n "$MOUNT_RO_SET" ]]; then
    spec_flag readOnly "$MOUNT_RO"
    if [[ "$FLAG_VALUE" == true ]]; then ro="1"; fi
  fi
  sandbox="$(posix_path "$MOUNT_SANDBOX")"
  [[ "$sandbox" == *[![:space:]]* ]] || sandbox="$host"
  MOUNT_HOSTS+=("$host")
  MOUNT_SANDBOXES+=("$sandbox")
  MOUNT_READONLY+=("$ro")
}

set_mount_key() {
  local key="$1" val="$2"
  case "$key" in
    host) [[ -z "$MOUNT_HOST_SET" ]] || spec_error "duplicate host in mount"; MOUNT_HOST_SET=1; MOUNT_HOST="$val" ;;
    sandbox) [[ -z "$MOUNT_SANDBOX_SET" ]] || spec_error "duplicate sandbox in mount"; MOUNT_SANDBOX_SET=1; MOUNT_SANDBOX="$val" ;;
    readOnly)
      [[ -z "$MOUNT_RO_SET" ]] || spec_error "duplicate readOnly in mount"
      MOUNT_RO_SET=1
      val="${val#"${val%%[![:space:]]*}"}"
      MOUNT_RO="${val%"${val##*[![:space:]]}"}"
      ;;
  esac
}

parse_spec() {
  local file="$1" section="" seen=" " line content key raw val g1 g3
  local version_raw="" install_v2="" bytes yaml="" LC_ALL=C seen_kits=$'\n'
  # Parse one bounded snapshot. In the C locale read -n and ${#yaml} count bytes.
  bytes="$(wc -c < "$file")" || spec_error "cannot read the sandbox spec"
  (( bytes <= 1024 * 1024 )) || spec_error "the sandbox spec exceeds 1 MiB"
  if IFS= read -r -d '' -n "$((bytes + 1))" yaml < "$file" || (( ${#yaml} != bytes )); then
    spec_error "the sandbox spec changed while reading or contains a NUL byte"
  fi
  # Bash reads arbitrary bytes. Match the plugin's strict decoder, even in comments.
  if [[ "$yaml" =~ [^[:print:][:space:]] ]]; then
    command -v iconv >/dev/null || spec_error "install iconv to check non-ASCII specs"
    iconv -f UTF-8 -t UTF-8 >/dev/null <<< "$yaml" || spec_error "save the file as UTF-8"
  fi
  MOUNT_OPEN=0
  CANONICAL_SET=0
  while IFS= read -r line || [[ -n "$line" ]]; do
    # Bash 3.2 scans every suffix for ${line%...} when it doesn't match. A long
    # LF-only comment can take seconds even before the parser skips it.
    if [[ "${line: -1}" == $'\r' ]]; then line="${line:0:${#line}-1}"; fi
    [[ "$line" != *$'\r'* ]] || spec_error "use LF or CRLF line endings"
    [[ "$line" =~ ^[[:blank:]]*# ]] && continue
    if [[ "$line" =~ [[:space:]]+$ ]]; then line="${line:0:${#line}-${#BASH_REMATCH[0]}}"; fi
    [[ -z "$line" ]] && continue
    [[ "$line" =~ ^([[:blank:]]*)(.*)$ ]]
    local indent_text="${BASH_REMATCH[1]}"
    content="${BASH_REMATCH[2]}"
    [[ "$indent_text" == *$'\t'* ]] && spec_error "tabs are not allowed for indentation"
    if [[ -z "$indent_text" ]]; then
      finish_mount
      [[ "$content" =~ ^([A-Za-z][A-Za-z0-9_]*):([[:space:]]+(.*))?$ ]] || spec_error "expected \"key: value\": $content"
      key="${BASH_REMATCH[1]}"
      raw="${BASH_REMATCH[3]}"
      [[ "$seen" == *" $key "* ]] && spec_error "duplicate key $key"
      seen="$seen$key "
      section="$key"
      case "$key" in
        kits)
          if [[ "$raw" == "["* ]]; then
            parse_flow_kits "$raw"
            section=""
          elif [[ -n "$raw" && "$raw" != \#* ]]; then
            spec_error "kits must be a list"
          fi
          ;;
        extraMounts)
          if [[ -n "$raw" && "$raw" != \#* ]]; then
            [[ "$raw" == "[]" || "$raw" =~ ^\[\][[:blank:]]+# ]] || spec_error "extraMounts must be a block list of host/sandbox entries"
            section=""
          fi
          ;;
        setupCommands|networkAllows|networkAllowPresets|extraNetworkAllows) ;;
        *)
          yaml_scalar "$raw"
          val="$YAML_VALUE"
          if [[ "$key" != canonicalDirectory && "$key" != workingDirectory ]]; then
            val="${val#"${val%%[![:space:]]*}"}"
            val="${val%"${val##*[![:space:]]}"}"
          fi
          case "$key" in
            schemaVersion) positive_decimal "$val" 1 || spec_error "unsupported schemaVersion $val" ;;
            canonicalDirectory) CANONICAL="$val"; CANONICAL_SET=1 ;;
            workingDirectory) WORKDIR="$val" ;;
            name)
              if [[ -n "$val" ]]; then
                valid_sandbox_name "$val" || spec_error "invalid sandbox name"
                NAME="$val"
              fi
              ;;
            memory)
              val="$(lower "$val")"
              [[ "$val" =~ ^[1-9][0-9]*[gm]$ ]] || spec_error "memory must be at least 512m, for example 4g"
              if [[ "$val" == *g ]]; then
                positive_decimal "${val%g}" 8589934591 || spec_error "memory is too large"
              else
                positive_decimal "${val%m}" 8796093022207 && [[ "$DECIMAL" -ge 512 ]] ||
                  spec_error "memory must be at least 512m and fit in a byte count"
              fi
              MEMORY="$val"
              ;;
            cpus)
              positive_decimal "$val" 32 || spec_error "cpus must be 1 to 32"
              CPUS="$DECIMAL"
              ;;
            hostPort)
              if [[ -n "$val" ]]; then
                positive_decimal "$val" 65535 || spec_error "hostPort must be 1 to 65535"
                HOST_PORT="$DECIMAL"
              fi
              ;;
            shareHostOpencodeConfig) spec_flag "$key" "$val"; SHARE_CONFIG="$FLAG_VALUE" ;;
            protectSandboxFiles) spec_flag "$key" "$val"; PROTECT_FILES="$FLAG_VALUE" ;;
            persistSandboxSessions) spec_flag "$key" "$val"; PERSIST_SESSIONS="$FLAG_VALUE" ;;
            useSandbox|enableIntellijMcp) spec_flag "$key" "$val" ;;
            installOpenCodeV2) spec_flag "$key" "$val"; install_v2="$FLAG_VALUE" ;;
            openCodeVersion)
              version_raw="$(lower "$val")"
              case "$version_raw" in
                1|1.x|v1|2|2.x|v2) ;;
                *) spec_error "openCodeVersion must be 1.x or 2.x" ;;
              esac
              ;;
            openCodeImage) [[ "$val" == latest ]] || OPENCODE_IMAGE="$val" ;;
          esac
          ;;
      esac
      continue
    fi
    case "$section" in
      "") spec_error "indented line outside a list: $content" ;;
      kits)
        [[ "$content" =~ ^-[[:space:]]+(.*)$ ]] || spec_error "expected \"- kit\": $content"
        yaml_scalar "${BASH_REMATCH[1]}"
        add_kit "$YAML_VALUE"
        ;;
      extraMounts)
        if [[ "$content" =~ ^-[[:space:]]+(host|sandbox|readOnly):([[:space:]]+(.*))?$ ]]; then
          g1="${BASH_REMATCH[1]}"
          g3="${BASH_REMATCH[3]}"
          finish_mount
          MOUNT_OPEN=1
          MOUNT_HOST="" MOUNT_SANDBOX="" MOUNT_RO=""
          MOUNT_HOST_SET="" MOUNT_SANDBOX_SET="" MOUNT_RO_SET=""
        elif [[ "$content" =~ ^(host|sandbox|readOnly):([[:space:]]+(.*))?$ ]]; then
          g1="${BASH_REMATCH[1]}"
          g3="${BASH_REMATCH[3]}"
          [[ "$MOUNT_OPEN" -eq 1 ]] || spec_error "mount entries start with \"- host:\""
        else
          spec_error "expected host, sandbox or readOnly: $content"
        fi
        yaml_scalar "$g3"
        set_mount_key "$g1" "$YAML_VALUE"
        ;;
      setupCommands|networkAllows|networkAllowPresets|extraNetworkAllows) ;;
      schemaVersion|canonicalDirectory|workingDirectory|name|memory|cpus|openCodeVersion|openCodeImage|hostPort|shareHostOpencodeConfig|protectSandboxFiles|persistSandboxSessions|useSandbox|enableIntellijMcp|installOpenCodeV2)
        spec_error "$section must be a plain value"
        ;;
    esac
  done <<< "$yaml"
  finish_mount
  [[ "$CANONICAL_SET" -eq 1 && "$CANONICAL" == *[![:space:]]* ]] || spec_error "canonicalDirectory is required"
  case "$version_raw" in
    2|2.x|v2) OPENCODE_VERSION="2.x" ;;
    1|1.x|v1) OPENCODE_VERSION="1.x" ;;
    *) [[ "$install_v2" == true ]] && OPENCODE_VERSION="2.x" || OPENCODE_VERSION="1.x" ;;
  esac
  # Same rules as SbxCli.openCodeImageProblem.
  if [[ -n "$OPENCODE_IMAGE" ]]; then
    [[ "$OPENCODE_VERSION" == "2.x" ]] || spec_error "openCodeImage applies only to openCodeVersion 2.x"
    local image_tag='^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$' image_digest='^sha256:[0-9a-f]{64}$'
    local release_tag='^([0-9]+)\.[0-9]+\.[0-9]+$'
    [[ "$OPENCODE_IMAGE" =~ $image_tag || "$OPENCODE_IMAGE" =~ $image_digest ]] ||
      spec_error "openCodeImage must be a Docker tag such as 2.2.7 or a sha256: digest"
    if [[ "$OPENCODE_IMAGE" =~ $release_tag && ! "${BASH_REMATCH[1]}" =~ ^0*2$ ]]; then
      spec_error "openCodeImage $OPENCODE_IMAGE is not an OpenCode 2 image"
    fi
  fi
}

write_init_spec() (
  mkdir -p "$CANONICAL/$CONTROL_DIR"
  cd "$CANONICAL/$CONTROL_DIR"
  if [[ -L "$CANONICAL/$CONTROL_DIR" || ! "$CANONICAL/$CONTROL_DIR" -ef . ]]; then
    echo "opencode-sbx: the project folder changed during setup. Check $CANONICAL/$CONTROL_DIR." >&2
    exit 1
  fi
  # A concurrent --init or editor save may have created the file since discovery.
  set -o noclobber
  cat > "$SPEC_NAME" <<EOF
schemaVersion: 1
canonicalDirectory: ./
workingDirectory: ./
name: $NAME
memory: 4g
cpus: "2"
kits: []
extraMounts: []
shareHostOpencodeConfig: false
openCodeVersion: 1.x
enableIntellijMcp: false
protectSandboxFiles: true
persistSandboxSessions: true
EOF
)

if [[ "$INIT" -eq 1 ]]; then
  if [[ -n "$SPEC" ]]; then
    echo "opencode-sbx: spec already exists at $SPEC" >&2
  else
    write_init_spec
    echo "Wrote $CANONICAL/$CONTROL_DIR/$SPEC_NAME" >&2
    SPEC="$CANONICAL/$CONTROL_DIR/$SPEC_NAME"
  fi
fi

if [[ -z "$SPEC" || ! -f "$SPEC" ]]; then
  echo "opencode-sbx: no $CONTROL_DIR/$SPEC_NAME in $CANONICAL (and no machine copy for $NAME)." >&2
  echo "Ask a teammate to commit $CONTROL_DIR/$SPEC_NAME, or run: opencode-sbx.sh --init" >&2
  exit 1
fi
NAME=""
parse_spec "$SPEC"
OPENCODE_VERSION="${OPENCODE_VERSION:-1.x}"
if [[ "$OPENCODE_VERSION" != "2.x" ]]; then
  AGENT="$V1_KIT"
elif [[ -z "$OPENCODE_IMAGE" ]]; then
  AGENT="$V2_AGENT"
elif [[ "$OPENCODE_IMAGE" == sha256:* ]]; then
  AGENT="$V2_IMAGE_REPOSITORY@$OPENCODE_IMAGE"
else
  AGENT="$V2_IMAGE_REPOSITORY:$OPENCODE_IMAGE"
fi

spec_dir="$(cd "$(dirname "$SPEC")" && pwd -P)"
if [[ "$(basename "$spec_dir")" == "$CONTROL_DIR" && "$(basename "$SPEC")" == "$SPEC_NAME" ]]; then
  spec_base="$(cd "$spec_dir/.." && pwd -P)"
else
  spec_base="$spec_dir"
fi
CANONICAL="$(posix_path "$CANONICAL")"
if ! is_absolute "$CANONICAL"; then
  resolved="$(cd "$spec_base/$CANONICAL" && pwd -P)" || exit 1
  CANONICAL="$(identity_path "$resolved")"
  NAME="ide-ocwp-$(hash12 "$CANONICAL")"
else
  resolved="$(cd "$CANONICAL" && pwd -P)" || exit 1
  CANONICAL="$(identity_path "$resolved")"
  if [[ -z "$NAME" ]]; then NAME="ide-ocwp-$(hash12 "$CANONICAL")"; fi
  if [[ "$CANONICAL" != "$(identity_path "$spec_base")" ]]; then
    echo "opencode-sbx: note: $SPEC mounts $CANONICAL read-write as the workspace." >&2
  fi
fi
WORKDIR="$(posix_path "$WORKDIR")"
if [[ "$WORKDIR" != *[![:space:]]* || "$WORKDIR" == "~"* || "$WORKDIR" =~ ^[A-Za-z]: ]] || is_absolute "$WORKDIR"; then
  spec_error "workingDirectory must be a relative path inside the workspace"
fi
if [[ "/$WORKDIR/" == */../* ]] && ! awk -F/ '{
  for (i = 1; i <= NF; i++) {
    if ($i == "" || $i == ".") continue
    if ($i == "..") { if (!depth) exit 1; depth-- }
    else depth++
  }
}' <<< "$WORKDIR"; then
  spec_error "workingDirectory must stay inside the workspace"
fi
if [[ ! -d "$CANONICAL/$WORKDIR" ]]; then
  spec_error "workingDirectory does not exist inside the workspace: $WORKDIR"
fi
selected_workdir="$CANONICAL/$WORKDIR"
resolved_workdir="$(cd -P "$selected_workdir" && pwd -P)"
if [[ "/$WORKDIR/" == */../* && "$resolved_workdir" != "$(cd -L "$CANONICAL/$WORKDIR" && pwd -P)" ]]; then
  spec_error "workingDirectory resolves to different folders through symbolic links"
fi
resolved_workdir="$(identity_path "$resolved_workdir")"
case "$resolved_workdir" in
  "$CANONICAL"|"$CANONICAL/"*) WORKDIR="$resolved_workdir" ;;
  *) spec_error "workingDirectory must be inside the workspace: $WORKDIR" ;;
esac
# OpenCode's positional [project] is relative to the caller, not the launcher's
# location or the sandbox's configured working directory. Subcommands and flags
# stay untouched; existing host directories get their in-guest spelling.
if [[ "$MODE" == cli && "$PROJECT_INDEX" -ge 0 ]]; then
  project_arg="${OPENCODE_ARGS[$PROJECT_INDEX]}"
  if [[ "$project_arg" == "~" || "$project_arg" == "~/"* ]]; then
    project_arg="${HOME}${project_arg:1}"
  elif [[ "$project_arg" == [A-Za-z]:* ]] && command -v cygpath >/dev/null 2>&1; then
    project_arg="$(cygpath -u "$project_arg")"
  elif ! is_absolute "$project_arg"; then
    project_arg="$CALLER_CWD/$project_arg"
  fi
  if [[ -d "$project_arg" ]]; then
    OPENCODE_ARGS[PROJECT_INDEX]="$(guest_bind_path "$(identity_path "$(cd "$project_arg" && pwd -P)")")"
  fi
fi
# Local kit and mount paths are project-relative, including for the machine launcher.
cd "$CANONICAL"

# Inventory reads below need a running daemon; a stopped one is not proof of absence.
if daemon_start_output="$("$SBX" daemon start --detach 2>&1)"; then
  :
elif [[ "$daemon_start_output" == *"detach"* &&
        ( "$daemon_start_output" == *"unknown flag"* || "$daemon_start_output" == *"flag provided but not defined"* ||
          "$daemon_start_output" == *"unrecognized option"* ) ]]; then
  "$SBX" daemon start >/dev/null
else
  echo "opencode-sbx: could not start sandbox daemon: $daemon_start_output" >&2
  exit 1
fi

sandbox_json() {
  local inventory
  inventory="$("$SBX" ls --json)" || return 2
  if ! sbx_json_rows "$inventory" >/dev/null; then
    echo "opencode-sbx: invalid sandbox inventory; refusing to create or remove a VM." >&2
    return 2
  fi
  printf '%s' "$inventory"
}

sbx_json_rows() {
  # No jq/runtime dependency in the standalone launcher. Validate the whole JSON
  # before emitting rows; accept both list envelopes and ignore unknown fields.
  # In port mode emit only TCP listeners forwarding to the requested guest port.
  printf '%s' "$1" | awk -v wanted="${2:-}" -v mode="${3:-}" '
    function fail() { exit 2 }
    function whitespace() { while (substr(text, pos, 1) ~ /[ \t\r\n]/ && pos <= length(text)) pos++ }
    function string(    start,c,escape) {
      start = pos++
      while (pos <= length(text)) {
        c = substr(text, pos++, 1)
        if (c == "\"") return substr(text, start, pos - start)
        if (c ~ /[[:cntrl:]]/) fail()
        if (c == "\\") {
          escape = substr(text, pos++, 1)
          if (escape == "u") {
            if (substr(text, pos, 4) !~ /^[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]$/) fail()
            pos += 4
          } else if (escape !~ /^["\\\/bfnrt]$/) fail()
        }
      }
      fail()
    }
    # Decode the path escapes produced by Go. Never treat a JSON string containing
    # a path, or a nested array in some other field, as a workspace.
    function workspace(token,    s,path,i,escaped,windows) {
      s = substr(token, 2, length(token)-2)
      windows = s ~ /^[a-zA-Z]:/ || substr(s, 1, 4) == "\\\\\\\\"
      while ((i = index(s, "\\"))) {
        path = path substr(s, 1, i-1)
        escaped = substr(s, i+1, 1)
        if (escaped == "u") {
          escaped = tolower(substr(s, i+2, 4))
          if (escaped == "0026") path = path "&"
          else if (escaped == "003c") path = path "<"
          else if (escaped == "003e") path = path ">"
          else fail()
          s = substr(s, i+6)
        } else {
          if (escaped == "\\") path = path (windows ? "/" : "\\")
          else if (escaped == "/" || escaped == "\"") path = path escaped
          else fail()
          s = substr(s, i+2)
        }
      }
      if (path s == "") fail()
      return path s
    }
    function value(depth, rows, paths,    c,key,start,tail) {
      if (depth > 64) fail()
      whitespace()
      c = substr(text, pos, 1)
      if ((rows || paths) && c != "[") fail()
      if (c == "\"") { string(); return }
      if (c == "{") {
        pos++; whitespace()
        if (substr(text, pos, 1) == "}") { pos++; return }
        while (pos <= length(text)) {
          whitespace()
          if (substr(text, pos, 1) != "\"") fail()
          key = string(); whitespace()
          if (substr(text, pos++, 1) != ":") fail()
          if (depth == 0 && key == "\"sandboxes\"") {
            if (found++) fail()
            value(depth + 1, 1)
          } else {
            whitespace(); start = pos
            value(depth + 1, 0, mode == "workspaces" && depth == rowDepth && key == "\"workspaces\"")
            if (rowDepth && depth == rowDepth) {
              if (key in fields) fail()
              fields[key] = substr(text, start, pos - start)
            }
          }
          whitespace(); c = substr(text, pos++, 1)
          if (c == "}") return
          if (c != ",") fail()
        }
        fail()
      }
      if (c == "[") {
        pos++; whitespace()
        if (substr(text, pos, 1) == "]") { pos++; return }
        while (pos <= length(text)) {
          whitespace(); start = pos
          if (rows && substr(text, pos, 1) != "{") fail()
          if (rows) {
            rowDepth = depth + 1
            for (key in fields) delete fields[key]
          }
          if (paths) {
            if (substr(text, pos, 1) != "\"") fail()
            objects[++count] = workspace(string())
          } else value(depth + 1, 0)
          if (rows) rowDepth = 0
          if (rows && probe) {
            if (checked++) fail()
            pid = fields["\"pid\""] ~ /^[0-9]+$/
            if (mode == "identity") {
              if (!pid || fields["\"version\""] !~ /^"[^"[:space:]]+"$/) fail()
              if ("\"urls\"" in fields && fields["\"urls\""] !~ /^\[/) fail()
            } else if (fields["\"healthy\""] != "true" &&
                       !(mode == "api-health" && pid && fields["\"healthy\""] == "")) fail()
          } else if (rows && mode == "ports") {
            host = fields["\"host_port\""]
            proto = tolower(fields["\"protocol\""])
            ip = fields["\"host_ip\""]
            if (ip == "\"127.0.0.1\"" || ip == "\"0.0.0.0\"") {
              if (host !~ /^[1-9][0-9]*$/ || host + 0 > 65535 || proto !~ /^"(tcp|udp)[46]?"$/) fail()
            }
            if ((ip == "\"127.0.0.1\"" || ip == "\"0.0.0.0\"") && proto ~ /^"tcp4?"$/) {
              if (listeners[host]++) fail()
              if (ip == "\"127.0.0.1\"" && fields["\"sandbox_port\""] "" == wanted)
                objects[++count] = host " " substr(proto, 2, length(proto)-2)
            }
          } else if (rows) {
            rowName = fields["\"name\""]
            if (rowName !~ /^".+"$/ || names[rowName]++) fail()
            if ("\"id\"" in fields && ids[fields["\"id\""]]++) fail()
            if (mode != "workspaces" && (wanted == "" || rowName == "\"" wanted "\"")) {
              if (wanted != "" && (fields["\"id\""] !~ /^"[a-zA-Z0-9_-]+"$/ ||
                  fields["\"agent\""] != "\"opencode\"")) fail()
              if (mode == "id") {
                objects[++count] = fields["\"id\""]
              } else objects[++count] = substr(text, start, pos - start)
            }
          }
          whitespace(); c = substr(text, pos++, 1)
          if (c == "]") return
          if (c != ",") fail()
        }
        fail()
      }
      tail = substr(text, pos)
      if (!match(tail, /^(true|false|null|-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?)/)) fail()
      pos += RLENGTH
    }
    { text = text $0 "\n" }
    END {
      pos = 1; whitespace()
      probe = mode == "identity" || mode == "health" || mode == "api-health"
      array = substr(text, pos, 1) == "["
      if (!array && (mode == "ports" || substr(text, pos, 1) != "{")) fail()
      if (array) found = 1
      value(0, array); whitespace()
      if (!found || pos <= length(text) || (probe && !checked)) fail()
      # Existing callers consume one object per line, including pretty-printed JSON.
      for (i = 1; i <= count; i++) {
        gsub(/[\r\n]/, "", objects[i])
        print objects[i]
      }
    }
  '
}

sandbox_entry_for_name() {
  local name="$1" json obj
  if [[ $# -ge 2 ]]; then json="$2"; else json="$(sandbox_json)" || return 2; fi
  if ! obj="$(sbx_json_rows "$json" "$name")"; then
    echo "opencode-sbx: cannot verify $name as an OpenCode sandbox. Check its ID and agent in sbx ls --json." >&2
    return 2
  fi
  [[ -n "$obj" ]] || return 1
  printf '%s' "$obj"
}

valid_bind_path() {
  local path="${1#[A-Za-z]:}"
  [[ "$path" == /* && "$path" != *:* && "$path" != *$'\n'* && "$path" != *$'\r'* &&
     "$path/" != */../* && "$path/" != */./* && "${path#/}" != *//* ]]
}

# sbx workspaces are source[:/guest/path][:ro]. Keep the Windows drive colon.
split_workspace() {
  local paths="${1%:[rR][oO]}" pattern='^([A-Za-z]:)?(/[^:]*)(:(/[^:]*))?$'
  [[ "$paths" =~ $pattern ]] || return 1
  BIND_SOURCE="${BASH_REMATCH[1]}${BASH_REMATCH[2]}"
  BIND_DEFAULT="$BIND_SOURCE"
  if [[ "$BIND_SOURCE" != /* ]]; then BIND_DEFAULT="$(guest_bind_path "$BIND_SOURCE")"; fi
  BIND_GUEST="${BASH_REMATCH[4]:-$BIND_DEFAULT}"
  valid_bind_path "$BIND_SOURCE" && valid_bind_path "$BIND_GUEST"
}

check_bind_path() {
  valid_bind_path "$1" || spec_error "use an absolute, normalized sandbox mount path without a colon or line break: $1"
}

# Keep XDG and the generated session link at the configured path. Docker retains
# the original source after a symlink moves; record that source in the inventory.
fixed_workspace() {
  local source
  source="$(resolve_host_path "$1")" || return 1
  check_bind_path "$source"
  if [[ "$source" == "$1" ]]; then printf '%s' "$source"
  else printf '%s:%s' "$source" "$(guest_bind_path "$1")"
  fi
}

# 1 means absent, 2 means the inventory is ambiguous or could not be verified.
entry_has_workspace() {
  local paths item host guest expected="${2%:ro}" arg="$2" found=0 BIND_SOURCE BIND_GUEST
  local source target BIND_DEFAULT
  if [[ "${3:-}" == config || "${3:-}" == store ]]; then
    arg="$(fixed_workspace "$expected")" || return 2
    if [[ "${3:-}" == config ]]; then arg+=":ro"; fi
  fi
  split_workspace "$arg" || return 2
  source="$BIND_SOURCE"
  target="$BIND_GUEST"
  paths="$(sbx_json_rows "[$1]" "" workspaces)" || return 2
  while IFS= read -r item; do
    split_workspace "$item" || return 2
    host="$BIND_SOURCE"
    guest="$BIND_GUEST"
    if [[ "$host" == "$source" || "$host" -ef "$source" || "${guest%/}" == "${target%/}" ]]; then
      [[ "$found" -eq 0 && "$item" == "$arg" ]] || return 2
      found=1
    elif [[ "$guest" != "$BIND_DEFAULT" &&
            ( "${guest%/}/" == "${target%/}/"* || "${target%/}/" == "${guest%/}/"* ) ]]; then
      # A mapped subtree can hide the working directory or .opencode.
      return 2
    elif [[ "${3:-}" == config ]]; then
      if overlaps_config "$host" || { [[ "$host" != "$guest" ]] && overlaps_config "$guest"; }; then return 2; fi
      if [[ -e "$host" ]] && overlaps_config "$(resolve_host_path "$host")"; then return 2; fi
    elif [[ "${3:-}" == store && ( "$host" == */sbx/"$NAME" || "$guest" == */sbx/"$NAME" ) ]]; then
      # A changed data root must not silently disconnect an existing store.
      return 2
    elif [[ "${3:-}" == store && -n "${STORE_BIND:-}" ]]; then
      if overlaps_store "$host" || overlaps_mount "$guest" "$PERSIST_HOME" "$STORE_BIND" "$PERSIST_GUEST"; then return 2; fi
    fi
  done <<< "$paths"
  [[ "$found" -eq 1 ]]
}

# Local sbx commands address a VM by name. Recheck its ID after slow setup and before removal.
refresh_sandbox_identity() {
  local current id expected
  expected="$(sbx_json_rows "[$EXISTING_ENTRY]" "$NAME" id)" || return 1
  current="$(sandbox_entry_for_name "$NAME")" || return 1
  id="$(sbx_json_rows "[$current]" "$NAME" id)" || return 1
  [[ -n "$id" && "$id" == "$expected" ]] || return 1
  entry_has_workspace "$current" "$CANONICAL" || return 1
  EXISTING_ENTRY="$current"
}

is_local_kit() {
  case "$1" in
    [Gg][Ii][Tt]+*|*'://'*) return 1 ;;
    .|..|./*|../*|/*|"~"*|[A-Za-z]:/*) return 0 ;;
    *) return 1 ;;
  esac
}

remove_sandbox() {
  if ! entry_has_workspace "$EXISTING_ENTRY" "$CANONICAL" || ! refresh_sandbox_identity; then
    echo "opencode-sbx: no owned sandbox $NAME for $CANONICAL with a verified ID. Nothing was removed." >&2
    exit 1
  fi
  if [[ "$RECREATE" -eq 1 ]]; then
    verify_mount_sources provision
    check_installed_store
    if [[ "$STORE_ATTACHED" == true || "$PERSIST_SESSIONS" == true ]]; then check_store_setup; fi
  fi
  if ! "$SBX" rm --force "$NAME"; then
    echo "opencode-sbx: could not remove sandbox $NAME" >&2
    exit 1
  fi
}

if [[ "$REMOVE" -eq 1 ]]; then
  if ! EXISTING_ENTRY="$(sandbox_entry_for_name "$NAME")"; then
    echo "opencode-sbx: no owned sandbox $NAME for $CANONICAL" >&2
    exit 1
  fi
  remove_sandbox
  echo "Removed sandbox $NAME"
  exit 0
fi

serve_env=()
HOST_CONFIG_DIR="${XDG_CONFIG_HOME:-${HOME}/.config}"
HOST_CONFIG_DIR="${HOST_CONFIG_DIR%/}/opencode"
HOST_CONFIG_DIR="$(posix_path "$HOST_CONFIG_DIR")"
HOST_CONFIG_DIR="$(identity_path "$HOST_CONFIG_DIR")"
PERSIST_GUEST="/home/agent/.local/share/opencode"
uname_s="$(uname -s 2>/dev/null || true)"
if [[ -n "${OCWP_DATA_DIR:-}" ]]; then
  PERSIST_ROOT="$(posix_path "$OCWP_DATA_DIR")"
elif [[ "$uname_s" == MINGW* || "$uname_s" == MSYS* || "$uname_s" == CYGWIN* ]]; then
  PERSIST_ROOT="${LOCALAPPDATA:-$HOME}/opencode-web-panel"
  PERSIST_ROOT="$(posix_path "$PERSIST_ROOT")"
else
  PERSIST_ROOT="${XDG_DATA_HOME:-${HOME}/.local/share}/opencode-web-panel"
fi
PERSIST_ROOT="$(identity_path "$PERSIST_ROOT")"
while [[ "$PERSIST_ROOT" == */ && "$PERSIST_ROOT" != / && "$PERSIST_ROOT" != [A-Za-z]:/ ]]; do
  PERSIST_ROOT="${PERSIST_ROOT%/}"
done
PERSIST_HOME="${PERSIST_ROOT%/}/sbx/$NAME"
# Older releases installed OpenCode 2 here instead of using Docker's kit (SbxCli.legacyGuestOpenCodeDataHome).
LEGACY_GUEST_OPENCODE_HOME="${PERSIST_ROOT%/}/sbx-opencode/$NAME"

resolve_host_path() {
  local host suffix="" spelling=-P
  host="$(posix_path "$1")"
  if [[ "$host" == "~" || "$host" == "~/"* ]]; then
    host="${HOME}${host:1}"
  fi
  if ! is_absolute "$host"; then
    host="$CANONICAL/${host#./}"
  fi
  # Keep the normalized request as well as the actual source: two different
  # aliases cannot share a bind, but several links from one request can.
  if [[ "${2:-}" == requested ]]; then spelling=-L; fi
  # A new store may not exist yet. Resolve the existing prefix before --recreate.
  if [[ "${2:-}" == planned ]]; then
    while [[ ! -e "$host" ]]; do
      [[ ! -L "$host" && "$host" != */ ]] || return 1
      suffix="/${host##*/}$suffix"
      host="${host%/*}"
      if [[ -z "$host" || "$host" == [A-Za-z]: ]]; then host+=/; fi
    done
    [[ -d "$host" ]] || return 1
  fi
  if [[ -d "$host" ]]; then
    host="$(cd "$host" && pwd "$spelling")" || return 1
    host="$(identity_path "$host")"
  elif [[ -e "$host" ]]; then
    if [[ -L "$host" && "$spelling" == -P ]]; then
      host="$(realpath "$host")" || return 1
      host="$(identity_path "$host")"
    else
      local parent
      parent="$(cd "$(dirname -- "$host")" && pwd "$spelling")" || return 1
      host="$(identity_path "${parent%/}/${host##*/}")"
    fi
  fi
  if [[ -n "$suffix" ]]; then host="${host%/}$suffix"; fi
  printf '%s' "$host"
}

# Portable host mounts, e.g. ${GRADLE_USER_HOME:-~/.gradle}. Match only a leading
# variable and never eval the YAML, fallback or value (which can contain spaces).
expand_host_mount_path() {
  local raw="$1" variable fallback has_fallback suffix value
  local pattern='^\$\{([A-Za-z_][A-Za-z0-9_]*)(:-([^{}]*))?\}(.*)$'
  if [[ "$raw" == "\${"* ]]; then
    if [[ ! "$raw" =~ $pattern ]]; then
      echo "opencode-sbx: invalid host mount variable; use \${NAME} or \${NAME:-fallback}" >&2
      return 1
    fi
    variable="${BASH_REMATCH[1]}"
    has_fallback="${BASH_REMATCH[2]}"
    fallback="${BASH_REMATCH[3]}"
    suffix="${BASH_REMATCH[4]}"
    value="${!variable-}"
    if [[ -z "$value" ]]; then
      if [[ -z "$has_fallback" ]]; then
        echo "opencode-sbx: host environment variable $variable is not set for a sandbox mount" >&2
        return 1
      fi
      value="$fallback"
    fi
    raw="$value$suffix"
    [[ "$raw" == *[![:space:]]* ]] || { echo 'opencode-sbx: host mount path must not be empty' >&2; return 1; }
  fi
  printf '%s' "$raw"
}

# SbxCli reads these literal blocks from the packaged resource too. Keep this launcher standalone.
link_mount() {
  local host sandbox replace script
  host="$(guest_bind_path "$1")"
  sandbox="$2"
  replace="${3:-}"
  if [[ "$replace" == replace ]]; then
    [[ "$1" == "$PERSIST_HOME" && "$2" == "$PERSIST_GUEST" && "$LINK_STORE" == true ]] || return 1
    script="$(cat <<'OCWP_SESSION_LINK'
set -eu
fail() { echo "opencode-link: $1" >&2; exit 1; }
[ -d "$1" ] && [ -w "$1" ] && [ ! -L "$1" ] && mountpoint -q -- "$1" ||
  fail "Conversation storage is not a writable mount: $1"
parent=$(dirname -- "$2")
[ "$(readlink -m -- "$parent")" = "$parent" ] ||
  fail "The sandbox data directory goes through a symbolic link: $parent"
mkdir -p -- "$parent"
pending="$1/.ocwp-copy-pending"
[ ! -e "$pending" ] && [ ! -L "$pending" ] ||
  fail "An earlier copy did not finish. Check $1 and $2 before removing $pending."
if [ -L "$2" ]; then
  [ "$(readlink -- "$2")" = "$1" ] && [ "$1" -ef "$2" ] ||
    fail "The sandbox already links $2 to another folder."
  exit 0
fi
if [ -e "$2" ]; then
  [ -d "$2" ] && [ ! "$1" -ef "$2" ] || fail "Cannot replace $2."
  backup="$2.ocwp-backup"
  [ ! -e "$backup" ] && [ ! -L "$backup" ] || fail "Check the existing backup at $backup."
  # Older kits seed this folder. Never merge two stores or discard the original.
  contents=$(ls -A -- "$1")
  if [ -z "$contents" ]; then
    mkdir -- "$pending"
    cp -a -- "$2"/. "$1"/
    rmdir -- "$pending"
  fi
  mv -nT -- "$2" "$backup"
fi
ln -sT -- "$1" "$2"
[ -L "$2" ] && [ "$1" -ef "$2" ] || fail "Could not link conversation storage."
OCWP_SESSION_LINK
)"
  else
    script="$(cat <<'OCWP_EXTRA_LINK'
set -eu
fail() { echo "opencode-link: $1" >&2; exit 1; }
[ -e "$1" ] || fail "The sandbox mount is missing: $1"
parent=$(dirname -- "$2")
[ "$(readlink -m -- "$parent")" = "$parent" ] ||
  fail "The sandbox mount path goes through a symbolic link: $parent"
mkdir -p -- "$parent"
if [ -L "$2" ] && [ "$(readlink -- "$2")" = "$1" ] && [ "$1" -ef "$2" ]; then
  exit 0
fi
[ ! -e "$2" ] && [ ! -L "$2" ] ||
  fail "$2 already exists in the sandbox. Choose another mount path."
ln -sT -- "$1" "$2"
OCWP_EXTRA_LINK
)"
  fi
  "$SBX" exec -w / "$NAME" sh -c "$script" opencode-link "$host" "$sandbox"
}

# Resolve mounts like SbxCli.resolveExtraMounts: the same raw host and sandbox path means
# "mount as-is" (no link); `~` and relative sandbox paths are under the guest home.
MOUNT_REQUESTS=()
for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
  raw_host="${MOUNT_HOSTS[$i]}"
  raw_sandbox="${MOUNT_SANDBOXES[$i]}"
  expanded_host="$(expand_host_mount_path "$raw_host")" || exit 1
  MOUNT_REQUESTS[i]="$(resolve_host_path "$expanded_host" requested)"
  host="$(resolve_host_path "${MOUNT_REQUESTS[$i]}")"
  if [[ -z "$raw_sandbox" || "$raw_sandbox" == "$raw_host" ]]; then
    sandbox="$host"
  else
    sandbox="$raw_sandbox"
    if [[ "$sandbox" == "~" || "$sandbox" == "~/"* ]]; then
      sandbox="/home/agent${sandbox:1}"
    elif [[ "$sandbox" != /* ]]; then
      sandbox="/home/agent/${sandbox#./}"
    fi
  fi
  MOUNT_HOSTS[i]="$host"
  MOUNT_SANDBOXES[i]="$sandbox"
done

protected_kits=()
kit_sources=()
if [[ "$PROTECT_FILES" == true || "$RECREATE" -eq 1 ]]; then
  protected_paths=$'\n'
  for ((i = 0; i < ${#KITS[@]}; i++)); do
    kit="${KITS[$i]}"
    is_local_kit "$kit" || continue
    kit_host="$(resolve_host_path "$kit")"
    kit_sources[i]="$kit_host"
    [[ "$PROTECT_FILES" == true ]] || continue
    case "$kit_host" in
      "$CANONICAL"|"$CANONICAL/$CONTROL_DIR"|"$CANONICAL/$CONTROL_DIR"/*) continue ;;
    esac
    if [[ -d "$kit_host" && "$protected_paths" != *$'\n'"$kit_host"$'\n'* ]]; then
      protected_paths+="$kit_host"$'\n'
      protected_kits+=("$kit_host")
    fi
  done
fi

normalized_guest_path() {
  guest_bind_path "$1" | awk -F/ '{
    for (i=1; i<=NF; i++) {
      if ($i == "" || $i == ".") continue
      if ($i == "..") { if (n) n--; continue }
      parts[++n] = $i
    }
    for (i=1; i<=n; i++) printf "/%s", parts[i]
  }'
}

# Check both host binds and guest links before creating or replacing a VM. A
# second mount can cover the config, expose a writable alias or replace a file.
overlaps_mount() {
  local path root
  path="$(normalized_guest_path "$1")" || return 0
  shift
  local host="$1"
  shift
  for root in "$@"; do
    if [[ "$host" == [A-Za-z]:/* || "$host" == //* ]]; then
      path="$(lower "$path")"
      root="$(lower "$root")"
    fi
    if [[ "$root/" == "$path/"* || "$path/" == "$root/"* ]]; then return 0; fi
  done
  return 1
}

overlaps_config() {
  overlaps_mount "$1" "$HOST_CONFIG_DIR" "$CONFIG_GUEST" "$CONFIG_REAL_GUEST"
}

overlaps_store() {
  local host="${1%:rw}" real
  overlaps_mount "$host" "$PERSIST_HOME" "$STORE_BIND" "$STORE_REAL_BIND" "$PERSIST_GUEST" && return 0
  # A second host bind can point at the same store through a symlink.
  if [[ -d "$host" ]]; then
    real="$(resolve_host_path "$host")" || return 0
    if [[ "$real" != "$host" ]]; then
      overlaps_mount "$real" "$PERSIST_HOME" "$STORE_REAL_BIND" && return 0
    fi
  fi
  return 1
}

check_store_mount() {
  if overlaps_store "$1"; then
    echo "opencode-sbx: $1 overlaps the sandbox conversation storage. Change the mount or turn off persistence." >&2
    exit 1
  fi
}

check_config_mount() {
  if overlaps_config "$1"; then
    echo "opencode-sbx: $1 overlaps the shared OpenCode config. Change the mount or turn off sharing." >&2
    exit 1
  fi
}

if [[ "$SHARE_CONFIG" == true && ! -d "$HOST_CONFIG_DIR" ]]; then
  echo "opencode-sbx: skipping shared OpenCode config: $HOST_CONFIG_DIR is not a directory." >&2
  SHARE_CONFIG=false
fi
if [[ "$SHARE_CONFIG" == true ]]; then
  check_bind_path "$HOST_CONFIG_DIR"
  CONFIG_BIND="$(fixed_workspace "$HOST_CONFIG_DIR")"
  CONFIG_GUEST="$(normalized_guest_path "$HOST_CONFIG_DIR")"
  CONFIG_REAL_GUEST="$(normalized_guest_path "$(resolve_host_path "$HOST_CONFIG_DIR")")"
  check_config_mount "$CANONICAL"
  if [[ "$PERSIST_SESSIONS" == true ]]; then
    check_config_mount "$PERSIST_HOME"
    check_config_mount "$PERSIST_GUEST"
  fi
  for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
    host="${MOUNT_HOSTS[$i]}"
    [[ -e "$host" ]] || continue
    if [[ "${MOUNT_REQUESTS[$i]}" == "$HOST_CONFIG_DIR" && "$host" == "${MOUNT_SANDBOXES[$i]}" ]]; then
      # The single read-only share below supplies this bind.
      MOUNT_HOSTS[i]=""
    else
      check_config_mount "${MOUNT_REQUESTS[$i]}"
      check_config_mount "$host"
      if [[ "$host" != "${MOUNT_SANDBOXES[$i]}" ]]; then
        check_config_mount "${MOUNT_SANDBOXES[$i]}"
      fi
    fi
  done
  for kit_host in "${protected_kits[@]+"${protected_kits[@]}"}"; do
    check_config_mount "$kit_host"
  done
fi

STORE_BIND=""
STORE_SOURCE=""
check_store_directory() {
  local source
  check_bind_path "$PERSIST_HOME"
  if ! is_absolute "$PERSIST_HOME" || [[ -L "${PERSIST_HOME%/*}" || -L "$PERSIST_HOME" ||
     ( -e "$PERSIST_HOME" && ( ! -d "$PERSIST_HOME" || ! -w "$PERSIST_HOME" ) ) ]]; then
    echo "opencode-sbx: sandbox conversation storage needs a writable folder without symbolic links: $PERSIST_HOME" >&2
    exit 1
  fi
  if [[ -e "$PERSIST_HOME/.ocwp-copy-pending" || -L "$PERSIST_HOME/.ocwp-copy-pending" ]]; then
    echo "opencode-sbx: an earlier copy did not finish. Check $PERSIST_HOME and the VM's conversations before removing .ocwp-copy-pending." >&2
    exit 1
  fi
  STORE_BIND="$(normalized_guest_path "$PERSIST_HOME")"
  source="$(resolve_host_path "$PERSIST_HOME" planned)" || spec_error "cannot resolve the sandbox conversation storage at $PERSIST_HOME"
  check_bind_path "$source"
  if [[ -n "$STORE_SOURCE" && "$source" != "$STORE_SOURCE" ]]; then
    spec_error "the sandbox conversation storage changed during setup. Check $PERSIST_HOME and retry."
  fi
  STORE_SOURCE="$source"
  STORE_REAL_BIND="$(normalized_guest_path "$source")"
}

check_store_setup() {
  check_store_directory
  if [[ "$SHARE_CONFIG" == true ]]; then
    check_config_mount "$PERSIST_HOME"
    check_config_mount "$STORE_REAL_BIND"
    check_config_mount "$PERSIST_GUEST"
  fi
  check_store_mount "$CANONICAL"
  for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
    host="${MOUNT_HOSTS[$i]}"
    [[ -n "$host" ]] || continue
    check_store_mount "${MOUNT_REQUESTS[$i]}"
    check_store_mount "$host"
    if [[ -n "${MOUNT_SANDBOXES[$i]}" && "$host" != "${MOUNT_SANDBOXES[$i]}" ]]; then
      check_store_mount "${MOUNT_SANDBOXES[$i]}"
    fi
  done
  for kit_host in "${protected_kits[@]+"${protected_kits[@]}"}"; do
    check_store_mount "$kit_host"
  done
}

# A VM keeps its original bind until recreation. Never create an empty folder
# in place of a missing store, even when the next VM will use local storage.
check_installed_store() {
  STORE_ATTACHED=false
  if entry_has_workspace "$EXISTING_ENTRY" "$PERSIST_HOME" store; then
    check_store_directory
    if [[ -d "$PERSIST_HOME" ]] && entry_has_workspace "$EXISTING_ENTRY" "$PERSIST_HOME" store; then
      STORE_ATTACHED=true
      return
    fi
  elif [[ $? -eq 1 ]]; then
    return 0
  fi
  echo "opencode-sbx: could not verify a separate writable storage folder for sandbox conversations at $PERSIST_HOME. Check the data directory and sbx ls --json." >&2
  exit 1
}

if [[ "$PERSIST_SESSIONS" == true ]]; then
  check_store_setup
fi

# sbx creates a single bind per host. Validate both the bind and its optional
# guest link before --recreate can remove the old VM.
mount_paths=()
mount_sources=()
mount_requests=()
mount_links=()
extra_binds=()
requested_binds=()
register_mount() {
  local index link="${3:-0}" request="${4:-${2%:ro}}"
  for ((index = 0; index < ${#mount_paths[@]}; index++)); do
    if [[ ( "$link" == 1 && "${mount_paths[$index]}" == "$1/"* ) ||
          ( "${mount_links[$index]}" == 1 && "$1" == "${mount_paths[$index]}/"* ) ]]; then
      spec_error "one mount would hide another at $1 and ${mount_paths[$index]}. Choose separate sandbox paths."
    fi
    [[ "${mount_paths[$index]}" == "$1" ]] || continue
    [[ "${mount_sources[$index]}" == "$2" && "${mount_requests[$index]}" == "$request" ]] ||
      spec_error "conflicting mounts at $1. Use one host path and access mode."
    return 0
  done
  mount_paths+=("$1")
  mount_sources+=("$2")
  mount_requests+=("$request")
  mount_links+=("$link")
}
check_bind_path "$CANONICAL"
for kit_host in "${protected_kits[@]+"${protected_kits[@]}"}"; do check_bind_path "$kit_host"; done
if [[ ${#MOUNT_HOSTS[@]} -gt 0 ]]; then
  guest_workdir="$(normalized_guest_path "$WORKDIR")"
  guest_selected="$(normalized_guest_path "$selected_workdir")"
  requested_paths=$'\n'
  register_mount "$(normalized_guest_path "$CANONICAL")" "$CANONICAL"
  if [[ "$PROTECT_FILES" == true && -d "$CANONICAL/$CONTROL_DIR" ]]; then
    register_mount "$(normalized_guest_path "$CANONICAL/$CONTROL_DIR")" "$CANONICAL/$CONTROL_DIR:ro"
  fi
  for kit_host in "${protected_kits[@]+"${protected_kits[@]}"}"; do
    register_mount "$(normalized_guest_path "$kit_host")" "$kit_host:ro"
  done
  for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
    host="${MOUNT_HOSTS[$i]}"
    [[ -n "$host" ]] || continue
    if [[ ! -e "$host" ]]; then
      echo "opencode-sbx: skipping mount $host: it does not exist on this machine." >&2
      MOUNT_HOSTS[i]=""
      continue
    fi
    check_bind_path "$host"
    bind="$host"
    if [[ "${MOUNT_READONLY[$i]}" == 1 ]]; then bind="$host:ro"; fi
    guest="$(normalized_guest_path "$host")"
    sandbox="$(normalized_guest_path "${MOUNT_SANDBOXES[$i]}")"
    [[ -n "$sandbox" ]] || spec_error "an extra mount cannot replace the sandbox root"
    before=${#mount_paths[@]}
    register_mount "$guest" "$bind" 0 "${MOUNT_REQUESTS[$i]}"
    if [[ ${#mount_paths[@]} -ne "$before" ]]; then extra_binds+=("$bind"); fi
    # A protected kit or control folder can already supply a requested read-only bind.
    # Verify it on reuse even if we did not have to append a second create argument.
    if [[ "$bind" != "$CANONICAL" && "$requested_paths" != *$'\n'"$bind"$'\n'* ]]; then
      requested_paths+="$bind"$'\n'
      requested_binds+=("$bind")
    fi
    if [[ "$guest" == "$sandbox" ]]; then
      MOUNT_SANDBOXES[i]=""
    else
      [[ "$guest_workdir/" != "$sandbox/"* && "$guest_selected/" != "$sandbox/"* ]] ||
        spec_error "the mount at $sandbox would hide the working directory. Choose a different sandbox path."
      register_mount "$sandbox" "$bind" 1 "${MOUNT_REQUESTS[$i]}"
      MOUNT_SANDBOXES[i]="$sandbox"
    fi
  done
fi

verify_mount_sources() {
  local i host kit
  check_control_dir
  if [[ ! "$CANONICAL" -ef . || ! -d "$WORKDIR" || ! "$selected_workdir" -ef "$WORKDIR" ]]; then
    spec_error "the workspace or working directory changed during setup. Check $WORKDIR and retry."
  fi
  if [[ "${1:-}" == provision ]]; then
    for i in "${!kit_sources[@]}"; do
      kit="${KITS[$i]}"
      if [[ "${kit_sources[$i]}" != "$(resolve_host_path "$kit")" ]]; then
        spec_error "local kit $kit changed during setup. Review the kit path and retry."
      fi
      # Match SbxCli.localKitProblem before --recreate can discard VM-only data.
      if [[ "$RECREATE" -eq 1 ]]; then
        if [[ -d "$kit" && -r "$kit" ]]; then
          [[ ( -f "$kit/spec.yaml" && -r "$kit/spec.yaml" ) || ( -f "$kit/spec.yml" && -r "$kit/spec.yml" ) ]] ||
            spec_error "no readable spec.yaml or spec.yml in local kit $kit"
        elif [[ ! -f "$kit" || ! -r "$kit" || "$kit" != *.[zZ][iI][pP] ]]; then
          spec_error "cannot read local kit $kit. Choose a kit folder or a .zip file."
        fi
      fi
    done
  fi
  for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
    host="${MOUNT_HOSTS[$i]}"
    [[ -n "$host" ]] || continue
    if [[ ! -e "$host" || "$host" != "$(resolve_host_path "${MOUNT_REQUESTS[$i]}")" ]]; then
      spec_error "the sandbox mount at $host changed. Review the host paths and retry."
    fi
  done
  if [[ "$SHARE_CONFIG" == true && ( ! -d "$HOST_CONFIG_DIR" || "$CONFIG_BIND" != "$(fixed_workspace "$HOST_CONFIG_DIR")" ) ]]; then
    spec_error "the shared OpenCode config mount changed. Review the host path and retry."
  fi
}

if [[ "$RECREATE" -eq 1 ]]; then
  if EXISTING_ENTRY="$(sandbox_entry_for_name "$NAME")"; then
    remove_sandbox
  elif [[ $? -ne 1 ]]; then
    exit 1
  fi
fi

EXISTING_ENTRY=""
if EXISTING_ENTRY="$(sandbox_entry_for_name "$NAME")"; then
  if [[ "$RECREATE" -eq 1 ]]; then
    echo "opencode-sbx: $NAME is still in use. Check sbx ls --json before retrying." >&2
    exit 1
  fi
  if ! entry_has_workspace "$EXISTING_ENTRY" "$CANONICAL"; then
    echo "opencode-sbx: sandbox $NAME exists for another workspace; refusing to use it." >&2
    exit 1
  fi
  if [[ "$OPENCODE_VERSION" == "2.x" ]] && entry_has_workspace "$EXISTING_ENTRY" "$LEGACY_GUEST_OPENCODE_HOME"; then
    echo "opencode-sbx: sandbox $NAME still runs the OpenCode 2 copy that older plugin releases installed. Run with --recreate to switch to Docker's OpenCode kit." >&2
    exit 1
  fi
else
  inventory_status=$?
  if [[ "$inventory_status" -ne 1 ]]; then
    echo "opencode-sbx: could not read sandbox inventory; existing sandbox state is unknown." >&2
    exit 1
  fi
fi

CREATED=0
if [[ -z "$EXISTING_ENTRY" ]]; then
  verify_mount_sources provision
  if [[ "$RECREATE" -eq 1 ]]; then
    # The old installer used a guest-writable mount. Leave links and unrelated files alone.
    legacy_bin="$LEGACY_GUEST_OPENCODE_HOME/bin"
    if is_absolute "$PERSIST_ROOT" && [[ ! -L "$PERSIST_ROOT" && ! -L "$PERSIST_ROOT/sbx-opencode" &&
         ! -L "$LEGACY_GUEST_OPENCODE_HOME" && ! -L "$legacy_bin" &&
         -f "$legacy_bin/opencode" && ! -L "$legacy_bin/opencode" ]]; then
      rm -f -- "$legacy_bin/opencode" && rmdir -- "$legacy_bin" "$LEGACY_GUEST_OPENCODE_HOME" 2>/dev/null || true
    fi
  fi
  if [[ "$PERSIST_SESSIONS" == true ]]; then
    check_store_directory
    mkdir -p -- "$PERSIST_HOME"
    check_store_directory
  fi
  CREATED=1
  PUBLISH="${IN_VM_PORT}/tcp4"
  if [[ "$HOST_PORT" =~ ^[1-9][0-9]*$ ]] && [[ "$HOST_PORT" -le 65535 ]]; then
    PUBLISH="127.0.0.1:${HOST_PORT}:${IN_VM_PORT}/tcp4"
  fi
  create=( "$SBX" create --name "$NAME" --memory "$MEMORY" --cpus "$CPUS" --publish "$PUBLISH" )
  for kit in "${KITS[@]+"${KITS[@]}"}"; do
    # sbx create decodes each --kit as CSV. Quote a single field, including literal quotes.
    if [[ "$kit" == *,* || "$kit" == *\"* ]]; then kit="\"${kit//\"/\"\"}\""; fi
    create+=( --kit "$kit" )
  done
  create+=( "$AGENT" "$CANONICAL" )
  if [[ "$PROTECT_FILES" == "true" ]]; then
    if [[ -d "$CANONICAL/$CONTROL_DIR" && "$CANONICAL/$CONTROL_DIR" != "$CANONICAL" ]]; then
      create+=( "$CANONICAL/$CONTROL_DIR:ro" )
    fi
    for kit_host in "${protected_kits[@]+"${protected_kits[@]}"}"; do
      create+=( "$kit_host:ro" )
    done
  fi
  if [[ "$PERSIST_SESSIONS" == "true" && -n "${PERSIST_HOME:-}" && -d "$PERSIST_HOME" && "$PERSIST_HOME" != "$CANONICAL" ]]; then
    store_arg="$(fixed_workspace "$PERSIST_HOME")"
    create+=( "$store_arg" )
  fi
  for bind in "${extra_binds[@]+"${extra_binds[@]}"}"; do
    create+=( "$bind" )
  done
  if [[ "$SHARE_CONFIG" == "true" ]]; then
    create+=( "$CONFIG_BIND:ro" )
  fi
  "${create[@]}"
  if ! EXISTING_ENTRY="$(sandbox_entry_for_name "$NAME")" ||
     ! entry_has_workspace "$EXISTING_ENTRY" "$CANONICAL"; then
    echo "opencode-sbx: could not verify the new sandbox $NAME for this project. Check sbx ls --json." >&2
    exit 1
  fi
fi

refresh_sandbox() {
  local bind
  refresh_sandbox_identity || return 1
  verify_mount_sources
  for bind in "${requested_binds[@]+"${requested_binds[@]}"}"; do
    if [[ ! -e "${bind%:ro}" ]] || ! entry_has_workspace "$EXISTING_ENTRY" "$bind"; then
      echo "opencode-sbx: could not verify mount $bind. Check the host path and access mode." >&2
      return 1
    fi
  done
  if [[ "$SHARE_CONFIG" == true ]]; then
    entry_has_workspace "$EXISTING_ENTRY" "$HOST_CONFIG_DIR:ro" config || return 1
  fi
  if [[ "$STORE_ATTACHED" == true ]]; then
    [[ -d "$PERSIST_HOME" ]] || return 1
    check_store_directory
    entry_has_workspace "$EXISTING_ENTRY" "$PERSIST_HOME" store || return 1
  fi
}

verify_sandbox() {
  if ! refresh_sandbox; then
    echo "opencode-sbx: could not verify the sandbox identity and mounts. Check sbx ls --json and retry." >&2
    exit 1
  fi
}

if [[ "$SHARE_CONFIG" == true ]]; then
  if ! entry_has_workspace "$EXISTING_ENTRY" "$HOST_CONFIG_DIR:ro" config; then
    echo "opencode-sbx: could not verify the read-only OpenCode config mount on $NAME. Check sbx ls --json before using --recreate (deletes VM-only data)." >&2
    exit 1
  fi
  XDG_CONFIG_HOME="$(guest_bind_path "${HOST_CONFIG_DIR%/opencode}")"
  export XDG_CONFIG_HOME
  serve_env+=( -e XDG_CONFIG_HOME )
fi

LINK_STORE=false
check_installed_store
if [[ "$PERSIST_SESSIONS" == true ]]; then
  if [[ "$STORE_ATTACHED" == true ]]; then
    LINK_STORE=true
  elif [[ "$CREATED" -eq 1 ]]; then
    echo "opencode-sbx: could not verify a separate writable storage folder for sandbox conversations. Check sbx ls --json." >&2
    exit 1
  else
    echo "opencode-sbx: this VM has no conversation storage mount. Reset deletes conversations stored only in the VM." >&2
  fi
elif [[ "$STORE_ATTACHED" == true ]]; then
  # Disabling persistence applies at recreation. Protect the current link until then.
  check_store_setup
fi

for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
  host="${MOUNT_HOSTS[$i]}"
  sandbox="${MOUNT_SANDBOXES[$i]}"
  [[ -n "$host" && -n "$sandbox" ]] || continue
  verify_sandbox
  link_mount "$host" "$sandbox"
done

if [[ "$LINK_STORE" == true ]]; then
  verify_sandbox
  link_mount "$PERSIST_HOME" "$PERSIST_GUEST" replace
fi

# Never send the serve credentials to another published service or a UDP port.
port_mappings() {
  local ports
  ports="$("$SBX" ports "$NAME" --json 2>/dev/null)" || return 1
  # A name can be reused while the port query is running.
  refresh_sandbox || return 1
  sbx_json_rows "$ports" "$IN_VM_PORT" ports
}
previous_port=""
publish_web_port() {
  local mappings
  if [[ "$CREATED" -eq 1 || -z "$HOST_PORT" ]]; then return 0; fi
  mappings="$(port_mappings)" || {
    echo "opencode-sbx: could not verify the sandbox port mappings." >&2
    return 1
  }
  if grep -q "^$HOST_PORT " <<< "$mappings"; then return 0; fi
  if ! "$SBX" ports "$NAME" --publish "127.0.0.1:${HOST_PORT}:${IN_VM_PORT}/tcp4" >/dev/null; then
    echo "opencode-sbx: could not publish 127.0.0.1:${HOST_PORT}; keeping the current port mapping." >&2
    return 1
  fi
  verify_sandbox
  # Multiple older mappings are ambiguous. Leave them and dual-stack bindings alone.
  if [[ "$mappings" =~ ^([0-9]+)' tcp4'$ ]]; then previous_port="${BASH_REMATCH[1]}"; fi
}

healthy() {
  local url="$1" body
  if [[ -n "$PASSWORD" ]]; then
    # Credentials go through a curl config on stdin, not argv (visible in ps).
    body="$(printf 'user = "opencode:%s"\n' "$CURL_PASSWORD" |
      curl -q --noproxy '*' -fsS --connect-timeout 1 --max-time 2 -K - "$url" 2>/dev/null)" || return 1
  else
    body="$(curl -q --noproxy '*' -fsS --connect-timeout 1 --max-time 2 "$url" 2>/dev/null)" || return 1
  fi
  # A 200 can be the SPA or an error document. Parse exactly one object,
  # checking only its top-level fields before retiring the previous port.
  case "$url" in
    */api/info|*/api/status) sbx_json_rows "[$body]" "" identity ;;
    */api/health) sbx_json_rows "[$body]" "" api-health ;;
    *) sbx_json_rows "[$body]" "" health ;;
  esac
}

print_url() {
  local i port confirmed owner_pid="$$"
  for ((i = 0; i < 90; i++)); do
    # The parent execs sbx below. Do not linger after a failed/closed serve.
    kill -0 "$owner_pid" 2>/dev/null || return 0
    while read -r port _; do
      [[ -n "$port" && ( -z "$HOST_PORT" || "$port" == "$HOST_PORT" ) ]] || continue
      if healthy "http://127.0.0.1:${port}/global/health" ||
         healthy "http://127.0.0.1:${port}/api/info" ||
         healthy "http://127.0.0.1:${port}/api/status" ||
         healthy "http://127.0.0.1:${port}/api/health"; then
        confirmed="$(port_mappings)" || break
        grep -q "^$port " <<< "$confirmed" || continue
        if [[ -n "$previous_port" ]] && kill -0 "$owner_pid" 2>/dev/null &&
           grep -qxF "$previous_port tcp4" <<< "$confirmed"; then
          "$SBX" ports "$NAME" --unpublish "127.0.0.1:${previous_port}:${IN_VM_PORT}/tcp4" >/dev/null || true
        fi
        if [[ -n "$PASSWORD" ]]; then
          echo "OpenCode: http://127.0.0.1:${port}  (user opencode)"
        else
          echo "OpenCode: http://127.0.0.1:${port}"
        fi
        return 0
      fi
    done <<< "$(port_mappings || true)"
    sleep 1
  done
  echo "opencode-sbx: serve started but health did not respond in time. Check: sbx ports $NAME --json" >&2
}

# Each version is a separate Docker kit (SbxCli.openCodeVersionMismatch). An existing VM keeps the
# kit it was created from; an unreadable version is not proof of a mismatch.
if [[ "$CREATED" -eq 0 ]]; then
  guest_version="$("$SBX" exec -w / "$NAME" opencode --version </dev/null 2>/dev/null || true)"
  # `opencode --version` prints `1.18.31` (1.x) or `opencode v2.3.0` (2.x) on its first line.
  guest_version="${guest_version%%$'\n'*}"
  guest_version="${guest_version%$'\r'}"
  guest_version_pattern='^[[:space:]]*(opencode[[:space:]]+)?v?([0-9]+)\.[0-9]+\.[0-9]+([^0-9]|$)'
  if [[ "$guest_version" =~ $guest_version_pattern ]]; then
    guest_major=$((10#${BASH_REMATCH[2]}))
    if [[ ( "$OPENCODE_VERSION" == "2.x" && "$guest_major" -lt 2 ) ||
          ( "$OPENCODE_VERSION" == "1.x" && "$guest_major" -ge 2 ) ]]; then
      echo "opencode-sbx: sandbox $NAME runs OpenCode $guest_major.x, but $SPEC selects $OPENCODE_VERSION. Run with --recreate to create it from Docker's $OPENCODE_VERSION kit." >&2
      exit 1
    fi
  fi
fi

# A version probe can boot a stopped VM. Verify it again before handing over the user's input.
verify_sandbox
opencode_cmd=()
if [[ "$MODE" == web ]]; then
  opencode_cmd+=( serve --hostname 0.0.0.0 --port "$IN_VM_PORT" --print-logs )
elif [[ "$MODE" == acp && "$NATIVE_COMMAND" != acp ]]; then
  opencode_cmd+=( acp )
fi
if [[ ${#OPENCODE_ARGS[@]} -gt 0 ]]; then
  opencode_cmd+=( "${OPENCODE_ARGS[@]}" )
fi

launch=( "$SBX" exec )
PASSWORD="${OPENCODE_PASSWORD:-${OPENCODE_SERVER_PASSWORD:-}}"
if [[ "$MODE" == web ]]; then
  # A help/version request exits without listening; do not leave the health poller behind.
  web_info=0
  if [[ ${#OPENCODE_ARGS[@]} -gt 0 ]]; then
    for arg in "${OPENCODE_ARGS[@]}"; do
      case "$arg" in -h|--help|-v|--version) web_info=1 ;; esac
    done
  fi
  if [[ "$web_info" -eq 0 ]]; then
    if [[ "$PASSWORD" == *$'\n'* || "$PASSWORD" == *$'\r'* ]]; then
      echo "opencode-sbx: the web password cannot contain a line break." >&2
      exit 1
    fi
    publish_web_port
    if [[ -z "$PASSWORD" && "$OPENCODE_VERSION" == 2.x ]]; then
      # CLI 2 always requires auth. Use one credential for serve and the host health check.
      PASSWORD="$(LC_ALL=C od -An -N24 -tx1 /dev/urandom | tr -d '[:space:]')"
      printf 'opencode-sbx: temporary web password (user opencode): %s\n' "$PASSWORD" >&2
    fi
    CURL_PASSWORD="$(printf '%s' "$PASSWORD" | sed 's/[\\"]/\\&/g')"
    print_url &
  fi
elif [[ "$MODE" == cli || "$MODE" == acp ]]; then
  launch+=( -i )
  if [[ "$MODE" == cli && -t 3 && -t 4 ]]; then
    launch+=( -t )
  fi
fi
if [[ -n "$PASSWORD" && ( "$MODE" == web || "$MODE" == command ) ]]; then
  export OPENCODE_SERVER_PASSWORD="$PASSWORD" OPENCODE_PASSWORD="$PASSWORD"
  launch+=( -e OPENCODE_SERVER_PASSWORD -e OPENCODE_PASSWORD )
fi
if [[ ${#serve_env[@]} -gt 0 ]]; then
  launch+=( "${serve_env[@]}" )
fi
launch+=( -w "$(guest_bind_path "$WORKDIR")" "$NAME" opencode ${opencode_cmd[@]+"${opencode_cmd[@]}"} )
exec 0<&3 1>&4 3<&- 4>&-
exec "${launch[@]}"
