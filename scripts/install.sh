#!/bin/bash
# Mezze Language Installer
#
# Installs the `mez` CLI for end users.
#
#   ./scripts/install.sh
#
# Builds the native binary + runtime jar from this checkout via gradle,
# installs them into ~/.mezze/, and adds ~/.mezze/bin to your shell's PATH.
#
# All build + copy work is delegated to `gradle :cli:installNative` —
# see cli/build.gradle.kts for the actual logic. This script's only
# unique responsibility is the PATH wiring at the end.
#
# Layout after install:
#   ~/.mezze/bin/mez            # native binary (~80 MB Mach-O / ELF)
#   ~/.mezze/lib/mezze-lang.jar # JVM fallback used by `mez dev` and `mez build`

set -e

GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

MEZZE_HOME="$HOME/.mezze"

echo -e "${BLUE}"
echo "    __  ___                     "
echo "   /  |/  /__  ________  ___    "
echo "  / /|_/ / _ \\/_  /_  / / _ \\   "
echo " / /  / /  __/ / /_/ /_/  __/   "
echo "/_/  /_/\\___/ /___/___/\\___/    "
echo -e "${NC}"
echo "Mezze Language Installer"
echo ""

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(dirname "$SCRIPT_DIR")"

if [ ! -f "$REPO_ROOT/gradlew" ]; then
    echo "Error: $REPO_ROOT does not look like the Mezze repo (no gradlew)."
    echo "Run this script from inside the Mezze checkout."
    exit 1
fi

echo "Building + installing native binary and runtime jar (~3 min first time)..."
echo ""
cd "$REPO_ROOT"
./gradlew :cli:installNative

echo ""
echo -e "${GREEN}Installed to $MEZZE_HOME${NC}"
ls -lh "$MEZZE_HOME/bin/mez" "$MEZZE_HOME/lib/mezze-lang.jar" 2>/dev/null | sed 's/^/  /'
echo ""

# ---- shell setup: mez on PATH, and tab completion -------------------------
# Added to the shell's rc file when it can be written; printed otherwise (a
# read-only rc, e.g. managed by home-manager, or MEZ_NO_MODIFY_RC set).
case "$SHELL" in
    */zsh)  SHELL_CONFIG="$HOME/.zshrc"; SHELL_NAME=zsh
            PATH_LINE='export PATH="$HOME/.mezze/bin:$PATH"'
            COMPLETION='command -v mez >/dev/null && eval "$(COMPLETE=zsh mez)"' ;;
    */bash) SHELL_CONFIG="$HOME/.bashrc"; SHELL_NAME=bash
            PATH_LINE='export PATH="$HOME/.mezze/bin:$PATH"'
            COMPLETION='command -v mez >/dev/null && eval "$(COMPLETE=bash mez)"' ;;
    */fish) SHELL_CONFIG="$HOME/.config/fish/config.fish"; SHELL_NAME=fish
            PATH_LINE='fish_add_path $HOME/.mezze/bin'
            COMPLETION='type -q mez; and COMPLETE=fish mez | source' ;;
    *)      SHELL_CONFIG="$HOME/.profile"; SHELL_NAME=sh
            PATH_LINE='export PATH="$HOME/.mezze/bin:$PATH"'
            COMPLETION= ;;
esac

LINES=()
grep -q '.mezze/bin' "$SHELL_CONFIG" 2>/dev/null || LINES+=("$PATH_LINE")
if [ -n "$COMPLETION" ] && ! grep -qF "COMPLETE=$SHELL_NAME mez" "$SHELL_CONFIG" 2>/dev/null; then
    LINES+=("$COMPLETION")
fi

writable() {
    if [ -e "$SHELL_CONFIG" ]; then [ -w "$SHELL_CONFIG" ]
    else mkdir -p "$(dirname "$SHELL_CONFIG")" 2>/dev/null && [ -w "$(dirname "$SHELL_CONFIG")" ]; fi
}

if [ ${#LINES[@]} -eq 0 ]; then
    echo -e "${GREEN}PATH and tab completion already set up in $SHELL_CONFIG${NC}"
elif [ -z "${MEZ_NO_MODIFY_RC:-}" ] && writable; then
    { echo ""; echo "# mez: on PATH, with tab completion (added by the mez installer)"; printf '%s\n' "${LINES[@]}"; } >> "$SHELL_CONFIG"
    echo -e "${GREEN}Added to $SHELL_CONFIG:${NC}"
    printf '  %s\n' "${LINES[@]}"
else
    echo -e "${YELLOW}$SHELL_CONFIG was left alone (read-only, or MEZ_NO_MODIFY_RC is set). Add:${NC}"
    printf '  %s\n' "${LINES[@]}"
fi

echo ""
echo "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
echo ""
echo -e "${GREEN}Done. Open a new terminal (or source $SHELL_CONFIG), then:${NC}"
echo ""
echo "  mez --version"
echo "  mez init my_app --app"
echo "  cd my_app && mez dev"
echo ""
