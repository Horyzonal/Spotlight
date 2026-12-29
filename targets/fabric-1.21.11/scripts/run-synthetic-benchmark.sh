#!/bin/sh
set -eu
exec "$(dirname "$0")/../../../scripts/dev" --target fabric-1.21.11 --benchmark synthetic "$@"
