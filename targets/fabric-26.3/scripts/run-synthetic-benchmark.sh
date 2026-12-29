#!/bin/sh
set -eu
exec "$(dirname "$0")/../../../scripts/dev" --target fabric-26.3 --benchmark synthetic "$@"
