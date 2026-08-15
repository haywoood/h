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
echo "installed '$name' -> $root/h"
echo "try: $name ls   (and: $name doctor)"
