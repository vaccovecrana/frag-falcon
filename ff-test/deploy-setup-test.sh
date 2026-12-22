#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

assert_eq() {
  local expected="$1" actual="$2" msg="$3"
  [ "$expected" = "$actual" ] || fail "$msg (expected '$expected', got '$actual')"
}

assert_contains() {
  local haystack="$1" needle="$2" msg="$3"
  case "$haystack" in
    *"$needle"*) ;;
    *) fail "$msg (missing '$needle' in: $haystack)" ;;
  esac
}

assert_not_contains() {
  local haystack="$1" needle="$2" msg="$3"
  case "$haystack" in
    *"$needle"*) fail "$msg (unexpected '$needle' in: $haystack)" ;;
  esac
}

fixtures="$tmp/fixtures"
mkdir -p "$fixtures"
mkdir -p "$tmp/tarsrc/frag-falcon-1.2.3"
printf 'fixture flc\n' > "$tmp/tarsrc/frag-falcon-1.2.3/flc"
tar -czf "$fixtures/tarball.tgz" -C "$tmp/tarsrc" frag-falcon-1.2.3
hash="$(sha256sum "$fixtures/tarball.tgz" | awk '{ print $1 }')"
other_hash="$(printf '0000000000000000000000000000000000000000000000000000000000000000')"
printf '%s  frag-falcon-1.2.3.tar.gz\n' "$hash" > "$fixtures/tarball.sha256"

cat > "$fixtures/rel-1.2.3.json" <<EOF
{
  "tag_name": "1.2.3",
  "assets": [
    {
      "url": "https://api.github.com/repos/vaccovecrana/frag-falcon/releases/assets/1",
      "name": "frag-falcon-1.2.3.tar.gz",
      "uploader": {
        "login": "bot",
        "name": "decoy-uploader-name"
      },
      "digest": "sha256:${hash}",
      "browser_download_url": "https://github.com/vaccovecrana/frag-falcon/releases/download/1.2.3/frag-falcon-1.2.3.tar.gz"
    },
    {
      "name": "frag-falcon-1.2.3.tar.gz.sha256",
      "digest": null,
      "browser_download_url": "https://github.com/vaccovecrana/frag-falcon/releases/download/1.2.3/frag-falcon-1.2.3.tar.gz.sha256"
    }
  ]
}
EOF

cat > "$fixtures/rel-1.1.3.json" <<EOF
{
  "tag_name": "1.1.3",
  "assets": [
    {
      "name": "frag-falcon.tar.gz",
      "digest": "sha256:${hash}",
      "browser_download_url": "https://github.com/vaccovecrana/frag-falcon/releases/download/1.1.3/frag-falcon.tar.gz"
    }
  ]
}
EOF

cat > "$fixtures/rel-noasset.json" <<EOF
{
  "tag_name": "noasset",
  "assets": [
    {
      "name": "notes.txt",
      "digest": null,
      "browser_download_url": "https://github.com/vaccovecrana/frag-falcon/releases/download/noasset/notes.txt"
    }
  ]
}
EOF

cat > "$fixtures/rel-nodigest.json" <<EOF
{
  "tag_name": "nodigest",
  "assets": [
    {
      "name": "frag-falcon-nodigest.tar.gz",
      "digest": null,
      "browser_download_url": "https://github.com/vaccovecrana/frag-falcon/releases/download/nodigest/frag-falcon-nodigest.tar.gz"
    }
  ]
}
EOF

mkdir -p "$tmp/bin"
cat > "$tmp/bin/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
log="${MOCK_CURL_LOG:?}"
printf '%s\n' "$*" >> "$log"
out=""
url=""
while [ $# -gt 0 ]; do
  case "$1" in
    -o) out="$2"; shift 2 ;;
    --retry) shift 2 ;;
    -*) shift ;;
    *) url="$1"; shift ;;
  esac
