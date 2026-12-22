#!/usr/bin/env bash
#
# frag-falcon installer / upgrader for a rootless, systemd-based deployment.
#
#   curl -fsSL https://raw.githubusercontent.com/vaccovecrana/frag-falcon/main/deploy/setup.sh -o /tmp/ff-setup.sh
#   sudo bash /tmp/ff-setup.sh
#
# It downloads the latest release tarball from GitHub, provisions the service
# user and directories, installs the binaries (with fg_usermap's file caps),
# hardens the vm-dir in /etc/fstab, installs a customized flc.service, and prints
# the commands to enable and start the service. Re-run it to upgrade: it reads
# the existing unit to reuse the user/dirs/API settings.
#
# Everything can be answered non-interactively with flags (for Ansible etc.):
#
#   --user NAME          service user                 (default flc)
#   --vm-dir PATH        VM working set              (default /var/lib/flc/vm)
#   --oci-dir PATH       OCI blob cache              (default /var/lib/flc/oci)
#   --install-dir PATH   binaries location           (default /opt/flc)
#   --api-host HOST      API bind address            (default 127.0.0.1)
#   --api-port PORT      API port                    (default 7070)
#   --token-registries LIST
#                        registries allowed to request anonymous Bearer tokens;
#                        adds to the default docker.io,ghcr.io list (on upgrade
#                        the existing unit value is kept and new entries added)
#   --version TAG        install a specific release tag instead of latest
#   --url URL            use an explicit tarball URL (http(s):// or file://)
#   --sha256 HEX         expected SHA-256 of the tarball (optional for GitHub
#                        releases; required for --url without a .sha256 sidecar)
#   --yes                do not prompt; use flags/defaults
#
# frag-falcon itself never runs as root: cap_net_admin comes from the unit's
# AmbientCapabilities, and the subuid/subgid range is mapped by fg_usermap.
set -euo pipefail

# `su` (without a login shell) can leave the sbin dirs out of PATH, so setcap,
# useradd, usermod and getent are not found. Add them so the script works the
# same whether invoked via `sudo` or `su`.
export PATH="/usr/local/sbin:/usr/sbin:/sbin:${PATH:-/usr/bin:/bin}"

repo_slug="vaccovecrana/frag-falcon"
repo_url="https://github.com/${repo_slug}"
legacy_asset="frag-falcon.tar.gz"
target_unit="/etc/systemd/system/flc.service"

user="flc"
install_dir="/opt/flc"
vm_dir="/var/lib/flc/vm"
oci_dir="/var/lib/flc/oci"
api_host="127.0.0.1"
api_port="7070"
token_registries="docker.io,ghcr.io"
token_registry_additions=""
version=""
url=""
sha256=""
assume_yes=0

set_user=0
set_vm_dir=0
set_oci_dir=0
set_install_dir=0
set_api_host=0
set_api_port=0

existing_unit=""
tmp_dir=""
stage_dir=""
resolved_url=""
resolved_digest=""
explicit_sha256=""

usage() {
  awk 'NR>1 && /^#/ { sub(/^# ?/, ""); print; next } NR>1 { exit }' "$0"
}

die() {
  echo "error: $*" >&2
  exit 1
}

# Locate an installed flc.service anywhere in systemd's search path (a unit may
# live in the vendor dir /usr/lib/systemd/system, not only /etc). Empty when not
# installed.
find_unit() {
  local p
  p="$(systemctl show -p FragmentPath --value flc.service 2>/dev/null || true)"
  if [ -n "$p" ] && [ -f "$p" ]; then
    printf '%s\n' "$p"
    return 0
  fi
  for p in /etc/systemd/system/flc.service \
           /run/systemd/system/flc.service \
           /usr/local/lib/systemd/system/flc.service \
           /usr/lib/systemd/system/flc.service; do
    if [ -f "$p" ]; then
      printf '%s\n' "$p"
      return 0
    fi
  done
  return 1
}

normalize_sha256() {
  local s="$1"
  [[ "$s" =~ ^[0-9a-fA-F]{64}$ ]] || return 1
  printf '%s\n' "${s,,}"
}

