#!/usr/bin/env bash
# Resolve the app version for a build from the current version state and the upstream sing-box tag.
#
# Usage: resolve-version.sh <current_version> <current_upstream_tag> <new_upstream_tag> <force>
#
# Version scheme: <major>.<upstream-encoded>.<branch patch>
#   - upstream 1.14.x -> 1.140.x, 1.15.x -> 1.150.x, 1.16.x -> 1.160.x
#   - upstream 2.0.x -> 1.200.x, 2.1.x -> 1.210.x
#   - within the same upstream minor, every new upstream tag bumps the patch by 1
#   - crossing to a new upstream minor resets the patch to 0
#
# Prints shell-assignable `key=value` lines:
#   version=..., upstream=..., prerelease=true|false, skip=true|false, changed=true|false
set -euo pipefail

cur_version="${1:?current version is required}"
cur_upstream="${2:-}"
new_tag="${3:?new upstream tag is required}"
force="${4:-false}"

if ! [[ "$new_tag" =~ ^v?([0-9]+)\.([0-9]+)\.[0-9]+ ]]; then
  echo "error: unsupported upstream tag format: $new_tag" >&2
  exit 1
fi
up_major="${BASH_REMATCH[1]}"
up_minor="${BASH_REMATCH[2]}"
if [ "$up_major" -le 1 ]; then
  # sing-box 1.x: encode the upstream minor as <minor>0 (1.14 -> 140, 1.15 -> 150).
  base=$(( up_minor * 10 ))
else
  # sing-box 2.x+: encode major and minor together (2.0 -> 200, 2.1 -> 210).
  base=$(( up_major * 100 + up_minor * 10 ))
fi

if ! [[ "$cur_version" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
  echo "error: unsupported VERSION_NAME format: $cur_version" >&2
  exit 1
fi
cur_major="${BASH_REMATCH[1]}"
cur_mid="${BASH_REMATCH[2]}"
cur_patch="${BASH_REMATCH[3]}"

if [ "$new_tag" = "$cur_upstream" ]; then
  version="$cur_version"
  skip="true"
else
  skip="false"
  if [ "$cur_mid" = "$base" ]; then
    version="${cur_major}.${base}.$(( cur_patch + 1 ))"
  else
    version="${cur_major}.${base}.0"
  fi
fi

if [ "$force" = "true" ]; then
  skip="false"
fi

# Upstream tags with a pre-release suffix (e.g. -beta.1) are published as pre-releases.
if [[ "$new_tag" == *-* ]]; then
  prerelease="true"
else
  prerelease="false"
fi

changed="false"
if [ "$version" != "$cur_version" ] || [ "$new_tag" != "$cur_upstream" ]; then
  changed="true"
fi

echo "version=$version"
echo "upstream=$new_tag"
echo "prerelease=$prerelease"
echo "skip=$skip"
echo "changed=$changed"