done
[ -n "$out" ] || exit 2
case "$url" in
  https://api.github.com/repos/vaccovecrana/frag-falcon/releases/tags/1.2.3)
    cp "$MOCK_FIXTURES/rel-1.2.3.json" "$out" ;;
  https://api.github.com/repos/vaccovecrana/frag-falcon/releases/tags/1.1.3)
    cp "$MOCK_FIXTURES/rel-1.1.3.json" "$out" ;;
  https://api.github.com/repos/vaccovecrana/frag-falcon/releases/tags/noasset)
    cp "$MOCK_FIXTURES/rel-noasset.json" "$out" ;;
  https://api.github.com/repos/vaccovecrana/frag-falcon/releases/tags/nodigest)
    cp "$MOCK_FIXTURES/rel-nodigest.json" "$out" ;;
  https://api.github.com/repos/vaccovecrana/frag-falcon/releases/latest)
    cp "$MOCK_FIXTURES/rel-1.1.3.json" "$out" ;;
  https://github.com/vaccovecrana/frag-falcon/releases/download/1.2.3/frag-falcon-1.2.3.tar.gz)
    cp "$MOCK_FIXTURES/tarball.tgz" "$out" ;;
  https://github.com/vaccovecrana/frag-falcon/releases/download/1.2.3/frag-falcon-1.2.3.tar.gz.sha256)
    cp "$MOCK_FIXTURES/tarball.sha256" "$out" ;;
  https://github.com/vaccovecrana/frag-falcon/releases/download/1.1.3/frag-falcon.tar.gz)
    cp "$MOCK_FIXTURES/tarball.tgz" "$out" ;;
  https://example.test/frag-falcon.tar.gz)
    cp "$MOCK_FIXTURES/tarball.tgz" "$out" ;;
  https://example.test/frag-falcon.tar.gz.sha256)
    cp "$MOCK_FIXTURES/tarball.sha256" "$out" ;;
  https://example.test/missing.tar.gz|https://example.test/missing.tar.gz.sha256)
    exit 22 ;;
  *) exit 22 ;;
esac
EOF
chmod +x "$tmp/bin/curl"

cat > "$tmp/bin/wget-mock" <<'EOF'
#!/bin/bash
set -euo pipefail
log="${MOCK_WGET_LOG:?}"
printf '%s\n' "$*" >> "$log"
out=""
url=""
while [ $# -gt 0 ]; do
  case "$1" in
    -O) out="$2"; shift 2 ;;
    -q) shift ;;
    *) url="$1"; shift ;;
  esac
done
[ -n "$out" ] || exit 2
case "$url" in
  https://example.test/frag-falcon.tar.gz)
    cp "$MOCK_FIXTURES/tarball.tgz" "$out" ;;
  *) exit 22 ;;
esac
EOF
chmod +x "$tmp/bin/wget-mock"

export MOCK_CURL_LOG="$tmp/curl.log"
export MOCK_FIXTURES="$fixtures"
: > "$MOCK_CURL_LOG"
export PATH="$tmp/bin:$PATH"

# shellcheck source=../deploy/setup.sh
source "$repo_root/deploy/setup.sh"

reset_vars() {
  repo_slug="vaccovecrana/frag-falcon"
  repo_url="https://github.com/vaccovecrana/frag-falcon"
  legacy_asset="frag-falcon.tar.gz"
  target_unit="$tmp/flc.service"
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
  existing_unit=""
  stage_dir=""
  resolved_url=""
  resolved_digest=""
  explicit_sha256=""
  tmp_dir="$(mktemp -d "$tmp/case.XXXXXX")"
}

# --- #52: explicit --version resolution -------------------------------------

: > "$MOCK_CURL_LOG"
(
  reset_vars
  version="1.2.3"
  resolve_release
  printf '%s\n%s\n' "$resolved_url" "$resolved_digest" > "$tmp/out-version"
)
[ "$(sed -n '1p' "$tmp/out-version")" = "https://github.com/vaccovecrana/frag-falcon/releases/download/1.2.3/frag-falcon-1.2.3.tar.gz" ] || fail "version resolved to wrong versioned asset"
[ "$(sed -n '2p' "$tmp/out-version")" = "$hash" ] || fail "version digest mismatch"
assert_contains "$(cat "$MOCK_CURL_LOG")" "releases/tags/1.2.3" "version request did not use tag API"
assert_not_contains "$(cat "$MOCK_CURL_LOG")" "releases/latest" "version request touched latest"

: > "$MOCK_CURL_LOG"
if (
  reset_vars
  version="9.9.9"
  resolve_release
) > "$tmp/out-missing-tag" 2>&1; then
  fail "missing tag unexpectedly succeeded"
fi
assert_contains "$(cat "$tmp/out-missing-tag")" "release tag '9.9.9'" "missing tag error not actionable"
assert_contains "$(cat "$MOCK_CURL_LOG")" "releases/tags/9.9.9" "missing tag did not query tag API"
assert_not_contains "$(cat "$MOCK_CURL_LOG")" "releases/latest" "missing tag fell back to latest"

