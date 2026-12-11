#!/usr/bin/env bash
set -euo pipefail

tag="$1"
version="$2"

if [[ ! "$tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "::error::Release tag '$tag' is malformed. Expected a stable release tag of the form vMAJOR.MINOR.PATCH" >&2
    exit 1
fi

if [[ "$tag" != "v$version" ]]; then
    echo "::error::Release tag '$tag' does not match project version $version. Expected tag: v$version" >&2
    exit 1
fi

exit 0