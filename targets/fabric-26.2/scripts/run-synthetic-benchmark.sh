#!/bin/sh
set -eu
exec "$(dirname "$0")/../../../scripts/dev" --target fabric-26.2 --benchmark synthetic "$@"