: > "$MOCK_CURL_LOG"
if (
  reset_vars
  version="noasset"
  resolve_release
) > "$tmp/out-noasset" 2>&1; then
  fail "release without tarball asset unexpectedly succeeded"
fi
assert_contains "$(cat "$tmp/out-noasset")" "no release tarball asset" "missing asset error not actionable"

if (
  reset_vars
  version="bad?tag"
  resolve_release
) > "$tmp/out-bad-tag" 2>&1; then
  fail "invalid tag unexpectedly succeeded"
fi
assert_contains "$(cat "$tmp/out-bad-tag")" "invalid release tag" "invalid tag error not actionable"

: > "$MOCK_CURL_LOG"
(
  reset_vars
  version="1.1.3"
  resolve_release
  printf '%s\n%s\n' "$resolved_url" "$resolved_digest" > "$tmp/out-legacy"
)
[ "$(sed -n '1p' "$tmp/out-legacy")" = "https://github.com/vaccovecrana/frag-falcon/releases/download/1.1.3/frag-falcon.tar.gz" ] || fail "legacy tag did not select stable asset"
[ "$(sed -n '2p' "$tmp/out-legacy")" = "$hash" ] || fail "legacy API digest fallback failed"

: > "$MOCK_CURL_LOG"
(
  reset_vars
  resolve_release
  printf '%s\n%s\n' "$resolved_url" "$resolved_digest" > "$tmp/out-latest"
)
[ "$(sed -n '1p' "$tmp/out-latest")" = "https://github.com/vaccovecrana/frag-falcon/releases/download/1.1.3/frag-falcon.tar.gz" ] || fail "latest did not resolve stable asset"
assert_contains "$(cat "$MOCK_CURL_LOG")" "releases/latest" "latest did not query latest API"

: > "$MOCK_CURL_LOG"
if (
  reset_vars
  version="nodigest"
  resolve_release
) > "$tmp/out-nodigest" 2>&1; then
  fail "release without digest unexpectedly succeeded"
fi
assert_contains "$(cat "$tmp/out-nodigest")" "no SHA-256 digest available" "missing digest error not actionable"

# --- #59: checksum and URL handling -----------------------------------------

: > "$MOCK_CURL_LOG"
(
  reset_vars
  url="http://example.test/frag-falcon.tar.gz"
  explicit_sha256="$hash"
  resolve_release
  printf '%s\n%s\n' "$resolved_url" "$resolved_digest" > "$tmp/out-http"
)
[ "$(sed -n '1p' "$tmp/out-http")" = "http://example.test/frag-falcon.tar.gz" ] || fail "HTTP --url was not accepted"
[ "$(sed -n '2p' "$tmp/out-http")" = "$hash" ] || fail "explicit --sha256 not preserved"

: > "$MOCK_CURL_LOG"
(
  reset_vars
  url="https://example.test/frag-falcon.tar.gz"
  resolve_release
  printf '%s\n' "$resolved_digest" > "$tmp/out-url-sidecar"
)
[ "$(sed -n '1p' "$tmp/out-url-sidecar")" = "$hash" ] || fail "URL sidecar checksum not resolved"

if (
  reset_vars
  url="https://example.test/missing.tar.gz"
  resolve_release
) > "$tmp/out-url-nochecksum" 2>&1; then
  fail "URL without checksum unexpectedly succeeded"
fi
assert_contains "$(cat "$tmp/out-url-nochecksum")" "no SHA-256 digest for --url" "missing URL checksum error not actionable"

cp "$fixtures/tarball.tgz" "$tmp/local.tar.gz"
printf '%s  local.tar.gz\n' "$hash" > "$tmp/local.tar.gz.sha256"
(
  reset_vars
  url="file://$tmp/local.tar.gz"
  resolve_release
  printf '%s\n' "$resolved_digest" > "$tmp/out-file-sidecar"
)
[ "$(sed -n '1p' "$tmp/out-file-sidecar")" = "$hash" ] || fail "file:// sidecar checksum not resolved"

: > "$MOCK_CURL_LOG"
(
  reset_vars
  download_release_tarball "https://github.com/vaccovecrana/frag-falcon/releases/download/1.2.3/frag-falcon-1.2.3.tar.gz" "$hash" "$tmp_dir/tarball"
)
assert_contains "$(cat "$MOCK_CURL_LOG")" "frag-falcon-1.2.3.tar.gz" "tarball download did not run"

