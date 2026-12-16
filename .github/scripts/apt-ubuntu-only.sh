#!/usr/bin/env bash
# Leaves apt with Ubuntu's own archives, and makes it retry a failed download. The hosted runners also list
# repositories of other vendors (packages.microsoft.com), from which no workflow installs anything, and one of them
# answering with an error fails every "apt-get update". Every job that runs apt-get calls this first.
set -euo pipefail
echo 'Acquire::Retries "5";' | sudo tee /etc/apt/apt.conf.d/90smalt-retries > /dev/null
for list in /etc/apt/sources.list.d/*; do
  # the runners name the archive by its host or through the mirror list of the cloud they run in
  if [ -f "$list" ] && ! grep -qE 'ubuntu\.com|apt-mirrors' "$list"; then
    echo "apt source left out: $list"
    sudo rm -f "$list"
  fi
done
