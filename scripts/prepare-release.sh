#!/usr/bin/env bash
# prepare-release.sh X.Y.Z
#
# Promotes the [Unreleased] section of CHANGELOG.md into a dated version
# section, fixes up the compare links, and prints plain-text release notes
# (Russian headings, no markdown) ready for `gh release create --notes`.
#
# Workflow:
#   1. before a release, write the changes under "## [Unreleased]" in CHANGELOG.md
#   2. ./scripts/prepare-release.sh 3.6.0  (first runs unit tests + lint + detekt, as CI does)
#   3. copy the printed notes into `gh release create v3.6.0 ... --notes "..."`
set -euo pipefail

VER="${1:?usage: prepare-release.sh X.Y.Z}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CL="$ROOT/CHANGELOG.md"
CL_EN="$ROOT/CHANGELOG.en.md"
GRADLE_FILE="$ROOT/app/build.gradle.kts"
DATE="$(date +%Y-%m-%d)"
URL="https://github.com/AndyShaman/BYDMate"

# --- guard: both changelogs must exist ---
if [ ! -f "$CL" ]; then
  echo "error: missing $CL" >&2
  exit 1
fi
if [ ! -f "$CL_EN" ]; then
  echo "error: missing $CL_EN (required for in-app docs and release parity)" >&2
  exit 1
fi

# --- guard: app/build.gradle.kts versionName must match VER ---
GRADLE_VER="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$GRADLE_FILE" | head -n1)"
if [ "$GRADLE_VER" != "$VER" ]; then
  echo "error: app/build.gradle.kts versionName is '${GRADLE_VER:-<missing>}', expected '$VER'" >&2
  exit 1
fi

# --- guard: the hidden Alice / Smart Home / bridge features stay out of public notes ---
# (v4.7.0 shipped a "канал Алисы" line into the release and announcements)
PRIVATE='[Кк]анал[а-я]* [Аа]лис|[Аа]лис[а-я]* [Кк]анал|[Уу]мн[а-я]* [Дд]ом|[Aa]lice [Cc]hannel|[Ss]mart ?[Hh]ome|duckdns|bydmate-alice|bydmate-bridge|bridge\.ai-handler'

check_unreleased() {
  local file="$1"
  local label
  label="$(basename "$file")"
  local unrel
  unrel="$(awk '/^## \[Unreleased\]/{f=1;next} /^## \[/{f=0} f' "$file")"
  if [ -z "$(printf '%s' "$unrel" | tr -d '[:space:]')" ]; then
    echo "error: [Unreleased] is empty in $label, nothing to release" >&2
    exit 1
  fi
  if printf '%s\n' "$unrel" | grep -nE "$PRIVATE" >&2; then
    echo "error: [Unreleased] in $label mentions a private feature (lines above) - reword or drop them" >&2
    exit 1
  fi
}

check_prev_heading() {
  local file="$1"
  local label
  label="$(basename "$file")"
  local prev
  prev="$(grep -m1 -oE '^## \[[0-9]+\.[0-9]+(\.[0-9]+)?\]' "$file" | tr -d '#[] ')"
  if [ -z "$prev" ]; then
    echo "error: could not find previous version heading in $label" >&2
    exit 1
  fi
  printf '%s\n' "$prev"
}

promote_changelog() {
  local file="$1"
  local out="$2"
  local label
  label="$(basename "$file")"
  local prev
  prev="$(grep -m1 -oE '^## \[[0-9]+\.[0-9]+(\.[0-9]+)?\]' "$file" | tr -d '#[] ')"
  if [ -z "$prev" ]; then
    echo "error: could not find previous version heading in $label" >&2
    exit 1
  fi

  awk -v ver="$VER" -v date="$DATE" '
    /^## \[Unreleased\]/ { print; print ""; print "## [" ver "] - " date; next }
    { print }
  ' "$file" > "$out.step1"

  awk -v ver="$VER" -v prev="$prev" -v url="$URL" '
    /^\[Unreleased\]:/ {
      print "[Unreleased]: " url "/compare/v" ver "...HEAD"
      print "[" ver "]: " url "/compare/v" prev "...v" ver
      next
    }
    { print }
  ' "$out.step1" > "$out"
  rm -f "$out.step1"

  echo "$label: [Unreleased] -> [$VER] - $DATE (prev v$prev)" >&2
}

