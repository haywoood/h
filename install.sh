#!/usr/bin/env bash
# install [name] — symlink the repo's h script into ~/.local/bin
set -euo pipefail
name="${1:-h}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
case ":$PATH:" in
  *":$HOME/.local/bin:"*) ;;
  *) echo "warning: $HOME/.local/bin is not on PATH" >&2 ;;
esac
ln -sfn "$root/h" "$HOME/.local/bin/$name"
# warm the TUI dep (offline installs still work — non-TUI paths need no deps)
(cd "$root" && bb prepare) || echo "warning: bb prepare failed (TUI will not load)" >&2
echo "installed '$name' -> $root/h"
echo "try: $name ls   (and: $name doctor)"
