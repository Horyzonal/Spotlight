#!/bin/sh
set -eu
exec "$(dirname "$0")/../../../scripts/dev" --target forge-1.20.1 --benchmark synthetic "$@"