# --- guard: [Unreleased] and previous version headings must be valid and matching in both changelogs ---
check_unreleased "$CL"
check_unreleased "$CL_EN"
prev_ru="$(check_prev_heading "$CL")"
prev_en="$(check_prev_heading "$CL_EN")"
if [ "$prev_ru" != "$prev_en" ]; then
  echo "error: previous version mismatch: CHANGELOG.md has '$prev_ru', CHANGELOG.en.md has '$prev_en'" >&2
  exit 1
fi
prev="$prev_ru"

# --- guard: app/build.gradle.kts versionCode must strictly exceed previous tag v$prev ---
GRADLE_CODE="$(awk '/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*[0-9]+/ { sub(/.*=[[:space:]]*/, ""); sub(/[^0-9].*/, ""); if (!f) { print; f=1 } }' "$GRADLE_FILE")"
if [ -z "$GRADLE_CODE" ]; then
  echo "error: app/build.gradle.kts is missing versionCode" >&2
  exit 1
fi
if (cd "$ROOT" && git rev-parse -q --verify "refs/tags/v$prev") >/dev/null 2>&1; then
  PREV_GRADLE="$(cd "$ROOT" && git show "v$prev:app/build.gradle.kts")"
  PREV_CODE="$(printf '%s\n' "$PREV_GRADLE" | awk '/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*[0-9]+/ { sub(/.*=[[:space:]]*/, ""); sub(/[^0-9].*/, ""); if (!f) { print; f=1 } }')"
  if [ -n "$PREV_CODE" ] && [ "$GRADLE_CODE" -le "$PREV_CODE" ]; then
    echo "error: app/build.gradle.kts versionCode ($GRADLE_CODE) must be greater than v$prev ($PREV_CODE)" >&2
    exit 1
  fi
fi

# --- gate: the same checks CI runs, so a release never ships what CI rejects ---
# (main CI runs after the push, i.e. after the APK is already out)
(cd "$ROOT" && ./gradlew :app:testDebugUnitTest :app:lintDebug :app:detekt --console=plain -q) || {
  echo "error: tests/lint/detekt failed - fix before releasing (reports: app/build/reports/)" >&2
  exit 1
}

# --- promote [Unreleased] -> [X.Y.Z] and update compare links atomically ---
CL_TMP="$CL.tmp"
CL_BAK="$CL.bak"
CL_EN_TMP="$CL_EN.tmp"
trap 'rm -f "$CL_TMP" "$CL_TMP.step1" "$CL_BAK" "$CL_EN_TMP" "$CL_EN_TMP.step1"' EXIT

promote_changelog "$CL" "$CL_TMP"
promote_changelog "$CL_EN" "$CL_EN_TMP"
cp -p "$CL" "$CL_BAK"
mv "$CL_TMP" "$CL"
if ! mv "$CL_EN_TMP" "$CL_EN"; then
  mv -f "$CL_BAK" "$CL" || true
  echo "error: failed to update CHANGELOG.en.md; restored CHANGELOG.md from backup" >&2
  exit 1
fi
rm -f "$CL_BAK"
trap - EXIT

echo "" >&2
echo "===== release notes for v$VER (plain text, paste into gh release) =====" >&2

# --- print plain-text notes: Russian headings, drop markdown ### ---
awk -v ver="$VER" '
  $0 ~ "^## \\[" ver "\\]" { f=1; next }
  /^## \[/ { f=0 }
  f {
    if ($0 ~ /^### Added/)   { print "Новое";       next }
    if ($0 ~ /^### Fixed/)   { print "Исправления"; next }
    if ($0 ~ /^### Changed/) { print "Изменено";    next }
    if ($0 ~ /^### /)        { sub(/^### /, ""); print; next }
    print
  }
' "$CL"

# --- APK SHA-256 for the release notes (AC-12) ---
APK="$ROOT/app/build/outputs/apk/release/BYDMate-v$VER.apk"
if [ -f "$APK" ]; then
  echo ""
  echo "SHA-256: $(shasum -a 256 "$APK" | cut -d' ' -f1)"
else
  echo "" >&2
  echo "note: $APK not found - build the APK, then append its SHA-256 to the notes manually" >&2
fi
