#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Does an image start its own program where there is no network?
#
#   scripts/image-starts-offline.sh IMAGE TEXT      TEXT: something the program itself prints once it runs
#
# The image is unpacked anew first, and its cache directory is empty. Without that, a start line that installs
# something (`uv run`) can pass on the machine that has just built the image: the file times still match, and the
# package index is still cached. The same image then fails wherever it is pulled.
set -euo pipefail

image="${1:?usage: image-starts-offline.sh IMAGE TEXT}"
text="${2:?usage: image-starts-offline.sh IMAGE TEXT}"
copy="offline-start-$$"
env_file="$(mktemp)"
cleanup() {
  docker rm -f "$copy" "$copy-source" >/dev/null 2>&1 || true
  docker image rm "$copy" >/dev/null 2>&1 || true
  rm -f "$env_file"
}
trap cleanup EXIT
config() { docker image inspect --format "$1" "$image"; }

docker create --name "$copy-source" "$image" >/dev/null
docker export "$copy-source" | docker import --platform "$(config '{{.Os}}/{{.Architecture}}')" - "$copy" >/dev/null

# An unpacked copy has no settings of its own: give it the image's.
config '{{range .Config.Env}}{{println .}}{{end}}' >"$env_file"
start=()
while IFS= read -r word; do
  if [ -n "$word" ]; then start+=("$word"); fi
done < <(config '{{range .Config.Entrypoint}}{{println .}}{{end}}{{range .Config.Cmd}}{{println .}}{{end}}')

echo "starting without a network: ${start[*]}"
docker run -d --name "$copy" --network none --tmpfs /root/.cache --env-file "$env_file" \
  --workdir "$(config '{{.Config.WorkingDir}}')" --user "$(config '{{.Config.User}}')" "$copy" "${start[@]}" >/dev/null

for _ in {1..60}; do
  running="$(docker inspect --format '{{.State.Running}}' "$copy")"
  log="$(docker logs "$copy" 2>&1)"
  case "$log" in
    *"$text"*) echo "started: \"$text\""; exit 0 ;;
  esac
  if [ "$running" = false ]; then break; fi
  sleep 1
done
echo "$image did not print \"$text\" without a network:" >&2
printf '%s\n' "$log" | tail -20 >&2
exit 1