validate_safe_text() {
  local label="$1" value="$2"
  [ -n "$value" ] || die "$label must not be empty"
  if [[ "$value" =~ [[:cntrl:]] ]]; then
    die "$label must not contain control characters"
  fi
}

validate_username() {
  local value="$1"
  validate_safe_text "user" "$value"
  [[ "$value" =~ ^[A-Za-z_][A-Za-z0-9._-]*$ ]] || die "invalid user name: $value"
}

validate_path() {
  local label="$1" value="$2"
  validate_safe_text "$label" "$value"
  case "$value" in
    /*) ;;
    *) die "$label must be an absolute path: $value" ;;
  esac
  if [[ "$value" =~ [[:space:]] ]]; then
    die "$label must not contain whitespace: $value"
  fi
}

valid_api_port() {
  local value="$1" n
  case "$value" in
    ''|*[!0-9]*) return 1 ;;
  esac
  n=$((10#$value))
  [ "$n" -ge 1 ] && [ "$n" -le 65535 ]
}

validate_registry_list() {
  local label="$1" value="$2" item rest
  [ -n "$value" ] || return 0
  rest="$value"
  while :; do
    item="${rest%%,*}"
    [ -n "$item" ] || die "$label contains an empty registry"
    if ! [[ "$item" =~ ^[][A-Za-z0-9._:-]+$ ]]; then
      die "invalid registry in $label: $item"
    fi
    [ "$item" = "$rest" ] && break
    rest="${rest#*,}"
  done
}

merge_registry_lists() {
  local IFS=',' out=() list item existing found
  for list in "$@"; do
    [ -n "$list" ] || continue
    for item in $list; do
      item="${item,,}"
      found=0
      for existing in "${out[@]}"; do
        if [ "$existing" = "$item" ]; then
          found=1
          break
        fi
      done
      if [ "$found" = 0 ]; then
        out+=("$item")
      fi
    done
  done
  printf '%s' "${out[*]}"
}

validate_config() {
  validate_username "$user"
  validate_path "install-dir" "$install_dir"
  validate_path "vm-dir" "$vm_dir"
  validate_path "oci-dir" "$oci_dir"
  validate_safe_text "api-host" "$api_host"
  [[ "$api_host" =~ ^[A-Za-z0-9._:-]+$ ]] || die "invalid api-host: $api_host"
  valid_api_port "$api_port" || die "api-port must be an integer in 1..65535: $api_port"
  api_port="$((10#$api_port))"
  validate_registry_list "token-registries" "$token_registries"
  if [ -n "$sha256" ]; then
    explicit_sha256="$(normalize_sha256 "$sha256")" || die "invalid --sha256 value: $sha256"
  fi
}

systemd_escape() {
  local s="$1" with_dollar="$2" out="" c i
  for ((i = 0; i < ${#s}; i++)); do
    c="${s:i:1}"
    case "$c" in
      '\') out+='\\' ;;
      '"') out+='\"' ;;
      '%') out+='%%' ;;
      '$')
        if [ "$with_dollar" = 1 ]; then
          out+='$$'
        else
          out+="$c"
        fi
        ;;
      *) out+="$c" ;;
    esac
  done
  printf '%s' "$out"
}

systemd_quote_value() {
  printf '"%s"' "$(systemd_escape "$1" 0)"
}

systemd_quote_arg() {
  printf '"%s"' "$(systemd_escape "$1" 1)"
}

systemd_unquote_value() {
  local v="$1" out="" c next i
  if [ "${#v}" -ge 2 ] && [ "${v:0:1}" = '"' ] && [ "${v: -1}" = '"' ]; then
    v="${v:1:${#v}-2}"
  fi
  for ((i = 0; i < ${#v}; i++)); do
    c="${v:i:1}"
    case "$c" in
      '\')
        i=$((i + 1))
        if [ "$i" -lt "${#v}" ]; then
          next="${v:i:1}"
          out+="$next"
        fi
        ;;
      '%')
        if [ "${v:i+1:1}" = '%' ]; then
          out+='%'
          i=$((i + 1))
        else
          out+='%'
        fi
        ;;
      '$')
        if [ "${v:i+1:1}" = '$' ]; then
          out+='$'
          i=$((i + 1))
        else
          out+='$'
        fi
        ;;
      *) out+="$c" ;;
    esac
  done
  printf '%s' "$out"
}

write_unit() {
  local install_q vm_q oci_q host_q exe_q token_q=""
  install_q="$(systemd_escape "$install_dir" 0)"
  vm_q="$(systemd_quote_arg "--vm-dir=$vm_dir")"
  oci_q="$(systemd_quote_arg "--oci-dir=$oci_dir")"
  host_q="$(systemd_quote_arg "--api-host=$api_host")"
  exe_q="$(systemd_quote_arg "$install_dir/flc")"
  if [ -n "$token_registries" ]; then
    token_q="$(systemd_quote_arg "--token-registries=$token_registries")"
  fi
  cat > "$target_unit" <<EOF
[Unit]
Description=frag-falcon libkrun microVM hypervisor
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$user
Group=$user
WorkingDirectory=$install_q
ExecStart=$exe_q $vm_q $oci_q $host_q $(systemd_quote_arg "--api-port=$api_port")${token_q:+ $token_q}
AmbientCapabilities=CAP_NET_ADMIN
CapabilityBoundingSet=CAP_NET_ADMIN CAP_SETUID CAP_SETGID
Restart=on-failure
KillMode=process
SyslogIdentifier=flc

[Install]
WantedBy=multi-user.target
EOF
}

unit_setting() {
  local file="$1" key="$2" val
  val="$(sed -n "s/^${key}=//p" "$file" | head -1)"
  systemd_unquote_value "$val"
}

unit_exec_option() {
  local line="$1" name="$2" re
  re="\"--${name}=(([^\"\\\\]|\\\\.)*)\""
  if [[ "$line" =~ $re ]]; then
    systemd_unquote_value "\"${BASH_REMATCH[1]}\""
    return 0
  fi
  re="(^|[[:space:]])--${name}=([^[:space:]]+)"
  if [[ "$line" =~ $re ]]; then
    systemd_unquote_value "${BASH_REMATCH[2]}"
    return 0
  fi
  return 1
}

download_file() {
  local url="$1" dest="$2" src
  case "$url" in
    file://*)
      src="${url#file://}"
      [ -f "$src" ] || return 1
      cp -- "$src" "$dest" || return 1
      return 0
      ;;
  esac
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --retry 3 -o "$dest" "$url"
  else
    wget -q -O "$dest" "$url"
  fi
}

release_tag_name() {
  local file="$1"
  sed -n 's/^[[:space:]]*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$file" | head -1
}

parse_release_assets() {
  local file="$1"
  awk '
    function extract(line, key,   rest, re) {
      re = "\"" key "\"[[:space:]]*:[[:space:]]*\"[^\"]*\""
      if (match(line, re)) {
        rest = substr(line, RSTART, RLENGTH)
        sub(".*\"[[:space:]]*:[[:space:]]*\"", "", rest)
        sub("\"$", "", rest)
        return rest
      }
      return ""
    }
    /"assets"[[:space:]]*:/ { in_assets = 1; next }
    in_assets && /^[[:space:]]*\][[:space:]]*,?[[:space:]]*$/ { in_assets = 0; next }
    in_assets && !in_asset && /^[[:space:]]*\{/ {
      in_asset = 1; depth = 1; name = ""; url = ""; digest = ""; next
    }
    in_asset {
      if (depth == 1) {
        v = extract($0, "name"); if (v != "") name = v
        v = extract($0, "browser_download_url"); if (v != "") url = v
        v = extract($0, "digest"); if (v != "") digest = v
      }
      n = gsub(/\{/, "{"); m = gsub(/\}/, "}")
      depth += n - m
      if (depth <= 0) {
        print name "\t" url "\t" digest
        in_asset = 0
      }
    }
  ' "$file"
}

asset_url_by_name() {
  local tabfile="$1" name="$2"
  awk -F '\t' -v want="$name" '$1 == want { print $2; exit }' "$tabfile"
}

asset_digest_by_name() {
  local tabfile="$1" name="$2"
  awk -F '\t' -v want="$name" '$1 == want { print $3; exit }' "$tabfile"
}

parse_sha256_file() {
  local file="$1" line sha
  [ -s "$file" ] || return 1
  line="$(awk 'NF { print; exit }' "$file")" || return 1
  sha="${line%%[[:space:]]*}"
  normalize_sha256 "$sha"
}

combine_sha256() {
  local v result=""
  for v in "$@"; do
    [ -n "$v" ] || continue
    if ! v="$(normalize_sha256 "$v")"; then
      echo "error: invalid SHA-256 digest: $v" >&2
      return 2
    fi
    if [ -n "$result" ] && [ "$result" != "$v" ]; then
      echo "error: conflicting SHA-256 digests: $result != $v" >&2
      return 2
    fi
    result="$v"
  done
  [ -n "$result" ] || return 1
  printf '%s\n' "$result"
}

resolve_release() {
  if [ -n "$url" ]; then
    validate_safe_text "url" "$url"
    resolved_url="$url"
    if [ -n "$explicit_sha256" ]; then
      resolved_digest="$explicit_sha256"
      return 0
    fi
    if download_file "${url}.sha256" "$tmp_dir/url.sha256" 2>/dev/null; then
      if ! resolved_digest="$(parse_sha256_file "$tmp_dir/url.sha256")"; then
        die "invalid checksum sidecar: ${url}.sha256"
      fi
      return 0
    fi
    die "no SHA-256 digest for --url $url; pass --sha256 or provide ${url}.sha256"
  fi

  local api_url release_json assets_tsv release_tag enc_version
  local asset_name asset_url sidecar_url sidecar_digest api_digest expected
  release_json="$tmp_dir/release.json"
  assets_tsv="$tmp_dir/assets.tsv"

  if [ -n "$version" ]; then
    validate_safe_text "version" "$version"
    if ! [[ "$version" =~ ^[A-Za-z0-9][A-Za-z0-9._+/-]*$ ]] || [[ "$version" == *..* ]]; then
      die "invalid release tag: $version"
    fi
    enc_version="$(printf '%s' "$version" | sed 's/%/%25/g; s|/|%2F|g')"
    api_url="https://api.github.com/repos/$repo_slug/releases/tags/$enc_version"
  else
    api_url="https://api.github.com/repos/$repo_slug/releases/latest"
  fi

  if ! download_file "$api_url" "$release_json"; then
    if [ -n "$version" ]; then
      die "could not resolve release tag '$version' (tag not found or GitHub API unavailable)"
    fi
    die "could not resolve the latest release from GitHub API"
  fi

  release_tag="$(release_tag_name "$release_json")"
  [ -n "$release_tag" ] || die "release metadata has no tag_name"
  if [ -n "$version" ] && [ "$release_tag" != "$version" ]; then
    die "GitHub API returned release '$release_tag' for requested tag '$version'"
  fi

  parse_release_assets "$release_json" > "$assets_tsv"

  asset_name="frag-falcon-${release_tag}.tar.gz"
  asset_url="$(asset_url_by_name "$assets_tsv" "$asset_name")"
  if [ -z "$asset_url" ]; then
    asset_name="$legacy_asset"
    asset_url="$(asset_url_by_name "$assets_tsv" "$asset_name")"
  fi
  [ -n "$asset_url" ] || die "release '$release_tag' has no release tarball asset (expected frag-falcon-${release_tag}.tar.gz or ${legacy_asset})"

  api_digest="$(asset_digest_by_name "$assets_tsv" "$asset_name")"
  if [ -n "$api_digest" ]; then
    case "$api_digest" in
      sha256:*) api_digest="${api_digest#sha256:}" ;;
      *) api_digest="" ;;
    esac
    if [ -n "$api_digest" ]; then
      normalize_sha256 "$api_digest" >/dev/null || die "release asset '$asset_name' has an invalid digest"
    fi
  fi

  sidecar_digest=""
  sidecar_url="$(asset_url_by_name "$assets_tsv" "${asset_name}.sha256")"
  if [ -n "$sidecar_url" ]; then
    if ! download_file "$sidecar_url" "$tmp_dir/sidecar.sha256"; then
      die "could not download checksum asset '${asset_name}.sha256'"
    fi
    if ! sidecar_digest="$(parse_sha256_file "$tmp_dir/sidecar.sha256")"; then
      die "invalid checksum asset '${asset_name}.sha256'"
    fi
  fi

  if ! expected="$(combine_sha256 "$explicit_sha256" "$sidecar_digest" "$api_digest")"; then
    die "no SHA-256 digest available (or digest sources disagree) for release '$release_tag' asset '$asset_name'; pass --sha256"
  fi
  resolved_url="$asset_url"
  resolved_digest="$expected"
}

compute_sha256() {
  local file="$1" sum
  sum="$(sha256sum "$file" | awk '{ print $1 }')" || return 1
  normalize_sha256 "$sum"
}

download_release_tarball() {
  local url="$1" expected="$2" dest="$3" actual
  if ! download_file "$url" "$dest"; then
    die "could not download release tarball: $url"
  fi
  if ! actual="$(compute_sha256 "$dest")"; then
    die "could not compute SHA-256 for downloaded tarball"
  fi
  if [ "$actual" != "$expected" ]; then
    die "checksum mismatch for $url: expected $expected, got $actual"
  fi
}

parse_args() {
  local argv=() a
  for a in "$@"; do
    case "$a" in
      --*=*) argv+=("${a%%=*}" "${a#*=}") ;;
      *) argv+=("$a") ;;
    esac
  done
  set -- "${argv[@]}"
  while [ $# -gt 0 ]; do
    case "$1" in
      --user) [ $# -ge 2 ] || die "option --user requires a value"; user="$2"; set_user=1; shift 2 ;;
      --vm-dir) [ $# -ge 2 ] || die "option --vm-dir requires a value"; vm_dir="$2"; set_vm_dir=1; shift 2 ;;
      --oci-dir) [ $# -ge 2 ] || die "option --oci-dir requires a value"; oci_dir="$2"; set_oci_dir=1; shift 2 ;;
      --install-dir) [ $# -ge 2 ] || die "option --install-dir requires a value"; install_dir="$2"; set_install_dir=1; shift 2 ;;
      --api-host) [ $# -ge 2 ] || die "option --api-host requires a value"; api_host="$2"; set_api_host=1; shift 2 ;;
      --api-port) [ $# -ge 2 ] || die "option --api-port requires a value"; api_port="$2"; set_api_port=1; shift 2 ;;
      --token-registries)
        [ $# -ge 2 ] || die "option --token-registries requires a value"
        if [ -n "$2" ]; then
          token_registry_additions="${token_registry_additions:+$token_registry_additions,}$2"
        fi
        shift 2
        ;;
      --version) [ $# -ge 2 ] || die "option --version requires a value"; version="$2"; shift 2 ;;
      --url) [ $# -ge 2 ] || die "option --url requires a value"; url="$2"; shift 2 ;;
      --sha256) [ $# -ge 2 ] || die "option --sha256 requires a value"; sha256="$2"; shift 2 ;;
      --yes|-y) assume_yes=1; shift ;;
      -h|--help) usage; exit 0 ;;
      *) die "unknown option: $1 (try --help)" ;;
    esac
  done
}

cleanup() {
  if [ -n "${tmp_dir:-}" ]; then
    rm -rf "$tmp_dir"
  fi
  if [ -n "${stage_dir:-}" ]; then
    rm -rf "$stage_dir"
  fi
}

main() {
  parse_args "$@"

  [ "$(id -u)" -eq 0 ] || die "run as root (sudo bash $0 ...)"
  for t in tar setcap systemctl useradd usermod getent awk sed grep mktemp sha256sum; do
    command -v "$t" >/dev/null 2>&1 || die "$t is required"
  done
  command -v curl >/dev/null 2>&1 || command -v wget >/dev/null 2>&1 || die "curl or wget is required"

  # --- reuse the existing deployment's settings on upgrade --------------------
  existing_unit="$(find_unit || true)"
  if [ -n "$existing_unit" ]; then
    echo "existing install detected: $existing_unit"
    if [ "$existing_unit" != "$target_unit" ]; then
      echo "note: $existing_unit is shadowed by $target_unit"
    fi
    existing_exec="$(sed -n 's/^ExecStart=//p' "$existing_unit" | head -1)"
    existing_user="$(unit_setting "$existing_unit" User)"
    existing_workdir="$(unit_setting "$existing_unit" WorkingDirectory)"
    existing_vm="$(unit_exec_option "$existing_exec" vm-dir || true)"
    existing_oci="$(unit_exec_option "$existing_exec" oci-dir || true)"
    existing_host="$(unit_exec_option "$existing_exec" api-host || true)"
    existing_port="$(unit_exec_option "$existing_exec" api-port || true)"
    if existing_token="$(unit_exec_option "$existing_exec" token-registries 2>/dev/null)"; then
      token_registries="$existing_token"
    fi
    [ "$set_user" = 1 ] || user="${existing_user:-$user}"
    [ "$set_vm_dir" = 1 ] || vm_dir="${existing_vm:-$vm_dir}"
    [ "$set_oci_dir" = 1 ] || oci_dir="${existing_oci:-$oci_dir}"
    [ "$set_install_dir" = 1 ] || install_dir="${existing_workdir:-$install_dir}"
    [ "$set_api_host" = 1 ] || api_host="${existing_host:-$api_host}"
    [ "$set_api_port" = 1 ] || api_port="${existing_port:-$api_port}"
  fi

  validate_registry_list "token-registries" "$token_registries"
  validate_registry_list "token-registries" "$token_registry_additions"
  token_registries="$(merge_registry_lists "$token_registries" "$token_registry_additions")"

  # --- interactive prompts (read from the tty, so `curl | bash` still works) ---
  prompt() {
    local __var="$1" __label="$2" __def="$3" __ans=""
    if [ "$assume_yes" = 1 ] || [ ! -r /dev/tty ]; then
      printf -v "$__var" '%s' "$__def"
      return
    fi
    read -r -p "$__label [$__def]: " __ans < /dev/tty || __ans=""
    printf -v "$__var" '%s' "${__ans:-$__def}"
  }

  prompt user      "Service user to create/use" "$user"
  prompt vm_dir    "VM storage dir (working set)" "$vm_dir"
  prompt oci_dir   "OCI blob cache dir" "$oci_dir"
  prompt api_host  "API bind host" "$api_host"

  validate_config

  # --- resolve and verify the release tarball --------------------------------
  tmp_dir="$(mktemp -d)"
  stage_dir=""
  trap cleanup EXIT

  echo "resolving release..."
  resolve_release
  [ -n "$resolved_url" ] || die "could not resolve a release tarball; pass --url or --version"
  [ -n "$resolved_digest" ] || die "no SHA-256 digest available for $resolved_url"

  tarball="$tmp_dir/frag-falcon.tar.gz"
  echo "downloading: $resolved_url"
  download_release_tarball "$resolved_url" "$resolved_digest" "$tarball"
  tar -tzf "$tarball" >/dev/null 2>&1 || die "downloaded file is not a gzip tarball"

  # --- stop the running service before replacing its binary -------------------
  if [ -n "$existing_unit" ] && systemctl is-active --quiet flc 2>/dev/null; then
    echo "stopping flc (upgrade)"
    systemctl stop flc
  fi

  # --- service user, kvm group ------------------------------------------------
  if ! id "$user" >/dev/null 2>&1; then
    echo "creating user: $user"
    useradd --system --create-home --shell /usr/sbin/nologin "$user"
  fi

  if getent group kvm >/dev/null 2>&1; then
    usermod -aG kvm "$user"
  else
    echo "warning: no 'kvm' group; ensure $user can read/write /dev/kvm" >&2
  fi

  # --- directories ------------------------------------------------------------
  for d in "$vm_dir" "$oci_dir"; do
    echo "creating dir: $d"
    mkdir -p "$d"
    chown "$user":"$user" "$d"
    chmod 0750 "$d"
  done

  # --- subuid/subgid range (arbitrary guest uids via fg_usermap) --------------
  subid_min="$(awk '/^SUB_UID_MIN/{print $2}' /etc/login.defs 2>/dev/null || true)"
  subid_count="$(awk '/^SUB_UID_COUNT/{print $2}' /etc/login.defs 2>/dev/null || true)"
  subid_min="${subid_min:-100000}"
  subid_count="${subid_count:-65536}"

  block_free() {
    local file="$1" start="$2" end="$3" _n s c e
    [ -f "$file" ] || return 0
    while IFS=: read -r _n s c; do
      [ -z "${s:-}" ] && continue
      e=$((s + c - 1))
      if [ "$start" -le "$e" ] && [ "$end" -ge "$s" ]; then
        return 1
      fi
    done < "$file"
    return 0
  }

  if grep -qE "^${user}:" /etc/subuid 2>/dev/null && grep -qE "^${user}:" /etc/subgid 2>/dev/null; then
    echo "subuid/subgid range already configured for $user"
  else
    start="$subid_min"
    while :; do
      end=$((start + subid_count - 1))
      if block_free /etc/subuid "$start" "$end" && block_free /etc/subgid "$start" "$end"; then
        break
      fi
      start=$((end + 1))
    done
    echo "allocating subuid/subgid range ${start}-${end} for $user"
    usermod --add-subuids "${start}-${end}" --add-subgids "${start}-${end}" "$user"
  fi

  # --- install binaries -------------------------------------------------------
  echo "installing binaries into: $install_dir"
  mkdir -p "$install_dir"
  stage_dir="$(mktemp -d "$install_dir/.stage.XXXXXX")"
  tar -xzf "$tarball" -C "$stage_dir" --strip-components=1

  helper="$stage_dir/fg_usermap"
  if [ -f "$helper" ]; then
    echo "setting fg_usermap capabilities"
    chown root:"$user" "$helper"
    chmod 0750 "$helper"
    setcap 'cap_setuid,cap_setgid+ep' "$helper"
  else
    echo "warning: $install_dir/fg_usermap not found; the launcher will fall back to a single-uid map" >&2
  fi

  shopt -s dotglob nullglob
  staged=("$stage_dir"/*)
  shopt -u dotglob nullglob
  [ "${#staged[@]}" -gt 0 ] || die "downloaded release contains no files"
  for f in "${staged[@]}"; do
    mv -f "$f" "$install_dir"/
  done
  rmdir "$stage_dir"

  # --- harden the vm-dir in /etc/fstab ----------------------------------------
  fstab_changed=0
  if ! awk -v d="$vm_dir" '$1==d && $2==d {found=1} END{exit !found}' /etc/fstab 2>/dev/null; then
    echo "adding vm-dir hardening to /etc/fstab"
    printf '%s %s none bind,nosuid,nodev,noexec 0 0\n' "$vm_dir" "$vm_dir" >> /etc/fstab
    fstab_changed=1
  fi

  # --- install the systemd unit -----------------------------------------------
  echo "writing $target_unit"
  write_unit

  systemctl daemon-reload

  # --- final instructions -----------------------------------------------------
  cat <<EOF

Setup complete.

  service user : $user (group $user, member of kvm)
  install dir  : $install_dir
  vm-dir       : $vm_dir
  oci-dir      : $oci_dir
  api          : $api_host:$api_port
  token-regs   : $token_registries
  unit         : $target_unit

Next steps (run as root):

EOF

  if [ "$fstab_changed" = 1 ]; then
    cat <<EOF
  1. Apply the vm-dir hardening added to /etc/fstab:
       systemctl daemon-reload && mount -a

EOF
    step=2
  else
    step=1
  fi

  cat <<EOF
  $step. Enable and start the service:
       systemctl enable --now flc

Then open http://$api_host:$api_port/ (no authentication: keep it on a private
LAN segment or behind a VPN). Logs: journalctl -u flc -f.

To upgrade later, re-run this script; it reuses the settings above and leaves
starting the new binary to you.
EOF
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
