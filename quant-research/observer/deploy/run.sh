#!/bin/sh
# A foreground command for an isolated, single-instance Linux worker.
# No arguments means one strictly offline cycle with messaging disabled.
set -eu
umask 077
base=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
if [ "$#" -eq 0 ]; then
    set -- --once
fi
exec python3 -B "$base" "$@"
