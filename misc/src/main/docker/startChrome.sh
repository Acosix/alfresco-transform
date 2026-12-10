#!/bin/bash

set -euo pipefail

# clean slate
rm -rf /var/cache/chrome/* /home/chrome/headless/* /tmp/chrome
mkdir -p /tmp/chrome
chown chrome:chrome /tmp/chrome

exec /sbin/setuser chrome google-chrome \
  --no-sandbox \
  --headless=new \
  --user-data-dir=/tmp/chrome/home/headless \
  --disk-cache-dir=/var/cache/chrome \
  --crash-dumps-dir=/tmp \
  --disable-gpu \
  --disable-software-rasterizer \
  --disable-translate \
  --disable-extensions \
  --disable-background-networking \
  --disable-dev-shm-usage \
  --disable-blink-features=AutomationControlled \
  --safebrowsing-disable-auto-update \
  --disable-sync \
  --disable-breakpad \
  --metrics-recording-only \
  --disable-default-apps \
  --no-first-run \
  --mute-audio \
  --hide-scrollbars \
  --remote-debugging-port=9222 \
  "about:blank" > /proc/1/fd/1 2>&1
