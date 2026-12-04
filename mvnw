#!/bin/sh
# Envoy Maven Wrapper with shared workspace-local .m2 cache (ADR 0002).
# Works identically from the root checkout and linked .worktrees/<slug> branches,
# keeping both the Maven distribution and local repository inside <repo-root>/.m2.
set -eu

SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
PROPS_FILE="$SCRIPT_DIR/.mvn/wrapper/maven-wrapper.properties"

if [ ! -f "$PROPS_FILE" ]; then
  echo "ERROR: Missing $PROPS_FILE" >&2
  exit 1
fi

# Resolve the shared git common root so linked worktrees share <repo-root>/.m2.
if command -v git >/dev/null 2>&1 && GIT_COMMON_DIR="$(git -C "$SCRIPT_DIR" rev-parse --git-common-dir 2>/dev/null)"; then
  case "$GIT_COMMON_DIR" in
    /*) WORKSPACE_ROOT="$(CDPATH= cd -- "$GIT_COMMON_DIR/.." && pwd)" ;;
    *)  WORKSPACE_ROOT="$(CDPATH= cd -- "$SCRIPT_DIR/$GIT_COMMON_DIR/.." && pwd)" ;;
  esac
else
  WORKSPACE_ROOT="$SCRIPT_DIR"
fi

MAVEN_USER_HOME="${MAVEN_USER_HOME:-$WORKSPACE_ROOT/.m2}"
export MAVEN_USER_HOME

DISTRIBUTION_URL="$(awk -F= '/^distributionUrl=/{sub(/^distributionUrl=/, ""); print; exit}' "$PROPS_FILE" | tr -d '\r')"
if [ -z "$DISTRIBUTION_URL" ]; then
  echo "ERROR: distributionUrl not set in $PROPS_FILE" >&2
  exit 1
fi

ARCHIVE_NAME="${DISTRIBUTION_URL##*/}"
case "$ARCHIVE_NAME" in
  *-bin.tar.gz) DIST_NAME="${ARCHIVE_NAME%-bin.tar.gz}" ;;
  *-bin.zip)    DIST_NAME="${ARCHIVE_NAME%-bin.zip}" ;;
  *.tar.gz)     DIST_NAME="${ARCHIVE_NAME%.tar.gz}" ;;
  *.zip)        DIST_NAME="${ARCHIVE_NAME%.zip}" ;;
  *)            DIST_NAME="$ARCHIVE_NAME" ;;
esac

DISTS_BASE="$MAVEN_USER_HOME/wrapper/dists"
MVN_HOME="$DISTS_BASE/$DIST_NAME"
MVN_BIN="$MVN_HOME/bin/mvn"

if [ ! -x "$MVN_BIN" ]; then
  mkdir -p "$DISTS_BASE"
  TMP_DIR="$(mktemp -d "$DISTS_BASE/.download.XXXXXX")"
  trap 'rm -rf "$TMP_DIR"' EXIT INT TERM
  ARCHIVE_PATH="$TMP_DIR/$ARCHIVE_NAME"

  if command -v curl >/dev/null 2>&1; then
    curl -fsSL "$DISTRIBUTION_URL" -o "$ARCHIVE_PATH"
  elif command -v wget >/dev/null 2>&1; then
    wget -qO "$ARCHIVE_PATH" "$DISTRIBUTION_URL"
  else
    echo "ERROR: Neither curl nor wget is available to download $DISTRIBUTION_URL" >&2
    exit 1
  fi

  case "$ARCHIVE_NAME" in
    *.tar.gz|*.tgz)
      tar -xzf "$ARCHIVE_PATH" -C "$TMP_DIR"
      ;;
    *.zip)
      if command -v unzip >/dev/null 2>&1; then
        unzip -q "$ARCHIVE_PATH" -d "$TMP_DIR"
      elif command -v jar >/dev/null 2>&1; then
        (cd "$TMP_DIR" && jar xf "$ARCHIVE_PATH")
      else
        echo "ERROR: Neither unzip nor jar is available to extract $ARCHIVE_NAME" >&2
        exit 1
      fi
      ;;
    *)
      echo "ERROR: Unsupported archive format: $ARCHIVE_NAME" >&2
      exit 1
      ;;
  esac

  if [ ! -x "$TMP_DIR/$DIST_NAME/bin/mvn" ]; then
    echo "ERROR: Extracted archive did not contain $DIST_NAME/bin/mvn" >&2
    exit 1
  fi

  rm -rf "$MVN_HOME"
  mv "$TMP_DIR/$DIST_NAME" "$MVN_HOME"
  chmod +x "$MVN_BIN"
  rm -rf "$TMP_DIR"
  trap - EXIT INT TERM
fi

HAS_LOCAL_REPO=0
for arg in "$@"; do
  case "$arg" in
    -Dmaven.repo.local=*) HAS_LOCAL_REPO=1 ;;
  esac
done

if [ "$HAS_LOCAL_REPO" -eq 0 ]; then
  LOCAL_REPO="$MAVEN_USER_HOME/repository"
  mkdir -p "$LOCAL_REPO"
  exec "$MVN_BIN" "-Dmaven.repo.local=$LOCAL_REPO" "$@"
else
  exec "$MVN_BIN" "$@"
fi
