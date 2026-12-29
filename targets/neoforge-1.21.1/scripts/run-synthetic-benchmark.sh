#!/bin/sh
set -eu
exec "$(dirname "$0")/../../../scripts/dev" --target neoforge-1.21.1 --benchmark synthetic "$@"
