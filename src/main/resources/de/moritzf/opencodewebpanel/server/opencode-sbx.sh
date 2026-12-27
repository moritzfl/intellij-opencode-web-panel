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
if [[ "$REMOVE" -eq 1 && ${#OPENCODE_ARGS[@]} -gt 0 ]]; then usage; fi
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
        drive="$(printf '%s' "${BASH_REMATCH[1]}" | tr 'a-z' 'A-Z')"
        p="${drive}:${BASH_REMATCH[2]}"
      elif [[ "$p" =~ ^[a-zA-Z]: ]]; then
        drive="$(printf '%s' "${p:0:1}" | tr 'a-z' 'A-Z')"
        p="${drive}${p:1}"
      fi
      ;;
  esac
  printf '%s' "$p"
}

is_absolute() {
  [[ "$1" == /* || "$1" =~ ^[A-Za-z]:(/|\\) ]]
}

guest_bind_path() {
  local p="$1"
  p="${p//\\//}"
  if [[ "$p" =~ ^[A-Za-z]:/ ]]; then
    local drive
    drive="$(printf '%s' "${p:0:1}" | tr 'A-Z' 'a-z')"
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

SPEC=""
if [[ -L "$CANONICAL/$CONTROL_DIR" ]]; then
  echo "opencode-sbx: expected a project folder at $CANONICAL/$CONTROL_DIR. Remove the symbolic link first." >&2
  exit 1
fi
if [[ -e "$CANONICAL/$CONTROL_DIR" && ( ! -d "$CANONICAL/$CONTROL_DIR" || ! -x "$CANONICAL/$CONTROL_DIR" ) ]]; then
  echo "opencode-sbx: cannot open the project folder at $CANONICAL/$CONTROL_DIR." >&2
  exit 1
fi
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

yaml_unquote() {
  local v="$1" quote="" escaped=0 i ch
  # Only whitespace-separated hashes outside a quoted scalar begin YAML comments.
  for ((i = 0; i < ${#v}; i++)); do
    ch="${v:i:1}"
    if [[ "$escaped" -eq 1 ]]; then
      escaped=0
    elif [[ "$quote" == '"' && "$ch" == '\' ]]; then
      escaped=1
    elif [[ "$quote" == "'" && "$ch" == "'" && "${v:i+1:1}" == "'" ]]; then
      i=$((i + 1))
    elif [[ -n "$quote" ]]; then
      [[ "$ch" == "$quote" ]] && quote=""
    elif [[ "$i" -eq 0 && ( "$ch" == '"' || "$ch" == "'" ) ]]; then
      quote="$ch"
    elif [[ "$ch" == '#' ]] && { [[ "$i" -eq 0 ]] || [[ "${v:i-1:1}" == [[:space:]] ]]; }; then
      v="${v:0:i}"
      break
    fi
  done
  v="${v%"${v##*[![:space:]]}"}"
  if [[ "$v" == \"*\" && "$v" == *\" ]]; then
    v="${v#\"}"
    v="${v%\"}"
    v="${v//\\\"/\"}"
    v="${v//\\\\/\\}"
  elif [[ "$v" == \'*\' ]]; then
    v="${v#\'}"
    v="${v%\'}"
    quote="'"
    v="${v//$quote$quote/$quote}"
  fi
  printf '%s' "$v"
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

parse_flow_kits() {
  local raw="$1" inner item="" quote="" escaped=0 i ch
  inner="${raw#\[}"
  inner="${inner%\]}"
  KITS=()
  inner="${inner#"${inner%%[![:space:]]*}"}"
  inner="${inner%"${inner##*[![:space:]]}"}"
  [[ -z "$inner" ]] && return 0
  for ((i = 0; i < ${#inner}; i++)); do
    ch="${inner:i:1}"
    if [[ "$escaped" -eq 1 ]]; then
      item+="$ch"
      escaped=0
    elif [[ "$quote" == '"' && "$ch" == '\' ]]; then
      item+="$ch"
      escaped=1
    elif [[ "$quote" == "'" && "$ch" == "'" && "${inner:i+1:1}" == "'" ]]; then
      item+="''"
      i=$((i + 1))
    elif [[ -n "$quote" ]]; then
      item+="$ch"
      [[ "$ch" == "$quote" ]] && quote=""
    elif [[ "$ch" == '"' || "$ch" == "'" ]]; then
      quote="$ch"
      item+="$ch"
    elif [[ "$ch" == "," ]]; then
      item="${item#"${item%%[![:space:]]*}"}"
      item="$(yaml_unquote "$item")"
      [[ -n "$item" ]] && KITS+=("$item")
      item=""
    else
      item+="$ch"
    fi
  done
  item="${item#"${item%%[![:space:]]*}"}"
  item="$(yaml_unquote "$item")"
  [[ -n "$item" ]] && KITS+=("$item")
}

spec_error() {
  echo "opencode-sbx: invalid spec $SPEC: $*" >&2
  exit 1
}

lower() {
  printf '%s' "$1" | tr 'A-Z' 'a-z'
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
  [[ -n "$MOUNT_HOST" ]] || spec_error "every extraMounts entry needs a host"
  local host="${MOUNT_HOST//\\//}" ro="0"
  if [[ "$(lower "$host")" == *:ro && "${#host}" -gt 3 ]]; then
    host="${host:0:${#host}-3}"
    ro="1"
  fi
  case "$(lower "$MOUNT_RO")" in
    "") ;;
    true) ro="1" ;;
    false) ;;
    *) spec_error "readOnly must be true or false" ;;
  esac
  local sandbox="${MOUNT_SANDBOX//\\//}"
  [[ -n "$sandbox" ]] || sandbox="$host"
  MOUNT_HOSTS+=("$host")
  MOUNT_SANDBOXES+=("$sandbox")
  MOUNT_READONLY+=("$ro")
}

set_mount_key() {
  local key="$1" val="$2"
  case "$key" in
    host) [[ -z "$MOUNT_HOST_SET" ]] || spec_error "duplicate host in mount"; MOUNT_HOST_SET=1; MOUNT_HOST="$val" ;;
    sandbox) [[ -z "$MOUNT_SANDBOX_SET" ]] || spec_error "duplicate sandbox in mount"; MOUNT_SANDBOX_SET=1; MOUNT_SANDBOX="$val" ;;
    readOnly) [[ -z "$MOUNT_RO_SET" ]] || spec_error "duplicate readOnly in mount"; MOUNT_RO_SET=1; MOUNT_RO="$val" ;;
  esac
}

parse_spec() {
  local file="$1" section="" seen=" " line content key raw val g1 g3
  local version_raw="" install_v2="" bytes yaml="" LC_ALL=C
  # Parse one bounded snapshot. In the C locale read -n and ${#yaml} count bytes.
  bytes="$(wc -c < "$file")" || spec_error "cannot read the sandbox spec"
  (( bytes <= 1024 * 1024 )) || spec_error "the sandbox spec exceeds 1 MiB"
  if IFS= read -r -d '' -n "$((bytes + 1))" yaml < "$file" || (( ${#yaml} != bytes )); then
    spec_error "the sandbox spec changed while reading or contains a NUL byte"
  fi
  MOUNT_OPEN=0
  CANONICAL_SET=0
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ "$line" =~ ^[[:blank:]]*# ]] && continue
    line="${line%$'\r'}"
    line="${line%"${line##*[![:space:]]}"}"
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
      val="$(yaml_unquote "$raw")"
      case "$key" in
        kits)
          if [[ "$raw" == "["* ]]; then
            [[ "$raw" == *"]" ]] || spec_error "invalid kits list"
            parse_flow_kits "$raw"
          elif [[ -n "$val" ]]; then
            spec_error "kits must be a list"
          fi
          ;;
        extraMounts)
          [[ -z "$val" || "$val" == "[]" ]] || spec_error "extraMounts must be a block list of host/sandbox entries"
          ;;
        setupCommands|networkAllows|networkAllowPresets|extraNetworkAllows) ;;
        *)
          case "$val" in
            "|"|">"|"{"*|"["*) spec_error "$key must be a plain value" ;;
          esac
          case "$key" in
            schemaVersion) [[ "$val" == 1 ]] || spec_error "unsupported schemaVersion $val" ;;
            canonicalDirectory) CANONICAL="$val"; CANONICAL_SET=1 ;;
            workingDirectory) WORKDIR="$val" ;;
            name) [[ -n "$val" ]] && NAME="$val" ;;
            memory)
              val="$(lower "$val")"
              [[ "$val" =~ ^[1-9][0-9]*[gm]$ ]] || spec_error "memory must look like 4g or 512m"
              MEMORY="$val"
              ;;
            cpus)
              [[ "$val" =~ ^[0-9]+$ ]] && [[ "$((10#$val))" -ge 1 && "$((10#$val))" -le 32 ]] || spec_error "cpus must be 1 to 32"
              CPUS="$((10#$val))"
              ;;
            hostPort)
              if [[ -n "$val" ]]; then
                [[ "$val" =~ ^[0-9]+$ ]] && [[ "$((10#$val))" -ge 1 && "$((10#$val))" -le 65535 ]] || spec_error "hostPort must be 1 to 65535"
                HOST_PORT="$((10#$val))"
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
        val="$(yaml_unquote "${BASH_REMATCH[1]}")"
        [[ -n "$val" ]] && KITS+=("$val")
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
        set_mount_key "$g1" "$(yaml_unquote "$g3")"
        ;;
      setupCommands|networkAllows|networkAllowPresets|extraNetworkAllows) ;;
      schemaVersion|canonicalDirectory|workingDirectory|name|memory|cpus|openCodeVersion|openCodeImage|hostPort|shareHostOpencodeConfig|protectSandboxFiles|persistSandboxSessions|useSandbox|enableIntellijMcp|installOpenCodeV2)
        spec_error "$section must be a plain value"
        ;;
    esac
  done <<< "$yaml"
  finish_mount
  [[ "$CANONICAL_SET" -eq 1 && -n "$CANONICAL" ]] || spec_error "canonicalDirectory is required"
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
    if [[ "$OPENCODE_IMAGE" =~ $release_tag && "$((10#${BASH_REMATCH[1]}))" -ne 2 ]]; then
      spec_error "openCodeImage $OPENCODE_IMAGE is not an OpenCode 2 image"
    fi
  fi
  local i
  for ((i = 0; i < ${#KITS[@]}; i++)); do
    KITS[$i]="${KITS[$i]//\\//}"
    if [[ "${KITS[$i]}" == "~" || "${KITS[$i]}" == "~/"* ]]; then
      KITS[$i]="${HOME}${KITS[$i]:1}"
    fi
  done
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
if ! is_absolute "$CANONICAL"; then
  resolved="$(cd "$spec_base/$CANONICAL" && pwd -P)" || exit 1
  CANONICAL="$(identity_path "$resolved")"
  NAME="ide-ocwp-$(hash12 "$CANONICAL")"
else
  resolved="$(cd "$CANONICAL" && pwd -P)" || exit 1
  CANONICAL="$(identity_path "$resolved")"
  if [[ "$CANONICAL" != "$(identity_path "$spec_base")" ]]; then
    echo "opencode-sbx: note: $SPEC mounts $CANONICAL read-write as the workspace." >&2
  fi
fi
WORKDIR="${WORKDIR//\\//}"
if [[ -z "$WORKDIR" || "$WORKDIR" == "~"* || "$WORKDIR" =~ ^[A-Za-z]: ]] || is_absolute "$WORKDIR"; then
  spec_error "workingDirectory must be a relative path inside the workspace"
fi
if [[ ! -d "$CANONICAL/$WORKDIR" ]]; then
  spec_error "workingDirectory does not exist inside the workspace: $WORKDIR"
fi
resolved_workdir="$(cd "$CANONICAL/$WORKDIR" && pwd -P)"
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
    OPENCODE_ARGS[$PROJECT_INDEX]="$(guest_bind_path "$(identity_path "$(cd "$project_arg" && pwd -P)")")"
  fi
fi
# NAME is joined into host paths below (persist store, --recreate cleanup).
# Same rule as SbxCli.isValidSandboxName.
case "$NAME" in
  [Dd][Ee][Ff][Aa][Uu][Ll][Tt]) valid_name=0 ;;
  *) valid_name=1 ;;
esac
if [[ "$valid_name" -ne 1 || ! "$NAME" =~ ^[A-Za-z0-9][A-Za-z0-9.-]+$ ]]; then
  echo "opencode-sbx: invalid sandbox name in spec: $NAME" >&2
  exit 1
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
      windows = s ~ /^[a-zA-Z]:/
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
            proto = fields["\"protocol\""]
            if (fields["\"host_ip\""] == "\"127.0.0.1\"" && fields["\"sandbox_port\""] "" == wanted &&
                host ~ /^[1-9][0-9]*$/ && host + 0 <= 65535 && proto ~ /^"tcp4?"$/)
              objects[++count] = host " " substr(proto, 2, length(proto)-2)
          } else if (rows) {
            rowName = fields["\"name\""]
            if (rowName !~ /^".+"$/ || names[rowName]++) fail()
            if (mode != "workspaces" && (wanted == "" || rowName == "\"" wanted "\"")) {
              if (mode == "id") {
                if (count || fields["\"id\""] !~ /^"[a-zA-Z0-9_-]+"$/) fail()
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
  obj="$(sbx_json_rows "$json" "$name")" || return 2
  [[ -n "$obj" ]] || return 1
  printf '%s' "$obj"
}

entry_has_workspace() {
  local paths item found=0
  paths="$(sbx_json_rows "[$1]" "" workspaces)" || return 1
  while IFS= read -r item; do
    if [[ "${item%:ro}" == "${2%:ro}" ]]; then
      [[ "$found" -eq 0 && "$item" == "$2" ]] || return 1
      found=1
    elif [[ "${3:-}" == config ]] && overlaps_config "${item%:ro}"; then
      return 1
    fi
  done <<< "$paths"
  [[ "$found" -eq 1 ]]
}

workspace_has() {
  local obj
  obj="$(sandbox_entry_for_name "$NAME")" || return 1
  entry_has_workspace "$obj" "$1"
}

if [[ "$REMOVE" -eq 1 ]]; then
  if ! workspace_has "$CANONICAL"; then
    echo "opencode-sbx: no owned sandbox $NAME for $CANONICAL" >&2
    exit 1
  fi
  if ! "$SBX" rm --force "$NAME"; then
    echo "opencode-sbx: could not remove sandbox $NAME" >&2
    exit 1
  fi
  echo "Removed sandbox $NAME"
  exit 0
fi

serve_env=()
HOST_CONFIG_DIR="${XDG_CONFIG_HOME:-${HOME}/.config}"
HOST_CONFIG_DIR="${HOST_CONFIG_DIR%/}/opencode"
HOST_CONFIG_DIR="${HOST_CONFIG_DIR//\\//}"
HOST_CONFIG_DIR="$(identity_path "$HOST_CONFIG_DIR")"
PERSIST_GUEST="/home/agent/.local/share/opencode"
uname_s="$(uname -s 2>/dev/null || true)"
if [[ -n "${OCWP_DATA_DIR:-}" ]]; then
  PERSIST_ROOT="${OCWP_DATA_DIR//\\//}"
elif [[ "$uname_s" == MINGW* || "$uname_s" == MSYS* || "$uname_s" == CYGWIN* ]]; then
  PERSIST_ROOT="${LOCALAPPDATA:-$HOME}/opencode-web-panel"
  PERSIST_ROOT="${PERSIST_ROOT//\\//}"
else
  PERSIST_ROOT="${XDG_DATA_HOME:-${HOME}/.local/share}/opencode-web-panel"
fi
PERSIST_HOME="$PERSIST_ROOT/sbx/$NAME"
# Older releases installed OpenCode 2 here instead of using Docker's kit (SbxCli.legacyGuestOpenCodeDataHome).
LEGACY_GUEST_OPENCODE_HOME="$PERSIST_ROOT/sbx-opencode/$NAME"

resolve_host_path() {
  local host="${1//\\//}"
  if [[ "$host" == "~" || "$host" == "~/"* ]]; then
    host="${HOME}${host:1}"
  fi
  if ! is_absolute "$host"; then
    host="$CANONICAL/${host#./}"
  fi
  if [[ -d "$host" ]]; then
    host="$(identity_path "$(cd "$host" && pwd -P)")"
  elif [[ -e "$host" ]]; then
    host="$(identity_path "$(cd "$(dirname -- "$host")" && pwd -P)/$(basename -- "$host")")"
  fi
  printf '%s' "$host"
}

# Portable host mounts, e.g. ${GRADLE_USER_HOME:-~/.gradle}. Match only a leading
# variable and never eval the YAML, fallback or value (which can contain spaces).
expand_host_mount_path() {
  local raw="$1" variable fallback has_fallback suffix value
  local pattern='^\$\{([A-Za-z_][A-Za-z0-9_]*)(:-([^{}]*))?\}(.*)$'
  if [[ "$raw" == '${'* ]]; then
    if [[ ! "$raw" =~ $pattern ]]; then
      echo 'opencode-sbx: invalid host mount variable; use ${NAME} or ${NAME:-fallback}' >&2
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

# Same guest scripts as SbxCli.extraMountLinkScript. The persist replace variant copies
# guest data onto the host only when the host store is still empty.
link_mount() {
  local host sandbox replace script
  host="$(guest_bind_path "$1")"
  sandbox="$2"
  replace="${3:-}"
  if [[ "$replace" == replace ]]; then
    script='mkdir -p -- "$(dirname -- "$2")"
if [ -d "$2" ] && [ ! -L "$2" ]; then
  mkdir -p -- "$1"
  if [ -z "$(ls -A -- "$1" 2>/dev/null)" ]; then
    cp -a -- "$2"/. "$1"/ || exit 1
  fi
  rm -rf -- "$2"
fi
ln -sfn -- "$1" "$2"'
  else
    script='mkdir -p -- "$(dirname -- "$2")" || exit 1
if [ -d "$2" ] && [ ! -L "$2" ]; then
  echo "opencode-link: $2 already exists as a directory in the sandbox" >&2
  exit 1
fi
ln -sfn -- "$1" "$2"'
  fi
  "$SBX" exec -w / "$NAME" sh -c "$script" opencode-link "$host" "$sandbox"
}

# Resolve mounts like SbxCli.resolveExtraMounts: the same raw host and sandbox path means
# "mount as-is" (no link); `~` and relative sandbox paths are under the guest home.
for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
  raw_host="${MOUNT_HOSTS[$i]}"
  raw_sandbox="${MOUNT_SANDBOXES[$i]}"
  expanded_host="$(expand_host_mount_path "$raw_host")" || exit 1
  host="$(resolve_host_path "$expanded_host")"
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
  MOUNT_HOSTS[$i]="$host"
  MOUNT_SANDBOXES[$i]="$sandbox"
done

protected_kits=()
if [[ "$PROTECT_FILES" == true ]]; then
  for kit in "${KITS[@]+"${KITS[@]}"}"; do
    case "$kit" in
      git+*|*'://'*) continue ;;
      .|..|./*|../*|/*|~*|[A-Za-z]:/*) ;;
      *) continue ;;
    esac
    kit_host="$(resolve_host_path "$kit")"
    case "$kit_host" in
      "$CANONICAL"|"$CANONICAL/$CONTROL_DIR"|"$CANONICAL/$CONTROL_DIR"/*) continue ;;
    esac
    if [[ -d "$kit_host" ]]; then protected_kits+=("$kit_host"); fi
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
overlaps_config() {
  local path root
  path="$(normalized_guest_path "$1")" || return 0
  for root in "$CONFIG_GUEST" "$CONFIG_REAL_GUEST"; do
    if [[ "$root/" == "$path/"* || "$path/" == "$root/"* ]]; then return 0; fi
  done
  return 1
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
    if [[ "$host" == "$HOST_CONFIG_DIR" && "$host" == "${MOUNT_SANDBOXES[$i]}" ]]; then
      # The single read-only share below supplies this bind.
      MOUNT_HOSTS[i]=""
    else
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

if [[ "$RECREATE" -eq 1 ]]; then
  # Inventory errors are not proof that the VM is absent. Only drop its legacy
  # OpenCode copy after an owned VM was removed successfully, or verified absent.
  if recreate_entry="$(sandbox_entry_for_name "$NAME")"; then
    if ! entry_has_workspace "$recreate_entry" "$CANONICAL"; then
      echo "opencode-sbx: refusing to recreate sandbox $NAME for another workspace." >&2
      exit 1
    fi
    if ! "$SBX" rm --force "$NAME"; then
      echo "opencode-sbx: could not remove sandbox $NAME." >&2
      exit 1
    fi
  elif [[ $? -ne 1 ]]; then
    exit 1
  fi
  rm -rf -- "$LEGACY_GUEST_OPENCODE_HOME"
fi
if [[ "$PERSIST_SESSIONS" == "true" ]]; then
  mkdir -p -- "$PERSIST_HOME"
fi

EXISTING_ENTRY=""
if EXISTING_ENTRY="$(sandbox_entry_for_name "$NAME")"; then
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
  CREATED=1
  PUBLISH="${IN_VM_PORT}/tcp4"
  if [[ "$HOST_PORT" =~ ^[1-9][0-9]*$ ]] && [[ "$HOST_PORT" -le 65535 ]]; then
    PUBLISH="127.0.0.1:${HOST_PORT}:${IN_VM_PORT}/tcp4"
  fi
  create=( "$SBX" create --name "$NAME" --memory "$MEMORY" --cpus "$CPUS" --publish "$PUBLISH" )
  for kit in "${KITS[@]+"${KITS[@]}"}"; do
    [[ -n "$kit" ]] && create+=( --kit "$kit" )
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
    create+=( "$PERSIST_HOME" )
  fi
  seen_mounts=$'\n'
  for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
    host="${MOUNT_HOSTS[$i]}"
    [[ -n "$host" ]] || continue
    # First entry per host wins, like SbxCli.extraMountCreateArgs.
    [[ "$seen_mounts" == *$'\n'"$host"$'\n'* ]] && continue
    seen_mounts="$seen_mounts$host"$'\n'
    if [[ "$host" != "$CANONICAL" && -e "$host" ]]; then
      if [[ "${MOUNT_READONLY[$i]:-0}" == "1" ]]; then
        create+=( "$host:ro" )
      else
        create+=( "$host" )
      fi
    else
      echo "opencode-sbx: skipping mount $host: it does not exist on this machine." >&2
    fi
  done
  # The shared config is mounted exactly at its host spelling (no symlink resolution), so
  # XDG_CONFIG_HOME below names the same path inside the VM.
  if [[ "$SHARE_CONFIG" == "true" ]]; then
    create+=( "$HOST_CONFIG_DIR:ro" )
  fi
  "${create[@]}"
fi
if [[ "$SHARE_CONFIG" == true ]]; then
  if [[ "$CREATED" -eq 1 ]]; then
    EXISTING_ENTRY="$(sandbox_entry_for_name "$NAME")" || EXISTING_ENTRY=""
  fi
  if ! entry_has_workspace "$EXISTING_ENTRY" "$CANONICAL" ||
     ! entry_has_workspace "$EXISTING_ENTRY" "$HOST_CONFIG_DIR:ro" config; then
    echo "opencode-sbx: could not verify the read-only OpenCode config mount on $NAME. Check sbx ls --json before using --recreate (deletes VM-only data)." >&2
    exit 1
  fi
  XDG_CONFIG_HOME="$(guest_bind_path "${HOST_CONFIG_DIR%/opencode}")"
  export XDG_CONFIG_HOME
  serve_env+=( -e XDG_CONFIG_HOME )
fi

for ((i = 0; i < ${#MOUNT_HOSTS[@]}; i++)); do
  host="${MOUNT_HOSTS[$i]}"
  sandbox="${MOUNT_SANDBOXES[$i]}"
  [[ -n "$sandbox" && "$host" != "$sandbox" && -e "$host" ]] || continue
  if [[ "$CREATED" -eq 1 ]] || entry_has_workspace "$EXISTING_ENTRY" "$host" || entry_has_workspace "$EXISTING_ENTRY" "$host:ro"; then
    link_mount "$host" "$sandbox"
  fi
done

if [[ "$PERSIST_SESSIONS" == "true" && -n "${PERSIST_HOME:-}" && -d "$PERSIST_HOME" ]]; then
  if [[ "$CREATED" -eq 1 ]] || workspace_has "$PERSIST_HOME"; then
    link_mount "$PERSIST_HOME" "$PERSIST_GUEST" replace
  fi
fi

# Never send the serve credentials to another published service or a UDP port.
port_mappings() {
  local ports
  ports="$("$SBX" ports "$NAME" --json 2>/dev/null)" || return 1
  sbx_json_rows "$ports" "$IN_VM_PORT" ports
}
same_web_sandbox() {
  local current id
  current="$(sandbox_entry_for_name "$NAME")" || return 1
  entry_has_workspace "$current" "$CANONICAL" || return 1
  id="$(sbx_json_rows "[$current]" "$NAME" id)" || return 1
  [[ -n "$id" && "$id" == "$web_sandbox_id" ]]
}
previous_port=""
web_sandbox_id=""
publish_web_port() {
  local mappings
  if [[ "$CREATED" -eq 1 || -z "$HOST_PORT" ]]; then return 0; fi
  mappings="$(port_mappings)" || {
    echo "opencode-sbx: could not verify the sandbox port mappings." >&2
    return 1
  }
  if grep -q "^$HOST_PORT " <<< "$mappings"; then return 0; fi
  if ! web_sandbox_id="$(sbx_json_rows "[$EXISTING_ENTRY]" "$NAME" id)" || ! same_web_sandbox; then
    echo "opencode-sbx: could not verify the sandbox identity; keeping the current port mapping." >&2
    return 1
  fi
  if ! "$SBX" ports "$NAME" --publish "127.0.0.1:${HOST_PORT}:${IN_VM_PORT}/tcp4" >/dev/null; then
    echo "opencode-sbx: could not publish 127.0.0.1:${HOST_PORT}; keeping the current port mapping." >&2
    return 1
  fi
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
  local i port owner_pid="$$"
  for ((i = 0; i < 90; i++)); do
    # The parent execs sbx below. Do not linger after a failed/closed serve.
    kill -0 "$owner_pid" 2>/dev/null || return 0
    while read -r port _; do
      [[ -n "$port" && ( -z "$HOST_PORT" || "$port" == "$HOST_PORT" ) ]] || continue
      if healthy "http://127.0.0.1:${port}/global/health" ||
         healthy "http://127.0.0.1:${port}/api/info" ||
         healthy "http://127.0.0.1:${port}/api/status" ||
         healthy "http://127.0.0.1:${port}/api/health"; then
        if [[ -n "$previous_port" ]] && kill -0 "$owner_pid" 2>/dev/null && same_web_sandbox; then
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
