#!/usr/bin/env bash
set -euxo pipefail

lein uberjar
docker build --pull -t game-catalog:latest .
