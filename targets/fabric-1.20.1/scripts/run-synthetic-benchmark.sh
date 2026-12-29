#!/bin/sh
set -eu
exec "$(dirname "$0")/../../../scripts/dev" --target fabric-1.20.1 --benchmark synthetic "$@"