if (
  reset_vars
  download_release_tarball "https://github.com/vaccovecrana/frag-falcon/releases/download/1.2.3/frag-falcon-1.2.3.tar.gz" "$other_hash" "$tmp_dir/bad"
) > "$tmp/out-bad-sha" 2>&1; then
  fail "checksum mismatch unexpectedly succeeded"
fi
assert_contains "$(cat "$tmp/out-bad-sha")" "checksum mismatch" "checksum mismatch error not actionable"
[ ! -e "$tmp/out-bad-extracted" ] || fail "unexpected extraction"

# wget fallback when curl is unavailable
wgetbin="$tmp/wgetbin"
mkdir -p "$wgetbin"
for tool in awk sed grep cp rm mktemp sha256sum mkdir head cat basename; do
  ln -s "$(command -v "$tool")" "$wgetbin/$tool"
done
cp "$tmp/bin/wget-mock" "$wgetbin/wget"
chmod +x "$wgetbin/wget"
(
  reset_vars
  PATH="$wgetbin"
  export PATH
  export MOCK_WGET_LOG="$tmp/wget.log"
  : > "$MOCK_WGET_LOG"
  download_file "https://example.test/frag-falcon.tar.gz" "$tmp_dir/wget.tgz"
  [ -f "$tmp_dir/wget.tgz" ] || exit 1
  grep -q "frag-falcon.tar.gz" "$MOCK_WGET_LOG" || exit 1
) || fail "wget fallback failed"

# --- #59: port, path, host validation ---------------------------------------

valid_api_port 1 || fail "port 1 should be valid"
valid_api_port 65535 || fail "port 65535 should be valid"
for p in 0 65536 abc '' 7070x; do
  if valid_api_port "$p"; then fail "port '$p' should be invalid"; fi
done

if (
  reset_vars
  api_port="0"
  validate_config
) > "$tmp/out-port0" 2>&1; then
  fail "validate_config accepted port 0"
fi
assert_contains "$(cat "$tmp/out-port0")" "1..65535" "port error not actionable"

if (
  reset_vars
  vm_dir=$'relative\nbad'
  validate_config
) > "$tmp/out-newline" 2>&1; then
  fail "validate_config accepted newline in path"
fi
assert_contains "$(cat "$tmp/out-newline")" "control characters" "control char error not actionable"

if (
  reset_vars
  install_dir="relative/path"
  validate_config
) > "$tmp/out-relative" 2>&1; then
  fail "validate_config accepted relative path"
fi
assert_contains "$(cat "$tmp/out-relative")" "absolute path" "relative path error not actionable"

if (
  reset_vars
  vm_dir="/var/lib/flc/vm with space"
  validate_config
) > "$tmp/out-space" 2>&1; then
  fail "validate_config accepted whitespace in path"
fi
assert_contains "$(cat "$tmp/out-space")" "whitespace" "whitespace path error not actionable"

if (
  reset_vars
  user="bad user"
  validate_config
) > "$tmp/out-user" 2>&1; then
  fail "validate_config accepted invalid user"
fi
assert_contains "$(cat "$tmp/out-user")" "invalid user name" "user validation error not actionable"

if (
  reset_vars
  api_host=$'127.0.0.1\nExecStart=/bin/true'
  validate_config
) > "$tmp/out-host" 2>&1; then
  fail "validate_config accepted injected api-host"
fi
assert_contains "$(cat "$tmp/out-host")" "control characters" "host validation error not actionable"

# --- #59: systemd unit generation/quoting and old-unit parsing --------------

(
  reset_vars
  install_dir="/opt/flc/a%b"
  write_unit
  cat "$target_unit" > "$tmp/unit-new"
)
assert_contains "$(cat "$tmp/unit-new")" 'WorkingDirectory=/opt/flc/a%%b' "WorkingDirectory not escaped"
assert_contains "$(cat "$tmp/unit-new")" 'ExecStart="/opt/flc/a%%b/flc"' "ExecStart executable not quoted/escaped"
assert_contains "$(cat "$tmp/unit-new")" '"--vm-dir=/var/lib/flc/vm"' "ExecStart vm-dir not quoted"
assert_contains "$(cat "$tmp/unit-new")" '"--api-port=7070"' "ExecStart api-port not quoted"
assert_contains "$(cat "$tmp/unit-new")" '"--token-registries=docker.io,ghcr.io"' "ExecStart default token-registries missing"

