#!/usr/bin/env bash
set -euo pipefail
unset http_proxy https_proxy all_proxy HTTP_PROXY HTTPS_PROXY ALL_PROXY
cd /mnt/d/scenic-ticketing-system
python3 ops/fault/run_fault_tests.py