(
  reset_vars
  target_unit="$tmp/unit-token-custom.service"
  token_registries="$(merge_registry_lists "$token_registries" "codefloe.com,ghcr.io,CODEFLOE.COM")"
  assert_eq "docker.io,ghcr.io,codefloe.com" "$token_registries" "token registry merge/dedupe failed"
  write_unit
  cat "$target_unit" > "$tmp/unit-token-custom"
)
assert_contains "$(cat "$tmp/unit-token-custom")" '"--token-registries=docker.io,ghcr.io,codefloe.com"' "custom token-registries not quoted"
custom_exec="$(sed -n 's/^ExecStart=//p' "$tmp/unit-token-custom" | head -1)"
assert_eq "docker.io,ghcr.io,codefloe.com" "$(unit_exec_option "$custom_exec" token-registries)" "custom token-registries parse failed"

(
  reset_vars
  token_registries=""
  target_unit="$tmp/unit-token-empty.service"
  write_unit
  cat "$target_unit" > "$tmp/unit-token-empty"
)
assert_not_contains "$(cat "$tmp/unit-token-empty")" "--token-registries" "empty token-registries should omit flag"

(
  reset_vars
  parse_args --token-registries codefloe.com --token-registries=registry.example.com:5000 --yes
  assert_eq "codefloe.com,registry.example.com:5000" "$token_registry_additions" "parse_args token-registries failed"
  assert_eq 1 "$assume_yes" "parse_args --yes failed"
)

(
  reset_vars
  token_registries="docker.io,ghcr.io"
  token_registry_additions="codefloe.com"
  token_registries="$(merge_registry_lists "$token_registries" "$token_registry_additions")"
  validate_config
)
for bad in "bad host" "docker.io,,ghcr.io" $'docker.io\nExecStart=/bin/true'; do
  if (
    reset_vars
    token_registries="$bad"
    validate_config
  ) > "$tmp/out-bad-registry" 2>&1; then
    fail "validate_config accepted bad token-registries: $bad"
  fi
done

cat > "$tmp/unit-old" <<'EOF'
[Service]
User=olduser
WorkingDirectory=/opt/old
ExecStart=/opt/old/flc --vm-dir=/var/old/vm --oci-dir=/var/old/oci --api-host=10.0.0.1 --api-port=8080
EOF
assert_eq "olduser" "$(unit_setting "$tmp/unit-old" User)" "old unit User parse failed"
assert_eq "/opt/old" "$(unit_setting "$tmp/unit-old" WorkingDirectory)" "old unit WorkingDirectory parse failed"
old_exec="$(sed -n 's/^ExecStart=//p' "$tmp/unit-old" | head -1)"
assert_eq "/var/old/vm" "$(unit_exec_option "$old_exec" vm-dir)" "old unit vm-dir parse failed"
assert_eq "/var/old/oci" "$(unit_exec_option "$old_exec" oci-dir)" "old unit oci-dir parse failed"
assert_eq "10.0.0.1" "$(unit_exec_option "$old_exec" api-host)" "old unit api-host parse failed"
assert_eq "8080" "$(unit_exec_option "$old_exec" api-port)" "old unit api-port parse failed"

new_exec="$(sed -n 's/^ExecStart=//p' "$tmp/unit-new" | head -1)"
assert_eq "/var/lib/flc/vm" "$(unit_exec_option "$new_exec" vm-dir)" "new quoted unit vm-dir parse failed"
assert_eq "7070" "$(unit_exec_option "$new_exec" api-port)" "new quoted unit api-port parse failed"
assert_eq "/opt/flc/a%b" "$(unit_setting "$tmp/unit-new" WorkingDirectory)" "new escaped WorkingDirectory unquote failed"

# --- #40: reference systemd unit matches generated default template ---------

ref_unit="$repo_root/deploy/flc.service"
generated_unit="$tmp/flc-generated.service"
(
  reset_vars
  target_unit="$generated_unit"
  write_unit
)
strip_unit() {
  awk '!/^[[:space:]]*#/ && NF { sub(/[[:space:]]+$/, ""); print }' "$1"
}
if ! diff -u <(strip_unit "$ref_unit") <(strip_unit "$generated_unit") > "$tmp/unit-boundary.diff"; then
  cat "$tmp/unit-boundary.diff" >&2
  fail "deploy/flc.service differs from write_unit defaults ($ref_unit vs $generated_unit)"
fi

echo "all deploy setup shell tests passed"
